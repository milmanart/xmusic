package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.CandidateGenerator
import win.milmanart.xmusic.personalization.CandidateKind
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.DevicePreferenceBucket
import win.milmanart.xmusic.personalization.HomeSessionCoordinator
import win.milmanart.xmusic.personalization.ImportResult
import win.milmanart.xmusic.personalization.InMemoryPersonalizationStore
import win.milmanart.xmusic.personalization.PersonalizationStore
import win.milmanart.xmusic.personalization.RecommendationCandidate
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.telemetryJson
import win.milmanart.xmusic.xlog
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonElement

/**
 * Desktop personalization runtime: durable SQLite store (`<profile>/personalization.db`, in-memory fallback when
 * the DB cannot be opened), file model registry, [ChoiceTracker], [HomeSessionCoordinator], local-only [Telemetry],
 * encrypted backup export/import, and Connect account sync (`prefs.*` + `analytics` upload/clear) — the same
 * behavior the Android host implements in `XMusicApp`.
 *
 * Threading: SQLite access is serialized inside the store; Home session tasks run on a single-lane
 * [personalizationDispatcher]; telemetry writes go through one background executor so audio/UI threads never block on
 * disk. [close] flushes telemetry, cancels background loops, uninstalls Telemetry and closes the database.
 */
class DesktopPersonalizationService(
    profileDir: Path,
    private val prefs: Prefs,
    private val connectProvider: () -> ConnectClient?,
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val candidateListSer = ListSerializer(RecommendationCandidate.serializer())
    private val candidateLock = Any()
    private val lifecycleLock = Any()

    /** Durable SQLite store; null when opening failed and [store] is the in-memory fallback. */
    val sqliteStore: DesktopPersonalizationStore?
    val store: PersonalizationStore
    val registry: DesktopModelRegistry
    val choiceTracker: ChoiceTracker
    val homeSession: HomeSessionCoordinator
    val personalizationDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val telemetryExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "xmusic-telemetry").apply { isDaemon = true }
    }
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var started = false
    @Volatile private var closed = false
    @Volatile private var connectBound: ConnectClient? = null
    private var loopsStarted = false

    init {
        val sqlite = runCatching {
            DesktopPersonalizationStore(profileDir.resolve(DesktopPersonalizationStore.DB_NAME))
        }.onFailure {
            xlog("desktop: personalization database unavailable (${it::class.simpleName}); using in-memory store")
        }.getOrNull()
        sqliteStore = sqlite
        store = sqlite ?: InMemoryPersonalizationStore()
        registry = DesktopModelRegistry(profileDir)
        choiceTracker = ChoiceTracker(
            store = store,
            snapshotProvider = { desktopContextSnapshot() },
            nowUtcMs = { Platform.nowMs() },
        )
        homeSession = HomeSessionCoordinator(
            store = store,
            registry = registry,
            snapshotProvider = { desktopContextSnapshot() },
            candidateProvider = { habits ->
                val all = cachedCandidates()
                CandidateGenerator.generate(
                    ownPlaylists = all.filter { it.kind == CandidateKind.OWN_PLAYLIST },
                    curatedPlaylists = all.filter { it.kind == CandidateKind.CURATED_MOOD },
                    habits = habits,
                )
            },
            nowUtcMs = { Platform.nowMs() },
            sessionProvider = { choiceTracker.ensureSession("home") },
            deviceIdProvider = { connectProvider()?.ui?.value?.deviceId ?: "local-desktop" },
        )
    }

    /** True while the durable SQLite store is in use (false = in-memory fallback). */
    val isPersistent: Boolean get() = sqliteStore != null

    fun historyEnabled(): Boolean = store.historyEnabled()

    fun dataGeneration(): Long = store.dataGeneration()

    // ---- candidate cache (survives restarts in prefs.json, same key as Android) -------------------------------

    fun cachedCandidates(): List<RecommendationCandidate> = synchronized(candidateLock) {
        val raw = prefs.get(PREF_CANDIDATES) ?: return emptyList()
        runCatching { json.decodeFromString(candidateListSer, raw) }.getOrDefault(emptyList())
    }

    fun recordCandidates(items: List<RecommendationCandidate>) {
        if (items.isEmpty()) return
        synchronized(candidateLock) {
            val merged = CandidateGenerator.merge(cachedCandidates(), items, maxCandidates = 40)
            runCatching { prefs.put(PREF_CANDIDATES, json.encodeToString(candidateListSer, merged)) }
        }
    }

    // ---- lifecycle ---------------------------------------------------------------------------------------------

    /** Installs local [Telemetry] (writes through to the store) and logs `app_start`. Idempotent. */
    fun start() {
        synchronized(lifecycleLock) {
            if (started || closed) return
            started = true
        }
        Telemetry.install(
            Telemetry.Config(
                // Detailed fields stay developer-mode-only on desktop; basic action logs are always recorded.
                detailed = { prefs.get("ui.developer_mode") == "1" },
                now = { Platform.nowMs() },
                sessionId = { choiceTracker.currentSessionId() },
                writer = { event ->
                    runCatching {
                        telemetryExecutor.execute { runCatching { store.appendEvent(event) } }
                    }
                },
            ),
        )
        Telemetry.log(
            "app_start",
            source = "LIFECYCLE",
            payload = buildJsonObject {
                put("appVersion", DesktopGraph.APP_VERSION)
                put("detailed", Telemetry.isDetailed())
                put("historyEnabled", store.historyEnabled())
                put("dataGeneration", store.dataGeneration())
            },
        )
    }

    /** Binds the opt-in Connect client: remote `prefs.state` push plus the periodic prefs/analytics loops. */
    fun attachConnect(client: ConnectClient?) {
        if (client == null) return
        connectBound = client
        client.onPrefsState = { msg -> applyRemotePrefs(msg) }
        val startLoops = synchronized(lifecycleLock) {
            if (closed || loopsStarted) false else {
                loopsStarted = true
                true
            }
        }
        if (startLoops) {
            startAnalyticsUploadLoop()
            startPrefsSyncLoop()
        }
    }

    /**
     * Runs a personalization task on the single serial lane (Home generation/retrain/erase, impressions, curated
     * labels), logging failures instead of letting them kill the caller/composition.
     */
    fun launch(block: suspend () -> Unit) {
        if (closed) return
        serviceScope.launch(personalizationDispatcher) {
            try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                xlog("desktop: personalization task failed (${t::class.simpleName})")
            }
        }
    }

    /** Waits until every event queued before this call is written to the store. */
    fun flushTelemetry(timeoutMs: Long = 1_500L) {
        val latch = CountDownLatch(1)
        runCatching { telemetryExecutor.execute { latch.countDown() } }
        runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }
    }

    // ---- owner controls (Settings → Personalization) -----------------------------------------------------------

    fun setHistoryEnabled(on: Boolean) {
        if (on) {
            store.setHistoryEnabled(true)
            Telemetry.log(
                "setting_history_enabled",
                source = "SETTINGS",
                label = "on",
                payload = buildJsonObject { put("enabled", true) },
            )
        } else {
            Telemetry.log(
                "setting_history_enabled",
                source = "SETTINGS",
                label = "off",
                payload = buildJsonObject { put("enabled", false) },
            )
            flushTelemetry()
            store.setHistoryEnabled(false)
        }
    }

    /** Owner erase: drops local history + models and (when connected) the server analytics/prefs for this account. */
    suspend fun eraseHistoryAndServer(): Long {
        flushTelemetry()
        homeSession.eraseHistoryAndModels()
        clearServerAnalytics()
        return store.dataGeneration()
    }

    /** Encrypted snapshot export; logs `backup_export` ok/failed exactly like Android. */
    fun exportBackup(password: CharArray): Result<ByteArray> = runCatching {
        flushTelemetry()
        val snap = store.exportSnapshot(Platform.nowMs())
        val enc = DesktopBackupCrypto.encrypt(snap, password)
        Telemetry.log(
            "backup_export",
            source = "SETTINGS",
            label = "ok",
            payload = buildJsonObject {
                put("bytes", enc.size)
                put("events", snap.events.size)
                put("choices", snap.choices.size)
                put("predictions", snap.predictions.size)
                put("examples", snap.trainingExamples.size)
            },
        )
        enc
    }.onFailure { err ->
        Telemetry.log(
            "backup_export",
            source = "SETTINGS",
            label = "failed",
            payload = buildJsonObject {
                put("errorType", err::class.simpleName)
                put("message", err.message?.take(200))
            },
        )
    }

    /** Restores an encrypted snapshot (from Android or desktop) and resets serving to shadow. */
    fun importBackup(bytes: ByteArray, password: CharArray): Result<ImportResult> = runCatching {
        flushTelemetry()
        val snap = DesktopBackupCrypto.decrypt(bytes, password)
        val res = store.importSnapshot(snap)
        homeSession.resetModelsToShadow()
        Telemetry.log(
            "backup_import",
            source = "SETTINGS",
            label = "ok",
            payload = buildJsonObject {
                put("bytes", bytes.size)
                put("added", res.added)
                put("skippedDuplicates", res.skippedDuplicates)
                put("events", snap.events.size)
                put("choices", snap.choices.size)
            },
        )
        res
    }.onFailure { err ->
        Telemetry.log(
            "backup_import",
            source = "SETTINGS",
            label = "failed",
            payload = buildJsonObject {
                put("errorType", err::class.simpleName)
                put("message", err.message?.take(200))
            },
        )
    }

    /** Streams the local action log as JSONL (one event per line). */
    fun exportActionLog(out: OutputStream): Int {
        flushTelemetry()
        val count = when (val s = store) {
            is DesktopPersonalizationStore -> s.exportEventsJsonl(out)
            else -> {
                var n = 0
                for (event in s.allEvents(limit = 50_000)) {
                    out.write(telemetryJson.encodeToString(AnalyticsEvent.serializer(), event).toByteArray(Charsets.UTF_8))
                    out.write('\n'.code)
                    n++
                }
                out.flush()
                n
            }
        }
        Telemetry.log("action_log_export", source = "DEV_PANEL", label = "ok", payload = buildJsonObject { put("events", count) })
        return count
    }

    // ---- Connect sync: prefs.* + analytics ---------------------------------------------------------------------

    private fun startAnalyticsUploadLoop() {
        serviceScope.launch {
            delay(ANALYTICS_UPLOAD_FIRST_DELAY_MS)
            while (!closed) {
                runCatching { uploadAnalyticsOnce() }
                    .onFailure { xlog("desktop: analytics upload failed (${it::class.simpleName})") }
                delay(ANALYTICS_UPLOAD_INTERVAL_MS)
            }
        }
    }

    private fun startPrefsSyncLoop() {
        serviceScope.launch {
            delay(PREFS_SYNC_FIRST_DELAY_MS)
            while (!closed) {
                runCatching { syncPrefsOnce() }
                    .onFailure { xlog("desktop: prefs sync failed (${it::class.simpleName})") }
                delay(PREFS_SYNC_INTERVAL_MS)
            }
        }
    }

    private fun JsonObject.longField(key: String): Long? = (this[key] as? JsonPrimitive)?.content?.toLongOrNull()
    private fun JsonObject.stringField(key: String): String? = (this[key] as? JsonPrimitive)?.content

    private fun eventsAfter(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> =
        when (val s = store) {
            is DesktopPersonalizationStore -> s.eventsAfter(ts, eventId, limit)
            else -> s.allEvents(limit = 50_000)
                .filter { it.createdUtcMs >= ts && (it.createdUtcMs > ts || it.eventId > eventId) }
                .take(limit)
        }

    /**
     * Automatic diagnostics upload: while Connect is ready, send local analytics events created after the persisted
     * cursor to the broker (`analytics`) in batches the server accepts (<=60 events, <=150 KB). Nothing is logged
     * through Telemetry here, otherwise each upload would create another event to upload.
     */
    internal suspend fun uploadAnalyticsOnce() {
        val c = connectProvider() ?: return
        if (!c.ui.value.ready || !store.historyEnabled()) return
        flushTelemetry(2_000L)
        val generation = store.dataGeneration()
        val accountId = c.ui.value.accountId
        val cursor = prefs.get(PREF_ANALYTICS_CURSOR)
        val sep = cursor?.indexOf('|') ?: -1
        val cursorTs = if (sep > 0) cursor!!.substring(0, sep).toLongOrNull() ?: Long.MIN_VALUE else Long.MIN_VALUE
        val cursorId = if (sep > 0) cursor!!.substring(sep + 1) else ""
        val pending = eventsAfter(cursorTs, cursorId, limit = 960)
        if (pending.isEmpty()) return
        var index = 0
        var batches = 0
        var lastUploaded = 0
        fun sameHistory(): Boolean = c.ui.value.ready && c.ui.value.accountId == accountId &&
            store.historyEnabled() && store.dataGeneration() == generation

        while (index < pending.size && batches < 16 && sameHistory()) {
            val batch = ArrayList<AnalyticsEvent>(60)
            val jsonEvents = ArrayList<JsonObject>(60)
            var bytes = 0
            while (index < pending.size && batch.size < 60) {
                val event = pending[index]
                val obj = telemetryJson.encodeToJsonElement(AnalyticsEvent.serializer(), event).jsonObject
                val size = obj.toString().encodeToByteArray().size + 1
                if (size > 150_000) {
                    index++
                    continue
                }
                if (batch.isNotEmpty() && bytes + size > 150_000) break
                batch.add(event)
                jsonEvents.add(obj)
                bytes += size
                index++
            }
            if (batch.isEmpty()) break
            val accepted = c.uploadAnalytics(jsonEvents)
            if (!sameHistory() || accepted !in 1..batch.size) break
            val last = batch[accepted - 1]
            prefs.put(PREF_ANALYTICS_CURSOR, "${last.createdUtcMs}|${last.eventId}")
            lastUploaded = accepted
            batches++
            if (accepted < batch.size) break
        }
        if (batches > 0) xlog("desktop analytics: uploaded $batches batch(es), last=$lastUploaded events")
    }

    /** Owner erase on the broker side: forget the upload cursor and delete uploaded analytics/prefs for the account. */
    internal suspend fun clearServerAnalytics() {
        prefs.put(PREF_ANALYTICS_CURSOR, null)
        val epoch = store.pendingClearEpoch().takeIf { it > 0L } ?: store.prefsEraseEpoch()
        val c = connectProvider() ?: return
        if (!c.ui.value.ready) return
        runCatching { c.clearAnalytics() }
            .onFailure { xlog("desktop: analytics clear failed (${it::class.simpleName})") }
        runCatching {
            val res = c.clearPrefs(epoch)
            if (res != null) {
                val sEpoch = res.longField("erase_epoch") ?: epoch
                val sRev = res.longField("state_rev") ?: 0L
                store.confirmPrefsClear(sEpoch, sRev)
            }
        }.onFailure { xlog("desktop: prefs clear failed (${it::class.simpleName})") }
    }

    private fun applyRemotePrefs(msg: JsonObject) {
        val state = runCatching {
            json.decodeFromJsonElement(AccountPreferenceState.serializer(), msg)
        }.getOrNull() ?: return
        val wiped = store.applyRemotePreferenceState(state)
        if (wiped) runCatching { homeSession.refreshMetrics() }
    }

    /** Pushes the local preference bucket to the broker right away (used after mood impressions are recorded). */
    fun pushPrefsNow() {
        launch {
            val c = connectProvider() ?: return@launch
            if (!c.ui.value.ready || !store.historyEnabled()) return@launch
            if (store.setAccountId(c.ui.value.accountId)) runCatching { homeSession.refreshMetrics() }
            val pending = store.pendingClearEpoch()
            if (pending > 0L) {
                val clr = c.clearPrefs(pending)
                if (clr != null) {
                    val sEpoch = clr.longField("erase_epoch") ?: pending
                    val sRev = clr.longField("state_rev") ?: 0L
                    store.confirmPrefsClear(sEpoch, sRev)
                }
                return@launch
            }
            val did = c.ui.value.deviceId ?: return@launch
            val bucket = store.buildLocalPreferenceBucket(Platform.nowMs(), did)
            if (bucket.global.isNotEmpty() || bucket.impressions.isNotEmpty()) {
                val obj = json.encodeToJsonElement(DevicePreferenceBucket.serializer(), bucket).jsonObject
                val res = c.putPrefs(obj)
                if (res != null && res.stringField("t") == "prefs.state") applyRemotePrefs(res)
            }
        }
    }

    internal suspend fun syncPrefsOnce() {
        val c = connectProvider() ?: return
        if (!c.ui.value.ready || !store.historyEnabled()) return
        if (store.setAccountId(c.ui.value.accountId)) runCatching { homeSession.refreshMetrics() }
        val pending = store.pendingClearEpoch()
        if (pending > 0L) {
            val clr = c.clearPrefs(pending)
            if (clr != null) {
                val sEpoch = clr.longField("erase_epoch") ?: pending
                val sRev = clr.longField("state_rev") ?: 0L
                store.confirmPrefsClear(sEpoch, sRev)
            }
            return
        }
        val did = c.ui.value.deviceId ?: return
        val remote = c.getPrefs()
        if (remote != null) applyRemotePrefs(remote)
        val bucket = store.buildLocalPreferenceBucket(Platform.nowMs(), did)
        if (bucket.global.isNotEmpty() || bucket.impressions.isNotEmpty()) {
            val remoteDevices = remote?.get("devices") as? JsonObject
            val remoteSeq = (remoteDevices?.get(did) as? JsonObject)?.longField("seq") ?: -1L
            if (bucket.seq > remoteSeq) {
                val obj = json.encodeToJsonElement(DevicePreferenceBucket.serializer(), bucket).jsonObject
                val res = c.putPrefs(obj)
                if (res != null && res.stringField("t") == "prefs.state") applyRemotePrefs(res)
            }
        }
    }

    /** Records mood impressions shown on Home and pushes the updated bucket to Connect. */
    fun recordMoodImpressions(sessionId: String, items: List<Pair<String, Int>>) {
        launch {
            val now = Platform.nowMs()
            var added = false
            for ((key, rank) in items) {
                if (store.recordMoodImpression(sessionId, key, rank, now)) added = true
            }
            if (added) pushPrefsNow()
        }
    }

    /** Saves curated label hints reported by the collection UI (feeds the habit/prior models). */
    fun recordCuratedTracks(moodId: String, playlistId: String, trackIds: List<String>) {
        if (trackIds.isEmpty()) return
        val now = Platform.nowMs()
        val theme = CandidateGenerator.moodThemeHint(moodId)
        launch {
            val gen = store.dataGeneration()
            for (tid in trackIds) {
                runCatching {
                    store.saveCuratedLabel(
                        win.milmanart.xmusic.personalization.TrackCuratedLabel(
                            trackId = tid,
                            moodCategoryId = moodId,
                            playlistId = playlistId,
                            theme = theme,
                            firstSeenUtcMs = now,
                            lastSeenUtcMs = now,
                        ),
                        gen,
                    )
                }
            }
        }
    }

    /** Starts a fresh Home recommendation session and retrains shadow models when due (off the UI thread). */
    fun onHomeForeground() {
        launch {
            runCatching { homeSession.startFreshSession() }
            runCatching { homeSession.maybeRetrain(force = false) }
        }
    }

    fun onBackground() {
        runCatching { homeSession.onBackground() }
    }

    override fun close() {
        synchronized(lifecycleLock) {
            if (closed) return
            closed = true
        }
        runCatching { connectBound?.onPrefsState = null }
        connectBound = null
        runCatching { flushTelemetry(1_000L) }
        runCatching { serviceScope.cancel() }
        runCatching { Telemetry.uninstall() }
        runCatching { telemetryExecutor.shutdown() }
        runCatching { telemetryExecutor.awaitTermination(1_000, TimeUnit.MILLISECONDS) }
        runCatching { sqliteStore?.close() }
            .onFailure { xlog("desktop: personalization store close failed (${it::class.simpleName})") }
    }

    companion object {
        const val PREF_CANDIDATES = "personalization.candidates"
        const val PREF_ANALYTICS_CURSOR = "telemetry.upload.cursor"
        const val ANALYTICS_UPLOAD_FIRST_DELAY_MS = 25_000L
        const val ANALYTICS_UPLOAD_INTERVAL_MS = 60_000L
        const val PREFS_SYNC_FIRST_DELAY_MS = 15_000L
        const val PREFS_SYNC_INTERVAL_MS = 120_000L
    }
}
