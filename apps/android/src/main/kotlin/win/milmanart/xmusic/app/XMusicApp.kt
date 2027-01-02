package win.milmanart.xmusic.app

import android.app.Application
import win.milmanart.xmusic.xlog
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import io.ktor.client.statement.bodyAsText
import io.ktor.client.request.get
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.noRedirectHttpClient
import win.milmanart.xmusic.app.audiomood.AndroidAudioMoodAnalyzer
import win.milmanart.xmusic.app.personalization.AndroidContextProbe
import win.milmanart.xmusic.app.personalization.FileModelRegistry
import win.milmanart.xmusic.app.personalization.SqlitePersonalizationStore
import win.milmanart.xmusic.app.update.Resume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.snapshotFlow
import win.milmanart.xmusic.BuildConfig
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.CONNECT_SIGNOUT_PENDING_KEY_PREFIX
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.connectHttpClient
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.offload.OffloadClient
import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.CandidateGenerator
import win.milmanart.xmusic.personalization.CandidateKind
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.DevicePreferenceBucket
import win.milmanart.xmusic.personalization.HomeSessionCoordinator
import win.milmanart.xmusic.personalization.RecommendationCandidate
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.telemetryJson
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.ml.AndroidFocusBridge
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.player.DownloadState
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.app.update.Updater
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.FocusHostUi
import win.milmanart.xmusic.ui.SubtitleTranslator

/**
 * Small main-thread WebView bridge for the emulator probe: loads an HTTPS-origin page without network resources and
 * reads/writes one localStorage key so the harness can verify persistence and deletion across real process restarts.
 */
private class ProbeWebStorageWindow(
    private val webView: WebView?,
    private val handler: android.os.Handler,
) {
    private var ready = false
    private val pending = ArrayList<() -> Unit>()

    fun prepare(onReady: () -> Unit) {
        val wv = webView ?: return onReady()
        if (ready) return onReady()
        pending.add(onReady)
        if (pending.size > 1) return
        runCatching {
            wv.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = false
                allowContentAccess = false
            }
            wv.webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    if (!ready) {
                        ready = true
                        val callbacks = pending.toList()
                        pending.clear()
                        handler.post { callbacks.forEach { runCatching { it() } } }
                    }
                }
            }
            wv.loadDataWithBaseURL(
                "https://music.youtube.com/",
                "<!doctype html><html><body></body></html>",
                "text/html",
                "utf-8",
                null,
            )
        }.onFailure {
            pending.clear()
            onReady()
        }
    }

    private fun jsString(value: String): String =
        "'" + value.replace("\\", "\\\\").replace("'", "\\'") + "'"

    private fun decodeString(raw: String?): String? {
        val text = raw?.trim() ?: return null
        if (text == "null") return null
        if (text.length >= 2 && text.startsWith('"') && text.endsWith('"')) {
            return runCatching {
                org.json.JSONTokener(text).nextValue() as? String
            }.getOrNull()
        }
        return text
    }

    fun read(key: String, onResult: (ProbeStorageRead) -> Unit) {
        val wv = webView
        if (wv == null) {
            onResult(ProbeStorageRead.Error)
            return
        }
        val js = "(function(){try{var v=localStorage.getItem(${jsString(key)});" +
            "if(v===null)return JSON.stringify({status:'missing'});" +
            "return JSON.stringify({status:'value',value:String(v)})}" +
            "catch(e){return JSON.stringify({status:'error'})}})()"
        runCatching {
            wv.evaluateJavascript(js) { raw -> handler.post { onResult(decodeProbeStorageRead(raw)) } }
        }.onFailure { onResult(ProbeStorageRead.Error) }
    }

    fun write(key: String, value: String, onResult: (Boolean) -> Unit) {
        val wv = webView
        if (wv == null) {
            onResult(false)
            return
        }
        val js = "(function(){try{localStorage.setItem(${jsString(key)},${jsString(value)});" +
            "return localStorage.getItem(${jsString(key)})}catch(e){return null}})()"
        runCatching {
            wv.evaluateJavascript(js) { raw -> handler.post { onResult(decodeString(raw) == value) } }
        }.onFailure { onResult(false) }
    }
}

/** Service data only (theme, quality, YouTube visitorData); audio never goes here. */
class SharedPrefs(c: Context) : Prefs {
    private val sp = c.getSharedPreferences("xmusic", Context.MODE_PRIVATE)
    /**
     * SharedPreferencesImpl updates RAM before commit() reports disk failure. A failed durable removal therefore
     * leaves get() null while the old marker is still on disk; keep returning the last marker value until a later
     * checked removal succeeds so login/marker recovery cannot falsely report success in the same process.
     */
    private val failedDurableRemovals = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = failedDurableRemovals[key] ?: sp.getString(key, null)
    override fun put(key: String, value: String?) {
        if (value != null) failedDurableRemovals.remove(key)
        sp.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }

    override fun putDurable(key: String, value: String?): Boolean {
        val previous = sp.getString(key, null)
        val ok = sp.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
        if (ok) {
            failedDurableRemovals.remove(key)
        } else if (value == null && previous != null) {
            failedDurableRemovals[key] = previous
        }
        return ok
    }
}

internal const val ANALYTICS_UPLOAD_CURSOR_KEY = "telemetry.upload.cursor"

/**
 * Stable broker ownership identity bound to durable analytics/preferences history. Uses only durable endpoint
 * identity (fingerprint + canonical URL), never a transient in-memory binding generation, so restarting on the same
 * endpoint preserves history while equal account IDs on different endpoints never share it.
 */
internal fun encodeBrokerOwnerId(endpointId: String?, endpointUrl: String?): String {
    val enc = java.util.Base64.getUrlEncoder().withoutPadding()
    fun part(value: String?): String = enc.encodeToString(value.orEmpty().toByteArray(Charsets.UTF_8))
    // Stable across process restarts and transient client bindings: the endpoint fingerprint/URL identify the broker.
    return "v2.${part(endpointId)}.${part(endpointUrl)}"
}

/**
 * True while either the legacy `"1"` pending sign-out marker or its newer owner metadata companion (`"$key.owner"`)
 * exists. An interrupted owner-only write must still fail closed and suppress legacy credential migration.
 */
internal fun connectSignOutPendingPresent(prefs: Prefs, key: String): Boolean =
    prefs.get(key) == "1" || prefs.get("$key.owner") != null

/**
 * Exact authenticated session captured when a preference/analytics operation is accepted. Every RPC on this
 * channel targets that ticket's client/socket; [isCurrent] drives ownership checks before durable mutations.
 */
internal interface PrefsSyncSession {
    val accountId: String
    val deviceId: String
    /** Broker binding/endpoint owner identity paired with [accountId] for durable preference/analytics ownership. */
    val brokerOwnerId: String get() = ""
    val isReady: Boolean
    fun isCurrent(): Boolean
    /** Runs [block] while binding replacement and ticket/sign-out invalidation are excluded. */
    fun <T> withOwnership(block: () -> T): T = block()
    suspend fun getPrefs(): JsonObject
    suspend fun putPrefs(bucket: JsonObject): JsonObject
    suspend fun clearPrefs(eraseEpoch: Long): JsonObject
    suspend fun uploadAnalytics(events: List<JsonObject>): Int
    suspend fun clearAnalytics()
}

/** Session-owned durable operations used by [PrefsSyncCoordinator] (implemented by SqlitePersonalizationStore). */
interface PrefsSyncStore {
    fun historyEnabled(): Boolean
    fun dataGeneration(): Long
    fun eventsAfter(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent>
    fun pendingClearEpoch(): Long
    fun pendingClearEpochForSession(accountId: String, brokerOwnerId: String, guard: () -> Boolean): Long = 0L
    fun pendingAnalyticsClearEpochForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): Long = 0L
    fun confirmAnalyticsClearForSession(
        accountId: String,
        brokerOwnerId: String,
        epoch: Long,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean = false
    fun analyticsUploadAdmissionForSession(
        accountId: String,
        brokerOwnerId: String,
        expectedGeneration: Long,
        guard: () -> Boolean,
    ): Boolean {
        if (!guard() || !historyEnabled()) return false
        if (!historyOwnerCurrentForSession(accountId, brokerOwnerId, guard)) return false
        if (dataGeneration() != expectedGeneration) return false
        if (pendingAnalyticsClearEpochForSession(accountId, brokerOwnerId, guard) > 0L) return false
        return true
    }
    fun prefsEraseEpoch(): Long

    fun historyOwnerCurrentForSession(accountId: String, brokerOwnerId: String, guard: () -> Boolean): Boolean =
        guard()

    fun eventsAfterForSession(
        accountId: String,
        brokerOwnerId: String,
        ts: Long,
        eventId: String,
        limit: Int,
        guard: () -> Boolean,
    ): List<AnalyticsEvent> =
        if (historyOwnerCurrentForSession(accountId, brokerOwnerId, guard)) {
            eventsAfter(ts, eventId, limit)
        } else {
            emptyList()
        }

    fun analyticsCursorForSession(accountId: String, brokerOwnerId: String, guard: () -> Boolean): String? = null

    fun commitAnalyticsCursorForSession(
        accountId: String,
        brokerOwnerId: String,
        expectedGeneration: Long,
        cursor: String,
        guard: () -> Boolean,
    ): Boolean = false

    fun setAccountIdForSession(accountId: String, guard: () -> Boolean): Boolean =
        setAccountIdForSession(accountId, "", guard) { it() }

    fun setAccountIdForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean = withOwnership { setAccountIdForSession(accountId, guard) }

    fun confirmPrefsClearForSession(
        accountId: String,
        serverEpoch: Long,
        serverRev: Long,
        guard: () -> Boolean,
    ): Boolean = confirmPrefsClearForSession(accountId, null, serverEpoch, serverRev, guard) { it() }

    fun confirmPrefsClearForSession(
        accountId: String,
        brokerOwnerId: String?,
        serverEpoch: Long,
        serverRev: Long,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean = withOwnership { confirmPrefsClearForSession(accountId, serverEpoch, serverRev, guard) }

    fun buildLocalPreferenceBucketForSession(
        nowUtcMs: Long,
        deviceId: String,
        accountId: String,
        guard: () -> Boolean,
    ): DevicePreferenceBucket? = buildLocalPreferenceBucketForSession(nowUtcMs, deviceId, accountId, null, guard)

    fun buildLocalPreferenceBucketForSession(
        nowUtcMs: Long,
        deviceId: String,
        accountId: String,
        brokerOwnerId: String?,
        guard: () -> Boolean,
    ): DevicePreferenceBucket? = buildLocalPreferenceBucketForSession(nowUtcMs, deviceId, accountId, guard)

    fun applyRemotePreferenceStateForSession(
        state: AccountPreferenceState,
        accountId: String,
        guard: () -> Boolean,
    ): Boolean = applyRemotePreferenceStateForSession(state, accountId, null, guard) { it() }

    fun applyRemotePreferenceStateForSession(
        state: AccountPreferenceState,
        accountId: String,
        brokerOwnerId: String?,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean = withOwnership { applyRemotePreferenceStateForSession(state, accountId, guard) }
}

/**
 * Session-scoped preference sync, push, analytics upload and owner erase. Operations capture one exact session and
 * revalidate ownership before every RPC and durable mutation; the store revalidates again inside SQLite transactions
 * before commit so an A -> B replacement can never direct an A-originated call or metadata change at B.
 */
internal class PrefsSyncCoordinator(
    private val store: PrefsSyncStore,
    private val prefs: Prefs,
    private val nowMs: () -> Long = { Platform.nowMs() },
    private val onMetricsChanged: () -> Unit = {},
    private val log: (String) -> Unit = {},
    private val serverErasureGate: Mutex = Mutex(),
    private val beforeUploadRpcAdmission: suspend () -> Unit = {},
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private fun decodeRemotePrefs(msg: JsonObject): AccountPreferenceState? = runCatching {
        json.decodeFromJsonElement(AccountPreferenceState.serializer(), msg)
    }.getOrNull()

    private fun parseClearReply(res: JsonObject, fallbackEpoch: Long): Pair<Long, Long> {
        val epoch = res["erase_epoch"]?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() } ?: fallbackEpoch
        val rev = res["state_rev"]?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() } ?: 0L
        return epoch to rev
    }

    private fun applyRemoteForSession(
        session: PrefsSyncSession,
        msg: JsonObject,
        guard: () -> Boolean,
    ): Boolean {
        if (!guard()) return false
        val state = decodeRemotePrefs(msg) ?: return false
        val wiped = store.applyRemotePreferenceStateForSession(
            state = state,
            accountId = session.accountId,
            brokerOwnerId = session.brokerOwnerId,
            guard = guard,
            withOwnership = { block -> session.withOwnership(block) },
        )
        if (wiped) onMetricsChanged()
        return wiped
    }

    /**
     * The upload cursor is durable in SQLite scoped by owner + generation and is reset inside the ownership/erase
     * transaction. The old unscoped preference is intentionally discarded rather than ever consulted, so an
     * interrupted upgrade cannot make a replacement account skip its own events.
     */
    private fun discardLegacyAnalyticsCursorForSession(session: PrefsSyncSession, guard: () -> Boolean) {
        if (prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY) == null) return
        session.withOwnership {
            if (guard()) prefs.put(ANALYTICS_UPLOAD_CURSOR_KEY, null)
        }
    }

    private suspend fun pendingAnalyticsForSession(session: PrefsSyncSession, guard: () -> Boolean): Long =
        session.withOwnership {
            if (!guard()) {
                0L
            } else {
                store.pendingAnalyticsClearEpochForSession(session.accountId, session.brokerOwnerId, guard)
            }
        }

    private suspend fun pendingPrefsForSession(session: PrefsSyncSession, guard: () -> Boolean): Long =
        session.withOwnership {
            if (!guard()) {
                0L
            } else {
                store.pendingClearEpochForSession(session.accountId, session.brokerOwnerId, guard)
            }
        }

    /** Retries one owner-scoped analytics deletion obligation and clears it only after its own acknowledgement. */
    private suspend fun clearAnalyticsObligationIfNeeded(session: PrefsSyncSession, guard: () -> Boolean): Boolean {
        val pending = pendingAnalyticsForSession(session, guard)
        if (pending <= 0L) return false
        if (!guard()) return true
        val cleared = try {
            session.clearAnalytics()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log("analytics clear failed (${e::class.simpleName})")
            false
        }
        if (cleared && guard()) {
            store.confirmAnalyticsClearForSession(
                accountId = session.accountId,
                brokerOwnerId = session.brokerOwnerId,
                epoch = pending,
                guard = guard,
                withOwnership = { block -> session.withOwnership(block) },
            )
        }
        return true
    }

    /** Retries one owner-scoped preference deletion obligation; returns true while it is pending. */
    private suspend fun clearPendingIfNeeded(
        session: PrefsSyncSession,
        guard: () -> Boolean,
    ): Boolean {
        val pending = pendingPrefsForSession(session, guard)
        if (pending <= 0L) return false
        if (!guard()) return true
        val clr = try {
            session.clearPrefs(pending)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (clr != null && guard()) {
            val (sEpoch, sRev) = parseClearReply(clr, pending)
            store.confirmPrefsClearForSession(
                accountId = session.accountId,
                brokerOwnerId = session.brokerOwnerId,
                serverEpoch = sEpoch,
                serverRev = sRev,
                guard = guard,
                withOwnership = { block -> session.withOwnership(block) },
            )
        }
        return true
    }

    /**
     * Replays both durable server-erasure obligations (uploaded analytics and synced preferences) under the same
     * serialization boundary as analytics upload admission. Each obligation is retained until its own ack.
     */
    private suspend fun replayPendingServerErasures(session: PrefsSyncSession, guard: () -> Boolean): Boolean {
        var prefsPending = false
        serverErasureGate.withLock {
            if (!guard()) return@withLock
            clearAnalyticsObligationIfNeeded(session, guard)
            if (!guard()) return@withLock
            prefsPending = clearPendingIfNeeded(session, guard)
        }
        return prefsPending
    }

    suspend fun syncPrefsOnce(session: PrefsSyncSession) {
        if (!session.isCurrent() || !session.isReady || !store.historyEnabled()) return
        val guard = { session.isCurrent() && session.isReady }
        if (!guard()) return
        if (store.setAccountIdForSession(
                accountId = session.accountId,
                brokerOwnerId = session.brokerOwnerId,
                guard = guard,
                withOwnership = { block -> session.withOwnership(block) },
            )
        ) {
            onMetricsChanged()
        }
        if (!guard()) return
        discardLegacyAnalyticsCursorForSession(session, guard)
        if (!guard()) return
        if (replayPendingServerErasures(session, guard)) return
        if (!guard()) return
        val did = session.deviceId
        if (did.isBlank()) return
        if (!guard()) return
        val remote = try {
            session.getPrefs()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (!guard()) return
        if (remote != null) applyRemoteForSession(session, remote, guard)
        if (!guard()) return
        val bucket = session.withOwnership {
            store.buildLocalPreferenceBucketForSession(
                nowMs(),
                did,
                session.accountId,
                session.brokerOwnerId,
                guard,
            )
        } ?: return
        if (bucket.global.isNotEmpty() || bucket.impressions.isNotEmpty()) {
            val remoteDevices = remote?.get("devices") as? JsonObject
            val remoteSeq = (remoteDevices?.get(did) as? JsonObject)
                ?.get("seq")?.let { (it as? JsonPrimitive)?.content?.toLongOrNull() } ?: -1L
            if (bucket.seq > remoteSeq) {
                if (!guard()) return
                val obj = json.encodeToJsonElement(DevicePreferenceBucket.serializer(), bucket).jsonObject
                val res = try {
                    session.putPrefs(obj)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                if (res != null && res["t"]?.let { (it as? JsonPrimitive)?.content } == "prefs.state" && guard()) {
                    applyRemoteForSession(session, res, guard)
                }
            }
        }
    }

    suspend fun pushPrefsNow(session: PrefsSyncSession) {
        if (!session.isCurrent() || !session.isReady || !store.historyEnabled()) return
        val guard = { session.isCurrent() && session.isReady }
        if (!guard()) return
        if (store.setAccountIdForSession(
                accountId = session.accountId,
                brokerOwnerId = session.brokerOwnerId,
                guard = guard,
                withOwnership = { block -> session.withOwnership(block) },
            )
        ) {
            onMetricsChanged()
        }
        if (!guard()) return
        discardLegacyAnalyticsCursorForSession(session, guard)
        if (!guard()) return
        if (replayPendingServerErasures(session, guard)) return
        if (!guard()) return
        val did = session.deviceId
        if (did.isBlank()) return
        if (!guard()) return
        val bucket = session.withOwnership {
            store.buildLocalPreferenceBucketForSession(
                nowMs(),
                did,
                session.accountId,
                session.brokerOwnerId,
                guard,
            )
        } ?: return
        if (bucket.global.isNotEmpty() || bucket.impressions.isNotEmpty()) {
            if (!guard()) return
            val obj = json.encodeToJsonElement(DevicePreferenceBucket.serializer(), bucket).jsonObject
            val res = try {
                session.putPrefs(obj)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (res != null && res["t"]?.let { (it as? JsonPrimitive)?.content } == "prefs.state" && guard()) {
                applyRemoteForSession(session, res, guard)
            }
        }
    }

    suspend fun clearServerAnalytics(session: PrefsSyncSession, epoch: Long) {
        if (!session.isCurrent() || !session.isReady) return
        val guard = { session.isCurrent() && session.isReady }
        if (!guard()) return
        fun ownerCurrent(): Boolean = session.withOwnership {
            store.historyOwnerCurrentForSession(session.accountId, session.brokerOwnerId, guard)
        }
        if (!ownerCurrent()) return
        serverErasureGate.withLock {
            if (!guard() || !ownerCurrent()) return@withLock
            var analyticsCleared = false
            try {
                session.clearAnalytics()
                analyticsCleared = true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("analytics clear failed (${e::class.simpleName})")
            }
            if (analyticsCleared && guard() && ownerCurrent()) {
                val pendingAnalytics = pendingAnalyticsForSession(session, guard)
                if (pendingAnalytics > 0L && pendingAnalytics == epoch) {
                    store.confirmAnalyticsClearForSession(
                        accountId = session.accountId,
                        brokerOwnerId = session.brokerOwnerId,
                        epoch = pendingAnalytics,
                        guard = guard,
                        withOwnership = { block -> session.withOwnership(block) },
                    )
                }
            }
            if (!guard() || !ownerCurrent()) return@withLock
            val res = try {
                session.clearPrefs(epoch)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                log("prefs clear failed (${e::class.simpleName})")
                null
            }
            if (res != null && guard() && ownerCurrent()) {
                val (sEpoch, sRev) = parseClearReply(res, epoch)
                store.confirmPrefsClearForSession(
                    accountId = session.accountId,
                    brokerOwnerId = session.brokerOwnerId,
                    serverEpoch = sEpoch,
                    serverRev = sRev,
                    guard = guard,
                    withOwnership = { block -> session.withOwnership(block) },
                )
            }
        }
    }

    suspend fun uploadAnalyticsOnce(session: PrefsSyncSession, flushTelemetry: (Long) -> Boolean) {
        if (!session.isCurrent() || !session.isReady) return
        if (!store.historyEnabled()) return
        val guard = { session.isCurrent() && session.isReady }
        val accountId = session.accountId
        val brokerOwnerId = session.brokerOwnerId
        fun ownerCurrent(): Boolean = session.withOwnership {
            store.historyOwnerCurrentForSession(accountId, brokerOwnerId, guard)
        }
        if (!ownerCurrent()) return
        if (pendingAnalyticsForSession(session, guard) > 0L) return
        discardLegacyAnalyticsCursorForSession(session, guard)
        if (!guard()) return
        if (!flushTelemetry(2_000L)) return
        if (!guard() || !store.historyEnabled()) return
        if (!ownerCurrent()) return
        val generationAndCursor = session.withOwnership {
            if (!guard() || !store.historyEnabled()) return@withOwnership null
            if (!store.historyOwnerCurrentForSession(accountId, brokerOwnerId, guard)) return@withOwnership null
            val generation = store.dataGeneration()
            val cursor = store.analyticsCursorForSession(accountId, brokerOwnerId, guard)
            generation to cursor
        } ?: return
        val generation = generationAndCursor.first
        val cursor = generationAndCursor.second
        val sep = cursor?.indexOf('|') ?: -1
        val cursorTs = if (sep > 0) cursor!!.substring(0, sep).toLongOrNull() ?: Long.MIN_VALUE else Long.MIN_VALUE
        val cursorId = if (sep > 0) cursor!!.substring(sep + 1) else ""
        val pending = session.withOwnership {
            if (!guard() || !store.historyEnabled()) return@withOwnership emptyList()
            if (!store.historyOwnerCurrentForSession(accountId, brokerOwnerId, guard)) {
                return@withOwnership emptyList()
            }
            if (store.dataGeneration() != generation) return@withOwnership emptyList()
            store.eventsAfterForSession(accountId, brokerOwnerId, cursorTs, cursorId, limit = 960, guard = guard)
        }
        if (pending.isEmpty()) return
        var index = 0
        var batches = 0
        var lastUploaded = 0
        fun sameHistory(): Boolean = session.withOwnership {
            guard() &&
                store.historyEnabled() && store.dataGeneration() == generation &&
                store.historyOwnerCurrentForSession(accountId, brokerOwnerId, guard)
        }
        fun uploadAdmissionValid(): Boolean = session.withOwnership {
            guard() &&
                store.historyEnabled() &&
                store.dataGeneration() == generation &&
                store.historyOwnerCurrentForSession(accountId, brokerOwnerId, guard) &&
                store.analyticsUploadAdmissionForSession(accountId, brokerOwnerId, generation, guard)
        }

        while (index < pending.size && batches < 16 && sameHistory()) {
            val batch = ArrayList<AnalyticsEvent>(60)
            val jsonBatch = ArrayList<JsonObject>(60)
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
                jsonBatch.add(obj)
                bytes += size
                index++
            }
            if (batch.isEmpty()) break
            if (!sameHistory()) break
            beforeUploadRpcAdmission()
            val accepted = try {
                serverErasureGate.withLock {
                    if (!uploadAdmissionValid()) {
                        null
                    } else {
                        val count = session.uploadAnalytics(jsonBatch)
                        if (uploadAdmissionValid()) count else null
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (!sameHistory()) break
                throw e
            }
            if (accepted == null || !sameHistory() || accepted !in 1..batch.size) break
            val last = batch[accepted - 1]
            if (!sameHistory()) break
            val cursorValue = "${last.createdUtcMs}|${last.eventId}"
            val advanced = session.withOwnership {
                if (!guard()) return@withOwnership false
                store.commitAnalyticsCursorForSession(accountId, brokerOwnerId, generation, cursorValue, guard)
            }
            if (!advanced) break
            lastUploaded = accepted
            batches++
            if (accepted < batch.size) break
        }
        if (batches > 0) log("analytics: uploaded $batches batch(es), last=$lastUploaded events")
    }
}

/** Owner/session snapshot captured when the UI accepts an erase, before any dispatcher queueing. */
internal interface HistoryEraseOwner {
    val session: PrefsSyncSession?

    /** Stable account captured at acceptance even while a linked account is offline without a live ticket. */
    val ownerAccountId: String? get() = session?.accountId

    /** Stable broker endpoint identity captured at acceptance, independent of a live ticket. */
    val ownerBrokerOwnerId: String? get() = session?.brokerOwnerId

    /** True when acceptance observed a linked Connect account (live or offline), false when signed out/unowned. */
    val ownerLinked: Boolean get() = session != null

    fun isCurrent(): Boolean
    fun <T> withOwnership(block: () -> T): T
}

internal class HistoryEraseRequest internal constructor(internal val owner: HistoryEraseOwner)

/**
 * Carries one owner erase from UI acceptance through local deletion, pending-epoch creation, cursor removal and the
 * server clear using only the captured owner/session. Any ownership change rejects the queued work before it touches
 * the replacement owner's local history, cursor or broker data.
 */
internal class HistoryEraseCoordinator(
    private val flushTelemetry: (Long) -> Boolean,
    private val eraseLocal: (HistoryEraseOwner, guard: () -> Boolean) -> EraseOutcome,
    private val clearServerAnalytics: (PrefsSyncSession, Long) -> Unit,
) {
    fun execute(request: HistoryEraseRequest): Boolean {
        val owner = request.owner
        if (!owner.isCurrent()) return false
        if (!flushTelemetry(1_500L)) return false
        if (!owner.isCurrent()) return false
        var outcome: EraseOutcome = EraseOutcome.Preserved(0L)
        val accepted = owner.withOwnership {
            if (!owner.isCurrent()) {
                outcome = EraseOutcome.Preserved(0L)
                false
            } else {
                val guard = { owner.isCurrent() }
                val result = eraseLocal(owner, guard)
                outcome = result
                result !is EraseOutcome.Preserved
            }
        }
        if (!accepted) return false
        val owned = outcome as? EraseOutcome.Owned ?: return true
        if (owner.ownerAccountId != owned.ownerAccountId ||
            owner.ownerBrokerOwnerId != owned.ownerBrokerOwnerId
        ) {
            return true
        }
        // Linked-but-offline owners keep their owner-scoped pending obligations for the next online sync.
        val session = owner.session ?: return true
        if (!owner.isCurrent() || !session.isCurrent()) return true
        if (session.accountId != owned.ownerAccountId || session.brokerOwnerId != owned.ownerBrokerOwnerId) return true
        clearServerAnalytics(session, owned.pendingClearEpoch)
        return true
    }
}

class XMusicApp : Application() {
    // Single background writer: UI/playback never wait on SQLite, and the unbounded FIFO keeps every event.
    private val telemetryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "xmusic-telemetry").apply { isDaemon = true }
    }

    private val historyEnabledLock = Any()
    private var historyEnabledState: MutableStateFlow<Boolean>? = null
    /** Committed history consent, initialized lazily from SQLite and refreshed after every committed toggle. */
    internal val historyEnabledFlow: StateFlow<Boolean>
        get() = synchronized(historyEnabledLock) {
            historyEnabledState ?: MutableStateFlow(personalizationStore.historyEnabled()).also {
                historyEnabledState = it
            }
        }

    /** Rereads the committed history flag from SQLite and publishes it to [historyEnabledFlow]. */
    internal fun refreshHistoryEnabled() {
        val committed = runCatching { personalizationStore.historyEnabled() }.getOrDefault(false)
        synchronized(historyEnabledLock) {
            val flow = historyEnabledState ?: MutableStateFlow(committed).also { historyEnabledState = it }
            flow.value = committed
        }
    }

    val prefs: Prefs by lazy { SharedPrefs(this) }

    /** True when Android currently has validated internet access for cold-start auth intent. */
    fun hasValidatedNetwork(): Boolean = runCatching {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return@runCatching false
        val network = cm.activeNetwork ?: return@runCatching false
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)
    val ytSecrets: DurableKeystoreSecretStore by lazy { youTubeCookieSecretStore(this) }
    private val ytPersistence: YouTubeSessionPersistence by lazy { YouTubeSessionPersistence(prefs, ytSecrets) }
    val jsSolver: WebViewJsSolver by lazy { WebViewJsSolver(this) }
    @Volatile var ytSessionEpoch: Long = 0L
        private set
    /** True when pending-marker finalization failed and the stored YouTube login must stay fail-closed. */
    val ytRecoveryRequired: Boolean get() = ytPersistence.recoveryRequired
    internal val lastCookieCleanupReport: CookieCleanupReport? get() = WebViewCleanup.lastCookieCleanupReport
    @Volatile private var startupCookieCleanupDone: Boolean = false

    /** Serializes persisted YouTube login publication with generation-checked 401 clearing. */
    private val ytSessionGate by lazy {
        // Force startup restore/recovery before the gate snapshots the immutable committed cookie.
        yt
        YtSessionPublicationGate(
            catalogGeneration = { yt.catalogGeneration },
            currentEpoch = { ytSessionEpoch },
            currentCookie = { ytPersistence.current() },
            setCookie = { yt.setCookie(it) },
            persistSave = { ytPersistence.save(it) },
            persistClear = { ytPersistence.clear() },
            recoveryRequired = { ytPersistence.recoveryRequired },
            sanitize = { sanitizeYouTubeCookieHeader(it) },
            onEpochPublished = { ytSessionEpoch += 1 },
        )
    }

    /** Handles authorized YouTube HTTP 401s: clears only the YouTube session and raises the expiry notice. */
    private val ytExpiryNotifier by lazy {
        YouTubeSessionExpiryNotifier(
            clearSession = { ytSessionGate.clearExplicit() },
            postCleanup = { action ->
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    cleanupWebViewCookies()
                    action()
                }
            },
            showNotice = { message -> player.showToast(message) },
            log = { message -> xlog(message) },
        )
    }

    private fun handleYtUnauthorized(generation: Long) {
        val cleared = ytSessionGate.clearForUnauthorized(generation) ?: return
        ytExpiryNotifier.onUnauthorizedOutcome(cleared)
    }

    val yt: InnerTube by lazy {
        InnerTube(
            Platform.httpClient(),
            prefs,
            jsSolver,
            httpNoRedirect = noRedirectHttpClient(),
        ).also { tube ->
            tube.setCookie(ytPersistence.restore())
            tube.onUnauthorized = { ytExpiryNotifier.onUnauthorized() }
            tube.onUnauthorizedForGeneration = { generation -> handleYtUnauthorized(generation) }
        }
    }

    /**
     * Centralized WebView cookie cleanup: observes the asynchronous removal callback and flushes afterwards.
     * Cleanup failure is tracked in [WebViewCleanup.lastCookieCleanupReport] independently from Keystore deletion.
     */
    internal fun cleanupWebViewCookies(onComplete: ((CookieCleanupReport) -> Unit)? = null) {
        WebViewCleanup.clearAllCookies(AndroidCookieCleanupTarget { CookieManager.getInstance() }) { report ->
            if (!report.ok) {
                xlog(
                    "yt: WebView cleanup incomplete (requested=${report.requested} completed=${report.completed} " +
                        "flushed=${report.flushed} webStorageCleared=${report.webStorageCleared})",
                )
            }
            onComplete?.invoke(report)
        }
    }

    /**
     * Debug builds only (`--es cookie_cleanup_probe seed|verify`), exercised by `.github/scripts/android_adb_tests.py`
     * on the API-36 emulator: seeds a probe cookie via the real WebView CookieManager, runs the production cleanup
     * path, then verifies after force-stop/process restart that the cookie stays removed.
     */
    fun debugWebViewCookieCleanupProbe(mode: String, probeWebView: WebView? = null) {
        val url = "https://music.youtube.com"
        val probeCookie = "xmusic_probe_cookie=1"
        val storageKey = "xmusic_probe_storage"
        val storageValue = "1"
        // Persistent cookie (expiry present): must survive a process restart before cleanup is tested.
        val probeSetCookie = "$probeCookie; Max-Age=86400; Expires=Wed, 31 Dec 2099 23:59:59 GMT; Path=/"
        fun hasProbeCookie(): Boolean? = runCatching {
            CookieManager.getInstance().getCookie(url)?.contains(probeCookie) == true
        }.getOrNull()
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val webStorage = ProbeWebStorageWindow(probeWebView, handler)
        fun logCleanup(prefix: String, report: CookieCleanupReport, storageRemaining: Boolean) {
            val remaining = hasProbeCookie()
            xlog(
                "cookie_probe: $prefix requested=${report.requested} completed=${report.completed} " +
                    "flushed=${report.flushed} removedAny=${report.removedAny} " +
                    "webStorageCleared=${report.webStorageCleared} ok=${report.ok} remaining=$remaining " +
                    "storage_remaining=$storageRemaining",
            )
        }
        fun pollStorageCleared(remaining: Int, onDone: (Boolean) -> Unit) {
            webStorage.read(storageKey) { storageAfter ->
                when {
                    storageAfter is ProbeStorageRead.Missing -> onDone(false)
                    remaining <= 0 -> onDone(true)
                    else -> handler.postDelayed({ pollStorageCleared(remaining - 1, onDone) }, 200)
                }
            }
        }
        fun logCleanupAfterStorage(prefix: String, report: CookieCleanupReport) {
            // WebStorage.deleteAllData is asynchronous inside Chromium; poll briefly for the JS-visible removal.
            // Fail closed: after the bounded wait an unreadable or still-present probe counts as remaining storage.
            pollStorageCleared(15) { storageRemaining -> logCleanup(prefix, report, storageRemaining) }
        }
        fun afterStartupCleanup(action: () -> Unit) {
            var attempts = 0
            fun poll() {
                if (startupCookieCleanupDone || attempts++ >= 50) action() else handler.postDelayed({ poll() }, 100)
            }
            poll()
        }
        when (mode) {
            "seed" -> {
                // Let the normal startup sweep finish first, then seed a persistent cookie + localStorage and arm the
                // two debug-only startup-sweep skips needed to observe survival and deletion on restarts.
                afterStartupCleanup {
                    val seededWrite = runCatching {
                        val cm = CookieManager.getInstance()
                        cm.setCookie(url, probeSetCookie)
                        cm.flush()
                        true
                    }.getOrDefault(false)
                    webStorage.prepare {
                        webStorage.write(storageKey, storageValue) { storageWritten ->
                            handler.postDelayed({
                                val present = hasProbeCookie()
                                val seeded = seededWrite && present == true
                                webStorage.read(storageKey) { storageRead ->
                                    val storageSeeded = storageWritten &&
                                        storageRead is ProbeStorageRead.Value &&
                                        storageRead.value == storageValue
                                    val skipRestarts = if (seeded && storageSeeded && runCatching {
                                            prefs.putDurable(PREF_DEBUG_COOKIE_PROBE_SKIP_SWEEPS, "2")
                                        }.getOrDefault(false)
                                    ) 2 else 0
                                    xlog(
                                        "cookie_probe: seed seeded=$seeded present=$present " +
                                            "storage_seeded=$storageSeeded skip_restarts=$skipRestarts",
                                    )
                                }
                            }, 1_200)
                        }
                    }
                }
            }
            "survive" -> {
                handler.postDelayed({
                    webStorage.prepare {
                        val cookiePresent = hasProbeCookie()
                        webStorage.read(storageKey) { storageNow ->
                            val storagePresent = probeStoragePresence(storageNow, expectedPresent = true, expectedValue = storageValue)
                            xlog("cookie_probe: survive present=$cookiePresent storage_present=$storagePresent")
                            cleanupWebViewCookies { report -> logCleanupAfterStorage("cleanup", report) }
                        }
                    }
                }, 300)
            }
            "verify" -> {
                handler.postDelayed({
                    webStorage.prepare {
                        val cookiePresent = hasProbeCookie()
                        webStorage.read(storageKey) { storageNow ->
                            val storagePresent = probeStoragePresence(storageNow, expectedPresent = false, expectedValue = storageValue)
                            xlog("cookie_probe: verify present=$cookiePresent storage_present=$storagePresent")
                            cleanupWebViewCookies { report -> logCleanupAfterStorage("verify_cleanup", report) }
                        }
                    }
                }, 300)
            }
            else -> xlog("cookie_probe: ignored mode")
        }
    }

    /**
     * Debug/qa builds only (`--es solver_probe <base64 json>`): solves real sig/n challenges with the same WebView
     * solver the Premium path uses and logs timing and whether the answer equals the desktop's. No values are logged.
     */
    fun debugSolverProbe(b64: String) {
        CoroutineScope(Dispatchers.Default + crashLogger("solverProbe")).launch {
            runCatching {
                val cfg = Json.parseToJsonElement(String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))).jsonObject
                fun str(k: String) = cfg.getValue(k).jsonPrimitive.content
                val url = str("player_url")
                val t0 = Platform.monoMs()
                val code = Platform.httpClient().get(url).bodyAsText()
                xlog("solver_probe: player js ${code.length / 1024} KB downloaded in ${Platform.monoMs() - t0} ms")
                for (round in 1..3) {
                    val t1 = Platform.monoMs()
                    val r = runCatching { jsSolver.solve(url, { code }, listOf(str("n")), listOf(str("sig"))) }
                    val ms = Platform.monoMs() - t1
                    val (nMap, sigMap) = r.getOrNull() ?: (emptyMap<String, String>() to emptyMap())
                    xlog("solver_probe: round $round ${ms} ms ok=${r.isSuccess} n_match=${nMap[str("n")] == str("expected_n")} " +
                        "sig_match=${sigMap[str("sig")] == str("expected_sig")} err=${r.exceptionOrNull()?.let { it::class.simpleName } ?: "-"}")
                }
            }.onFailure { xlog("solver_probe: bad input (${it::class.simpleName})") }
        }
    }

    /**
     * Debug/qa builds only (`--es playback_probe <videoId|local>`): proves the real Android playback path
     * (Player + StreamLoader + xcore JNI + output device) and logs each stage for the ADB smoke gate.
     * `local` serves the bundled WebM/Opus fixture through [Downloads.open] (no network, deterministic).
     */
    fun debugPlaybackProbe(mode: String) {
        CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("playbackProbe")).launch {
            try {
                when (mode) {
                    LOCAL_PLAYBACK_PROBE_ID -> debugLocalPlaybackProbe()
                    PROBE_MODE_SONG -> debugNetworkPlaybackProbe(PROBE_VIDEO_ID, "song", viaPlaySong = true)
                    PROBE_MODE_MULTI -> debugMultiPlaybackProbe()
                    PROBE_MODE_SOLVER -> debugSolverRuntimeProbe()
                    PROBE_MODE_BADCOOKIE -> {
                        // Simulates a migrated/expired YouTube session (legacy app data carried over OTA).
                        yt.setCookie(
                            "SID=bad; HSID=bad; SSID=bad; APISID=bad; " +
                                "SAPISID=bad; __Secure-3PAPISID=bad",
                        )
                        xlog("playback_probe: badcookie signed_in=${yt.signedIn.value}")
                        debugNetworkPlaybackProbe(PROBE_VIDEO_ID, "badcookie", viaPlaySong = true)
                    }
                    else -> debugNetworkPlaybackProbe(mode, "network", viaPlaySong = false)
                }
            } catch (t: Throwable) {
                xlog("playback_probe: exception ${t::class.simpleName} ${t.message?.take(120)}")
            }
        }
    }

    private suspend fun debugNetworkPlaybackProbe(
        videoId: String,
        modeLabel: String,
        viaPlaySong: Boolean,
    ) {
        val visitorBefore = prefs.get("yt.visitorData")
        xlog(
            "playback_probe: start mode=$modeLabel id=$videoId signed_in=${yt.signedIn.value} " +
                "pref_visitor=${visitorBefore?.length ?: -1} visitor_prefix=${visitorBefore?.take(16)}",
        )
        val t0 = Platform.monoMs()
        val resolved = runCatching { yt.stream(videoId, Quality.AUTO, AudioTier.NORMAL) }
        val s = resolved.getOrNull()
        if (s != null) {
            xlog(
                "playback_probe: resolve_ok ms=${Platform.monoMs() - t0} itag=${s.itag} client=${s.client} " +
                    "len=${s.contentLength} kbps=${s.kbps} container=${s.container}",
            )
        } else {
            val e = resolved.exceptionOrNull()
            xlog(
                "playback_probe: resolve_fail ms=${Platform.monoMs() - t0} type=${e?.let { it::class.simpleName }} " +
                    "msg=${e?.message?.take(160)}",
            )
            xlog("playback_probe: diag ${yt.playbackDiagnostics().replace('\n', '|')}")
        }
        val song = Song(videoId = videoId, title = "Playback probe", durationMs = 30_000)
        val started = Platform.monoMs()
        if (viaPlaySong) {
            player.playSong(song, SelectionMeta(source = ChoiceSource.SEARCH))
        } else {
            player.playQueue(listOf(song), 0, SelectionMeta(source = ChoiceSource.SEARCH))
        }
        delay(12_000)
        val ui = player.ui.value
        val pr = player.progress.value
        xlog(
            "playback_probe: state after=${Platform.monoMs() - started}ms load=${ui.load::class.simpleName} " +
                "playing=${ui.playing} want=${ui.wantPlay} err=${ui.audioDeviceError} " +
                "pos=${pr.positionMs} dur=${pr.durationMs} loaded=${pr.loaded}",
        )
        delay(3_000)
        val ui2 = player.ui.value
        val pr2 = player.progress.value
        xlog(
            "playback_probe: state2 load=${ui2.load::class.simpleName} playing=${ui2.playing} " +
                "err=${ui2.audioDeviceError} pos=${pr2.positionMs}",
        )
        xlog("playback_probe: stats ${player.debugPlaybackStats()}")
        val visitorAfter = prefs.get("yt.visitorData")
        xlog(
            "playback_probe: visitor after=${visitorAfter?.length ?: -1} " +
                "prefix=${visitorAfter?.take(16)} changed=${visitorAfter != visitorBefore}",
        )
        xlog("playback_probe: diag ${yt.playbackDiagnostics().replace('\n', '|')}")
        xlog("playback_probe: done mode=$modeLabel")
    }

    private suspend fun debugMultiPlaybackProbe() {
        val ids = listOf(
            "kJQP7kiw5Fk", "wof_00G2M7Q", "dQw4w9WgXcQ", "9bZkp7q19f0",
            "JGwWNGJdvx8", "OPf0YbXqDm0", "fJ9rUzIMcZQ", "hT_nvWreIhg",
        )
        xlog(
            "playback_probe: multi start count=${ids.size} signed_in=${yt.signedIn.value} " +
                "pref_visitor=${prefs.get("yt.visitorData")?.length ?: -1}",
        )
        for ((i, id) in ids.withIndex()) {
            val t0 = Platform.monoMs()
            val r = runCatching { yt.stream(id, Quality.AUTO, AudioTier.HIGH) }
            val s = r.getOrNull()
            if (s != null) {
                val nParam = s.url.contains("?n=") || s.url.contains("&n=")
                xlog(
                    "playback_probe: multi[$i] id=$id ok ms=${Platform.monoMs() - t0} itag=${s.itag} " +
                        "client=${s.client} n_param=$nParam len=${s.contentLength}",
                )
            } else {
                val e = r.exceptionOrNull()
                xlog(
                    "playback_probe: multi[$i] id=$id fail ms=${Platform.monoMs() - t0} " +
                        "type=${e?.let { it::class.simpleName }} msg=${e?.message?.take(120)}",
                )
            }
        }
        xlog("playback_probe: diag ${yt.playbackDiagnostics().replace('\n', '|')}")
        xlog("playback_probe: done mode=multi")
    }

    private suspend fun debugSolverRuntimeProbe() {
        xlog("playback_probe: solver start")
        try {
            val http = Platform.httpClient()
            val iframe = http.get("https://www.youtube.com/iframe_api").bodyAsText()
            val pid = Regex("""www\.youtube\.com\\?/s\\?/player\\?/([A-Za-z0-9_-]+)\\?/""")
                .find(iframe)?.groupValues?.getOrNull(1)
            xlog("playback_probe: solver iframe_len=${iframe.length} pid_present=${pid != null}")
            if (pid == null) {
                xlog("playback_probe: done mode=solver")
                return
            }
            val url = "https://www.youtube.com/s/player/$pid/tv-player-ias.vflset/tv-player-ias.js"
            val t0 = Platform.monoMs()
            val code = http.get(url).bodyAsText()
            xlog("playback_probe: solver player_js len=${code.length} ms=${Platform.monoMs() - t0}")
            val t1 = Platform.monoMs()
            val r = runCatching {
                jsSolver.solve(url, { code }, listOf("test_challenge"), emptyList())
            }
            val e = r.exceptionOrNull()
            xlog(
                "playback_probe: solver result ms=${Platform.monoMs() - t1} ok=${r.isSuccess} " +
                    "type=${e?.let { it::class.simpleName }} msg=${e?.message?.take(160)}",
            )
        } catch (t: Throwable) {
            xlog("playback_probe: solver exception ${t::class.simpleName} ${t.message?.take(120)}")
        }
        xlog("playback_probe: done mode=solver")
    }

    private suspend fun debugLocalPlaybackProbe() {
        val bytes = assets.open("playback_fixture.webm").use { it.readBytes() }
        xlog("playback_probe: start mode=local bytes=${bytes.size}")
        val base = downloads
        val fixture = object : Downloads by base {
            override val state: kotlinx.coroutines.flow.StateFlow<DownloadState> get() = base.state
            override fun open(id: String): OfflineFile? {
                if (id != LOCAL_PLAYBACK_PROBE_ID) return base.open(id)
                return object : OfflineFile {
                    override val length: Long = bytes.size.toLong()
                    override fun read(offset: Long, buffer: ByteArray, count: Int) {
                        System.arraycopy(bytes, offset.toInt(), buffer, 0, count)
                    }
                    override fun close() {}
                }
            }
        }
        player.downloads = fixture
        val song = Song(videoId = LOCAL_PLAYBACK_PROBE_ID, title = "Local playback probe", durationMs = 10_000)
        val started = Platform.monoMs()
        try {
            player.playQueue(
                listOf(song), 0, SelectionMeta(source = ChoiceSource.LIBRARY), context = "downloads",
            )
            delay(4_000)
            val ui = player.ui.value
            val pr = player.progress.value
            xlog(
                "playback_probe: state after=${Platform.monoMs() - started}ms load=${ui.load::class.simpleName} " +
                    "playing=${ui.playing} want=${ui.wantPlay} err=${ui.audioDeviceError} " +
                    "pos=${pr.positionMs} dur=${pr.durationMs} loaded=${pr.loaded}",
            )
            delay(1_500)
            val ui2 = player.ui.value
            val pr2 = player.progress.value
            xlog(
                "playback_probe: state2 load=${ui2.load::class.simpleName} playing=${ui2.playing} " +
                    "err=${ui2.audioDeviceError} pos=${pr2.positionMs}",
            )
        } finally {
            player.downloads = base
        }
        xlog("playback_probe: done mode=local")
    }

    /** Cookie header currently valid for QR sender purposes, or null when signed out or logout is pending. */
    fun currentYouTubeCookie(): String? = currentYouTubeCookieSnapshot()?.cookie

    /** Atomic generation-bound cookie snapshot; null when signed out, recovery-pending or unreadable. */
    internal fun currentYouTubeCookieSnapshot(): YtCookieSnapshot? = ytSessionGate.cookieSnapshot()

    /** Reads the QR cookie only if [expectedEpoch] still owns the published YouTube session. */
    internal fun youtubeCookieForEpoch(expectedEpoch: Long): String? = ytSessionGate.cookieForEpoch(expectedEpoch)

    /** Saves or clears YouTube Music session cookies and updates InnerTube auth in RAM. */
    fun saveYouTubeCookie(cookie: String?): Boolean {
        if (cookie.isNullOrBlank()) {
            val cleared = ytSessionGate.clearExplicit()
            ytExpiryNotifier.onSessionStateChangedExplicitly()
            // WebView cleanup is asynchronous and tracked independently from Keystore/marker deletion.
            cleanupWebViewCookies()
            return cleared
        }
        return when (val result = ytSessionGate.save(cookie)) {
            is YtSessionSaveResult.Saved -> {
                ytExpiryNotifier.onSessionStateChangedExplicitly()
                true
            }
            YtSessionSaveResult.Invalid -> false
            is YtSessionSaveResult.Failed -> {
                if (result.recoveryRequired) {
                    xlog("yt: login finalization failed; recovery required")
                } else {
                    xlog("yt: could not persist cookies")
                }
                false
            }
        }
    }

    /**
     * Saves a QR-received YouTube session only while [expectedEpoch] still owns the local YouTube session.
     * Returns null when another login/logout replaced the session while the transfer was in flight.
     */
    internal fun saveYouTubeCookieAtEpoch(cookie: String, expectedEpoch: Long): Boolean? {
        return when (val result = ytSessionGate.saveAtEpoch(cookie, expectedEpoch)) {
            null -> null
            is YtSessionSaveResult.Saved -> {
                ytExpiryNotifier.onSessionStateChangedExplicitly()
                true
            }
            YtSessionSaveResult.Invalid -> false
            is YtSessionSaveResult.Failed -> {
                if (result.recoveryRequired) {
                    xlog("yt: login finalization failed; recovery required")
                } else {
                    xlog("yt: could not persist cookies")
                }
                false
            }
        }
    }

    /** On-device neural vocal remover (M4 fallback when no PC GPU host is connected). */
    val localFocus: LocalFocusEngine by lazy { LocalFocusEngine(this, Platform.httpClient(), prefs) }

    /** Honest capability registry shared with the Compose UI (replaces the legacy null-capabilities mode). */
    val capabilities = CapabilityRegistry()
    val audioEngine: AudioEngine by lazy { createAudioEngine() }
    private val capabilityScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("capabilities"))

    // Serializes all Home-session generation/retrain/erase mutations (sensor burst + SQLite) on one worker lane.
    val personalizationDispatcher = Dispatchers.Default.limitedParallelism(1)

    // Local-only personalization store, model registry, context probe, choice tracker & Home session coordinator.
    val personalizationStore: SqlitePersonalizationStore by lazy { SqlitePersonalizationStore(this) }
    private val homePersonalizationStore: OwnershipGuardedPersonalizationStore by lazy {
        OwnershipGuardedPersonalizationStore(personalizationStore)
    }
    private val prefsSync by lazy {
        PrefsSyncCoordinator(
            store = personalizationStore,
            prefs = prefs,
            nowMs = { Platform.nowMs() },
            onMetricsChanged = { homeSession.refreshMetrics() },
            log = { xlog(it) },
        )
    }
    val modelRegistry: FileModelRegistry by lazy { FileModelRegistry(filesDir) }
    val contextProbe: AndroidContextProbe by lazy { AndroidContextProbe(this) }
    val choiceTracker: ChoiceTracker by lazy {
        ChoiceTracker(
            store = personalizationStore,
            snapshotProvider = { contextProbe.cachedOrSystemOnly() },
            nowUtcMs = { Platform.nowMs() },
        )
    }
    private val candidateJson = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val candidateListSer = kotlinx.serialization.builtins.ListSerializer(RecommendationCandidate.serializer())
    private val candidateLock = Any()

    fun cachedCandidates(): List<RecommendationCandidate> = synchronized(candidateLock) {
        val raw = prefs.get(PREF_CANDIDATES) ?: return emptyList()
        runCatching { candidateJson.decodeFromString(candidateListSer, raw) }.getOrDefault(emptyList())
    }

    fun recordCandidates(items: List<RecommendationCandidate>) {
        if (items.isEmpty()) return
        synchronized(candidateLock) {
            val merged = CandidateGenerator.merge(cachedCandidates(), items, maxCandidates = 40)
            runCatching { prefs.put(PREF_CANDIDATES, candidateJson.encodeToString(candidateListSer, merged)) }
        }
    }

    val homeSession: HomeSessionCoordinator by lazy {
        HomeSessionCoordinator(
            store = homePersonalizationStore,
            registry = modelRegistry,
            snapshotProvider = { contextProbe.captureBurst(forceFresh = true) },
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
            deviceIdProvider = { connect.ui.value.deviceId ?: "local-mobile" },
        )
    }

    /** Safe incremental PCM AudioMood analyzer (yields to Focus/Focus-host; zero bundled weights). */
    val audioMood: AndroidAudioMoodAnalyzer by lazy {
        AndroidAudioMoodAnalyzer(
            context = this,
            prefs = prefs,
            store = personalizationStore,
            player = player,
            isFocusBusy = { player.ui.value.vocalOff || focusHost.ui.value.enabled },
        )
    }

    /** The phone's real STREAM_MUSIC volume; shared over Connect as 0..1. */
    val volumeBridge: AndroidVolumeBridge by lazy { AndroidVolumeBridge(this) }

    /** Vocal removal offloaded to the desktop host (M3), falling back to on-device NPU/CPU (M4). */
    val offload: OffloadClient by lazy { OffloadClient({ connect }, localFocus) }
    val downloads: DeviceDownloads by lazy {
        DeviceDownloads(this, yt, Platform.httpClient(), { player.quality }) { player.showToast(it) }
    }
    val player: Player by lazy {
        Player(yt, Platform.httpClient(), audioEngine).also { p ->
            p.downloads = downloads
            p.attachOffload(offload)
            p.attachChoiceTracker(choiceTracker)
            // Focus survives a restart, process death and an in-app update (it never switches itself off).
            p.onVocalModeChanged = { on -> prefs.put(PREF_FOCUS, if (on) "1" else null) }
            p.onQualityChanged = { q -> prefs.put("audio.quality", q.name) }
            // The queue saved right before an in-app update wins over the account's place on the server.
            p.serverResumeAllowed = { !Resume.hasUpdateSave(prefs) }
            p.attachVolumeBridge(volumeBridge)
            volumeBridge.observe { p.onLocalVolumeChanged(it) }
            if (prefs.get(PREF_FOCUS) == "1") p.restoreVocalMode(true)
        }
    }
    /** This phone as the account's Focus host (spec B4): one core shared with the local NPU path. */
    val focusHost: FocusHostController by lazy {
        FocusHostController(
            context = this,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("focusHost")),
            connectProvider = { connect },
            playerProvider = { player },
            prefs = prefs,
            localFocus = localFocus,
        )
    }

    val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }

    /** In-app updates (U1): the check loop, the install and the playback point across a replaced APK. */
    val updates: Updater by lazy { Updater(this) }

    /** This phone hands its own YouTube Music session to another device by QR. */
    val ytSyncHost: YtSyncHost by lazy { YtSyncHost(this) }

    /** Process-scoped, memory-only latch: the cold-start Google picker is offered at most once per process. */
    private val coldEntrySignInClaimed = java.util.concurrent.atomic.AtomicBoolean(false)
    fun claimColdEntrySignIn(): Boolean = coldEntrySignInClaimed.compareAndSet(false, true)

    private val activityForeground = MutableStateFlow(false)
    private val linkModalBusy = MutableStateFlow(false)
    private val validatedNetwork = MutableStateFlow(false)
    val activityForegroundFlow: StateFlow<Boolean> = activityForeground
    val networkValidatedFlow: StateFlow<Boolean> = validatedNetwork
    @Volatile private var foregroundNow = false

    fun setActivityForeground(active: Boolean) {
        foregroundNow = active
        activityForeground.value = active
    }

    fun isActivityForeground(): Boolean = foregroundNow

    fun setLinkModalBusy(busy: Boolean) {
        linkModalBusy.value = busy
    }

    /** Recomputes validated internet reachability and publishes it for the cold-start coordinator. */
    fun refreshValidatedNetwork() {
        validatedNetwork.value = hasValidatedNetwork()
    }

    /** Android B offers YouTube only while the UI is foreground-resumed and no competing modal is open. */
    private fun startLinkEligibilityPublishing() {
        analyticsUploadScope.launch {
            connectClientsFlow.collectLatest { client ->
                if (client == null) return@collectLatest
                combine(
                    activityForeground,
                    linkModalBusy,
                    client.ui,
                    client.syncSession,
                    yt.signedIn,
                ) { fg, busy, ui, ticket, ytSigned ->
                    fg && !busy && ytSigned && !ytRecoveryRequired && ui.linked && ui.ready &&
                        !ui.deviceId.isNullOrBlank() && ticket != null
                }.distinctUntilChanged().collect { eligible ->
                    client.setLinkOfferEligible(eligible)
                }
            }
        }
    }

    /** The queue auto-save loop (item 43); its own root scope so the handler logs instead of killing the app. */
    private val autoSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("app"))
    private val analyticsUploadScope = CoroutineScope(SupervisorJob() + Dispatchers.IO + crashLogger("analytics-upload"))

    /** What the last auto-save wrote, so the 30 s tick only writes on a change (or a forced refresh). */
    private var autoSaveIds: List<String>? = null
    private var autoSaveIndex = -1
    private var autoSaveAt = 0L

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The system language (or the per-app one in the system settings) changed.
        win.milmanart.xmusic.AppLanguage.refresh()
    }

    override fun onCreate() {
        super.onCreate()
        // First: every later string (notification, InnerTube hl) reads the app language.
        win.milmanart.xmusic.AppLanguage.init(this)
        // Sweep leftover WebView cookies/WebStorage from a killed or interrupted login before normal startup.
        // Dev-only cookie probe arms two one-shot skips so it can observe a persistent cookie across restarts.
        val skipStartupSweep = BuildConfig.DEV_EXTRAS && runCatching {
            val remaining = prefs.get(PREF_DEBUG_COOKIE_PROBE_SKIP_SWEEPS)?.toIntOrNull() ?: 0
            if (remaining > 0) {
                if (remaining == 1) prefs.putDurable(PREF_DEBUG_COOKIE_PROBE_SKIP_SWEEPS, null)
                else prefs.putDurable(PREF_DEBUG_COOKIE_PROBE_SKIP_SWEEPS, (remaining - 1).toString())
                true
            } else {
                false
            }
        }.getOrDefault(false)
        if (skipStartupSweep) {
            startupCookieCleanupDone = true
        } else {
            cleanupWebViewCookies { startupCookieCleanupDone = true }
        }
        val telemetryWriter = TelemetryQueueWriter(personalizationStore, telemetryExecutor) {
            captureTelemetryOrigin()
        }
        Telemetry.install(
            Telemetry.Config(
                // Detailed diagnostics are opt-in developer mode only; release keeps basic action logs for all.
                detailed = { prefs.get("ui.developer_mode") == "1" },
                now = { Platform.nowMs() },
                sessionId = { choiceTracker.currentSessionId() },
                writer = { event -> telemetryWriter.enqueue(event) },
            ),
        )
        AndroidDiagnostics.install(this)
        // Debug builds are not release-signed: the updater logs one line and stays idle.
        updates.start()
        watchNetwork()
        refreshValidatedNetwork()
        // NPU caches of an older firmware / QAIRT / skel set would otherwise stay forever (~100 MB each).
        Thread({ LocalFocusEngine.pruneStaleFiles(this) }, "xmusic-prune").apply { isDaemon = true }.start()
        startAutoSave()
        startAnalyticsUpload()
        startPrefsSyncLoop()
        audioMood.start()
        startCapabilityPublishing()
        startLinkEligibilityPublishing()
        Telemetry.log(
            "app_start",
            source = "LIFECYCLE",
            payload = buildJsonObject {
                put("appVersion", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull())
                put("detailed", Telemetry.isDetailed())
                put("historyEnabled", personalizationStore.historyEnabled())
                put("dataGeneration", personalizationStore.dataGeneration())
            },
        )
    }

    private fun capabilityEnvironment(): CapabilityEnvironment = CapabilityEnvironment(
        audioEngineVersion = runCatching { audioEngine.version }.getOrNull(),
        downloadsIdentityMatches = player.downloads === downloads,
        releaseSigned = updates.releaseSigned,
        subtitleTranslationAvailable = SubtitleTranslator.languages.isNotEmpty(),
    )

    /**
     * One collector combines every observable runtime input through the pure mapping in
     * [AndroidCapabilityInputs] and publishes one atomic snapshot per distinct input.
     */
    private fun startCapabilityPublishing() {
        val local = combine(
            localFocus.state,
            localFocus.npuAvailableFlow,
            localFocus.moduleChoice,
            localFocus.runtime,
        ) { state, npu, module, runtime ->
            LocalFocusSignals(state, npu, module, runtime)
        }
        capabilityScope.launch {
            // Rebind to every replacement Connect client (A -> B -> A). Never capture the initial client at startup:
            // the debug URL override in MainActivity is applied before the first binding is created.
            connectClientsFlow.collectLatest { client ->
                val host = if (client != null) {
                    combine(focusHost.ui, focusHost.readiness, client.ui) { ui, readiness, connectUi ->
                        HostConnectSignals(ui, readiness, connectUi)
                    }
                } else {
                    combine(focusHost.ui, focusHost.readiness) { ui, readiness ->
                        HostConnectSignals(ui, readiness, ConnectUi())
                    }
                }
                combine(
                    local,
                    host,
                    player.ui.map { it.audioDeviceError }.distinctUntilChanged(),
                    historyEnabledFlow,
                    snapshotFlow { Lang.current },
                ) { localSignals, hostSignals, audioError, historyEnabled, language ->
                    CapabilityPublishInputs(localSignals, hostSignals, audioError, historyEnabled, language)
                }.distinctUntilChanged().collect { input ->
                    capabilities.setAll(capabilityStates(input, capabilityEnvironment()))
                }
            }
        }
    }

    /** Waits until every event queued before this call is written to SQLite; false when not drained in time. */
    fun flushTelemetry(timeoutMs: Long = 1500L): Boolean = flushExecutor(telemetryExecutor, timeoutMs)

    /**
     * Automatic diagnostics upload: every minute while Connect is ready, send local analytics events created after
     * the persisted cursor to the broker (`analytics`), in batches the server accepts (≤60 events, ≤150 KB).
     * Nothing is logged through [Telemetry] here, otherwise each upload would create another event to upload.
     */
    private fun startAnalyticsUpload() {
        analyticsUploadScope.launch {
            delay(25_000L)
            while (true) {
                runCatching { uploadAnalyticsOnce() }
                    .onFailure { xlog("analytics upload failed (${it::class.simpleName})") }
                delay(60_000L)
            }
        }
    }

    private suspend fun uploadAnalyticsOnce() {
        val session = currentPrefsSession() ?: return
        prefsSync.uploadAnalyticsOnce(session) { timeoutMs -> flushTelemetry(timeoutMs) }
    }

    private val historyEraseCoordinator by lazy {
        HistoryEraseCoordinator(
            flushTelemetry = { timeoutMs -> flushTelemetry(timeoutMs) },
            eraseLocal = { owner, guard ->
                if (!guard()) {
                    EraseOutcome.Preserved(personalizationStore.dataGeneration())
                } else {
                    val scope = OwnershipGuardedPersonalizationStore.EraseScope(
                        guard = guard,
                        ownerAccountId = owner.ownerAccountId,
                        ownerBrokerOwnerId = owner.ownerBrokerOwnerId,
                        ownerLinked = owner.ownerLinked,
                    )
                    try {
                        homePersonalizationStore.withOwnershipGuard(scope) {
                            homeSession.eraseHistoryAndModels()
                        }
                        scope.outcome ?: EraseOutcome.LocalOnly(personalizationStore.dataGeneration())
                    } catch (_: EraseOwnershipLostException) {
                        scope.outcome ?: EraseOutcome.Preserved(personalizationStore.dataGeneration())
                    }
                }
            },
            clearServerAnalytics = { session, epoch ->
                analyticsUploadScope.launch {
                    runCatching { prefsSync.clearServerAnalytics(session, epoch) }
                        .onFailure { xlog("analytics clear failed (${it::class.simpleName})") }
                }
            },
        )
    }

    /**
     * Captures the authenticated owner/session synchronously at UI acceptance. The returned request can be queued on
     * the serialized personalization dispatcher and is rejected if ownership changes before it executes.
     */
    internal fun acceptHistoryErase(): HistoryEraseRequest {
        connect // idempotent: ensure the current binding/client exists before snapshotting
        return synchronized(connectBindingLock) {
            val binding = connectBinding
            val client = binding?.client
            val session = if (binding != null) {
                currentPrefsSessionForBinding(binding) as? ConnectPrefsSession
            } else {
                null
            }
            val ui = client?.ui?.value
            val linked = ui?.linked == true
            val identity = capturedHistoryEraseIdentity(
                linked = linked,
                uiAccountId = ui?.accountId,
                endpointId = binding?.endpointId,
                endpointUrl = binding?.endpointUrl,
                liveAccountId = session?.accountId,
                liveBrokerOwnerId = session?.brokerOwnerId,
            )
            HistoryEraseRequest(
                AppHistoryEraseOwner(
                    binding = binding,
                    client = client,
                    prefsSession = session,
                    identity = identity,
                    observedAccountId = ui?.accountId,
                    observedDeviceId = ui?.deviceId,
                    observedLinked = linked,
                ),
            )
        }
    }

    internal fun runHistoryErase(request: HistoryEraseRequest): Boolean =
        historyEraseCoordinator.execute(request)

    /**
     * Captures the originating Connect account/broker synchronously at acceptance. Offline linked accounts retain
     * their stable account/endpoint identity from Connect UI/binding; genuinely signed-out/unlinked activity is
     * represented as [TelemetryOrigin.Unlinked] and only accepted by unowned durable history.
     */
    internal fun captureTelemetryOrigin(): TelemetryOrigin = synchronized(connectBindingLock) {
        val binding = connectBinding
            ?: return@synchronized TelemetryOrigin.Unlinked
        val client = binding.client
        val brokerOwnerId = encodeBrokerOwnerId(binding.endpointId, binding.endpointUrl)
        val ticket = client.syncSession.value
        if (ticket != null &&
            ticket.accountId.isNotBlank() &&
            client.ui.value.ready &&
            client.isCurrent(ticket)
        ) {
            return@synchronized TelemetryOrigin.Linked(ticket.accountId, brokerOwnerId)
        }
        val ui = client.ui.value
        val accountId = ui.accountId?.trim()
        if (ui.linked && !accountId.isNullOrEmpty()) {
            return@synchronized TelemetryOrigin.Linked(accountId, brokerOwnerId)
        }
        TelemetryOrigin.Unlinked
    }

    /** Acceptance snapshot for queued personalization writes (mood impressions) taken on the accepting thread. */
    internal fun capturePersonalizationAcceptance(): TelemetryAcceptance =
        personalizationStore.captureTelemetryAcceptance(captureTelemetryOrigin())

    private inner class AppHistoryEraseOwner(
        private val binding: ConnectBinding?,
        private val client: ConnectClient?,
        private val prefsSession: ConnectPrefsSession?,
        private val identity: CapturedEraseIdentity,
        private val observedAccountId: String?,
        private val observedDeviceId: String?,
        private val observedLinked: Boolean,
    ) : HistoryEraseOwner {
        override val session: PrefsSyncSession? get() = prefsSession
        override val ownerAccountId: String? get() = identity.accountId
        override val ownerBrokerOwnerId: String? get() = identity.brokerOwnerId
        override val ownerLinked: Boolean get() = identity.linked

        override fun isCurrent(): Boolean {
            val currentBinding = connectBinding
            if (binding != null) {
                if (currentBinding !== binding || client == null || binding.client !== client) return false
            } else if (currentBinding != null) {
                return false
            }
            if (prefsSession != null) return prefsSession.isCurrent()
            val c = client ?: binding?.client
            if (c != null) {
                val ui = c.ui.value
                if (ui.accountId != observedAccountId || ui.deviceId != observedDeviceId) return false
                if ((ui.linked == true) != observedLinked) return false
            }
            val current = currentBinding?.let { currentPrefsSessionForBinding(it) }
            return current == null
        }

        override fun <T> withOwnership(block: () -> T): T {
            val s = prefsSession
            return if (s != null) {
                s.withOwnership(block)
            } else {
                synchronized(connectBindingLock) { block() }
            }
        }
    }

    private fun startPrefsSyncLoop() {
        analyticsUploadScope.launch {
            delay(15_000L)
            while (true) {
                runCatching { syncPrefsOnce() }
                    .onFailure { xlog("prefs sync failed (${it::class.simpleName})") }
                delay(120_000L)
            }
        }
    }

    private fun decodeRemotePrefs(msg: JsonObject): win.milmanart.xmusic.personalization.AccountPreferenceState? =
        runCatching {
            candidateJson.decodeFromJsonElement(
                win.milmanart.xmusic.personalization.AccountPreferenceState.serializer(),
                msg,
            )
        }.getOrNull()

    private fun applyRemotePrefsForSession(
        client: ConnectClient,
        ticket: ConnectClient.SyncSession,
        msg: JsonObject,
    ) {
        val binding = connectBinding ?: return
        if (binding.client !== client) return
        if (client.syncSession.value !== ticket || !client.isCurrent(ticket)) return
        val session = ConnectPrefsSession(binding, client, ticket)
        if (!session.isCurrent()) return
        val state = decodeRemotePrefs(msg) ?: return
        val wiped = personalizationStore.applyRemotePreferenceStateForSession(
            state = state,
            accountId = ticket.accountId,
            brokerOwnerId = session.brokerOwnerId,
            guard = {
                connectBinding === binding && binding.client === client &&
                    client.syncSession.value === ticket && client.isCurrent(ticket)
            },
            withOwnership = { block -> session.withOwnership(block) },
        )
        if (wiped) {
            homeSession.refreshMetrics()
        }
    }

    fun pushPrefsNow() {
        val session = currentPrefsSession() ?: return
        analyticsUploadScope.launch {
            runCatching { prefsSync.pushPrefsNow(session) }
                .onFailure { xlog("prefs push failed (${it::class.simpleName})") }
        }
    }

    private suspend fun syncPrefsOnce() {
        val session = currentPrefsSession() ?: return
        prefsSync.syncPrefsOnce(session)
    }

    /** Item 43: the queue survives a kill/swipe; only the device that owns playback writes it. */
    private fun startAutoSave() {
        autoSaveScope.launch {
            // Linked but the broker never answered (offline, broker down): the phone's own last queue comes back.
            delay(RESUME_FALLBACK_MS)
            if (connect.ui.value.linked && !connect.ui.value.ready && player.ui.value.current == null) {
                Resume.restore(this@XMusicApp, afterUpdate = false, fallback = true)
            }
        }
        autoSaveScope.launch {
            while (true) {
                delay(AUTO_SAVE_TICK_MS)
                runCatching { saveAutoResume() }
                    .onFailure { xlog("app: auto-save failed (${it::class.simpleName})") }
            }
        }
    }

    private fun saveAutoResume() {
        val u = player.ui.value
        if (u.remoteDevice != null) return
        val point = player.resumePoint() ?: return
        val ids = point.queue.map { it.videoId }
        val now = Platform.nowMs()
        if (ids == autoSaveIds && point.index == autoSaveIndex && now - autoSaveAt < AUTO_SAVE_FORCE_MS) {
            // Same queue and track: only the position moves, a two-key write instead of the whole queue.
            Resume.saveAutoPosition(prefs, point.positionMs)
            return
        }
        Resume.saveAuto(prefs, point)
        autoSaveIds = ids
        autoSaveIndex = point.index
        autoSaveAt = now
    }

    private fun watchNetwork() {
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            var initialized = false
            var lastHandle: Long? = null
            var lastTransport = 0

            fun notifyIfChanged(handle: Long?, transport: Int) {
                if (!initialized) {
                    initialized = true
                    lastHandle = handle
                    lastTransport = transport
                    return
                }
                if (handle != lastHandle || (transport != 0 && transport != lastTransport)) {
                    lastHandle = handle
                    if (transport != 0) lastTransport = transport
                    connect.onNetworkChanged()
                    player.onNetworkChanged()
                    offload.onNetworkChanged()
                }
            }

            fun transportBits(caps: NetworkCapabilities): Int {
                var bits = 0
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) bits = bits or 1
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) bits = bits or 2
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) bits = bits or 4
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) bits = bits or 8
                return bits
            }

            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    val tr = if (caps != null) transportBits(caps) else lastTransport
                    notifyIfChanged(network.networkHandle, tr)
                    refreshValidatedNetwork()
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    notifyIfChanged(network.networkHandle, transportBits(networkCapabilities))
                    refreshValidatedNetwork()
                }

                override fun onLost(network: Network) {
                    if (network.networkHandle == lastHandle) {
                        lastHandle = null
                        lastTransport = 0
                        connect.onNetworkChanged()
                        player.onNetworkChanged()
                        offload.onNetworkChanged()
                    }
                    refreshValidatedNetwork()
                }
            })
        }
    }

    private fun validatedConnectUrl(): String? =
        AndroidConnectConfig.resolveUrl(prefs.get(PREF_URL), DEFAULT_URL).also { valid ->
            if (valid == null) xlog("connect: ignored invalid broker URL")
        }

    private data class ConnectBinding(
        val endpointUrl: String?,
        val endpointId: String?,
        val client: ConnectClient,
        val close: () -> Unit,
    )

    private val connectBindingLock = Any()
    @Volatile private var connectBinding: ConnectBinding? = null
    private val connectClientsFlow = MutableStateFlow<ConnectClient?>(null)

    private inner class ConnectPrefsSession(
        private val binding: ConnectBinding,
        private val client: ConnectClient,
        private val ticket: ConnectClient.SyncSession,
    ) : PrefsSyncSession {
        override val accountId: String = ticket.accountId
        override val deviceId: String = ticket.deviceId
        override val brokerOwnerId: String =
            encodeBrokerOwnerId(binding.endpointId, binding.endpointUrl)
        override val isReady: Boolean get() = client.ui.value.ready
        override fun isCurrent(): Boolean =
            connectBinding === binding &&
                client.syncSession.value === ticket &&
                client.isCurrent(ticket)

        override fun <T> withOwnership(block: () -> T): T =
            synchronized(connectBindingLock) {
                client.withSessionOwnership(ticket) { block() }
            }

        override suspend fun getPrefs(): JsonObject = client.getPrefs(ticket)
        override suspend fun putPrefs(bucket: JsonObject): JsonObject = client.putPrefs(ticket, bucket)
        override suspend fun clearPrefs(eraseEpoch: Long): JsonObject = client.clearPrefs(ticket, eraseEpoch)
        override suspend fun uploadAnalytics(events: List<JsonObject>): Int = client.uploadAnalytics(ticket, events)
        override suspend fun clearAnalytics() = client.clearAnalytics(ticket)
    }

    private fun currentPrefsSessionForBinding(binding: ConnectBinding): PrefsSyncSession? {
        val c = binding.client
        if (!c.ui.value.ready) return null
        val ticket = c.syncSession.value ?: return null
        if (ticket.accountId.isBlank() || ticket.deviceId.isBlank()) return null
        if (!c.isCurrent(ticket)) return null
        return ConnectPrefsSession(binding, c, ticket)
    }

    /** Captures the exact live client/ticket at operation acceptance; null when unlinked, unready or stale. */
    private fun currentPrefsSession(): PrefsSyncSession? {
        val c = connect
        val binding = connectBinding ?: return null
        if (binding.client !== c) return null
        return currentPrefsSessionForBinding(binding)
    }

    /**
     * The Connect link (docs/ARCHITECTURE.md §6): URL, credential store and pending sign-out marker are bound to one
     * immutable endpoint snapshot. Changing the configured endpoint closes the old client and creates a new one with
     * the new endpoint's storage/key, so credentials can never cross broker boundaries.
     */
    val connect: ConnectClient
        get() {
            val endpointUrl = validatedConnectUrl()
            val endpointId = endpointUrl?.let { AndroidConnectConfig.endpointId(it) }
            val current = connectBinding
            if (current != null && current.endpointUrl == endpointUrl && current.endpointId == endpointId) {
                return current.client
            }
            synchronized(connectBindingLock) {
                val existing = connectBinding
                if (existing != null && existing.endpointUrl == endpointUrl && existing.endpointId == endpointId) {
                    return existing.client
                }
                val http = connectHttpClient()
                val client = buildConnectClient(endpointUrl, endpointId, http)
                val binding = ConnectBinding(
                    endpointUrl = endpointUrl,
                    endpointId = endpointId,
                    client = client,
                    close = {
                        runCatching { client.close() }
                        runCatching { http.close() }
                    },
                )
                connectBinding = binding
                connectClientsFlow.value = client
                // Rebind every consumer to the replacement before the new client starts its greeting, so its
                // hello carries the Focus caps and both RTC + YouTube QR handlers target the live client.
                runCatching { player.attachConnect(client) }
                runCatching { focusHost.rebindConnect(client) }
                runCatching { ytSyncHost.rebindConnect(client) }
                if (existing != null) {
                    runCatching { player.detachConnect(existing.client) }
                    existing.close()
                }
                runCatching { client.start() }
                return client
            }
        }

    private fun buildConnectClient(
        endpointUrl: String?,
        endpointId: String?,
        http: io.ktor.client.HttpClient,
    ): ConnectClient {
        val pendingPrefix = CONNECT_SIGNOUT_PENDING_KEY_PREFIX
        val scopedMarkerKey = if (endpointId != null) "$pendingPrefix.$endpointId" else "$pendingPrefix.disabled"
        if (endpointId != null) {
            // Old builds kept one global marker. Recovery is all-or-nothing across legacy/scoped credentials; while
            // it fails, the selected endpoint also stays fail-closed instead of silently consuming another endpoint's
            // pending sign-out marker.
            if (prefs.get(pendingPrefix) == "1") {
                if (recoverLegacyConnectSignOut(this)) {
                    prefs.putDurable(pendingPrefix, null)
                } else {
                    prefs.putDurable(scopedMarkerKey, "1")
                }
            }
        }
        val markerPresent = connectSignOutPendingPresent(prefs, scopedMarkerKey)
        val legacyGlobalPending = connectSignOutPendingPresent(prefs, pendingPrefix)
        // Legacy unscoped credentials carry no trusted broker provenance by default; the scoped store migrates
        // only when the blob itself names this exact endpoint, otherwise it quarantines/invalidates it.
        val allowLegacyMigration = endpointId != null && !markerPresent && !legacyGlobalPending
        val ownsLegacyData = endpointId != null
        val secrets = if (endpointUrl != null && endpointId != null) {
            connectScopedSecretStore(
                this,
                endpointId,
                allowLegacyMigration = allowLegacyMigration,
                ownsLegacyData = ownsLegacyData,
            )
        } else {
            DisabledConnectSecretStore
        }
        val client = ConnectClient(
            http = http,
            secrets = secrets,
            prefs = prefs,
            device = { deviceInfo() },
            urlProvider = { endpointUrl.orEmpty() },
            userAgent = "xMusic/$version (android)",
            signOutPendingKey = scopedMarkerKey,
        )
        client.verifyConfigSignature = { body, sigHex ->
            val pub = win.milmanart.xmusic.app.update.FEED_PUBLIC_KEY_HEX
                .chunked(2).map { hex -> hex.toInt(16).toByte() }.toByteArray()
            val sig = runCatching {
                sigHex.trim().chunked(2).map { hex -> hex.toInt(16).toByte() }.toByteArray()
            }.getOrNull()
            sig != null && win.milmanart.xmusic.app.update.Ed25519.verify(pub, body, sig)
        }
        client.onConfigApplied = { params ->
            params.forEach { (k, v) -> prefs.put("config.$k", v) }
            xlog("connect: applied ${params.size} signed config overrides")
        }
        client.onSessionPrefsState = { ticket, msg -> applyRemotePrefsForSession(client, ticket, msg) }
        return client
    }

    private fun deviceInfo(): DeviceInfo {
        val name = prefs.get(PREF_NAME)?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return DeviceInfo(name = name, platform = "android", model = Build.MODEL, appVersion = version)
    }

    companion object {
        const val PREF_URL = "connect.url"
        const val PREF_FOCUS = "focus.on"
        const val PREF_CANDIDATES = "personalization.candidates"
        const val PREF_NAME = "connect.name"
        private const val PREF_DEBUG_COOKIE_PROBE_SKIP_SWEEPS = "debug.cookie_probe.skip_sweeps"
        const val DEFAULT_URL = "wss://xmusic.milmanart.win/v1/ws"
        private const val LOCAL_PLAYBACK_PROBE_ID = "local"
        private const val PROBE_MODE_SONG = "song"
        private const val PROBE_MODE_BADCOOKIE = "badcookie"
        private const val PROBE_MODE_MULTI = "multi"
        private const val PROBE_MODE_SOLVER = "solver"
        private const val PROBE_VIDEO_ID = "kJQP7kiw5Fk"
        private const val AUTO_SAVE_TICK_MS = 30_000L
        private const val RESUME_FALLBACK_MS = 15_000L
        // The write is repeated this often even without a change, so a kill loses very little of the position.
        private const val AUTO_SAVE_FORCE_MS = 60_000L
    }
}
