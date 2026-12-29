package win.milmanart.xmusic.desktop.discord

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import win.milmanart.xmusic.tr
import java.net.URI
import java.net.URLEncoder

data class DiscordTrackMetadata(
    val title: String? = null,
    val artists: List<String> = emptyList(),
    val artistIds: List<String> = emptyList(),
    val album: String? = null,
    val albumId: String? = null,
    val videoId: String? = null,
    val artworkUrl: String? = null,
)

/** A locally-playing sample; D6 must exclude remote playback, ads, output errors and failed loads. */
data class DiscordPlaybackSample(
    val track: DiscordTrackMetadata,
    val sampledAtUtcMs: Long,
    val positionMs: Long = 0L,
    val durationMs: Long? = null,
    val playing: Boolean = true,
    val focusActive: Boolean = false,
    val seekRevision: Long = 0L,
    val playbackKey: String? = null,
)

/** xMusic Listening activity payload builder (§4.2): bounded fields, validated links/art, frozen timestamps. */
object DiscordPresencePayloadBuilder {
    const val ACTIVITY_TYPE_LISTENING = 2
    const val STATUS_DISPLAY_STATE = 1
    const val STATUS_DISPLAY_DETAILS = 2
    const val MAX_FIELD_SCALARS = 128
    const val MAX_URL_CHARS = 256
    const val MAX_ARTWORK_URL_CHARS = 512

    const val BUNDLED_PLAYING_BADGE_URL = "https://cdn.discordapp.com/app-assets/1576693200893120772/1576695864683139305.png"
    const val BUNDLED_FOCUS_BADGE_URL = "https://xmusic.milmanart.win/focus.png"

    private const val BUNDLED_APP_ID = DiscordPolicy.BUNDLED_XMUSIC_APP_ID
    private const val THIN_SPACE = "\u2009"
    private val SAFE_ID = Regex("^[A-Za-z0-9_-]{2,128}$")
    private val APPROVED_ARTWORK_HOSTS = setOf(
        "i.ytimg.com",
        "img.youtube.com",
        "lh3.googleusercontent.com",
        "yt3.ggpht.com",
    )

    fun buildActivity(
        sample: DiscordPlaybackSample,
        clientId: String,
        focusBadgeRequested: Boolean = true,
    ): JsonObject {
        val track = sample.track
        val focusEnabled = sample.focusActive && focusBadgeRequested
        val artistLine = track.artists
            .asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(", ")
            .takeIf { it.isNotEmpty() }
        val focusLabel = tr("Фокус", "Focus")
        val stateRaw = when {
            artistLine != null && focusEnabled -> "$artistLine · $focusLabel"
            artistLine != null -> artistLine
            focusEnabled -> focusLabel
            else -> null
        }
        val state = formatField(stateRaw)
        val details = formatField(track.title)
        val watch = watchUrl(track.videoId)
        val artistUrl = artistUrl(track)
        val albumUrl = albumUrl(track, watch)
        val largeImage = sanitizeArtworkUrl(track.artworkUrl)
        val largeText = formatField(track.album?.takeIf { it.isNotBlank() } ?: track.title)
        val smallImage = if (focusEnabled) badgeImage("focus", clientId) else badgeImage("playing", clientId)
        val smallText = formatField(
            if (focusEnabled) tr("Режим фокуса · xMusic", "Focus mode · xMusic")
            else tr("Играет в xMusic", "Playing in xMusic"),
        )
        val timestamps: Pair<Long, Long>? = sample.durationMs?.takeIf { it > 0L }?.let { duration ->
            val position = sample.positionMs.coerceAtLeast(0L)
            val start = Math.floorDiv(sample.sampledAtUtcMs - position, 1000L)
            val end = start + duration / 1000L
            start to end
        }
        return buildJsonObject {
            put("type", JsonPrimitive(ACTIVITY_TYPE_LISTENING))
            put(
                "status_display_type",
                JsonPrimitive(if (state != null) STATUS_DISPLAY_STATE else STATUS_DISPLAY_DETAILS),
            )
            if (details != null) {
                put("details", JsonPrimitive(details))
                if (watch != null && watch.length <= MAX_URL_CHARS) {
                    put("details_url", JsonPrimitive(watch))
                }
            }
            if (state != null) {
                put("state", JsonPrimitive(state))
                if (artistUrl != null && artistUrl.length <= MAX_URL_CHARS) {
                    put("state_url", JsonPrimitive(artistUrl))
                }
            }
            if (timestamps != null) {
                put("timestamps", buildJsonObject {
                    put("start", JsonPrimitive(timestamps.first))
                    put("end", JsonPrimitive(timestamps.second))
                })
            }
            val assets = buildJsonObject {
                if (largeImage != null) put("large_image", JsonPrimitive(largeImage))
                if (largeText != null) put("large_text", JsonPrimitive(largeText))
                if (albumUrl != null && albumUrl.length <= MAX_URL_CHARS) {
                    put("large_url", JsonPrimitive(albumUrl))
                }
                if (smallImage != null) put("small_image", JsonPrimitive(smallImage))
                if (smallText != null) put("small_text", JsonPrimitive(smallText))
            }
            if (assets.isNotEmpty()) put("assets", assets)
            if (watch != null && watch.length <= MAX_URL_CHARS) {
                put("buttons", JsonArray(listOf(buildJsonObject {
                    put("label", JsonPrimitive(tr("Слушать в YouTube Music", "Listen on YouTube Music")))
                    put("url", JsonPrimitive(watch))
                })))
            }
        }
    }

    /** Trim, bound to 128 Unicode scalar values without splitting surrogate pairs, omit empty, pad 1 char with U+2009. */
    fun formatField(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        var endIndex = 0
        var scalars = 0
        while (endIndex < trimmed.length && scalars < MAX_FIELD_SCALARS) {
            val ch = trimmed[endIndex]
            val pair = Character.isHighSurrogate(ch) && endIndex + 1 < trimmed.length &&
                Character.isLowSurrogate(trimmed[endIndex + 1])
            endIndex += if (pair) 2 else 1
            scalars++
        }
        val bounded = trimmed.substring(0, endIndex).trim()
        if (bounded.isEmpty()) return null
        val count = countScalars(bounded)
        if (count <= 0) return null
        if (count == 1) return bounded + THIN_SPACE
        return bounded
    }

    private fun countScalars(text: String): Int {
        var index = 0
        var count = 0
        while (index < text.length) {
            val ch = text[index]
            val pair = Character.isHighSurrogate(ch) && index + 1 < text.length &&
                Character.isLowSurrogate(text[index + 1])
            index += if (pair) 2 else 1
            count++
        }
        return count
    }

    fun watchUrl(videoId: String?): String? {
        val id = videoId?.trim().orEmpty()
        if (!SAFE_ID.matches(id)) return null
        val url = "https://music.youtube.com/watch?v=$id"
        return url.takeIf { it.length <= MAX_URL_CHARS }
    }

    fun artistUrl(track: DiscordTrackMetadata): String? {
        for (rawId in track.artistIds) {
            val id = rawId.trim()
            if (SAFE_ID.matches(id)) {
                val url = "https://music.youtube.com/channel/$id"
                if (url.length <= MAX_URL_CHARS) return url
            }
        }
        val artist = track.artists.firstOrNull { it.isNotBlank() }?.trim() ?: return null
        val query = artist.take(160)
        return searchUrl(query)
    }

    fun albumUrl(track: DiscordTrackMetadata, watch: String?): String? {
        val albumId = track.albumId?.trim().orEmpty()
        if (SAFE_ID.matches(albumId)) {
            val url = if (albumId.startsWith("OLAK") || albumId.startsWith("PL") || albumId.startsWith("VL")) {
                "https://music.youtube.com/playlist?list=$albumId"
            } else {
                "https://music.youtube.com/browse/$albumId"
            }
            if (url.length <= MAX_URL_CHARS) return url
        }
        val album = track.album?.trim().orEmpty()
        if (album.isNotEmpty()) {
            val artist = track.artists.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            val query = listOf(album, artist).filter { it.isNotEmpty() }.joinToString(" ").take(200)
            val url = searchUrl(query)
            if (url != null) return url
        }
        return watch
    }

    fun sanitizeArtworkUrl(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty() || text.length > MAX_ARTWORK_URL_CHARS) return null
        val uri = try {
            URI(text)
        } catch (_: Throwable) {
            return null
        }
        if (uri.scheme?.lowercase() != "https" || !uri.isAbsolute) return null
        if (uri.rawUserInfo != null) return null
        if (uri.port != -1 && uri.port != 443) return null
        val host = uri.host?.lowercase() ?: return null
        if (host !in APPROVED_ARTWORK_HOSTS) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        val path = uri.rawPath ?: return null
        if (path.isEmpty() || path.contains("..") || path.contains('\\')) return null
        return uri.toASCIIString()
    }

    fun badgeImage(key: String, clientId: String): String? {
        if (clientId == BUNDLED_APP_ID) {
            return when (key) {
                "focus" -> BUNDLED_FOCUS_BADGE_URL
                "playing" -> BUNDLED_PLAYING_BADGE_URL
                else -> null
            }
        }
        if (!SAFE_ID.matches(key)) return null
        return key
    }

    private fun searchUrl(query: String): String? {
        if (query.isEmpty()) return null
        val encoded = try {
            URLEncoder.encode(query, "UTF-8")
        } catch (_: Throwable) {
            return null
        }
        val url = "https://music.youtube.com/search?q=$encoded"
        return url.takeIf { it.length <= MAX_URL_CHARS }
    }
}

data class DiscordRpcPublisherState(
    val status: DiscordRpcStatus = DiscordRpcStatus.OFF,
    val pipeIndex: Int? = null,
    val effectiveClientId: String? = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
)

/**
 * Bounded local Discord RPC publisher (§4.2). All methods are synchronous and synchronized: bounded handshake
 * (10 s) and request (3 s) I/O happens on the caller's non-UI thread. [pump] executes a due retry or a
 * conflated rate-limited update; [nextWakeDelayMs] tells the caller when to wake. No timer or forced refresh
 * exists here.
 */
class DiscordRpcPublisher(
    private val clock: DiscordClock = SystemDiscordClock,
    private val pipeSource: DiscordPipeSource = WindowsDiscordProbes.pipeSource(),
    private val transport: DiscordRpcTransport = WindowsNamedPipeTransport(),
    private val peerSource: DiscordPeerSource = WindowsDiscordPeerSource,
    private val selfPid: Long = ProcessHandle.current().pid(),
    focusBadgeRequested: Boolean = true,
    selectedHostInstallPath: String? = null,
) : AutoCloseable {
    companion object {
        const val MIN_SEND_INTERVAL_MS = 4_000L
        const val IDENTICAL_SKIP_MS = 60_000L
        const val CONNECT_RETRY_DELAY_MS = 15_000L
        const val LOST_SESSION_RETRY_DELAY_MS = 5_000L
        private const val NO_TIME = Long.MIN_VALUE
    }

    private val _state = MutableStateFlow(DiscordRpcPublisherState())
    val state: StateFlow<DiscordRpcPublisherState> = _state
    val status: DiscordRpcStatus get() = _state.value.status

    private var optIn = false
    private var idValid = true
    private var effectiveClientId: String? = DiscordPolicy.BUNDLED_XMUSIC_APP_ID
    private var selectedPipeIndex: Int? = null
    private var automaticRoutingConfirmed = false
    private var hostInstallPath: String? = selectedHostInstallPath?.trim()?.takeIf { it.isNotEmpty() }
    private var focusBadge = focusBadgeRequested

    private var desired: DiscordPlaybackSample? = null
    private var transitionKey: String? = null
    private var suspended = false
    private var closed = false
    private var operationEpoch = 0L
    private var nonceSequence = 0L

    private var connection: DiscordRpcConnection? = null
    private var connectedPeer: DiscordPeerIdentity? = null
    private var connectedClientId: String? = null
    private var activePipeIndex: Int? = null
    private var shownActivity = false
    private var lastSentPayload: JsonObject? = null
    private var lastSentAtMonoMs = NO_TIME
    private var rejectedPayload: JsonObject? = null
    private var pendingSendAtMonoMs: Long? = null
    private var retryAtMonoMs: Long? = null
    private var retryConsumedForTransition = false

    @Synchronized
    fun setOptIn(enabled: Boolean) {
        if (closed || optIn == enabled) return
        optIn = enabled
        operationEpoch++
        if (!enabled) {
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = false
            transitionKey = null
            clearAndCloseConnectionBestEffort()
            setStatus(DiscordRpcStatus.OFF)
        } else {
            retryAtMonoMs = null
            retryConsumedForTransition = false
            transitionKey = null
            rejectedPayload = null
            if (!idValid) {
                setStatus(DiscordRpcStatus.INVALID_ID)
            } else if (suspended) {
                setStatus(DiscordRpcStatus.CLEARED)
            } else {
                reconcile()
            }
        }
    }

    @Synchronized
    fun setClientId(raw: String?) {
        if (closed) return
        val validation = DiscordPolicy.validatePrefAppId(raw ?: "")
        val newId = if (validation.ok) validation.id else null
        if (validation.ok == idValid && newId == effectiveClientId) {
            return
        }
        operationEpoch++
        clearAndCloseConnectionBestEffort()
        idValid = validation.ok
        effectiveClientId = newId
        pendingSendAtMonoMs = null
        retryAtMonoMs = null
        retryConsumedForTransition = false
        transitionKey = null
        rejectedPayload = null
        if (!optIn) {
            setStatus(DiscordRpcStatus.OFF)
            return
        }
        if (!idValid) {
            setStatus(DiscordRpcStatus.INVALID_ID)
            return
        }
        if (suspended) {
            setStatus(DiscordRpcStatus.CLEARED)
            return
        }
        if (desired != null) reconcile() else setStatus(DiscordRpcStatus.CLEARED)
    }

    @Synchronized
    fun setPipeSelection(selectedPipeIndex: Int?, automaticRoutingConfirmed: Boolean) {
        if (closed) return
        if (this.selectedPipeIndex == selectedPipeIndex && this.automaticRoutingConfirmed == automaticRoutingConfirmed) {
            return
        }
        operationEpoch++
        clearAndCloseConnectionBestEffort()
        this.selectedPipeIndex = selectedPipeIndex
        this.automaticRoutingConfirmed = automaticRoutingConfirmed
        pendingSendAtMonoMs = null
        retryAtMonoMs = null
        retryConsumedForTransition = false
        transitionKey = null
        rejectedPayload = null
        when {
            !optIn -> setStatus(DiscordRpcStatus.OFF)
            !idValid -> setStatus(DiscordRpcStatus.INVALID_ID)
            suspended -> setStatus(DiscordRpcStatus.CLEARED)
            desired != null -> reconcile()
            else -> setStatus(DiscordRpcStatus.CLEARED)
        }
    }

    @Synchronized
    fun setSelectedHostInstallPath(path: String?) {
        if (closed) return
        val normalized = path?.trim()?.takeIf { it.isNotEmpty() }
        if (hostInstallPath == normalized) return
        operationEpoch++
        clearAndCloseConnectionBestEffort()
        hostInstallPath = normalized
        pendingSendAtMonoMs = null
        retryAtMonoMs = null
        retryConsumedForTransition = false
        transitionKey = null
        rejectedPayload = null
        when {
            !optIn -> setStatus(DiscordRpcStatus.OFF)
            !idValid -> setStatus(DiscordRpcStatus.INVALID_ID)
            suspended -> setStatus(DiscordRpcStatus.CLEARED)
            desired != null -> reconcile()
            else -> setStatus(DiscordRpcStatus.CLEARED)
        }
    }

    @Synchronized
    fun setFocusBadgeRequested(enabled: Boolean) {
        if (closed || focusBadge == enabled) return
        operationEpoch++
        focusBadge = enabled
        if (!optIn || !idValid || suspended) return
        val sample = desired ?: return
        if (connection != null) {
            rejectedPayload = null
            publishOrScheduleActivity(sample)
        }
    }

    @Synchronized
    fun onPlayback(sample: DiscordPlaybackSample?) {
        if (closed) return
        operationEpoch++
        val active = sample?.takeIf { it.playing }
        if (active == null) {
            desired = null
            transitionKey = null
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = false
            rejectedPayload = null
            when {
                !optIn -> setStatus(DiscordRpcStatus.OFF)
                !idValid -> setStatus(DiscordRpcStatus.INVALID_ID)
                suspended -> setStatus(DiscordRpcStatus.CLEARED)
                else -> {
                    if (connection != null) clearCurrentActivity() else setStatus(DiscordRpcStatus.CLEARED)
                }
            }
            return
        }
        desired = active
        val key = transitionKeyOf(active)
        if (key != transitionKey) {
            transitionKey = key
            retryAtMonoMs = null
            retryConsumedForTransition = false
            pendingSendAtMonoMs = null
            rejectedPayload = null
        }
        when {
            !optIn -> setStatus(DiscordRpcStatus.OFF)
            !idValid -> setStatus(DiscordRpcStatus.INVALID_ID)
            suspended -> return
            else -> reconcile()
        }
    }

    @Synchronized
    fun onPause() {
        onPlayback(null)
    }

    @Synchronized
    fun onStop() {
        onPlayback(null)
    }

    @Synchronized
    fun onRemoteTakeover() {
        onPlayback(null)
    }

    @Synchronized
    fun onSuspend() {
        if (closed) return
        operationEpoch++
        suspended = true
        desired = null
        transitionKey = null
        pendingSendAtMonoMs = null
        retryAtMonoMs = null
        retryConsumedForTransition = false
        rejectedPayload = null
        when {
            !optIn -> setStatus(DiscordRpcStatus.OFF)
            !idValid -> setStatus(DiscordRpcStatus.INVALID_ID)
            connection != null -> clearCurrentActivity()
            else -> setStatus(DiscordRpcStatus.CLEARED)
        }
    }

    @Synchronized
    fun onResume() {
        if (closed || !suspended) return
        operationEpoch++
        suspended = false
        when {
            !optIn -> setStatus(DiscordRpcStatus.OFF)
            !idValid -> setStatus(DiscordRpcStatus.INVALID_ID)
            else -> reconcile()
        }
    }

    /** Explicit Retry: resets the per-transition retry budget and attempts immediately. */
    @Synchronized
    fun retry() {
        if (closed) return
        if (!optIn) {
            setStatus(DiscordRpcStatus.OFF)
            return
        }
        if (!idValid) {
            setStatus(DiscordRpcStatus.INVALID_ID)
            return
        }
        if (suspended) return
        operationEpoch++
        retryAtMonoMs = null
        retryConsumedForTransition = false
        pendingSendAtMonoMs = null
        rejectedPayload = null
        val sample = desired
        if (connection != null) {
            if (sample != null) publishOrScheduleActivity(sample)
            else if (shownActivity) clearCurrentActivity()
            else setStatus(DiscordRpcStatus.CONNECTED)
        } else {
            attemptConnectAndPublish()
        }
    }

    /** Executes a due retry or a due conflated activity update. */
    @Synchronized
    fun pump() {
        if (closed || !optIn || !idValid || suspended) return
        val now = clock.monoMs
        val retryDue = retryAtMonoMs?.let { now >= it } == true
        if (retryDue) {
            retryAtMonoMs = null
            if (desired != null && connection == null) {
                attemptConnectAndPublish()
            }
        }
        val pendingDue = pendingSendAtMonoMs?.let { clock.monoMs >= it } == true
        if (pendingDue) {
            pendingSendAtMonoMs = null
            val sample = desired
            if (sample != null && connection != null && !closed && optIn && !suspended && idValid) {
                publishOrScheduleActivity(sample)
            }
        }
    }

    /** Delay until the next scheduled retry/pending send, or null when there is nothing to wake for. */
    @Synchronized
    fun nextWakeDelayMs(): Long? {
        if (closed || !optIn || !idValid || suspended) return null
        val now = clock.monoMs
        var next: Long? = null
        retryAtMonoMs?.let { at ->
            next = (at - now).coerceAtLeast(0L)
        }
        pendingSendAtMonoMs?.let { at ->
            val delay = (at - now).coerceAtLeast(0L)
            val current = next
            next = if (current == null) delay else minOf(current, delay)
        }
        return next
    }

    @Synchronized
    fun shutdown() {
        if (closed) return
        closed = true
        operationEpoch++
        desired = null
        transitionKey = null
        suspended = false
        pendingSendAtMonoMs = null
        retryAtMonoMs = null
        clearAndCloseConnectionBestEffort()
        _state.value = DiscordRpcPublisherState(
            status = DiscordRpcStatus.OFF,
            pipeIndex = null,
            effectiveClientId = effectiveClientId,
        )
    }

    override fun close() = shutdown()

    private fun reconcile() {
        if (closed) return
        if (!optIn) {
            setStatus(DiscordRpcStatus.OFF)
            return
        }
        if (!idValid) {
            setStatus(DiscordRpcStatus.INVALID_ID)
            return
        }
        if (suspended) return
        val sample = desired
        if (sample == null) {
            if (connection != null) clearCurrentActivity() else setStatus(DiscordRpcStatus.CLEARED)
            return
        }
        if (connection == null) {
            if (retryConsumedForTransition) return
            attemptConnectAndPublish()
            return
        }
        publishOrScheduleActivity(sample)
    }

    private fun attemptConnectAndPublish() {
        val clientId = effectiveClientId
        if (clientId == null) {
            setStatus(DiscordRpcStatus.INVALID_ID)
            return
        }
        val discovered = try {
            DiscordPipeRules.parseAndSort(pipeSource.names()).indices
        } catch (_: Throwable) {
            emptyList()
        }
        when (val selection = DiscordRpcPipeSelector.select(discovered, selectedPipeIndex, automaticRoutingConfirmed)) {
            DiscordRpcPipeSelection.None -> failConnect(DiscordRpcStatus.NO_PIPE, autoRetry = true)
            DiscordRpcPipeSelection.Choose -> {
                pendingSendAtMonoMs = null
                retryAtMonoMs = null
                setStatus(DiscordRpcStatus.CHOOSE_PIPE)
            }
            is DiscordRpcPipeSelection.Selected -> {
                setStatus(DiscordRpcStatus.CONNECTING)
                val conn = try {
                    transport.open(selection.index)
                } catch (_: DiscordRpcTimeoutException) {
                    failConnect(DiscordRpcStatus.TIMEOUT, autoRetry = true)
                    return
                } catch (_: Throwable) {
                    failConnect(DiscordRpcStatus.NO_PIPE, autoRetry = true)
                    return
                }
                val peer = verifyNewPeer(conn)
                if (peer == null) {
                    closeCandidate(conn)
                    pendingSendAtMonoMs = null
                    retryAtMonoMs = null
                    retryConsumedForTransition = true
                    setStatus(DiscordRpcStatus.PEER_UNKNOWN)
                    return
                }
                when (val handshake = performHandshake(conn, clientId)) {
                    HandshakeResult.Ready -> {
                        connection = conn
                        connectedPeer = peer
                        connectedClientId = clientId
                        activePipeIndex = selection.index
                        shownActivity = false
                        lastSentPayload = null
                        pendingSendAtMonoMs = null
                        rejectedPayload = null
                        retryAtMonoMs = null
                        setStatus(DiscordRpcStatus.CONNECTED)
                        val sample = desired
                        if (sample != null) publishOrScheduleActivity(sample)
                    }
                    HandshakeResult.Timeout -> {
                        closeCandidate(conn)
                        failConnect(DiscordRpcStatus.TIMEOUT, autoRetry = true)
                    }
                    HandshakeResult.Rejected -> {
                        closeCandidate(conn)
                        failConnect(DiscordRpcStatus.REJECTED, autoRetry = false)
                    }
                    HandshakeResult.Closed -> {
                        closeCandidate(conn)
                        failConnect(DiscordRpcStatus.NO_PIPE, autoRetry = true)
                    }
                }
            }
        }
    }

    private fun failConnect(status: DiscordRpcStatus, autoRetry: Boolean) {
        pendingSendAtMonoMs = null
        setStatus(status)
        if (autoRetry && desired != null && !retryConsumedForTransition) {
            retryConsumedForTransition = true
            retryAtMonoMs = clock.monoMs + CONNECT_RETRY_DELAY_MS
        } else {
            retryConsumedForTransition = true
            retryAtMonoMs = null
        }
    }

    private fun verifyNewPeer(conn: DiscordRpcConnection): DiscordPeerIdentity? {
        val serverPid = try {
            conn.serverProcessId()
        } catch (_: Throwable) {
            null
        } ?: return null
        if (serverPid <= 0L) return null
        val session = try {
            peerSource.currentSessionId()
        } catch (_: Throwable) {
            null
        }
        val identity = try {
            peerSource.lookup(serverPid)
        } catch (_: Throwable) {
            null
        }
        val verification = DiscordPeerPolicy.verify(identity, session, hostInstallPath, selfPid)
        return (verification as? DiscordPeerVerification.Approved)?.identity
    }

    private fun verifyConnectedPeer(): Boolean {
        val conn = connection ?: return false
        val stored = connectedPeer ?: return false
        val serverPid = try {
            conn.serverProcessId()
        } catch (_: Throwable) {
            null
        } ?: return false
        if (serverPid != stored.pid) return false
        val session = try {
            peerSource.currentSessionId()
        } catch (_: Throwable) {
            null
        }
        val identity = try {
            peerSource.lookup(serverPid)
        } catch (_: Throwable) {
            null
        }
        val verification = DiscordPeerPolicy.verify(identity, session, hostInstallPath, selfPid)
        val fresh = (verification as? DiscordPeerVerification.Approved)?.identity ?: return false
        return DiscordPeerPolicy.sameIncarnation(stored, fresh)
    }

    private fun performHandshake(conn: DiscordRpcConnection, clientId: String): HandshakeResult {
        val deadline = clock.monoMs + DiscordRpcProtocol.HANDSHAKE_TIMEOUT_MS
        val frame = try {
            DiscordRpcProtocol.buildHandshake(clientId)
        } catch (_: Throwable) {
            return HandshakeResult.Rejected
        }
        val bytes = try {
            DiscordRpcProtocol.encodeFrame(frame)
        } catch (_: Throwable) {
            return HandshakeResult.Rejected
        }
        try {
            conn.writeAll(bytes, remainingMs(deadline))
        } catch (_: DiscordRpcTimeoutException) {
            return HandshakeResult.Timeout
        } catch (_: Throwable) {
            return HandshakeResult.Closed
        }
        while (true) {
            when (val read = readFrame(conn, deadline)) {
                FrameRead.Timeout -> return HandshakeResult.Timeout
                FrameRead.Closed -> return HandshakeResult.Closed
                FrameRead.BadFrame -> return HandshakeResult.Rejected
                is FrameRead.Frame -> {
                    val received = read.frame
                    when (received.opcode) {
                        DiscordRpcProtocol.OP_PING -> {
                            try {
                                val pong = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildPong(received.payload))
                                conn.writeAll(pong, remainingMs(deadline))
                            } catch (_: DiscordRpcTimeoutException) {
                                return HandshakeResult.Timeout
                            } catch (_: Throwable) {
                                return HandshakeResult.Closed
                            }
                        }
                        DiscordRpcProtocol.OP_PONG -> { }
                        DiscordRpcProtocol.OP_CLOSE -> return HandshakeResult.Rejected
                        DiscordRpcProtocol.OP_FRAME -> {
                            val envelope = DiscordRpcProtocol.parseEnvelope(received.payload) ?: return HandshakeResult.Rejected
                            if (envelope.hasError || envelope.success == false || envelope.evt == "ERROR") {
                                return HandshakeResult.Rejected
                            }
                            if (envelope.evt == "READY") return HandshakeResult.Ready
                        }
                        else -> return HandshakeResult.Rejected
                    }
                }
            }
        }
    }

    private fun publishOrScheduleActivity(sample: DiscordPlaybackSample) {
        if (closed || !optIn || !idValid || suspended) return
        if (connection == null) return
        val clientId = effectiveClientId ?: return
        val now = clock.monoMs
        val payload = DiscordPresencePayloadBuilder.buildActivity(sample, clientId, focusBadge)
        if (rejectedPayload == payload) {
            pendingSendAtMonoMs = null
            setStatus(DiscordRpcStatus.REJECTED)
            return
        }
        if (shownActivity && lastSentPayload == payload && lastSentAtMonoMs != NO_TIME &&
            now - lastSentAtMonoMs < IDENTICAL_SKIP_MS
        ) {
            pendingSendAtMonoMs = null
            setStatus(DiscordRpcStatus.SENT)
            return
        }
        if (lastSentAtMonoMs != NO_TIME && now - lastSentAtMonoMs < MIN_SEND_INTERVAL_MS) {
            val due = lastSentAtMonoMs + MIN_SEND_INTERVAL_MS
            if (due > now) {
                pendingSendAtMonoMs = due
                return
            }
        }
        pendingSendAtMonoMs = null
        sendActivityRequest(payload)
    }

    private fun sendActivityRequest(payload: JsonObject) {
        val conn = connection ?: return
        if (!verifyConnectedPeer()) {
            closeConnection(sendCloseFrame = false)
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = true
            setStatus(DiscordRpcStatus.PEER_UNKNOWN)
            return
        }
        val clientId = connectedClientId ?: effectiveClientId ?: return
        val epoch = operationEpoch
        if (closed || !optIn || suspended || desired == null || effectiveClientId != clientId) return
        val nonce = nextNonce()
        val frame = DiscordRpcProtocol.buildSetActivity(pid = selfPid, activity = payload, nonce = nonce)
        val bytes = DiscordRpcProtocol.encodeFrame(frame)
        val deadline = clock.monoMs + DiscordRpcProtocol.REQUEST_TIMEOUT_MS
        if (operationEpoch != epoch || closed || !optIn || suspended || connection !== conn || desired == null) return
        when (sendRequest(conn, bytes, nonce, deadline)) {
            RequestOutcome.Acked -> {
                if (operationEpoch == epoch && connection === conn && desired != null && effectiveClientId == clientId) {
                    lastSentPayload = payload
                    lastSentAtMonoMs = clock.monoMs
                    shownActivity = true
                    rejectedPayload = null
                    pendingSendAtMonoMs = null
                    setStatus(DiscordRpcStatus.SENT)
                }
            }
            RequestOutcome.Rejected -> {
                pendingSendAtMonoMs = null
                rejectedPayload = payload
                setStatus(DiscordRpcStatus.REJECTED)
            }
            RequestOutcome.Timeout -> {
                pendingSendAtMonoMs = null
                closeConnection(sendCloseFrame = false)
                setStatus(DiscordRpcStatus.TIMEOUT)
                scheduleLostSessionRetry()
            }
            RequestOutcome.Closed -> {
                pendingSendAtMonoMs = null
                closeConnection(sendCloseFrame = false)
                setStatus(DiscordRpcStatus.NO_PIPE)
                scheduleLostSessionRetry()
            }
        }
    }

    private fun clearCurrentActivity() {
        val conn = connection
        pendingSendAtMonoMs = null
        if (conn == null) {
            setStatus(DiscordRpcStatus.CLEARED)
            return
        }
        if (!shownActivity) {
            setStatus(DiscordRpcStatus.CLEARED)
            return
        }
        when (requestClear(conn)) {
            RequestOutcome.Acked -> {
                shownActivity = false
                lastSentPayload = null
                lastSentAtMonoMs = clock.monoMs
                rejectedPayload = null
                setStatus(DiscordRpcStatus.CLEARED)
            }
            RequestOutcome.Rejected -> {
                closeConnection(sendCloseFrame = false)
                retryAtMonoMs = null
                retryConsumedForTransition = true
                setStatus(DiscordRpcStatus.REJECTED)
            }
            RequestOutcome.Timeout -> {
                closeConnection(sendCloseFrame = false)
                retryAtMonoMs = null
                retryConsumedForTransition = true
                setStatus(DiscordRpcStatus.TIMEOUT)
            }
            RequestOutcome.Closed -> {
                closeConnection(sendCloseFrame = false)
                retryAtMonoMs = null
                retryConsumedForTransition = true
                setStatus(DiscordRpcStatus.NO_PIPE)
            }
        }
    }

    private fun requestClear(conn: DiscordRpcConnection): RequestOutcome {
        if (connectedClientId == null && effectiveClientId == null) return RequestOutcome.Rejected
        val nonce = nextNonce()
        return try {
            val frame = DiscordRpcProtocol.buildSetActivityClear(selfPid, nonce)
            val bytes = DiscordRpcProtocol.encodeFrame(frame)
            val deadline = clock.monoMs + DiscordRpcProtocol.REQUEST_TIMEOUT_MS
            sendRequest(conn, bytes, nonce, deadline)
        } catch (_: Throwable) {
            RequestOutcome.Closed
        }
    }

    private fun sendRequest(
        conn: DiscordRpcConnection,
        bytes: ByteArray,
        nonce: String,
        deadlineMonoMs: Long,
    ): RequestOutcome {
        try {
            conn.writeAll(bytes, remainingMs(deadlineMonoMs))
        } catch (_: DiscordRpcTimeoutException) {
            return RequestOutcome.Timeout
        } catch (_: Throwable) {
            return RequestOutcome.Closed
        }
        while (true) {
            if (clock.monoMs >= deadlineMonoMs) return RequestOutcome.Timeout
            when (val read = readFrame(conn, deadlineMonoMs)) {
                FrameRead.Timeout -> return RequestOutcome.Timeout
                FrameRead.Closed -> return RequestOutcome.Closed
                FrameRead.BadFrame -> return RequestOutcome.Rejected
                is FrameRead.Frame -> {
                    val frame = read.frame
                    when (frame.opcode) {
                        DiscordRpcProtocol.OP_PING -> {
                            try {
                                val pong = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildPong(frame.payload))
                                conn.writeAll(pong, remainingMs(deadlineMonoMs))
                            } catch (_: DiscordRpcTimeoutException) {
                                return RequestOutcome.Timeout
                            } catch (_: Throwable) {
                                return RequestOutcome.Closed
                            }
                        }
                        DiscordRpcProtocol.OP_PONG -> { }
                        DiscordRpcProtocol.OP_CLOSE -> return RequestOutcome.Closed
                        DiscordRpcProtocol.OP_FRAME -> {
                            val envelope = DiscordRpcProtocol.parseEnvelope(frame.payload) ?: return RequestOutcome.Rejected
                            if (envelope.nonce == null || envelope.nonce != nonce) continue
                            if (envelope.cmd != null && envelope.cmd != "SET_ACTIVITY") continue
                            if (envelope.hasError || envelope.success == false) return RequestOutcome.Rejected
                            if (envelope.cmd == "SET_ACTIVITY" || envelope.success == true) {
                                return RequestOutcome.Acked
                            }
                        }
                        else -> return RequestOutcome.Rejected
                    }
                }
            }
        }
    }

    private fun readFrame(conn: DiscordRpcConnection, deadlineMonoMs: Long): FrameRead {
        val headerBytes = try {
            conn.readExact(DiscordRpcProtocol.HEADER_BYTES, remainingMs(deadlineMonoMs))
        } catch (_: DiscordRpcTimeoutException) {
            return FrameRead.Timeout
        } catch (_: Throwable) {
            return FrameRead.Closed
        }
        val header = try {
            DiscordRpcProtocol.decodeHeader(headerBytes)
        } catch (_: Throwable) {
            return FrameRead.BadFrame
        }
        val payload = if (header.length == 0) {
            ByteArray(0)
        } else {
            try {
                conn.readExact(header.length, remainingMs(deadlineMonoMs))
            } catch (_: DiscordRpcTimeoutException) {
                return FrameRead.Timeout
            } catch (_: Throwable) {
                return FrameRead.Closed
            }
        }
        return FrameRead.Frame(DiscordRpcFrame(header.opcode, payload))
    }

    private fun scheduleLostSessionRetry() {
        if (closed || !optIn || !idValid || suspended || desired == null) {
            retryAtMonoMs = null
            return
        }
        if (!retryConsumedForTransition) {
            retryConsumedForTransition = true
            retryAtMonoMs = clock.monoMs + LOST_SESSION_RETRY_DELAY_MS
        } else {
            retryAtMonoMs = null
        }
    }

    private fun clearAndCloseConnectionBestEffort() {
        val conn = connection
        if (conn != null && shownActivity) {
            try {
                if (requestClear(conn) == RequestOutcome.Acked) {
                    shownActivity = false
                    lastSentPayload = null
                    lastSentAtMonoMs = clock.monoMs
                }
            } catch (_: Throwable) {
                // Best effort: the handle is closed on every branch below.
            }
        }
        closeConnection(sendCloseFrame = conn != null)
    }

    private fun closeConnection(sendCloseFrame: Boolean) {
        val conn = connection
        val clientId = connectedClientId
        connection = null
        connectedPeer = null
        connectedClientId = null
        activePipeIndex = null
        shownActivity = false
        lastSentPayload = null
        pendingSendAtMonoMs = null
        rejectedPayload = null
        if (conn != null) {
            if (sendCloseFrame) {
                try {
                    val close = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildClose(clientId))
                    conn.writeAll(close, DiscordRpcProtocol.CLOSE_TIMEOUT_MS.toInt())
                } catch (_: Throwable) {
                    // Best effort close notification; the OS handle is still closed.
                }
            }
            try {
                conn.close()
            } catch (_: Throwable) {
                // Already closed/broken pipes are ignored.
            }
        }
    }

    private fun closeCandidate(conn: DiscordRpcConnection) {
        try {
            conn.close()
        } catch (_: Throwable) {
            // Candidate handles are always closed on every failure path.
        }
    }

    private fun nextNonce(): String {
        nonceSequence += 1L
        return "xmusic-$nonceSequence"
    }

    private fun transitionKeyOf(sample: DiscordPlaybackSample): String {
        val track = sample.track
        val identity = sample.playbackKey
            ?: track.videoId
            ?: (track.title.orEmpty() + "\u0000" + track.artists.joinToString("\u0000"))
        return "$identity\u0001${sample.seekRevision}\u0001${sample.focusActive}"
    }

    private fun setStatus(status: DiscordRpcStatus, pipeIndex: Int? = activePipeIndex) {
        _state.value = DiscordRpcPublisherState(
            status = status,
            pipeIndex = pipeIndex,
            effectiveClientId = effectiveClientId,
        )
    }

    private fun remainingMs(deadlineMonoMs: Long): Int {
        val remaining = deadlineMonoMs - clock.monoMs
        if (remaining <= 0L) throw DiscordRpcTimeoutException()
        return remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private sealed interface FrameRead {
        data class Frame(val frame: DiscordRpcFrame) : FrameRead
        data object Timeout : FrameRead
        data object Closed : FrameRead
        data object BadFrame : FrameRead
    }

    private sealed interface RequestOutcome {
        data object Acked : RequestOutcome
        data object Rejected : RequestOutcome
        data object Timeout : RequestOutcome
        data object Closed : RequestOutcome
    }

    private sealed interface HandshakeResult {
        data object Ready : HandshakeResult
        data object Timeout : HandshakeResult
        data object Rejected : HandshakeResult
        data object Closed : HandshakeResult
    }
}
