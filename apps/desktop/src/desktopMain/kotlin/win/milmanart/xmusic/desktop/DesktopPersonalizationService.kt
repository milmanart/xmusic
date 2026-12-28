package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.CandidateGenerator
import win.milmanart.xmusic.personalization.CandidateKind
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.DevicePreferenceBucket
import win.milmanart.xmusic.personalization.HomeSessionCoordinator
import win.milmanart.xmusic.personalization.ImportResult
import win.milmanart.xmusic.personalization.InMemoryModelRegistry
import win.milmanart.xmusic.personalization.InMemoryPersonalizationStore
import win.milmanart.xmusic.personalization.PersonalizationStore
import win.milmanart.xmusic.personalization.RecommendationCandidate
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.xlog
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Desktop personalization runtime (W3): durable SQLite store (`<profile>/personalization.db`, fail-closed in-memory
 * fallback when the DB cannot be opened), file model registry, generation/consent-pinned tracker and Home coordinator,
 * single FIFO writer, token-owned global Telemetry, bounded export readers and one serialized Connect sync pump
 * (`prefs.*` + `analytics` upload/clear + durable per-scope reconciliation).
 */
class DesktopPersonalizationService(
    private val profileDir: Path,
    private val prefs: Prefs,
    private val connectProvider: () -> ConnectClient?,
) : AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val candidateListSer = ListSerializer(RecommendationCandidate.serializer())
    private val candidateLock = Any()
    private val stateLock = Any()
    private val lifecycleLock = Any()
    private val syncLock = Any()

    private val personalizationDispatcherLocal: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
    val personalizationDispatcher: CoroutineDispatcher get() = personalizationDispatcherLocal
    private val writer = DesktopHistoryWriter(personalizationDispatcherLocal)

    private val syncJob = SupervisorJob()
    private val syncScope = CoroutineScope(syncJob + Dispatchers.IO)
    private val closeStarted = AtomicBoolean(false)
    private val closeResult = CompletableDeferred<Boolean>()
    private val opSequence = AtomicLong(0L)

    private val fallbackStore: InMemoryPersonalizationStore =
        InMemoryPersonalizationStore().apply { setHistoryEnabled(false) }
    private val registryLocal = DesktopModelRegistry(profileDir)

    val sqliteStore: DesktopPersonalizationStore?

    @Volatile
    private var useFallbackStore = false

    /** Durable SQLite store, or the disabled in-memory fallback solely for read-only compatibility. */
    val store: PersonalizationStore
        get() = sqliteStore?.takeIf { !useFallbackStore && !failedState } ?: fallbackStore

    val registry: DesktopModelRegistry get() = registryLocal

    // ---- committed state ------------------------------------------------------------------------------------------

    @Volatile private var healthyState = false
    @Volatile private var persistentState = false
    @Volatile private var failedState = false
    @Volatile private var closingState = false
    @Volatile private var closedState = false
    @Volatile private var committedEnabled = false
    @Volatile private var committedGeneration = 1L
    @Volatile private var committedScope = ""
    @Volatile private var consentRevision = 0L
    @Volatile private var boundState = false
    @Volatile private var pendingState = false
    @Volatile private var pendingElsewhereState = false
    @Volatile private var cleanupPendingState = false
    @Volatile private var lifetime = 1L
    @Volatile private var endpointId: String? = null
    @Volatile private var attachedClient: ConnectClient? = null
    @Volatile private var startedState = false
    @Volatile private var acceptingTelemetry = false
    @Volatile private var telemetryToken: Any? = null
    @Volatile private var prefsPushHandler: ((ConnectClient.SyncSession, JsonObject) -> Unit)? = null
    @Volatile private var syncStarted = false
    @Volatile private var trackerInstaller: ((ChoiceTracker) -> Unit)? = null
    @Volatile private var syncingInitialized = false

    private var visible = false
    private var readerState = ReaderState()

    /** Test-only hook invoked inside [closeAndDrain] before the telemetry token is unregistered. */
    @Volatile internal var beforeTelemetryUninstall: (suspend () -> Unit)? = null

    private val _status = MutableStateFlow(DesktopHistoryStatus())
    internal val status: StateFlow<DesktopHistoryStatus> get() = _status

    private val _confirmedErase = MutableStateFlow<Long?>(null)
    internal val confirmedErase: StateFlow<Long?> get() = _confirmedErase

    private val _home = MutableStateFlow(
        HomeSessionCoordinator(
            store = fallbackStore,
            registry = InMemoryModelRegistry(),
            snapshotProvider = { desktopContextSnapshot() },
            candidateProvider = { emptyList() },
            nowUtcMs = { Platform.nowMs() },
            sessionProvider = { "home" },
            deviceIdProvider = { "local-desktop" },
        ),
    )
    internal val home: StateFlow<HomeSessionCoordinator> get() = _home

    @Volatile private var currentTracker: ChoiceTracker =
        ChoiceTracker(fallbackStore, { desktopContextSnapshot() }, { Platform.nowMs() })
    @Volatile private var currentTrackerWrapper: PinnedTrackerStore? = null

    private val fifoContext = ThreadLocal<FifoContext?>()

    private val syncPump: DesktopSyncPump by lazy { DesktopSyncPump(this) }

    private class FifoContext(val tagged: Boolean, val eligibleScope: String?)

    private class ReaderState {
        val lock = Any()
        var reject = false
        var active = 0
        var completed = CompletableDeferred<Unit>().apply { complete(Unit) }

        inner class Lease {
            private val released = AtomicBoolean(false)
            fun release() {
                if (!released.compareAndSet(false, true)) return
                synchronized(lock) {
                    active--
                    if (active == 0) completed.complete(Unit)
                }
            }
        }

        fun begin(): Lease? = synchronized(lock) {
            if (reject || active < 0) return null
            if (active == 0) completed = CompletableDeferred()
            active++
            Lease()
        }

        fun rejectAndSnapshot(): CompletableDeferred<Unit> = synchronized(lock) {
            reject = true
            completed
        }
    }

    init {
        val openedAttempt = try {
            DesktopPersonalizationStore(profileDir.resolve(DesktopPersonalizationStore.DB_NAME))
        } catch (t: Throwable) {
            xlog("desktop: personalization database unavailable (${t::class.simpleName}); using fail-closed memory store")
            null
        }
        val opened: DesktopPersonalizationStore?
        val initialState: Triple<Boolean, Long, String>?
        if (openedAttempt != null) {
            initialState = try {
                openedAttempt.eligibleScope = { eligibleScopeRead() }
                Triple(openedAttempt.historyEnabled(), openedAttempt.dataGeneration(), openedAttempt.activeScope())
            } catch (t: Throwable) {
                xlog("desktop: personalization database unavailable (${t::class.simpleName}); using fail-closed memory store")
                runCatching { openedAttempt.close() }
                null
            }
            opened = if (initialState != null) openedAttempt else null
        } else {
            opened = null
            initialState = null
        }
        sqliteStore = opened
        if (opened != null && initialState != null) {
            val (enabled, gen, scope) = initialState
            synchronized(stateLock) {
                healthyState = true
                persistentState = true
                failedState = false
                useFallbackStore = false
                committedEnabled = enabled
                committedGeneration = gen
                committedScope = scope
                consentRevision = 1L
            }
            val pin = BoundaryPin(lifetime, gen, consentRevision, scope)
            val (tracker, wrapper, homeCoordinator) = createBoundaryObjects(opened, pin)
            currentTracker = tracker
            currentTrackerWrapper = wrapper
            _home.value = homeCoordinator
            // Finish any interrupted model cleanup before admitting Home.
            val cleanupGen = try { opened.cleanupGeneration() } catch (_: Throwable) { 0L }
            if (cleanupGen > 0L) {
                val ok = runCleanupArtifactsInWriter(opened)
                synchronized(stateLock) { cleanupPendingState = !ok; publishStatusLocked() }
                if (!ok) xlog("desktop: personalization model cleanup incomplete")
            }
            refreshStoreFlagsInWriter()
            // Remove the obsolete FilePrefs cursor only after a healthy open.
            if (prefs.get(PREF_ANALYTICS_CURSOR) != null) {
                runCatching { prefs.put(PREF_ANALYTICS_CURSOR, null) }
            }
            opened.onUnusable = { onStorePoisoned() }
        } else {
            synchronized(stateLock) {
                healthyState = false
                persistentState = false
                failedState = true
                useFallbackStore = true
                committedEnabled = false
                committedGeneration = fallbackStore.dataGeneration()
                committedScope = ""
                consentRevision = 1L
            }
            publishFallbackBoundary()
            refreshStoreFlagsInWriter()
        }
        syncingInitialized = true
    }

    /** True while the durable SQLite store is in use and healthy. */
    val isPersistent: Boolean get() = sqliteStore != null && persistentState && healthyState && !failedState

    fun historyEnabled(): Boolean = committedEnabled && healthyState && !failedState

    fun dataGeneration(): Long = committedGeneration

    val choiceTracker: ChoiceTracker get() = currentTracker

    val homeSession: HomeSessionCoordinator get() = _home.value

    // ---- configuration / tracker / session attachments -----------------------------------------------------------

    internal fun configureEndpoint(endpointId: String?) {
        this.endpointId = endpointId?.takeIf { it.isNotBlank() }
    }

    internal fun bindTracker(install: (ChoiceTracker) -> Unit) {
        val tracker = synchronized(stateLock) {
            trackerInstaller = install
            currentTracker
        }
        try {
            install(tracker)
        } catch (t: Throwable) {
            xlog("desktop: tracker bind failed (${t::class.simpleName})")
        }
    }

    internal fun attachSession(client: ConnectClient?) {
        val oldClient: ConnectClient?
        val oldHandler: ((ConnectClient.SyncSession, JsonObject) -> Unit)?
        val newlyAttached: Boolean
        synchronized(lifecycleLock) {
            if (closedState || failedState || closingState) return
            if (client === null) {
                if (attachedClient == null) return
                oldClient = attachedClient
                oldHandler = prefsPushHandler
                attachedClient = null
                prefsPushHandler = null
                newlyAttached = false
            } else {
                if (client === attachedClient) {
                    oldClient = null
                    oldHandler = null
                    newlyAttached = false
                } else {
                    oldClient = attachedClient
                    oldHandler = prefsPushHandler
                    val handler: (ConnectClient.SyncSession, JsonObject) -> Unit = { ticket, msg ->
                        onIncomingSessionPrefs(client, ticket, msg)
                    }
                    attachedClient = client
                    prefsPushHandler = handler
                    client.onSessionPrefsState = handler
                    newlyAttached = true
                }
            }
        }
        if (oldClient != null && oldClient !== client) {
            if (oldHandler != null && oldClient.onSessionPrefsState === oldHandler) {
                runCatching { oldClient.onSessionPrefsState = null }
            }
        }
        if (client != null && healthyState && !failedState && !closingState && startedState) {
            if (newlyAttached || !syncStarted) startSyncJobs(client)
        }
    }

    fun attachConnect(client: ConnectClient?) {
        attachSession(client)
    }

    // ---- candidate cache (survives restarts in prefs.json, same key as Android) ----------------------------------

    fun cachedCandidates(): List<RecommendationCandidate> {
        if (!healthyState || failedState) return emptyList()
        return synchronized(candidateLock) {
            val raw = prefs.get(PREF_CANDIDATES) ?: return emptyList()
            runCatching { json.decodeFromString(candidateListSer, raw) }.getOrDefault(emptyList())
        }
    }

    fun recordCandidates(items: List<RecommendationCandidate>) {
        if (items.isEmpty()) return
        val snapshot = items.toList()
        val stamp = captureNewWriteStamp() ?: return
        if (fifoContext.get() != null) {
            if (!isWriteStampCurrent(stamp)) return
            writeCandidatesInWriter(snapshot)
        } else {
            submitWriteCommand(stamp, null) { writeCandidatesInWriter(snapshot) }
        }
    }

    private fun writeCandidatesInWriter(items: List<RecommendationCandidate>) {
        synchronized(candidateLock) {
            val merged = CandidateGenerator.merge(cachedCandidates(), items, maxCandidates = 40)
            prefs.put(PREF_CANDIDATES, json.encodeToString(candidateListSer, merged))
        }
    }

    // ---- lifecycle -----------------------------------------------------------------------------------------------

    /** Installs the token-owned Telemetry writer (writes through the guarded FIFO) and schedules sync loops. */
    fun start() {
        synchronized(lifecycleLock) {
            if (startedState || closingState || closedState) return
            startedState = true
        }
        if (!healthyState || failedState) return
        val config = Telemetry.Config(
            detailed = { prefs.get("ui.developer_mode") == "1" },
            now = { Platform.nowMs() },
            sessionId = { currentTracker.currentSessionId() },
            writer = { event -> admitTelemetry(event) },
        )
        val token = try {
            DesktopTelemetryOwner.install(config)
        } catch (t: Throwable) {
            xlog("desktop: telemetry install failed (${t::class.simpleName})")
            null
        }
        if (token != null) {
            synchronized(stateLock) {
                telemetryToken = token
                acceptingTelemetry = healthyState && !failedState && !closingState
            }
            Telemetry.log(
                "app_start",
                source = "LIFECYCLE",
                payload = buildJsonObject {
                    put("appVersion", DesktopGraph.APP_VERSION)
                    put("detailed", Telemetry.isDetailed())
                    put("historyEnabled", committedEnabled)
                    put("dataGeneration", committedGeneration)
                },
            )
        }
        val c = attachedClient
        if (c != null) startSyncJobs(c)
    }

    private fun admitTelemetry(event: AnalyticsEvent) {
        if (fifoContext.get() != null) {
            val stamp = synchronized(stateLock) {
                if (!healthyState || failedState || closedState || !acceptingTelemetry || !committedEnabled) null
                else SubmissionStamp(committedGeneration, consentRevision, committedScope, lifetime, null)
            } ?: return
            try {
                val s = sqliteStore ?: return
                s.appendEvent(event, expectedGeneration = stamp.generation)
            } catch (t: Throwable) {
                recordCommandFailure(t)
            }
            return
        }
        val stamp = captureNewWriteStamp() ?: return
        synchronized(stateLock) {
            if (!acceptingTelemetry || closingState || closedState) return
            val offered = writer.tryOffer {
                if (!isWriteStampCurrent(stamp)) return@tryOffer
                withFifoContext(FifoContext(tagged = true, eligibleScope = stamp.eligibleScope)) {
                    try {
                        val s = sqliteStore ?: return@withFifoContext
                        s.appendEvent(event, expectedGeneration = stamp.generation)
                    } catch (t: Throwable) {
                        recordCommandFailure(t)
                    }
                }
            }
            if (!offered) return
        }
    }

    /**
     * Runs [block] on the single serial lane through the guarded FIFO. Work captured while history is enabled is
     * rejected if consent, generation, owner or lifetime changed before execution.
     */
    fun launch(block: suspend () -> Unit) {
        val stamp = captureNewWriteStamp() ?: return
        submitWriteCommand(stamp, null) { block() }
    }

    /** FIFO barrier; throws `storage_unavailable` on rejection and `flush_timeout` on timeout. */
    fun flushTelemetry(timeoutMs: Long = 1_500L) {
        val deferred = CompletableDeferred<Result<Unit>>()
        val accepted = synchronized(stateLock) {
            if (!healthyState || failedState || closingState || closedState) false
            else writer.tryOffer { deferred.complete(Result.success(Unit)) }
        }
        if (!accepted) throw IllegalStateException("storage_unavailable")
        val result = runBlocking {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) { deferred.await() }
        } ?: throw IllegalStateException("flush_timeout")
        result.getOrThrow()
    }

    /** FIFO barrier used by tests and internal callers; waits until every previously accepted command completed. */
    internal suspend fun awaitIdle() {
        if (failedState) throw IllegalStateException("storage_unavailable")
        val deferred = CompletableDeferred<Result<Unit>>()
        val accepted = synchronized(stateLock) {
            if (closedState) false
            else writer.tryOffer { deferred.complete(Result.success(Unit)) }
        }
        if (!accepted) {
            if (closedState || closingState) {
                closeResult.await()
                return
            }
            throw IllegalStateException("storage_unavailable")
        }
        deferred.await().getOrThrow()
    }

    // ---- owner controls (Settings -> Personalization) ------------------------------------------------------------

    internal fun requestHistory(on: Boolean): Deferred<Result<Boolean>> {
        val deferred = CompletableDeferred<Result<Boolean>>()
        synchronized(stateLock) {
            if (!healthyState || failedState || closingState || closedState) {
                deferred.complete(Result.failure(IllegalStateException("storage_unavailable")))
                return deferred
            }
            val offered = writer.tryOffer {
                withFifoContext(FifoContext(tagged = false, eligibleScope = null)) {
                    executeToggleInWriter(on, deferred)
                }
            }
            if (!offered) deferred.complete(Result.failure(IllegalStateException("storage_unavailable")))
        }
        return deferred
    }

    fun setHistoryEnabled(on: Boolean) {
        val result = runBlocking { requestHistory(on).await() }
        result.getOrThrow()
    }

    private suspend fun executeToggleInWriter(on: Boolean, deferred: CompletableDeferred<Result<Boolean>>) {
        try {
            if (!isHealthyStorage()) throw IllegalStateException("storage_unavailable")
            val s = sqliteStore ?: throw IllegalStateException("storage_unavailable")
            val wasEnabled = s.historyEnabled()
            val gen = s.dataGeneration()
            if (on) {
                s.setHistoryEnabled(true)
                appendSettingEventDirect(s, gen, true)
            } else {
                if (wasEnabled) {
                    runCatching { appendSettingEventDirect(s, gen, false) }
                }
                s.setHistoryEnabled(false)
            }
            val enabledNow = s.historyEnabled()
            val newGen = s.dataGeneration()
            val newScope = s.activeScope()
            synchronized(stateLock) {
                committedEnabled = enabledNow
                committedGeneration = newGen
                committedScope = newScope
                consentRevision += 1
            }
            rotateBoundaryInWriter(
                startFreshIfVisible = enabledNow,
                clearModels = false,
                clearCandidates = true,
                resetVisible = false,
            )
            refreshStoreFlagsInWriter()
            deferred.complete(Result.success(enabledNow))
        } catch (t: Throwable) {
            if (!(t is IllegalStateException && t.message == "storage_unavailable")) {
                recordCommandFailure(t)
            }
            deferred.complete(Result.failure(t))
        }
    }

    private fun appendSettingEventDirect(store: DesktopPersonalizationStore, gen: Long, on: Boolean) {
        val event = AnalyticsEvent(
            eventId = ChoiceTracker.newId("ev"),
            sessionId = currentTracker.currentSessionId(),
            createdUtcMs = Platform.nowMs(),
            type = "setting_history_enabled",
            source = "SETTINGS",
            label = if (on) "on" else "off",
            payloadJson = buildJsonObject { put("enabled", on) }.toString(),
            schemaVersion = 1,
        )
        store.appendEvent(event, expectedGeneration = gen)
    }

    internal fun requestErase(): Deferred<Result<Long>> = requestEraseInternal().first

    private fun requestEraseInternal(): Pair<Deferred<Result<Long>>, Deferred<Unit>> {
        val local = CompletableDeferred<Result<Long>>()
        val pumpDone = CompletableDeferred<Unit>()
        val stamp: SubmissionStamp?
        val accepted = synchronized(stateLock) {
            if (!healthyState || failedState || closingState || closedState) {
                local.complete(Result.failure(IllegalStateException("storage_unavailable")))
                stamp = null
                false
            } else {
                stamp = SubmissionStamp(committedGeneration, consentRevision, committedScope, lifetime, null)
                val offered = writer.tryOffer {
                    withFifoContext(FifoContext(tagged = false, eligibleScope = null)) {
                        executeEraseInWriter(stamp!!, local)
                    }
                }
                if (!offered) local.complete(Result.failure(IllegalStateException("storage_unavailable")))
                offered
            }
        }
        if (!accepted || !syncJob.isActive) {
            pumpDone.complete(Unit)
        } else {
            try {
                syncScope.launch {
                    try {
                        val localResult = local.await()
                        if (localResult.isSuccess) {
                            try {
                                syncPump.run(DesktopPumpTrigger.ERASE)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                xlog("desktop: erase sync failed (${t::class.simpleName})")
                            }
                        }
                    } catch (ce: CancellationException) {
                        // Cleanup/cancellation must not hang the wrapper's pump completion.
                    } finally {
                        pumpDone.complete(Unit)
                    }
                }
            } catch (t: Throwable) {
                pumpDone.complete(Unit)
            }
        }
        return local to pumpDone
    }

    private suspend fun executeEraseInWriter(stamp: SubmissionStamp, deferred: CompletableDeferred<Result<Long>>) {
        try {
            if (!isHealthyStorage()) throw IllegalStateException("storage_unavailable")
            val s = sqliteStore ?: throw IllegalStateException("storage_unavailable")
            if (!isOwnerStampCurrent(stamp)) throw IllegalStateException("owner_changed")
            val persisted = s.activeScope()
            if (persisted != stamp.scope) throw IllegalStateException("owner_changed")
            val liveLinked = liveLinkedScopeForConflict()
            if (persisted.isNotEmpty() && liveLinked != null && liveLinked != persisted) {
                throw IllegalStateException("owner_changed")
            }
            val nextGen = try {
                s.eraseAll()
            } catch (t: Throwable) {
                recordCommandFailure(t)
                throw t
            }
            val newGen = try { s.dataGeneration() } catch (_: Throwable) { nextGen }
            val newScope = try { s.activeScope() } catch (_: Throwable) { persisted }
            val enabledNow = try { s.historyEnabled() } catch (_: Throwable) { committedEnabled }
            synchronized(stateLock) {
                committedGeneration = newGen
                committedScope = newScope
                committedEnabled = enabledNow
                consentRevision += 1
            }
            _confirmedErase.value = null
            // Never double-erase via eraseHistoryAndModels: SQL already wiped the rows.
            rotateBoundaryInWriter(
                startFreshIfVisible = false,
                clearModels = true,
                clearCandidates = true,
                resetVisible = true,
            )
            refreshStoreFlagsInWriter()
            deferred.complete(Result.success(newGen))
        } catch (t: Throwable) {
            if (!(t is IllegalStateException && (t.message == "storage_unavailable" || t.message == "owner_changed"))) {
                recordCommandFailure(t)
            }
            deferred.complete(Result.failure(t))
        }
    }

    /** Owner erase: drops local history + models and (when connected) asks the pump to clear server state once. */
    suspend fun eraseHistoryAndServer(): Long {
        val (local, pumpDone) = requestEraseInternal()
        val gen = local.await().getOrThrow()
        pumpDone.await()
        return gen
    }

    /**
     * Protected desktop mood read for Home ranking: checks the live coordinator boundary, committed history state,
     * persistent healthy storage, consent/scope stamp and a registered reader lease before and after the read, and
     * runs the scoring on IO outside the writer state lock. Returns null when the boundary became stale or closed.
     */
    internal suspend fun desktopMood(
        expectedHome: HomeSessionCoordinator,
        expectedGeneration: Long,
        focusMode: Boolean,
    ): Map<String, Double>? {
        if (!canStartReader() || !isPersistent || !historyEnabled()) return null
        if (_home.value !== expectedHome || _status.value.generation != expectedGeneration) return null
        val stamp = captureOwnerStamp() ?: return null
        val lease = readerState.begin() ?: return null
        try {
            if (!isOwnerAndConsentStampCurrent(stamp)) return null
            val barrier = CompletableDeferred<Result<Unit>>()
            val accepted = synchronized(stateLock) {
                if (!canStartReader()) false
                else writer.tryOffer { barrier.complete(Result.success(Unit)) }
            }
            if (!accepted) return null
            barrier.await().getOrNull() ?: return null
            if (!canStartReader() || !isPersistent || !historyEnabled()) return null
            if (!isOwnerAndConsentStampCurrent(stamp)) return null
            if (_home.value !== expectedHome || _status.value.generation != expectedGeneration) return null
            val sqlite = sqliteStore ?: return null
            if (!sqlite.usable) return null
            val deviceId = linkedOrLocalDeviceId()
            val probs = withContext(Dispatchers.IO) {
                DesktopMoodScorer.scoreMoodProbs(
                    store = store,
                    ownDeviceId = deviceId,
                    focusMode = focusMode,
                )
            }
            if (!canStartReader() || !isPersistent || !historyEnabled()) return null
            if (!isOwnerAndConsentStampCurrent(stamp)) return null
            if (_home.value !== expectedHome || _status.value.generation != expectedGeneration) return null
            if (linkedOrLocalDeviceId() != deviceId) return null
            return probs
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return null
        } finally {
            lease.release()
        }
    }

    /** Encrypted snapshot export; runs outside the FIFO after a barrier with a registered reader lease. */
    fun exportBackup(password: CharArray): Result<ByteArray> {
        if (!canStartReader()) return Result.failure(IllegalStateException("storage_unavailable"))
        val lease = readerState.begin() ?: return Result.failure(IllegalStateException("storage_unavailable"))
        return try {
            runBarrierBlocking()
            val s = sqliteStore ?: throw IllegalStateException("storage_unavailable")
            val enc = s.exportEncrypted(Platform.nowMs(), password)
            logTelemetry(
                "backup_export",
                source = "SETTINGS",
                label = "ok",
                payload = buildJsonObject { put("bytes", enc.size) },
            )
            Result.success(enc)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            if (healthyState && !failedState && !closingState && !closedState) {
                logTelemetry(
                    "backup_export",
                    source = "SETTINGS",
                    label = "failed",
                    payload = buildJsonObject { put("errorType", t::class.simpleName ?: "error") },
                )
            }
            Result.failure(t)
        } finally {
            lease.release()
        }
    }

    /** Restores an encrypted snapshot (from Android or desktop) and resets serving to shadow. */
    fun importBackup(bytes: ByteArray, password: CharArray): Result<ImportResult> {
        if (!isHealthyForSubmission()) return Result.failure(IllegalStateException("storage_unavailable"))
        val stamp = captureOwnerStamp() ?: return Result.failure(IllegalStateException("storage_unavailable"))
        val snap = try {
            DesktopBackupCrypto.decrypt(bytes, password)
        } catch (t: Throwable) {
            if (healthyState && !failedState && !closingState && !closedState) {
                logTelemetry(
                    "backup_import",
                    source = "SETTINGS",
                    label = "failed",
                    payload = buildJsonObject { put("errorType", t::class.simpleName ?: "error") },
                )
            }
            return Result.failure(t)
        }
        val result: Result<ImportResult> = try {
            if (fifoContext.get() != null) {
                importInWriter(snap, bytes, stamp)
            } else {
                val deferred = CompletableDeferred<Result<ImportResult>>()
                val accepted = synchronized(stateLock) {
                    if (!healthyState || failedState || closingState || closedState) {
                        deferred.complete(Result.failure(IllegalStateException("storage_unavailable")))
                        false
                    } else {
                        val offered = writer.tryOffer {
                            withFifoContext(FifoContext(tagged = false, eligibleScope = null)) {
                                deferred.complete(importInWriter(snap, bytes, stamp))
                            }
                        }
                        if (!offered) deferred.complete(Result.failure(IllegalStateException("storage_unavailable")))
                        offered
                    }
                }
                if (!accepted && !deferred.isCompleted) deferred.complete(Result.failure(IllegalStateException("storage_unavailable")))
                runBlocking { deferred.await() }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (!(t is IllegalStateException && t.message == "owner_changed")) recordCommandFailure(t)
            Result.failure(t)
        }
        result.onFailure { err ->
            if (healthyState && !failedState && !closingState && !closedState) {
                logTelemetry(
                    "backup_import",
                    source = "SETTINGS",
                    label = "failed",
                    payload = buildJsonObject { put("errorType", err::class.simpleName ?: "error") },
                )
            }
        }
        return result
    }

    private fun importInWriter(snap: win.milmanart.xmusic.personalization.AnalyticsSnapshot, bytes: ByteArray, stamp: SubmissionStamp): Result<ImportResult> {
        return try {
            if (!isHealthyStorage()) throw IllegalStateException("storage_unavailable")
            if (!isOwnerAndConsentStampCurrent(stamp)) throw IllegalStateException("owner_changed")
            val s = sqliteStore ?: throw IllegalStateException("storage_unavailable")
            val res = s.importSnapshot(snap)
            if (committedEnabled) {
                runCatching { _home.value.resetModelsToShadow() }
            } else {
                runCatching { registryLocal.clearAllChecked() }
            }
            logTelemetry(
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
            Result.success(res)
        } catch (t: Throwable) {
            if (t is IllegalStateException && t.message == "owner_changed") return Result.failure(t)
            recordCommandFailure(t)
            Result.failure(t)
        }
    }

    /** Streams the local action log as JSONL (one event per line) from a bounded read-only snapshot. */
    fun exportActionLog(out: OutputStream): Int {
        if (!canStartReader()) throw IllegalStateException("storage_unavailable")
        val lease = readerState.begin() ?: throw IllegalStateException("storage_unavailable")
        try {
            runBarrierBlocking()
            val s = sqliteStore ?: throw IllegalStateException("storage_unavailable")
            val count = s.exportEventsJsonl(out)
            logTelemetry(
                "action_log_export",
                source = "DEV_PANEL",
                label = "ok",
                payload = buildJsonObject { put("events", count) },
            )
            return count
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            lease.release()
        }
    }

    private fun logTelemetry(
        type: String,
        source: String = "",
        label: String? = null,
        payload: JsonObject? = null,
    ) {
        if (!healthyState || failedState || closingState || closedState) return
        try {
            Telemetry.log(type, source = source, label = label, payload = payload)
        } catch (t: Throwable) {
            xlog("desktop: telemetry log failed (${t::class.simpleName})")
        }
    }

    private fun canStartReader(): Boolean = healthyState && !failedState && !closingState && !closedState

    private fun runBarrierBlocking() {
        val deferred = CompletableDeferred<Result<Unit>>()
        val accepted = synchronized(stateLock) {
            if (!healthyState || failedState || closingState || closedState) false
            else writer.tryOffer { deferred.complete(Result.success(Unit)) }
        }
        if (!accepted) throw IllegalStateException("storage_unavailable")
        val res = runBlocking { deferred.await() }
        res.getOrThrow()
    }

    // ---- recording / labels / Home --------------------------------------------------------------------------------

    /** Records mood impressions shown on Home and requests a prefs sync after commit. */
    fun recordMoodImpressions(sessionId: String, items: List<Pair<String, Int>>) {
        if (items.isEmpty()) return
        val snapshot = items.toList()
        val now = Platform.nowMs()
        val stamp = captureNewWriteStamp() ?: return
        if (fifoContext.get() != null) {
            if (!isWriteStampCurrent(stamp)) return
            writeMoodImpressionsInWriter(stamp, sessionId, snapshot, now)
        } else {
            submitWriteCommand(stamp, null) {
                writeMoodImpressionsInWriter(stamp, sessionId, snapshot, now)
            }
        }
    }

    private fun writeMoodImpressionsInWriter(
        stamp: SubmissionStamp,
        sessionId: String,
        snapshot: List<Pair<String, Int>>,
        now: Long,
    ) {
        val s = requireUsableSqliteInWriter()
        if (!isWriteStampCurrent(stamp)) return
        var added = false
        for ((key, rank) in snapshot) {
            if (!isWriteStampCurrent(stamp)) return
            if (s.recordMoodImpression(sessionId, key, rank, now)) added = true
        }
        if (added) schedulePump(DesktopPumpTrigger.PUSH_PREFS)
    }

    /** Saves curated label hints reported by the collection UI (feeds the habit/prior models). */
    fun recordCuratedTracks(moodId: String, playlistId: String, trackIds: List<String>) {
        if (trackIds.isEmpty()) return
        val ids = trackIds.toList()
        val now = Platform.nowMs()
        val theme = CandidateGenerator.moodThemeHint(moodId)
        val stamp = captureNewWriteStamp() ?: return
        if (fifoContext.get() != null) {
            if (!isWriteStampCurrent(stamp)) return
            writeCuratedLabelsInWriter(stamp, ids, moodId, playlistId, theme, now)
        } else {
            submitWriteCommand(stamp, null) {
                writeCuratedLabelsInWriter(stamp, ids, moodId, playlistId, theme, now)
            }
        }
    }

    private fun writeCuratedLabelsInWriter(
        stamp: SubmissionStamp,
        ids: List<String>,
        moodId: String,
        playlistId: String,
        theme: win.milmanart.xmusic.personalization.ThemeClass,
        now: Long,
    ) {
        val s = requireUsableSqliteInWriter()
        if (!isWriteStampCurrent(stamp)) return
        for (tid in ids) {
            if (!isWriteStampCurrent(stamp)) return
            s.saveCuratedLabel(
                TrackCuratedLabel(
                    trackId = tid,
                    moodCategoryId = moodId,
                    playlistId = playlistId,
                    theme = theme,
                    firstSeenUtcMs = now,
                    lastSeenUtcMs = now,
                ),
                stamp.generation,
            )
        }
    }

    /** Starts a fresh Home recommendation session on real foreground return (deduplicated by visibility state). */
    fun onHomeForeground() {
        if (!isHealthyForSubmission()) return
        enqueueOwnerCommand("home_foreground") {
            if (!isHealthyStorage()) return@enqueueOwnerCommand
            if (visible) return@enqueueOwnerCommand
            visible = true
            if (failedState || !committedEnabled) return@enqueueOwnerCommand
            val h = _home.value
            try {
                h.startFreshSession()
            } catch (t: Throwable) {
                logFixed("home_session", t)
            }
            try {
                h.maybeRetrain(force = false)
            } catch (t: Throwable) {
                logFixed("home_train", t)
            }
        }
    }

    /** Stops the current Home session on real background transition. */
    fun onBackground() {
        if (!isHealthyForSubmission()) return
        enqueueOwnerCommand("home_background") {
            if (!visible) return@enqueueOwnerCommand
            visible = false
            try {
                _home.value.onBackground()
            } catch (t: Throwable) {
                logFixed("home_background", t)
            }
        }
    }

    // ---- Connect sync pump entry points ---------------------------------------------------------------------------

    private fun schedulePump(trigger: DesktopPumpTrigger) {
        if (!canRunSync() || !syncJob.isActive) return
        try {
            syncScope.launch {
                try {
                    syncPump.run(trigger)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logFixed("sync_pump", t)
                }
            }
        } catch (t: Throwable) {
            logFixed("sync_pump_schedule", t)
        }
    }

    /** Pushes the local preference bucket through the serialized pump (used after mood impressions). */
    fun pushPrefsNow() {
        schedulePump(DesktopPumpTrigger.PUSH_PREFS)
    }

    internal suspend fun syncPrefsOnce() {
        syncPump.run(DesktopPumpTrigger.PREFS)
    }

    internal suspend fun uploadAnalyticsOnce() {
        syncPump.run(DesktopPumpTrigger.UPLOAD)
    }

    internal suspend fun clearServerAnalytics() {
        syncPump.run(DesktopPumpTrigger.ERASE)
    }

    internal suspend fun stopSync() {
        val client = attachedClient
        val handler = prefsPushHandler
        if (client != null && handler != null && client.onSessionPrefsState === handler) {
            runCatching { client.onSessionPrefsState = null }
        }
        prefsPushHandler = null
        synchronized(syncLock) { syncStarted = false }
        invalidateBoundImmediately()
        syncJob.cancelAndJoin()
    }

    private fun startSyncJobs(client: ConnectClient) {
        synchronized(syncLock) {
            if (syncStarted || !healthyState || failedState || closingState || closedState) return
            if (attachedClient !== client) return
            syncStarted = true
        }
        val handler = prefsPushHandler
        if (handler != null) client.onSessionPrefsState = handler
        syncScope.launch {
            client.syncSession.collect { ticket ->
                if (ticket == null) {
                    invalidateBoundImmediately()
                } else {
                    syncScope.launch {
                        try {
                            syncPump.bindOnly(client, ticket)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            logFixed("sync_bind", t)
                        }
                    }
                }
            }
        }
        syncScope.launch {
            var wasReady = false
            client.ui.collect { ui ->
                val nowReady = ui.linked && ui.ready
                if (nowReady && !wasReady) {
                    syncScope.launch {
                        try {
                            syncPump.run(DesktopPumpTrigger.ERASE)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            logFixed("sync_ready_clear", t)
                        }
                    }
                }
                wasReady = nowReady
            }
        }
        syncScope.launch {
            delay(PREFS_SYNC_FIRST_DELAY_MS)
            while (isActive) {
                try {
                    syncPump.run(DesktopPumpTrigger.PREFS)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logFixed("prefs_sync", t)
                }
                delay(PREFS_SYNC_INTERVAL_MS)
            }
        }
        syncScope.launch {
            delay(ANALYTICS_UPLOAD_FIRST_DELAY_MS)
            while (isActive) {
                try {
                    syncPump.run(DesktopPumpTrigger.UPLOAD)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    logFixed("analytics_upload", t)
                }
                delay(ANALYTICS_UPLOAD_INTERVAL_MS)
            }
        }
    }

    private fun onIncomingSessionPrefs(
        client: ConnectClient,
        ticket: ConnectClient.SyncSession,
        msg: JsonObject,
    ) {
        if (!canRunSync() || currentClientOrNull() !== client) return
        if (client.syncSession.value !== ticket || !client.isCurrent(ticket)) return
        syncScope.launch {
            try {
                syncPump.run(DesktopPumpTrigger.PUSH, client, ticket, msg)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                logFixed("prefs_push", t)
            }
        }
    }

    // ---- close / drain --------------------------------------------------------------------------------------------

    internal suspend fun closeAndDrain(): Boolean {
        if (!closeStarted.compareAndSet(false, true)) return closeResult.await()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val ok = try {
                runCloseCleanup()
            } catch (ce: CancellationException) {
                xlog("desktop: personalization close cancelled")
                false
            } catch (t: Throwable) {
                xlog("desktop: personalization close failed (${t::class.simpleName})")
                false
            }
            closeResult.complete(ok)
        }
        return closeResult.await()
    }

    private suspend fun runCloseCleanup(): Boolean {
        var ok = true
        synchronized(stateLock) {
            closingState = true
            acceptingTelemetry = false
        }
        readerState.rejectAndSnapshot()
        // Stop producers and detach our own sync callback/jobs.
        try {
            stopSync()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ok = false
            logFixed("close_stop_sync", t)
        }
        val hook = beforeTelemetryUninstall
        if (hook != null) {
            try {
                hook()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                ok = false
                logFixed("close_hook", t)
            }
        }
        val token = synchronized(stateLock) {
            val t = telemetryToken
            telemetryToken = null
            t
        }
        if (token != null) {
            try {
                DesktopTelemetryOwner.uninstall(token)
            } catch (t: Throwable) {
                ok = false
                logFixed("close_telemetry_uninstall", t)
            }
        }
        val drained = try {
            writer.sealAndDrain()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            ok = false
            logFixed("close_writer", t)
            false
        }
        if (!drained) ok = false
        val readers = readerState.rejectAndSnapshot()
        readers.await()
        val s = sqliteStore
        if (s != null) {
            try {
                s.close()
            } catch (t: Throwable) {
                ok = false
                logFixed("close_store", t)
            }
        }
        synchronized(stateLock) {
            closedState = true
            healthyState = false
            persistentState = false
            committedEnabled = false
            boundState = false
            pendingState = false
            pendingElsewhereState = false
            cleanupPendingState = false
            publishStatusLocked()
        }
        return ok
    }

    override fun close() {
        val ok = try {
            runBlocking(Dispatchers.IO) { closeAndDrain() }
        } catch (t: Throwable) {
            xlog("desktop: personalization close failed (${t::class.simpleName})")
            false
        }
        if (!ok) xlog("desktop: personalization close incomplete")
    }

    // ---- internal coordination for pump / writer / guards ---------------------------------------------------------

    internal fun currentClientOrNull(): ConnectClient? =
        attachedClient ?: runCatching { connectProvider() }.getOrNull()

    internal fun endpointIdForSync(): String? = endpointId

    internal fun isHealthyStorage(): Boolean = healthyState && !failedState && !closedState

    internal fun isHealthyForSubmission(): Boolean = healthyState && !failedState && !closingState && !closedState

    internal fun canRunSync(): Boolean = isHealthyForSubmission()

    internal fun isEnabledNow(): Boolean = committedEnabled

    internal fun newOperation(scope: String): OperationId = synchronized(stateLock) {
        OperationId(opSequence.incrementAndGet(), lifetime, committedGeneration, consentRevision, scope)
    }

    internal fun isOperationValid(op: OperationId, client: ConnectClient, ticket: ConnectClient.SyncSession): Boolean {
        if (!isHealthyForSubmission()) return false
        if (currentClientOrNull() !== client) return false
        if (client.syncSession.value !== ticket || !client.isCurrent(ticket)) return false
        val ep = endpointId ?: return false
        if (desktopScope(ep, ticket.accountId, ticket.deviceId) != op.scope) return false
        return synchronized(stateLock) {
            !closingState && healthyState && !failedState && !closedState &&
                lifetime == op.lifetime && committedGeneration == op.generation &&
                consentRevision == op.consentRevision && committedScope == op.scope
        }
    }

    internal fun isVerifiedTicket(client: ConnectClient, ticket: ConnectClient.SyncSession): Boolean {
        if (!isHealthyForSubmission()) return false
        if (currentClientOrNull() !== client) return false
        if (client.syncSession.value !== ticket || !client.isCurrent(ticket)) return false
        val ep = endpointId ?: return false
        val scope = desktopScope(ep, ticket.accountId, ticket.deviceId) ?: return false
        return scope == committedScope
    }

    internal fun invalidateBoundImmediately() {
        synchronized(stateLock) {
            if (boundState) {
                boundState = false
                publishStatusLocked()
            }
        }
    }

    internal fun markBoundInvalid() = invalidateBoundImmediately()

    internal fun isBoundaryWritable(pin: BoundaryPin): Boolean = synchronized(stateLock) {
        healthyState && !failedState && !closedState &&
            lifetime == pin.lifetime && committedGeneration == pin.generation &&
            consentRevision == pin.consentRevision && committedScope == pin.scope && committedEnabled
    }

    internal fun submitTrackerWrite(pin: BoundaryPin, block: (PersonalizationStore) -> Unit) {
        val s = sqliteStore ?: return
        if (!healthyState || failedState) return
        if (fifoContext.get() != null) {
            if (!isBoundaryWritable(pin)) return
            try {
                block(s)
            } catch (t: Throwable) {
                recordCommandFailure(t)
            }
            return
        }
        val stamp = synchronized(stateLock) {
            if (!healthyState || failedState || closingState || closedState || !committedEnabled) return
            if (lifetime != pin.lifetime || committedGeneration != pin.generation ||
                consentRevision != pin.consentRevision || committedScope != pin.scope
            ) return
            SubmissionStamp(
                generation = pin.generation,
                consentRevision = pin.consentRevision,
                scope = pin.scope,
                lifetime = pin.lifetime,
                eligibleScope = liveEligibleScopeLockFree(),
            )
        }
        submitWriteCommand(stamp, null) { block(s) }
    }

    /** Runs a short store command on the FIFO (used by the sync pump between socket operations). */
    internal suspend fun <T> storeCommand(block: suspend () -> T): T {
        val deferred = CompletableDeferred<Result<T>>()
        val accepted = synchronized(stateLock) {
            if (closedState || failedState) {
                deferred.complete(Result.failure(IllegalStateException("storage_unavailable")))
                false
            } else {
                val offered = writer.tryOffer {
                    withFifoContext(FifoContext(tagged = false, eligibleScope = null)) {
                        try {
                            deferred.complete(Result.success(block()))
                        } catch (ce: CancellationException) {
                            recordCommandFailure(ce)
                            deferred.complete(Result.failure(ce))
                        } catch (t: Throwable) {
                            recordCommandFailure(t)
                            deferred.complete(Result.failure(t))
                        }
                    }
                }
                if (!offered) deferred.complete(Result.failure(IllegalStateException("storage_unavailable")))
                offered
            }
        }
        if (!accepted) throw IllegalStateException("storage_unavailable")
        return deferred.await().getOrThrow()
    }

    internal fun refreshFlagsInWriter() {
        refreshStoreFlagsInWriter()
    }

    internal fun refreshFlagsInWriter(scope: String) {
        refreshStoreFlagsInWriter(scope)
    }

    internal fun performVerifiedBind(
        client: ConnectClient,
        ticket: ConnectClient.SyncSession,
        endpoint: String,
        scope: String,
    ): Boolean {
        if (!isHealthyStorage()) return false
        if (currentClientOrNull() !== client) return false
        if (endpointId != endpoint) return false
        if (client.syncSession.value !== ticket || !client.isCurrent(ticket)) return false
        val s = sqliteStore ?: return false
        if (!s.usable) return false
        val wasBound = synchronized(stateLock) { boundState }
        val changed: Boolean
        try {
            changed = s.bindScope(scope)
        } catch (t: Throwable) {
            recordCommandFailure(t)
            return false
        }
        val newGen: Long
        val newScope: String
        val enabledNow: Boolean
        val cleanupNeeded: Long
        try {
            newGen = s.dataGeneration()
            newScope = s.activeScope()
            enabledNow = s.historyEnabled()
            cleanupNeeded = s.cleanupGeneration()
        } catch (t: Throwable) {
            recordCommandFailure(t)
            return false
        }
        synchronized(stateLock) {
            committedGeneration = newGen
            committedScope = newScope
            committedEnabled = enabledNow
            if (changed) consentRevision += 1
        }
        val cleanupOk: Boolean = if (changed) {
            _confirmedErase.value = null
            rotateBoundaryInWriter(
                startFreshIfVisible = false,
                clearModels = true,
                clearCandidates = true,
                resetVisible = false,
            )
        } else if (cleanupNeeded > 0L) {
            runCleanupArtifactsInWriter(s)
        } else {
            true
        }
        refreshStoreFlagsInWriter()
        val ticketCurrent = currentClientOrNull() === client && endpointId == endpoint &&
            client.syncSession.value === ticket && client.isCurrent(ticket)
        val shouldBound = cleanupOk && ticketCurrent
        synchronized(stateLock) {
            if (boundState != shouldBound) {
                boundState = shouldBound
                publishStatusLocked()
            }
        }
        if (shouldBound && !wasBound) _confirmedErase.value = null
        if (shouldBound && visible && healthyState && !failedState && committedEnabled) {
            val h = _home.value
            if (changed || !h.isSessionActive()) {
                try {
                    h.startFreshSession()
                } catch (t: Throwable) {
                    logFixed("bind_home_session", t)
                }
            }
        }
        return shouldBound
    }

    internal fun applyRemoteStateInWriter(
        scope: String,
        state: AccountPreferenceState,
        historyOn: Boolean,
        pending: PendingClear?,
    ): RemoteApplyOutcome {
        if (!isHealthyStorage()) return RemoteApplyOutcome(false, false, false, committedGeneration)
        val s = sqliteStore ?: return RemoteApplyOutcome(false, false, false, committedGeneration)
        return try {
            val genBefore = s.dataGeneration()
            var wiped = false
            var pendingCleared = false
            if (historyOn) {
                wiped = s.applyRemotePreferenceState(state)
                if (pending != null) {
                    val after = s.pending(scope)
                    pendingCleared = after == null
                }
            } else {
                if (pending != null && pending.prefsTarget > 0L) {
                    val confirmed = s.confirmPrefs(pending, state.eraseEpoch, state.stateRev)
                    pendingCleared = confirmed && s.pending(scope) == null
                } else {
                    return RemoteApplyOutcome(false, false, false, genBefore)
                }
            }
            val genAfter = s.dataGeneration()
            val scopeAfter = s.activeScope()
            val enabledAfter = s.historyEnabled()
            val wipeDetected = wiped || genAfter != genBefore
            synchronized(stateLock) {
                committedGeneration = genAfter
                committedScope = scopeAfter
                committedEnabled = enabledAfter
                if (wipeDetected) consentRevision += 1
            }
            if (wipeDetected) {
                _confirmedErase.value = null
                rotateBoundaryInWriter(
                    startFreshIfVisible = true,
                    clearModels = true,
                    clearCandidates = true,
                    resetVisible = false,
                )
            } else {
                if (pendingCleared && pending != null) maybeSetConfirmedEraseInWriter(pending)
                refreshStoreFlagsInWriter()
                if (historyOn) maybeRefreshHomeIfEmptyInWriter()
            }
            RemoteApplyOutcome(true, wipeDetected, pendingCleared, genAfter)
        } catch (t: Throwable) {
            recordCommandFailure(t)
            RemoteApplyOutcome(false, false, false, committedGeneration)
        }
    }

    internal fun confirmPendingPrefsAfterClearInWriter(
        scope: String,
        pending: PendingClear,
        epoch: Long,
        rev: Long,
    ): RemoteApplyOutcome {
        if (!isHealthyStorage()) return RemoteApplyOutcome(false, false, false, committedGeneration)
        val s = sqliteStore ?: return RemoteApplyOutcome(false, false, false, committedGeneration)
        return try {
            val cur = s.pending(scope) ?: return RemoteApplyOutcome(false, false, false, committedGeneration)
            if (cur.eraseGen != pending.eraseGen || cur.prefsTarget != pending.prefsTarget) {
                return RemoteApplyOutcome(false, false, false, committedGeneration)
            }
            val genBefore = s.dataGeneration()
            val confirmed = s.confirmPrefs(cur, epoch, rev)
            val genAfter = s.dataGeneration()
            val scopeAfter = s.activeScope()
            val enabledAfter = s.historyEnabled()
            val wipeDetected = genAfter != genBefore
            val pendingCleared = confirmed && s.pending(scope) == null
            synchronized(stateLock) {
                committedGeneration = genAfter
                committedScope = scopeAfter
                committedEnabled = enabledAfter
                if (wipeDetected) consentRevision += 1
            }
            if (wipeDetected) {
                _confirmedErase.value = null
                rotateBoundaryInWriter(
                    startFreshIfVisible = true,
                    clearModels = true,
                    clearCandidates = true,
                    resetVisible = false,
                )
            } else {
                if (pendingCleared) maybeSetConfirmedEraseInWriter(cur)
                refreshStoreFlagsInWriter()
                if (confirmed) maybeRefreshHomeIfEmptyInWriter()
            }
            RemoteApplyOutcome(confirmed, wipeDetected, pendingCleared, genAfter)
        } catch (t: Throwable) {
            recordCommandFailure(t)
            RemoteApplyOutcome(false, false, false, committedGeneration)
        }
    }

    internal fun confirmAnalyticsInWriter(scope: String, pending: PendingClear): Boolean {
        if (!isHealthyStorage()) return false
        val s = sqliteStore ?: return false
        return try {
            val confirmed = s.confirmAnalytics(pending)
            if (confirmed) {
                if (s.pending(scope) == null) maybeSetConfirmedEraseInWriter(pending)
            }
            refreshStoreFlagsInWriter()
            confirmed
        } catch (t: Throwable) {
            recordCommandFailure(t)
            false
        }
    }

    internal fun readPendingInWriter(scope: String): PendingClear? {
        val s = sqliteStore ?: return null
        return try {
            s.pending(scope)
        } catch (t: Throwable) {
            recordCommandFailure(t)
            null
        }
    }

    internal fun maybeRefreshHomeIfEmptyInWriter() {
        if (!isHealthyStorage() || !committedEnabled) return
        try {
            _home.value.refreshIfEmpty()
        } catch (t: Throwable) {
            logFixed("home_refresh", t)
        }
    }

    // ---- guards / lifecycle helpers -------------------------------------------------------------------------------

    private fun publishStatusLocked() {
        _status.value = DesktopHistoryStatus(
            persistent = persistentState && healthyState && !failedState,
            enabled = committedEnabled,
            generation = committedGeneration,
            bound = boundState,
            pending = pendingState,
            pendingElsewhere = pendingElsewhereState,
            cleanupPending = cleanupPendingState,
            failed = failedState,
        )
    }

    private fun refreshStoreFlagsInWriter() {
        val scope = synchronized(stateLock) { committedScope }
        refreshStoreFlagsInWriter(scope)
    }

    private fun refreshStoreFlagsInWriter(scope: String) {
        val s = sqliteStore
        if (s == null || !s.usable) {
            synchronized(stateLock) {
                if (!failedState) {
                    pendingState = false
                    pendingElsewhereState = false
                    cleanupPendingState = false
                    publishStatusLocked()
                }
            }
            return
        }
        val activeScope = synchronized(stateLock) { committedScope }
        val pending = runCatching { s.pending(activeScope) != null }.getOrDefault(false)
        val elsewhere = runCatching { s.hasPendingElsewhere(activeScope) }.getOrDefault(false)
        val cleanup = runCatching { s.cleanupGeneration() > 0L }.getOrDefault(false)
        synchronized(stateLock) {
            if (!failedState) {
                pendingState = pending
                pendingElsewhereState = elsewhere
                cleanupPendingState = cleanup
                publishStatusLocked()
            }
        }
    }

    private fun maybeSetConfirmedEraseInWriter(pending: PendingClear) {
        val s = sqliteStore ?: return
        try {
            val active = s.activeScope()
            val after = s.pending(pending.scope)
            val currentGen = synchronized(stateLock) {
                if (!failedState && !closingState && committedScope == pending.scope) committedGeneration else null
            }
            if (after == null && active == pending.scope && currentGen != null) {
                _confirmedErase.value = currentGen
            }
        } catch (t: Throwable) {
            logFixed("confirmed_erase", t)
        }
    }

    private fun captureOwnerStamp(): SubmissionStamp? = synchronized(stateLock) {
        if (!healthyState || failedState || closingState || closedState) return null
        SubmissionStamp(committedGeneration, consentRevision, committedScope, lifetime, null)
    }

    private fun captureNewWriteStamp(): SubmissionStamp? = synchronized(stateLock) {
        if (!healthyState || failedState || closingState || closedState || !committedEnabled) return null
        SubmissionStamp(
            generation = committedGeneration,
            consentRevision = consentRevision,
            scope = committedScope,
            lifetime = lifetime,
            eligibleScope = liveEligibleScopeLockFree(),
        )
    }

    private fun isOwnerStampCurrent(stamp: SubmissionStamp): Boolean = synchronized(stateLock) {
        healthyState && !failedState && !closedState &&
            lifetime == stamp.lifetime && committedGeneration == stamp.generation && committedScope == stamp.scope
    }

    private fun isOwnerAndConsentStampCurrent(stamp: SubmissionStamp): Boolean = synchronized(stateLock) {
        healthyState && !failedState && !closedState &&
            lifetime == stamp.lifetime && committedGeneration == stamp.generation &&
            consentRevision == stamp.consentRevision && committedScope == stamp.scope
    }

    private fun isWriteStampCurrent(stamp: SubmissionStamp): Boolean = synchronized(stateLock) {
        healthyState && !failedState && !closedState &&
            lifetime == stamp.lifetime && committedGeneration == stamp.generation &&
            consentRevision == stamp.consentRevision && committedScope == stamp.scope && committedEnabled
    }

    private fun submitWriteCommand(stamp: SubmissionStamp, deferred: CompletableDeferred<Result<Unit>>?, block: suspend () -> Unit): Boolean {
        return synchronized(stateLock) {
            if (closedState || failedState) {
                deferred?.complete(Result.failure(IllegalStateException("storage_unavailable")))
                return false
            }
            val offered = writer.tryOffer {
                if (!isWriteStampCurrent(stamp)) {
                    deferred?.complete(Result.failure(IllegalStateException("stale_work")))
                    return@tryOffer
                }
                withFifoContext(FifoContext(tagged = true, eligibleScope = stamp.eligibleScope)) {
                    try {
                        block()
                        deferred?.complete(Result.success(Unit))
                    } catch (ce: CancellationException) {
                        recordCommandFailure(ce)
                        deferred?.complete(Result.failure(ce))
                    } catch (t: Throwable) {
                        recordCommandFailure(t)
                        deferred?.complete(Result.failure(t))
                    }
                }
            }
            if (!offered) deferred?.complete(Result.failure(IllegalStateException("storage_unavailable")))
            offered
        }
    }

    private fun enqueueOwnerCommand(name: String, block: suspend () -> Unit) {
        val offered = synchronized(stateLock) {
            if (!healthyState || failedState || closingState || closedState) return
            writer.tryOffer {
                withFifoContext(FifoContext(tagged = false, eligibleScope = null)) {
                    try {
                        block()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        recordCommandFailure(t)
                        logFixed(name, t)
                    }
                }
            }
        }
        if (!offered) return
    }

    private fun requireUsableSqliteInWriter(): DesktopPersonalizationStore {
        val s = sqliteStore
        if (s == null || !s.usable || !healthyState || failedState || closedState) {
            throw IllegalStateException("storage_unavailable")
        }
        return s
    }

    private fun eligibleScopeRead(): String? {
        val ctx = fifoContext.get()
        if (ctx != null && ctx.tagged) {
            val captured = ctx.eligibleScope ?: return null
            return if (liveEligibleScopeLockFree() == captured) captured else null
        }
        return liveEligibleScopeLockFree()
    }

    private fun liveEligibleScopeLockFree(): String? {
        if (!healthyState || failedState || closedState || !committedEnabled) return null
        val ep = endpointId ?: return null
        val client = attachedClient ?: runCatching { connectProvider() }.getOrNull() ?: return null
        val ui = try { client.ui.value } catch (_: Throwable) { return null }
        if (!ui.linked) return null
        val account = ui.accountId ?: return null
        val device = ui.deviceId ?: return null
        return desktopScope(ep, account, device)
    }

    private fun liveLinkedScopeForConflict(): String? {
        val ep = endpointId ?: return null
        val client = attachedClient ?: runCatching { connectProvider() }.getOrNull() ?: return null
        val ui = try { client.ui.value } catch (_: Throwable) { return null }
        if (!ui.linked) return null
        val account = ui.accountId ?: return null
        val device = ui.deviceId ?: return null
        return desktopScope(ep, account, device)
    }

    private fun linkedOrLocalDeviceId(): String {
        val client = attachedClient ?: runCatching { connectProvider() }.getOrNull()
        val ui = try { client?.ui?.value } catch (_: Throwable) { null }
        val device = ui?.deviceId
        return if (ui?.linked == true && !device.isNullOrBlank()) device else "local-desktop"
    }

    private suspend fun <T> withFifoContext(ctx: FifoContext, block: suspend () -> T): T {
        val previous = fifoContext.get()
        fifoContext.set(ctx)
        try {
            return block()
        } finally {
            if (previous == null) fifoContext.remove() else fifoContext.set(previous)
        }
    }

    private fun recordCommandFailure(t: Throwable) {
        writer.markFailed()
        logFixed("command", t)
    }

    private fun logFixed(op: String, t: Throwable) {
        xlog("desktop: personalization $op failed (${t::class.simpleName ?: "error"})")
    }

    private fun createBoundaryObjects(
        sqlite: DesktopPersonalizationStore,
        pin: BoundaryPin,
    ): Triple<ChoiceTracker, PinnedTrackerStore, HomeSessionCoordinator> {
        val trackerStore = PinnedTrackerStore(sqlite, this, pin)
        val tracker = ChoiceTracker(
            store = trackerStore,
            snapshotProvider = { desktopContextSnapshot() },
            nowUtcMs = { Platform.nowMs() },
        )
        val homeStore = GuardedHomeStore(sqlite, this, pin)
        val homeCoordinator = HomeSessionCoordinator(
            store = homeStore,
            registry = GuardedModelRegistry(registryLocal, this, pin),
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
            sessionProvider = { tracker.ensureSession("home") },
            deviceIdProvider = { linkedOrLocalDeviceId() },
        )
        return Triple(tracker, trackerStore, homeCoordinator)
    }

    private fun clearCandidatesPrefInWriter(): Boolean {
        return synchronized(candidateLock) {
            try {
                prefs.put(PREF_CANDIDATES, null)
                val filePrefs = prefs as? FilePrefs
                filePrefs == null || filePrefs.flush()
            } catch (t: Throwable) {
                logFixed("candidate_clear", t)
                false
            }
        }
    }

    private fun runCleanupArtifactsInWriter(sqlite: DesktopPersonalizationStore): Boolean {
        val candidatesOk = clearCandidatesPrefInWriter()
        val modelsOk = try {
            registryLocal.clearAllChecked()
        } catch (t: Throwable) {
            logFixed("model_clear", t)
            false
        }
        val allOk = candidatesOk && modelsOk
        val gen = try { sqlite.cleanupGeneration() } catch (_: Throwable) { 0L }
        val markerOk = if (gen > 0L) {
            if (allOk) {
                try { sqlite.finishCleanup(gen) } catch (t: Throwable) { logFixed("cleanup_mark", t); false }
            } else {
                false
            }
        } else true
        return allOk && markerOk
    }

    private fun rotateBoundaryInWriter(
        startFreshIfVisible: Boolean,
        clearModels: Boolean,
        clearCandidates: Boolean,
        resetVisible: Boolean,
    ): Boolean {
        val oldHome = _home.value
        try {
            oldHome.onBackground()
        } catch (t: Throwable) {
            logFixed("home_background", t)
        }
        currentTrackerWrapper?.retire()
        val sqlite = sqliteStore
        val installer: ((ChoiceTracker) -> Unit)?
        if (sqlite != null && healthyState && !failedState) {
            val pin = synchronized(stateLock) { BoundaryPin(lifetime, committedGeneration, consentRevision, committedScope) }
            val (tracker, wrapper, homeCoordinator) = createBoundaryObjects(sqlite, pin)
            synchronized(stateLock) {
                if (resetVisible) visible = false
                currentTracker = tracker
                currentTrackerWrapper = wrapper
                installer = trackerInstaller
            }
            _home.value = homeCoordinator
            if (installer != null) {
                try {
                    installer.invoke(tracker)
                } catch (t: Throwable) {
                    logFixed("tracker_reattach", t)
                }
            }
        } else {
            synchronized(stateLock) { if (resetVisible) visible = false }
            installer = null
        }
        var cleanupOk = true
        if (clearCandidates) cleanupOk = clearCandidatesPrefInWriter() && cleanupOk
        if (clearModels && sqlite != null) {
            val ok = runCleanupArtifactsInWriter(sqlite)
            cleanupOk = cleanupOk && ok
        }
        refreshStoreFlagsInWriter()
        if (startFreshIfVisible && visible && healthyState && !failedState && committedEnabled) {
            try {
                _home.value.startFreshSession()
            } catch (t: Throwable) {
                logFixed("home_session", t)
            }
        }
        return cleanupOk
    }

    private fun publishFallbackBoundary() {
        val tracker = ChoiceTracker(
            store = fallbackStore,
            snapshotProvider = { desktopContextSnapshot() },
            nowUtcMs = { Platform.nowMs() },
        )
        val homeCoordinator = HomeSessionCoordinator(
            store = fallbackStore,
            registry = InMemoryModelRegistry(),
            snapshotProvider = { desktopContextSnapshot() },
            candidateProvider = { emptyList() },
            nowUtcMs = { Platform.nowMs() },
            sessionProvider = { tracker.ensureSession("home") },
            deviceIdProvider = { "local-desktop" },
        )
        synchronized(stateLock) {
            visible = false
            currentTracker = tracker
            currentTrackerWrapper = null
            _home.value = homeCoordinator
            publishStatusLocked()
        }
    }

    private fun onStorePoisoned() {
        if (!syncingInitialized) return
        val oldHome: HomeSessionCoordinator
        synchronized(stateLock) {
            if (failedState) return
            healthyState = false
            persistentState = false
            failedState = true
            useFallbackStore = true
            committedEnabled = false
            acceptingTelemetry = false
            boundState = false
            pendingState = false
            pendingElsewhereState = false
            cleanupPendingState = false
            consentRevision += 1
            _confirmedErase.value = null
            publishStatusLocked()
            oldHome = _home.value
        }
        try {
            oldHome.onBackground()
        } catch (t: Throwable) {
            logFixed("poison_home", t)
        }
        currentTrackerWrapper?.retire()
        currentTrackerWrapper = null
        val client = attachedClient
        val handler = prefsPushHandler
        if (client != null && handler != null && client.onSessionPrefsState === handler) {
            runCatching { client.onSessionPrefsState = null }
        }
        prefsPushHandler = null
        publishFallbackBoundary()
        // Atomically stop accepting/processing sync work; no suspend calls from a store callback.
        syncJob.cancel()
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

internal data class RemoteApplyOutcome(
    val accepted: Boolean,
    val wiped: Boolean,
    val pendingCleared: Boolean,
    val generation: Long,
)
