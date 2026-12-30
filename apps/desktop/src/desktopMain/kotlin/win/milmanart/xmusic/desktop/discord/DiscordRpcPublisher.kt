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
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock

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
    private const val MAX_RAW_ARTWORK_URL_CHARS = 2048

    const val BUNDLED_PLAYING_BADGE_URL = "https://cdn.discordapp.com/app-assets/1576693200893120772/1576695864683139305.png"
    const val BUNDLED_FOCUS_BADGE_URL = "https://xmusic.milmanart.win/focus.png"

    private const val BUNDLED_APP_ID = DiscordPolicy.BUNDLED_XMUSIC_APP_ID
    private const val THIN_SPACE = "\u2009"
    private const val MAX_METADATA_ENTRIES = 64
    private const val MAX_METADATA_SIZE_SLACK_CHARS = 512
    private val VIDEO_ID = Regex("^[A-Za-z0-9_-]{11}$")
    private val CHANNEL_ID = Regex("^UC[A-Za-z0-9_-]{22}$")
    private val PLAYLIST_QUERY_ID = Regex("^(?:PL[A-Za-z0-9_-]{6,64}|OLAK5uy_[A-Za-z0-9_-]{6,64})$")
    private val ALBUM_BROWSE_ID = Regex("^MPREb_[A-Za-z0-9_-]{6,64}$")
    private val SAFE_ID = Regex("^[A-Za-z0-9_-]{2,128}$")
    private val DRIVE_PATH = Regex("[A-Za-z]:[\\\\/]")
    private val EMBEDDED_URI_SCHEME = Regex("(?i)[A-Za-z][A-Za-z0-9+.-]*:(//|/|\\\\)")
    private val EMBEDDED_POSIX_PATH = Regex("(?:^|[\\s(\\[{\"'])/(?:[^\\s/]+/)*[^\\s/]*")
    private val RELATIVE_FILE_LOCATOR = Regex(
        "(?i)(?:^|[\\s(\\[{\"'])(?:[^\\s/]+/)+[^\\s/]+\\.(?:" +
            "wav|mp3|flac|ogg|opus|m4a|aac|wma|aiff?|alac|mp4|mkv|mov|avi|webm|midi?|pdf|txt|docx?|" +
            "zip|rar|7z|exe|dll|bat|cmd|ps1|lnk|json|log|csv|m3u8?|wpl|pls" +
            ")(?=$|[\\s)\\]}\"',.;:!?])",
    )
    private val SIGNED_URL_PARAM = Regex(
        "(?i)(?:^|[?&\\s])(?:sig|signature|token|expire|expires|exp|key|auth|authorization|access_token|x-amz-[a-z0-9-]+|x-goog-[a-z0-9-]+)=",
    )
    private val ENV_REFERENCE = Regex("%[A-Za-z_][A-Za-z0-9_]*%")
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
        frozenTimestamps: Pair<Long, Long>? = null,
    ): JsonObject {
        val track = sample.track
        val focusEnabled = sample.focusActive && focusBadgeRequested
        val artistLine = boundedArtistLine(track.artists)
        val focusLabel = tr("Фокус", "Focus")
        val stateRaw = when {
            artistLine != null && focusEnabled -> "$artistLine · $focusLabel"
            artistLine != null -> artistLine
            focusEnabled -> focusLabel
            else -> null
        }
        val state = formatField(stateRaw)
        val publicTitle = track.title?.let { isPublicMetadata(it, 1024) }
        val details = formatField(publicTitle)
        val watch = watchUrl(track.videoId)
        val artistUrl = artistUrl(track)
        val albumUrl = albumUrl(track, watch)
        val largeImage = sanitizeArtworkUrl(track.artworkUrl)
        val publicAlbum = track.album?.let { isPublicMetadata(it, 1024) }
        val largeText = formatField(publicAlbum ?: publicTitle)
        val smallImage = if (focusEnabled) badgeImage("focus", clientId) else badgeImage("playing", clientId)
        val smallText = formatField(
            if (focusEnabled) tr("Режим фокуса · xMusic", "Focus mode · xMusic")
            else tr("Играет в xMusic", "Playing in xMusic"),
        )
        val timestamps: Pair<Long, Long>? = sample.durationMs?.takeIf { it > 0L }?.let { duration ->
            val position = sample.positionMs.coerceAtLeast(0L)
            val start = frozenTimestamps?.first ?: Math.floorDiv(sample.sampledAtUtcMs - position, 1000L)
            val end = frozenTimestamps?.second ?: (start + duration / 1000L)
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

    private fun boundedId(raw: String?, maxChars: Int): String? {
        if (raw == null || raw.length > maxChars + MAX_METADATA_SIZE_SLACK_CHARS) return null
        val text = raw.trim()
        if (text.isEmpty() || text.length > maxChars) return null
        return text
    }

    fun watchUrl(videoId: String?): String? {
        val id = boundedId(videoId, 64) ?: return null
        if (!VIDEO_ID.matches(id)) return null
        val url = "https://music.youtube.com/watch?v=$id"
        return url.takeIf { it.length <= MAX_URL_CHARS }
    }

    fun artistUrl(track: DiscordTrackMetadata): String? {
        var consideredIds = 0
        for (rawId in track.artistIds) {
            if (consideredIds >= MAX_METADATA_ENTRIES) break
            consideredIds++
            val id = boundedId(rawId, 64) ?: continue
            if (CHANNEL_ID.matches(id)) {
                val url = "https://music.youtube.com/channel/$id"
                if (url.length <= MAX_URL_CHARS) return url
            }
        }
        val artist = firstPublicArtist(track.artists, 160) ?: return null
        return searchUrl(artist)
    }

    fun albumUrl(track: DiscordTrackMetadata, watch: String?): String? {
        val albumId = boundedId(track.albumId, 128)
        if (albumId != null) {
            val playlistCandidate = if (albumId.startsWith("VL")) albumId.removePrefix("VL") else albumId
            val url = when {
                PLAYLIST_QUERY_ID.matches(playlistCandidate) ->
                    "https://music.youtube.com/playlist?list=$playlistCandidate"
                ALBUM_BROWSE_ID.matches(albumId) ->
                    "https://music.youtube.com/browse/$albumId"
                else -> null
            }
            if (url != null && url.length <= MAX_URL_CHARS) return url
        }
        val album = isPublicMetadata(track.album.orEmpty(), 1024)?.let { truncateScalars(it, 160) }
        if (album != null) {
            val artist = firstPublicArtist(track.artists, 80).orEmpty()
            val query = listOf(album, artist).filter { it.isNotEmpty() }.joinToString(" ")
            val url = searchUrl(query)
            if (url != null) return url
        }
        return watch
    }

    fun sanitizeArtworkUrl(raw: String?): String? {
        if (raw == null || raw.length > MAX_RAW_ARTWORK_URL_CHARS + MAX_METADATA_SIZE_SLACK_CHARS) return null
        val text = raw.trim()
        if (text.isEmpty() || text.length > MAX_RAW_ARTWORK_URL_CHARS) return null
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
        val ascii = uri.toASCIIString()
        if (ascii.length > MAX_ARTWORK_URL_CHARS) return null
        return ascii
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

    private fun firstPublicArtist(artists: List<String>, maxScalars: Int): String? {
        var considered = 0
        for (raw in artists) {
            if (considered >= MAX_METADATA_ENTRIES) break
            considered++
            val artist = isPublicMetadata(raw, 1024) ?: continue
            return truncateScalars(artist, maxScalars)
        }
        return null
    }

    private fun boundedArtistLine(artists: List<String>): String? {
        if (artists.isEmpty()) return null
        val out = StringBuilder()
        var scalars = 0
        var considered = 0
        for (raw in artists) {
            if (considered >= MAX_METADATA_ENTRIES || scalars >= MAX_FIELD_SCALARS) break
            considered++
            val artist = isPublicMetadata(raw, 1024) ?: continue
            if (out.isNotEmpty()) {
                if (scalars >= MAX_FIELD_SCALARS) break
                out.append(", ")
                scalars += 2
            }
            var index = 0
            while (index < artist.length && scalars < MAX_FIELD_SCALARS) {
                val ch = artist[index]
                val pair = Character.isHighSurrogate(ch) && index + 1 < artist.length &&
                    Character.isLowSurrogate(artist[index + 1])
                val step = if (pair) 2 else 1
                out.append(artist, index, index + step)
                index += step
                scalars++
            }
            if (scalars >= MAX_FIELD_SCALARS) break
        }
        if (out.isEmpty()) return null
        return out.toString()
    }

    internal fun truncateScalars(text: String, maxScalars: Int): String {
        if (maxScalars <= 0) return ""
        var index = 0
        var count = 0
        while (index < text.length && count < maxScalars) {
            val ch = text[index]
            val pair = Character.isHighSurrogate(ch) && index + 1 < text.length &&
                Character.isLowSurrogate(text[index + 1])
            index += if (pair) 2 else 1
            count++
        }
        return text.substring(0, index)
    }

    private fun isPublicMetadata(raw: String, maxChars: Int): String? {
        if (raw.length > maxChars + MAX_METADATA_SIZE_SLACK_CHARS) return null
        val text = raw.trim()
        if (text.isEmpty() || text.length > maxChars) return null
        if (text.any { it.code < 0x20 || it.code == 0x7F }) return null
        if (text.contains('\\') || text.contains("~/") || text.startsWith("~")) return null
        if (DRIVE_PATH.containsMatchIn(text)) return null
        if (EMBEDDED_URI_SCHEME.containsMatchIn(text)) return null
        if (ENV_REFERENCE.containsMatchIn(text)) return null
        if (SIGNED_URL_PARAM.containsMatchIn(text)) return null
        if (text.contains("./") || text.contains("../") || text.contains(".\\") || text.contains("..\\")) return null
        if (text.contains("//") || text.contains("/../") || text.contains("/./") || text.endsWith("/")) return null
        if (text.count { it == '/' } > 1) return null
        if (EMBEDDED_POSIX_PATH.containsMatchIn(text)) return null
        if (RELATIVE_FILE_LOCATOR.containsMatchIn(text)) return null
        if (text == "." || text == "..") return null
        return text
    }
}

/**
 * Persistent per-connection inbound state shared across idle monitoring and request reads. Partial header/payload
 * bytes and decoded frames survive an idle-monitor stop so a handoff cannot desynchronize the stream.
 */
internal enum class ReceiveTerminal { CLOSE, CORRUPT }

internal class ConnectionReceiveState {
    private val lock = Any()
    private val accumulator = DiscordRpcFrameAccumulator()
    private val frames = ArrayDeque<DiscordRpcFrame>()
    private var terminal: ReceiveTerminal? = null

    fun feedChunk(chunk: ByteArray) {
        if (chunk.isEmpty()) return
        synchronized(lock) {
            if (terminal != null) return
            val parsed = accumulator.feed(chunk)
            for (frame in parsed) frames.addLast(frame)
        }
    }

    fun pollFrame(): DiscordRpcFrame? = synchronized(lock) {
        if (terminal != null) return@synchronized null
        if (frames.isEmpty()) null else frames.removeFirst()
    }

    fun requeueFront(frame: DiscordRpcFrame) {
        synchronized(lock) {
            if (terminal == null) frames.addFirst(frame)
        }
    }

    fun hasPartialFrame(): Boolean = synchronized(lock) {
        terminal == null && accumulator.hasPartialFrame()
    }

    /** Terminal frames stay terminal even if the idle monitor is stopped before it can deliver onLost. */
    fun markTerminal(corrupt: Boolean) {
        synchronized(lock) {
            if (terminal == null) terminal = if (corrupt) ReceiveTerminal.CORRUPT else ReceiveTerminal.CLOSE
        }
    }

    fun terminal(): ReceiveTerminal? = synchronized(lock) { terminal }

    internal fun pendingFrameCountForTest(): Int = synchronized(lock) { frames.size }
}

internal class IdleReceiveMonitor(
    val connection: DiscordRpcConnection,
    private val receiver: ConnectionReceiveState,
    private val onLost: (Boolean) -> Unit,
) {
    @Volatile private var stopped = false
    internal var onFramePolledForTest: (() -> Unit)? = null
    internal val receiveStateForTest: ConnectionReceiveState get() = receiver
    private val thread = Thread({ runLoop() }, "xmusic-discord-rpc-monitor")

    init {
        thread.isDaemon = true
    }

    fun start() {
        thread.start()
    }

    fun stop(): Boolean {
        stopped = true
        connection.cancelPendingIo()
        if (Thread.currentThread() !== thread) {
            try {
                thread.join(MONITOR_STOP_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return !thread.isAlive
    }

    private fun runLoop() {
        try {
            while (!stopped) {
                if (!drainBufferedFrames()) return
                if (stopped) return
                val chunk = try {
                    connection.readSome(IDLE_READ_CHUNK_BYTES, IDLE_READ_TIMEOUT_MS)
                } catch (_: Throwable) {
                    if (!stopped) notifyLost(false)
                    return
                }
                if (chunk.isNotEmpty()) {
                    try {
                        receiver.feedChunk(chunk)
                    } catch (_: Throwable) {
                        receiver.markTerminal(true)
                        if (!stopped) notifyLost(true)
                        return
                    }
                }
                // A chunk read just before stop was already preserved in the shared receiver for the request reader.
                if (stopped) return
                // Loop back to drain buffered frames before blocking on another read.
            }
        } catch (_: Throwable) {
            if (!stopped) notifyLost(false)
        }
    }

    private fun drainBufferedFrames(): Boolean {
        while (true) {
            if (stopped) return false
            if (receiver.terminal() != null) return false
            val frame = receiver.pollFrame() ?: return true
            onFramePolledForTest?.invoke()
            when (frame.opcode) {
                DiscordRpcProtocol.OP_PING -> {
                    if (stopped) {
                        receiver.requeueFront(frame)
                        return false
                    }
                    try {
                        val pong = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildPong(frame.payload))
                        connection.writeAll(pong, IDLE_PONG_TIMEOUT_MS)
                    } catch (_: Throwable) {
                        receiver.markTerminal(false)
                        if (!stopped) notifyLost(false)
                        return false
                    }
                }
                DiscordRpcProtocol.OP_PONG -> {
                    if (stopped) {
                        receiver.requeueFront(frame)
                        return false
                    }
                }
                DiscordRpcProtocol.OP_CLOSE -> {
                    receiver.markTerminal(false)
                    if (!stopped) notifyLost(false)
                    return false
                }
                DiscordRpcProtocol.OP_FRAME -> {
                    if (DiscordRpcProtocol.parseEnvelope(frame.payload) == null) {
                        receiver.markTerminal(true)
                        if (!stopped) notifyLost(true)
                        return false
                    }
                    if (stopped) {
                        receiver.requeueFront(frame)
                        return false
                    }
                }
                else -> {
                    receiver.markTerminal(true)
                    if (!stopped) notifyLost(true)
                    return false
                }
            }
        }
    }

    private fun notifyLost(corrupt: Boolean) {
        if (stopped) return
        stopped = true
        onLost(corrupt)
    }

    private companion object {
        const val IDLE_READ_CHUNK_BYTES = 4096
        const val IDLE_READ_TIMEOUT_MS = 1_000
        const val IDLE_PONG_TIMEOUT_MS = 1_000
        const val MONITOR_STOP_TIMEOUT_MS = 2_000L
    }
}

data class DiscordRpcPublisherState(
    val status: DiscordRpcStatus = DiscordRpcStatus.OFF,
    val pipeIndex: Int? = null,
    val effectiveClientId: String? = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
)

private data class DetachedConnectionState(
    val connection: DiscordRpcConnection,
    val monitor: IdleReceiveMonitor?,
    val receiver: ConnectionReceiveState?,
    val shownActivity: Boolean,
    val connectedClientId: String?,
    val effectiveClientId: String?,
)

private class LifecycleDetach(
    val monitor: IdleReceiveMonitor?,
    val clearable: DetachedConnectionState?,
    val cancelledConnection: DiscordRpcConnection?,
) {
    var applied = false
    var watcherStarted = false
}

/**
 * Bounded local Discord RPC publisher (§4.2). Desired state is updated under a short state monitor; discovery,
 * handshake and request I/O are serialized separately under an I/O lock so pause/takeover/opt-out/shutdown can
 * invalidate an in-flight operation without blocking on it. All methods remain synchronous and bounded.
 */
class DiscordRpcPublisher(
    private val clock: DiscordClock = SystemDiscordClock,
    private val pipeSource: DiscordPipeSource = WindowsDiscordProbes.pipeSource(),
    private val transport: DiscordRpcTransport = WindowsNamedPipeTransport(),
    private val peerSource: DiscordPeerSource = WindowsDiscordPeerSource,
    private val selfPid: Long = ProcessHandle.current().pid(),
    focusBadgeRequested: Boolean = true,
    selectedHostInstallPath: String? = null,
    private val processSource: DiscordProcessSource = WindowsDiscordProbes.processSource(),
    private val imageVerifier: DiscordImageVerifier = WindowsDiscordImageVerifier,
) : AutoCloseable {
    companion object {
        const val MIN_SEND_INTERVAL_MS = 4_000L
        const val IDENTICAL_SKIP_MS = 60_000L
        const val CONNECT_RETRY_DELAY_MS = 15_000L
        const val LOST_SESSION_RETRY_DELAY_MS = 5_000L
        private const val NO_TIME = Long.MIN_VALUE
        private const val MAX_IDENTITY_ARTISTS = 64
        private val DISCORD_CLIENT_IMAGES = setOf("discord.exe", "discordptb.exe", "discordcanary.exe")
        private const val HEX_DIGITS = "0123456789abcdef"
    }

    private val stateLock = Any()
    private val ioLock = ReentrantLock()
    private val driveStateLock = Any()
    private var driveOwner = false
    private var driveRequested = false
    private val pendingRetirements = ArrayDeque<LifecycleDetach>()
    private val nonceSequence = AtomicLong(0L)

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
    private var frozenTimestamps: Pair<Long, Long>? = null
    private var frozenIncarnationKey: String? = null
    private var transitionKey: String? = null
    private var suspended = false
    @Volatile private var closed = false
    private var lifecycleEpoch = 0L
    private var pendingLifecycleDetach = false
    private var pendingClearFailure: DiscordRpcStatus? = null
    private var playbackTransitionEpoch = 0L
    internal var onDrivePassCompleteForTest: (() -> Unit)? = null
    internal var configureMonitorForTest: ((IdleReceiveMonitor) -> Unit)? = null

    private var connection: DiscordRpcConnection? = null
    private var connectionReceiver: ConnectionReceiveState? = null
    private var idleMonitor: IdleReceiveMonitor? = null
    private var connectedPeer: DiscordPeerIdentity? = null
    private var connectedClientId: String? = null
    private var activePipeIndex: Int? = null
    private var activeIoConnection: DiscordRpcConnection? = null
    private var shownActivity = false
    private var lastSentPayload: JsonObject? = null
    private var lastSentAtMonoMs = NO_TIME
    private var lastActivityAttemptAtMonoMs = NO_TIME
    private var rejectedPayload: JsonObject? = null
    private var pendingSendAtMonoMs: Long? = null
    private var retryAtMonoMs: Long? = null
    private var retryConsumedForTransition = false
    private var awaitingRouteDecision = false
    private var pendingIdleConnect = false
    private var forceConnectAttempt = false

    fun setOptIn(enabled: Boolean) {
        var detach: LifecycleDetach? = null
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed || optIn == enabled) return
            optIn = enabled
            lifecycleEpoch++
            pendingClearFailure = null
            if (!enabled) {
                desired = null
                frozenTimestamps = null
                frozenIncarnationKey = null
                transitionKey = null
                pendingSendAtMonoMs = null
                retryAtMonoMs = null
                retryConsumedForTransition = false
                rejectedPayload = null
                awaitingRouteDecision = false
                pendingIdleConnect = false
                forceConnectAttempt = false
                detach = detachForLifecycleLocked()
                detach?.let {
                    pendingRetirements.addLast(it)
                    pendingLifecycleDetach = true
                }
                setStatusLocked(DiscordRpcStatus.OFF, null)
            } else {
                retryAtMonoMs = null
                retryConsumedForTransition = false
                transitionKey = null
                rejectedPayload = null
                awaitingRouteDecision = false
                pendingIdleConnect = false
                forceConnectAttempt = false
                when {
                    !idValid -> setStatusLocked(DiscordRpcStatus.INVALID_ID, null)
                    suspended -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
                    desired == null && connection == null -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
                    else -> { }
                }
                driveNeeded = true
            }
        }
        completeLifecycleChange(detach, driveAfter = driveNeeded)
    }

    fun setClientId(raw: String?) {
        var detach: LifecycleDetach? = null
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed) return
            val validation = DiscordPolicy.validatePrefAppId(raw)
            val newId = if (validation.ok) validation.id else null
            if (validation.ok == idValid && newId == effectiveClientId) return
            lifecycleEpoch++
            pendingClearFailure = null
            detach = detachForLifecycleLocked()
            detach?.let {
                pendingRetirements.addLast(it)
                pendingLifecycleDetach = true
            }
            idValid = validation.ok
            effectiveClientId = newId
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = false
            transitionKey = null
            rejectedPayload = null
            awaitingRouteDecision = false
            pendingIdleConnect = false
            forceConnectAttempt = false
            when {
                !optIn -> setStatusLocked(DiscordRpcStatus.OFF, null)
                !idValid -> setStatusLocked(DiscordRpcStatus.INVALID_ID, null)
                suspended -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
                desired != null -> driveNeeded = true
                else -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
            }
        }
        completeLifecycleChange(detach, driveAfter = driveNeeded)
    }

    fun setPipeSelection(selectedPipeIndex: Int?, automaticRoutingConfirmed: Boolean) {
        var detach: LifecycleDetach? = null
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed) return
            if (this.selectedPipeIndex == selectedPipeIndex &&
                this.automaticRoutingConfirmed == automaticRoutingConfirmed
            ) {
                return
            }
            lifecycleEpoch++
            pendingClearFailure = null
            detach = detachForLifecycleLocked()
            detach?.let {
                pendingRetirements.addLast(it)
                pendingLifecycleDetach = true
            }
            this.selectedPipeIndex = selectedPipeIndex
            this.automaticRoutingConfirmed = automaticRoutingConfirmed
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = false
            transitionKey = null
            rejectedPayload = null
            awaitingRouteDecision = false
            pendingIdleConnect = false
            forceConnectAttempt = false
            when {
                !optIn -> setStatusLocked(DiscordRpcStatus.OFF, null)
                !idValid -> setStatusLocked(DiscordRpcStatus.INVALID_ID, null)
                suspended -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
                desired != null -> driveNeeded = true
                else -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
            }
        }
        completeLifecycleChange(detach, driveAfter = driveNeeded)
    }

    fun setSelectedHostInstallPath(path: String?) {
        var detach: LifecycleDetach? = null
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed) return
            val normalized = path?.trim()?.takeIf { it.isNotEmpty() }
            if (hostInstallPath == normalized) return
            lifecycleEpoch++
            pendingClearFailure = null
            detach = detachForLifecycleLocked()
            detach?.let {
                pendingRetirements.addLast(it)
                pendingLifecycleDetach = true
            }
            hostInstallPath = normalized
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = false
            transitionKey = null
            rejectedPayload = null
            awaitingRouteDecision = false
            pendingIdleConnect = false
            forceConnectAttempt = false
            when {
                !optIn -> setStatusLocked(DiscordRpcStatus.OFF, null)
                !idValid -> setStatusLocked(DiscordRpcStatus.INVALID_ID, null)
                suspended -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
                desired != null -> driveNeeded = true
                else -> setStatusLocked(DiscordRpcStatus.CLEARED, null)
            }
        }
        completeLifecycleChange(detach, driveAfter = driveNeeded)
    }

    fun setFocusBadgeRequested(enabled: Boolean) {
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed || focusBadge == enabled) return
            focusBadge = enabled
            if (!optIn || !idValid || suspended) return
            if (desired == null) return
            rejectedPayload = null
            driveNeeded = true
        }
        if (driveNeeded) drive()
    }

    fun onPlayback(sample: DiscordPlaybackSample?) {
        val active = sample?.takeIf { it.playing }
        if (active == null) {
            clearPlayback(suspendNow = false)
            return
        }
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed) return
            if (!optIn) {
                // Discard playback received while opted out; re-enabling requires a fresh eligible sample.
                desired = null
                frozenTimestamps = null
                frozenIncarnationKey = null
                transitionKey = null
                setStatusLocked(DiscordRpcStatus.OFF, null)
                return
            }
            playbackTransitionEpoch++
            pendingClearFailure = null
            val wasActive = desired != null
            desired = active
            val key = transitionKeyOf(active)
            if (key != transitionKey) {
                transitionKey = key
                retryAtMonoMs = null
                retryConsumedForTransition = false
                pendingSendAtMonoMs = null
                rejectedPayload = null
            }
            val incarnation = incarnationKeyOf(active)
            if (!wasActive || frozenIncarnationKey != incarnation) {
                frozenTimestamps = null
                frozenIncarnationKey = incarnation
            }
            val pipe = if (connection != null) activePipeIndex else null
            when {
                !idValid -> setStatusLocked(DiscordRpcStatus.INVALID_ID, pipe)
                suspended -> { }
                else -> driveNeeded = true
            }
        }
        if (driveNeeded) drive()
    }

    fun onPause() = clearPlayback(suspendNow = false)

    fun onStop() = clearPlayback(suspendNow = false)

    fun onRemoteTakeover() = clearPlayback(suspendNow = false)

    fun onSuspend() = clearPlayback(suspendNow = true)

    fun onResume() {
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed || !suspended) return
            lifecycleEpoch++
            suspended = false
            frozenTimestamps = null
            frozenIncarnationKey = null
            val pipe = if (connection != null) activePipeIndex else null
            when {
                !optIn -> setStatusLocked(DiscordRpcStatus.OFF, pipe)
                !idValid -> setStatusLocked(DiscordRpcStatus.INVALID_ID, pipe)
                else -> driveNeeded = true
            }
        }
        if (driveNeeded) drive()
    }

    /** Explicit Retry: resets the per-transition retry budget and attempts immediately. */
    fun retry() {
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed) return
            if (!optIn) {
                setStatusLocked(DiscordRpcStatus.OFF, if (connection != null) activePipeIndex else null)
                return
            }
            if (!idValid) {
                setStatusLocked(DiscordRpcStatus.INVALID_ID, if (connection != null) activePipeIndex else null)
                return
            }
            if (suspended) return
            lifecycleEpoch++
            retryAtMonoMs = null
            retryConsumedForTransition = false
            pendingSendAtMonoMs = null
            rejectedPayload = null
            awaitingRouteDecision = false
            forceConnectAttempt = false
            if (connection == null) {
                pendingIdleConnect = desired == null
                driveNeeded = true
            } else if (desired != null || shownActivity) {
                driveNeeded = true
            } else {
                setStatusLocked(DiscordRpcStatus.CONNECTED, activePipeIndex)
            }
        }
        if (driveNeeded) drive()
    }

    /** Executes a due retry or a due conflated activity update. */
    fun pump() {
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed || !optIn || !idValid || suspended) return
            val now = clock.monoMs
            val retryDue = retryAtMonoMs?.let { now >= it } == true
            if (retryDue) {
                retryAtMonoMs = null
                if (desired != null && connection == null) {
                    pendingIdleConnect = false
                    forceConnectAttempt = true
                    driveNeeded = true
                }
            }
            val pendingDue = pendingSendAtMonoMs?.let { clock.monoMs >= it } == true
            if (pendingDue) {
                pendingSendAtMonoMs = null
                if (desired != null && connection != null) driveNeeded = true
            }
        }
        if (driveNeeded) drive()
    }

    /** Delay until the next scheduled retry/pending send, or null when there is nothing to wake for. */
    fun nextWakeDelayMs(): Long? = synchronized(stateLock) {
        if (closed || !optIn || !idValid || suspended) return@synchronized null
        if (awaitingRouteDecision) return@synchronized null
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
        next
    }

    fun shutdown() {
        var detach: LifecycleDetach? = null
        synchronized(stateLock) {
            if (closed) return
            closed = true
            lifecycleEpoch++
            pendingClearFailure = null
            desired = null
            frozenTimestamps = null
            frozenIncarnationKey = null
            transitionKey = null
            suspended = false
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = false
            rejectedPayload = null
            awaitingRouteDecision = false
            pendingIdleConnect = false
            forceConnectAttempt = false
            detach = detachForLifecycleLocked()
            detach?.let {
                pendingRetirements.addLast(it)
                pendingLifecycleDetach = true
            }
            _state.value = DiscordRpcPublisherState(
                status = DiscordRpcStatus.OFF,
                pipeIndex = null,
                effectiveClientId = effectiveClientId,
            )
        }
        completeLifecycleChange(detach, driveAfter = false)
    }

    override fun close() = shutdown()

    private fun clearPlayback(suspendNow: Boolean) {
        var detach: LifecycleDetach? = null
        var cancelledWasConnection = false
        var driveNeeded = false
        synchronized(stateLock) {
            if (closed) return
            lifecycleEpoch++
            playbackTransitionEpoch++
            if (suspendNow) suspended = true
            desired = null
            frozenTimestamps = null
            frozenIncarnationKey = null
            transitionKey = null
            pendingSendAtMonoMs = null
            retryAtMonoMs = null
            retryConsumedForTransition = false
            rejectedPayload = null
            awaitingRouteDecision = false
            pendingIdleConnect = false
            forceConnectAttempt = false
            val active = activeIoConnection
            if (active != null) {
                cancelledWasConnection = connection === active
                detach = detachForLifecycleLocked()
                detach?.let {
                    pendingRetirements.addLast(it)
                    pendingLifecycleDetach = true
                }
            }
            val pipe = if (connection != null) activePipeIndex else null
            when {
                !optIn -> {
                    pendingClearFailure = null
                    setStatusLocked(DiscordRpcStatus.OFF, null)
                }
                !idValid -> {
                    pendingClearFailure = null
                    setStatusLocked(DiscordRpcStatus.INVALID_ID, null)
                }
                cancelledWasConnection -> {
                    pendingClearFailure = DiscordRpcStatus.NO_PIPE
                    setStatusLocked(DiscordRpcStatus.NO_PIPE, null)
                }
                connection != null && shownActivity -> {
                    pendingClearFailure = null
                    driveNeeded = true
                }
                else -> {
                    val failure = if (connection == null) pendingClearFailure else null
                    if (connection != null) pendingClearFailure = null
                    if (failure != null) {
                        setStatusLocked(failure, pipe)
                    } else {
                        setStatusLocked(DiscordRpcStatus.CLEARED, pipe)
                    }
                }
            }
        }
        if (detach != null) {
            completeLifecycleChange(detach, driveAfter = driveNeeded)
        } else if (driveNeeded) {
            drive()
        }
    }

    /**
     * Retires an old session before any replacement publication. Active connections are cancelled/closed
     * immediately; queued retirement work is drained by the single drive owner before any new enable/send.
     */
    private fun completeLifecycleChange(detach: LifecycleDetach?, driveAfter: Boolean) {
        if (detach == null) {
            if (driveAfter) drive()
            return
        }
        cancelDetachedActiveConnection(detach)
        requestDrive(forceRetirementDrain = true)
    }

    private fun cancelDetachedActiveConnection(detach: LifecycleDetach) {
        val conn = detach.cancelledConnection ?: return
        runCatching { conn.cancelPendingIo() }
        closeRaw(conn)
        if (detach.clearable == null) {
            detach.monitor?.let { monitor -> runCatching { monitor.stop() } }
        }
    }

    private fun detachConnections(detach: LifecycleDetach): List<DiscordRpcConnection> {
        val out = ArrayList<DiscordRpcConnection>(2)
        detach.cancelledConnection?.let { out += it }
        detach.clearable?.connection?.let { conn ->
            if (out.none { it === conn }) out += conn
        }
        return out
    }

    private fun detachRetired(detach: LifecycleDetach): Boolean =
        detachConnections(detach).all { it.isRetired() }

    /**
     * Applies queued detach work and removes an entry only after the transport reports actual native retirement.
     * If retirement is still pending after close(), an asynchronous waiter keeps the barrier and requests a new
     * drive once the handle/workspace is really retired, so lifecycle callers remain bounded.
     */
    private fun drainPendingRetirementsUnderIoLock(): Boolean {
        while (true) {
            val detach = synchronized(stateLock) {
                val first = pendingRetirements.firstOrNull()
                if (first == null) {
                    pendingLifecycleDetach = false
                    null
                } else {
                    first
                }
            } ?: return true
            if (!detach.applied) {
                applyLifecycleDetach(detach, attemptClear = true, sendCloseFrame = true)
                detach.applied = true
            }
            if (!detachRetired(detach)) {
                scheduleRetirementWatcher(detach)
                return false
            }
            synchronized(stateLock) {
                if (pendingRetirements.firstOrNull() === detach) pendingRetirements.removeFirst()
            }
        }
    }

    private fun scheduleRetirementWatcher(detach: LifecycleDetach) {
        val start = synchronized(stateLock) {
            if (detach.watcherStarted) {
                false
            } else {
                detach.watcherStarted = true
                true
            }
        }
        if (!start) return
        val connections = detachConnections(detach)
        val thread = Thread({
            while (connections.any { !it.isRetired() }) {
                for (conn in connections) {
                    if (!conn.isRetired()) runCatching { conn.awaitRetired(1_000L) }
                }
            }
            synchronized(stateLock) {
                if (pendingRetirements.firstOrNull() === detach) pendingRetirements.removeFirst()
            }
            requestDrive(forceRetirementDrain = true)
        }, "xmusic-discord-retirement-waiter")
        thread.isDaemon = true
        thread.start()
    }

    private fun drive() {
        requestDrive(forceRetirementDrain = false)
    }

    private fun requestDrive(forceRetirementDrain: Boolean) {
        if (closed && !forceRetirementDrain) return
        synchronized(driveStateLock) {
            if (driveOwner) {
                driveRequested = true
                return
            }
            driveOwner = true
        }
        runOwnedDriveLoop()
    }

    private fun runOwnedDriveLoop() {
        var released = false
        try {
            while (true) {
                synchronized(driveStateLock) { driveRequested = false }
                var blockedOnRetirement = false
                ioLock.lock()
                try {
                    val drained = drainPendingRetirementsUnderIoLock()
                    blockedOnRetirement = !drained
                    if (drained && !closed) {
                        runDrivePass()
                    }
                } finally {
                    ioLock.unlock()
                }
                if (!blockedOnRetirement) onDrivePassCompleteForTest?.invoke()
                val pendingRetirementReady = !blockedOnRetirement &&
                    synchronized(stateLock) { pendingRetirements.isNotEmpty() }
                val more = synchronized(driveStateLock) {
                    if (closed) {
                        if (pendingRetirementReady || driveRequested) {
                            true
                        } else {
                            driveOwner = false
                            released = true
                            false
                        }
                    } else if (driveRequested || pendingRetirementReady) {
                        true
                    } else {
                        driveOwner = false
                        released = true
                        false
                    }
                }
                if (!more) return
            }
        } finally {
            if (!released) {
                synchronized(driveStateLock) { driveOwner = false }
            }
        }
    }

    private fun runDrivePass() {
        var guard = 0
        while (guard++ < 8) {
            val action = synchronized(stateLock) {
                if (closed || !optIn || !idValid || pendingLifecycleDetach) null else nextActionLocked()
            } ?: break
            val progressed = when (action) {
                is IoAction.Connect -> performConnect(action)
                is IoAction.Send -> performSend(action)
                is IoAction.Clear -> performClear(action)
            }
            if (!progressed) break
        }
        val current = synchronized(stateLock) {
            val conn = connection
            if (conn != null && idleMonitor == null && !closed && optIn && idValid && !suspended &&
                activeIoConnection == null && !pendingLifecycleDetach
            ) {
                conn to connectionReceiver
            } else {
                null
            }
        }
        if (current != null) startIdleMonitor(current.first, current.second)
    }

    private fun nextActionLocked(): IoAction? {
        if (closed || !optIn || !idValid || pendingLifecycleDetach) return null
        val conn = connection
        if (conn != null && desired == null) {
            return if (shownActivity) IoAction.Clear(conn, lifecycleEpoch, playbackTransitionEpoch) else null
        }
        if (suspended) return null
        if (conn == null) {
            if (pendingIdleConnect) {
                val clientId = effectiveClientId ?: return null
                pendingIdleConnect = false
                forceConnectAttempt = false
                return IoAction.Connect(clientId, lifecycleEpoch, idleOnly = true)
            }
            val sample = desired ?: return null
            if (awaitingRouteDecision) {
                setStatusLocked(DiscordRpcStatus.CHOOSE_PIPE, null)
                return null
            }
            if (retryConsumedForTransition && !forceConnectAttempt) return null
            forceConnectAttempt = false
            val clientId = effectiveClientId ?: return null
            return IoAction.Connect(clientId, lifecycleEpoch, idleOnly = false)
        }
        val sample = desired ?: return null
        val clientId = effectiveClientId ?: return null
        val payload = buildPayloadLocked(sample, clientId)
        val now = clock.monoMs
        if (rejectedPayload == payload) {
            pendingSendAtMonoMs = null
            setStatusLocked(DiscordRpcStatus.REJECTED)
            return null
        }
        if (shownActivity && lastSentPayload == payload && lastSentAtMonoMs != NO_TIME &&
            now - lastSentAtMonoMs < IDENTICAL_SKIP_MS
        ) {
            pendingSendAtMonoMs = null
            setStatusLocked(DiscordRpcStatus.SENT)
            return null
        }
        if (lastActivityAttemptAtMonoMs != NO_TIME && now - lastActivityAttemptAtMonoMs < MIN_SEND_INTERVAL_MS) {
            val due = lastActivityAttemptAtMonoMs + MIN_SEND_INTERVAL_MS
            if (due > now) {
                pendingSendAtMonoMs = due
                return null
            }
        }
        pendingSendAtMonoMs = null
        return IoAction.Send(conn, payload, clientId, lifecycleEpoch)
    }

    private fun buildPayloadLocked(sample: DiscordPlaybackSample, clientId: String): JsonObject {
        val incarnation = incarnationKeyOf(sample)
        if (frozenIncarnationKey != incarnation) {
            frozenIncarnationKey = incarnation
            frozenTimestamps = null
        }
        val duration = sample.durationMs?.takeIf { it > 0L }
        if (duration == null) {
            frozenTimestamps = null
        } else if (frozenTimestamps == null) {
            val position = sample.positionMs.coerceAtLeast(0L)
            val start = Math.floorDiv(sample.sampledAtUtcMs - position, 1000L)
            frozenTimestamps = start to (start + duration / 1000L)
        }
        return DiscordPresencePayloadBuilder.buildActivity(sample, clientId, focusBadge, frozenTimestamps)
    }

    private fun performConnect(action: IoAction.Connect): Boolean {
        val initialValid = synchronized(stateLock) { isConnectEpochValidLocked(action) }
        if (!initialValid) return false
        val observation = try {
            pipeSource.observe()
        } catch (_: Throwable) {
            DiscordPipeObservation(emptyList(), complete = false)
        }
        val scan = DiscordPipeRules.parseAndSort(observation.names)
        val explicitSelection = synchronized(stateLock) {
            if (!isConnectEpochValidLocked(action)) return false
            selectedPipeIndex
        }
        val clientEvidence = if (explicitSelection == null) {
            queryRunningDiscordClients()
        } else {
            RunningClientEvidence(complete = true, distinctClients = 0, unique = null)
        }
        val runningClients = if (clientEvidence.complete) clientEvidence.distinctClients else null
        val selectionWithExpected = synchronized(stateLock) {
            if (!isConnectEpochValidLocked(action)) {
                null
            } else {
                val selected = DiscordRpcPipeSelector.select(
                    discovered = scan.indices,
                    selectedIndex = selectedPipeIndex,
                    automaticRoutingConfirmed = automaticRoutingConfirmed,
                    truncated = scan.truncated,
                    runningClientCount = runningClients,
                    evidenceComplete = observation.complete && clientEvidence.complete,
                )
                val expected = if (selected is DiscordRpcPipeSelection.Selected && selectedPipeIndex == null) {
                    clientEvidence.unique
                } else {
                    null
                }
                selected to expected
            }
        } ?: return false
        val selection = selectionWithExpected.first
        val expectedClient = selectionWithExpected.second
        when (selection) {
            DiscordRpcPipeSelection.None -> {
                synchronized(stateLock) {
                    if (isConnectEpochValidLocked(action)) failConnectLocked(DiscordRpcStatus.NO_PIPE, autoRetry = true)
                }
                return false
            }
            DiscordRpcPipeSelection.Choose -> {
                synchronized(stateLock) {
                    if (isConnectEpochValidLocked(action)) {
                        pendingSendAtMonoMs = null
                        retryAtMonoMs = null
                        awaitingRouteDecision = true
                        setStatusLocked(DiscordRpcStatus.CHOOSE_PIPE, null)
                    }
                }
                return false
            }
            is DiscordRpcPipeSelection.Selected -> {
                val connectingAllowed = synchronized(stateLock) {
                    if (!isConnectEpochValidLocked(action)) {
                        false
                    } else {
                        setStatusLocked(DiscordRpcStatus.CONNECTING, null)
                        true
                    }
                }
                if (!connectingAllowed) return false
                val conn = try {
                    transport.open(selection.index)
                } catch (_: DiscordRpcTimeoutException) {
                    synchronized(stateLock) {
                        if (isConnectEpochValidLocked(action)) failConnectLocked(DiscordRpcStatus.TIMEOUT, autoRetry = true)
                    }
                    return false
                } catch (_: Throwable) {
                    synchronized(stateLock) {
                        if (isConnectEpochValidLocked(action)) failConnectLocked(DiscordRpcStatus.NO_PIPE, autoRetry = true)
                    }
                    return false
                }
                val registered = synchronized(stateLock) {
                    if (!isConnectEpochValidLocked(action)) {
                        false
                    } else {
                        activeIoConnection = conn
                        true
                    }
                }
                if (!registered) {
                    closeRaw(conn)
                    return false
                }
                try {
                    val peer = verifyNewPeer(conn)
                    if (peer == null) {
                        synchronized(stateLock) {
                            if (activeIoConnection === conn) activeIoConnection = null
                            if (isConnectEpochValidLocked(action)) {
                                pendingSendAtMonoMs = null
                                retryAtMonoMs = null
                                retryConsumedForTransition = true
                                setStatusLocked(DiscordRpcStatus.PEER_UNKNOWN, null)
                            }
                        }
                        closeRaw(conn)
                        return false
                    }
                    if (expectedClient != null && !matchesObservedClient(peer, expectedClient)) {
                        synchronized(stateLock) {
                            if (activeIoConnection === conn) activeIoConnection = null
                            if (isConnectEpochValidLocked(action)) {
                                pendingSendAtMonoMs = null
                                retryAtMonoMs = null
                                awaitingRouteDecision = true
                                setStatusLocked(DiscordRpcStatus.CHOOSE_PIPE, null)
                            }
                        }
                        closeRaw(conn)
                        return false
                    }
                    val receiver = ConnectionReceiveState()
                    val handshake = performHandshake(conn, receiver, action)
                    var ready = false
                    synchronized(stateLock) {
                        if (activeIoConnection === conn) activeIoConnection = null
                        if (isConnectEpochValidLocked(action)) {
                            when (handshake) {
                                HandshakeResult.Ready -> {
                                    connection = conn
                                    connectionReceiver = receiver
                                    connectedPeer = peer
                                    connectedClientId = action.clientId
                                    activePipeIndex = selection.index
                                    shownActivity = false
                                    lastSentPayload = null
                                    pendingSendAtMonoMs = null
                                    rejectedPayload = null
                                    retryAtMonoMs = null
                                    awaitingRouteDecision = false
                                    setStatusLocked(DiscordRpcStatus.CONNECTED)
                                    ready = true
                                }
                                HandshakeResult.Timeout -> failConnectLocked(DiscordRpcStatus.TIMEOUT, autoRetry = true)
                                HandshakeResult.Rejected -> failConnectLocked(DiscordRpcStatus.REJECTED, autoRetry = false)
                                HandshakeResult.Closed -> failConnectLocked(DiscordRpcStatus.NO_PIPE, autoRetry = true)
                                HandshakeResult.Cancelled -> { }
                            }
                        }
                    }
                    if (!ready) {
                        closeRaw(conn)
                        return false
                    }
                    return true
                } catch (_: Throwable) {
                    synchronized(stateLock) {
                        if (activeIoConnection === conn) activeIoConnection = null
                    }
                    closeRaw(conn)
                    return false
                }
            }
        }
        return false
    }

    private fun isConnectEpochValidLocked(action: IoAction.Connect): Boolean {
        if (closed || !optIn || !idValid || suspended) return false
        if (pendingLifecycleDetach) return false
        if (lifecycleEpoch != action.epoch) return false
        if (connection != null) return false
        if (effectiveClientId != action.clientId) return false
        if (awaitingRouteDecision) return false
        if (action.idleOnly) return true
        return desired != null
    }

    private fun failConnectLocked(status: DiscordRpcStatus, autoRetry: Boolean) {
        pendingSendAtMonoMs = null
        setStatusLocked(status, null)
        if (autoRetry && desired != null && !retryConsumedForTransition) {
            retryConsumedForTransition = true
            retryAtMonoMs = clock.monoMs + CONNECT_RETRY_DELAY_MS
        } else {
            retryConsumedForTransition = true
            retryAtMonoMs = null
        }
    }

    private data class VerifiedDiscordClient(
        val pids: MutableSet<Long>,
        val normalizedPath: String,
        val installRoot: String,
        val sessionId: Int,
        val image: DiscordVerifiedImage,
    )

    private data class RunningClientEvidence(
        val complete: Boolean,
        val distinctClients: Int,
        val unique: VerifiedDiscordClient?,
    )

    private fun queryRunningDiscordClients(): RunningClientEvidence {
        val currentSession = try {
            peerSource.currentSessionId()
        } catch (_: Throwable) {
            null
        } ?: return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
        val snapshot = try {
            processSource.snapshotComplete()
        } catch (_: Throwable) {
            return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
        }
        if (!snapshot.complete) {
            return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
        }
        val clients = LinkedHashMap<String, VerifiedDiscordClient>()
        for (process in snapshot.processes) {
            if (process.pid <= 0L) continue
            val raw = process.imagePath?.trim().orEmpty()
            val rawBasename = raw.substringAfterLast('\\').substringAfterLast('/').trim()
            val declared = process.name.trim().lowercase(Locale.ROOT)
            val rawBaseLower = rawBasename.lowercase(Locale.ROOT)
            if (declared.isNotEmpty() && rawBaseLower.isNotEmpty() && declared != rawBaseLower) {
                // Contradictory Toolhelp/image basenames must never let one source silently hide the other.
                return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            }
            val name = if (declared.isNotEmpty()) declared else rawBaseLower
            if (name.isEmpty()) return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            if (name !in DISCORD_CLIENT_IMAGES) continue
            if (raw.isEmpty()) return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            val normalized = DiscordPeerPolicy.normalizeImagePath(raw)
                ?: return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            val layoutRoot = DiscordPeerPolicy.layoutInstallRoot(normalized)
                ?: return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            val image = try {
                imageVerifier.verify(raw)
            } catch (_: Throwable) {
                null
            } ?: return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            val verifiedRoot = DiscordPeerPolicy.normalizeImagePath(image.installRoot)
                ?: return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            if (verifiedRoot != layoutRoot) {
                return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            }
            val session = process.sessionId
                ?: return RunningClientEvidence(complete = false, distinctClients = 0, unique = null)
            if (session != currentSession) continue
            val identity = image.executableIdentity
            val key = "$normalized|${identity.volumeSerial}|${identity.fileIndexHigh}|${identity.fileIndexLow}|${identity.fileSize}"
            val existing = clients[key]
            if (existing != null) {
                existing.pids += process.pid
            } else {
                clients[key] = VerifiedDiscordClient(
                    pids = linkedSetOf(process.pid),
                    normalizedPath = normalized,
                    installRoot = verifiedRoot,
                    sessionId = session,
                    image = image,
                )
                if (clients.size > 1) {
                    return RunningClientEvidence(complete = true, distinctClients = clients.size, unique = null)
                }
            }
        }
        return RunningClientEvidence(complete = true, distinctClients = clients.size, unique = clients.values.firstOrNull())
    }

    private fun matchesObservedClient(peer: DiscordPeerIdentity, client: VerifiedDiscordClient): Boolean {
        if (peer.pid !in client.pids) return false
        val peerPath = peer.executablePath?.let { DiscordPeerPolicy.normalizeImagePath(it) } ?: return false
        if (peerPath != client.normalizedPath) return false
        val peerRoot = peer.verifiedInstallRoot?.let { DiscordPeerPolicy.normalizeImagePath(it) } ?: return false
        if (peerRoot != client.installRoot) return false
        if (peer.sessionId != client.sessionId) return false
        if (peer.imageTrust != client.image.trust) return false
        if (peer.signer != client.image.signer) return false
        return peer.executableIdentity == client.image.executableIdentity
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
        val hostPath = synchronized(stateLock) { hostInstallPath }
        val identity = try {
            peerSource.lookup(serverPid)
        } catch (_: Throwable) {
            null
        }
        if (identity != null && identity.pid != serverPid) return null
        val verification = DiscordPeerPolicy.verify(identity, session, hostPath, selfPid)
        return (verification as? DiscordPeerVerification.Approved)?.identity
    }

    private fun verifyConnectedPeerFor(conn: DiscordRpcConnection): Boolean {
        var stored: DiscordPeerIdentity? = null
        var hostPath: String? = null
        synchronized(stateLock) {
            if (connection !== conn) return false
            stored = connectedPeer
            hostPath = hostInstallPath
        }
        val storedPeer = stored ?: return false
        val serverPid = try {
            conn.serverProcessId()
        } catch (_: Throwable) {
            null
        } ?: return false
        if (serverPid != storedPeer.pid) return false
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
        if (identity != null && identity.pid != serverPid) return false
        val verification = DiscordPeerPolicy.verify(identity, session, hostPath, selfPid)
        val fresh = (verification as? DiscordPeerVerification.Approved)?.identity ?: return false
        return DiscordPeerPolicy.sameIncarnation(storedPeer, fresh)
    }

    private fun performHandshake(
        conn: DiscordRpcConnection,
        receiver: ConnectionReceiveState,
        action: IoAction.Connect,
    ): HandshakeResult {
        val deadline = clock.monoMs + DiscordRpcProtocol.HANDSHAKE_TIMEOUT_MS
        val frame = try {
            DiscordRpcProtocol.buildHandshake(action.clientId)
        } catch (_: Throwable) {
            return HandshakeResult.Rejected
        }
        val bytes = try {
            DiscordRpcProtocol.encodeFrame(frame)
        } catch (_: Throwable) {
            return HandshakeResult.Rejected
        }
        if (!synchronized(stateLock) { isConnectEpochValidLocked(action) }) return HandshakeResult.Cancelled
        try {
            conn.writeAll(bytes, remainingMs(deadline))
        } catch (_: DiscordRpcTimeoutException) {
            return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                HandshakeResult.Timeout
            } else {
                HandshakeResult.Cancelled
            }
        } catch (_: Throwable) {
            return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                HandshakeResult.Closed
            } else {
                HandshakeResult.Cancelled
            }
        }
        while (true) {
            if (!synchronized(stateLock) { isConnectEpochValidLocked(action) }) return HandshakeResult.Cancelled
            when (val read = readFrame(conn, receiver, deadline)) {
                FrameRead.Timeout -> return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                    HandshakeResult.Timeout
                } else {
                    HandshakeResult.Cancelled
                }
                FrameRead.Closed -> return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                    HandshakeResult.Closed
                } else {
                    HandshakeResult.Cancelled
                }
                FrameRead.BadFrame -> return HandshakeResult.Rejected
                is FrameRead.Frame -> {
                    if (clock.monoMs >= deadline) {
                        return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                            HandshakeResult.Timeout
                        } else {
                            HandshakeResult.Cancelled
                        }
                    }
                    val received = read.frame
                    when (received.opcode) {
                        DiscordRpcProtocol.OP_PING -> {
                            try {
                                val pong = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildPong(received.payload))
                                if (!synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                                    return HandshakeResult.Cancelled
                                }
                                conn.writeAll(pong, remainingMs(deadline))
                            } catch (_: DiscordRpcTimeoutException) {
                                return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                                    HandshakeResult.Timeout
                                } else {
                                    HandshakeResult.Cancelled
                                }
                            } catch (_: Throwable) {
                                return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                                    HandshakeResult.Closed
                                } else {
                                    HandshakeResult.Cancelled
                                }
                            }
                        }
                        DiscordRpcProtocol.OP_PONG -> { }
                        DiscordRpcProtocol.OP_CLOSE -> return HandshakeResult.Rejected
                        DiscordRpcProtocol.OP_FRAME -> {
                            val envelope = DiscordRpcProtocol.parseEnvelope(received.payload)
                                ?: return HandshakeResult.Rejected
                            if (envelope.hasError || envelope.success == false || envelope.evt == "ERROR") {
                                return HandshakeResult.Rejected
                            }
                            if (envelope.evt == "READY") {
                                if (envelope.cmd == "DISPATCH" && envelope.nonce == null) {
                                    if (clock.monoMs >= deadline) {
                                        return if (synchronized(stateLock) { isConnectEpochValidLocked(action) }) {
                                            HandshakeResult.Timeout
                                        } else {
                                            HandshakeResult.Cancelled
                                        }
                                    }
                                    return HandshakeResult.Ready
                                }
                                return HandshakeResult.Rejected
                            }
                        }
                        else -> return HandshakeResult.Rejected
                    }
                }
            }
        }
    }

    private fun performSend(action: IoAction.Send): Boolean {
        val conn = action.connection
        val started = synchronized(stateLock) {
            if (closed || !optIn || !idValid || suspended || pendingLifecycleDetach) {
                false
            } else if (lifecycleEpoch != action.epoch || connection !== conn ||
                effectiveClientId != action.clientId
            ) {
                false
            } else if (activeIoConnection != null) {
                false
            } else {
                activeIoConnection = conn
                true
            }
        }
        if (!started) return false
        try {
            if (!stopIdleMonitorFor(conn)) {
                handleMonitorStopFailure(conn)
                return false
            }
            val receiver = synchronized(stateLock) {
                if (connection !== conn) return false
                connectionReceiver ?: ConnectionReceiveState().also { connectionReceiver = it }
            }
            val deadline = clock.monoMs + DiscordRpcProtocol.REQUEST_TIMEOUT_MS
            when (drainBufferedFrames(conn, receiver, deadline)) {
                BufferedDrainResult.OK -> { }
                BufferedDrainResult.TIMEOUT -> {
                    applyConnectionLoss(conn, DiscordRpcStatus.TIMEOUT, corrupt = false)
                    return false
                }
                BufferedDrainResult.CLOSED -> {
                    applyConnectionLoss(conn, DiscordRpcStatus.NO_PIPE, corrupt = false)
                    return false
                }
                BufferedDrainResult.CORRUPT -> {
                    applyConnectionLoss(conn, DiscordRpcStatus.REJECTED, corrupt = true)
                    return false
                }
            }
            if (!verifyConnectedPeerFor(conn)) {
                var snap: DetachedConnectionState? = null
                synchronized(stateLock) {
                    if (activeIoConnection === conn) activeIoConnection = null
                    if (connection === conn) {
                        val hadShownActivity = shownActivity
                        snap = detachPutConnectionLocked()
                        pendingSendAtMonoMs = null
                        retryAtMonoMs = null
                        retryConsumedForTransition = true
                        if (hadShownActivity) pendingClearFailure = DiscordRpcStatus.PEER_UNKNOWN
                        setStatusLocked(DiscordRpcStatus.PEER_UNKNOWN, null)
                    }
                }
                closeDetachedWithoutClear(snap)
                return false
            }
            val nonce = nextNonce()
            val frame = DiscordRpcProtocol.buildSetActivity(pid = selfPid, activity = action.payload, nonce = nonce)
            val bytes = DiscordRpcProtocol.encodeFrame(frame)
            val allowed = synchronized(stateLock) {
                if (closed || !optIn || !idValid || suspended || pendingLifecycleDetach) {
                    false
                } else if (lifecycleEpoch != action.epoch || connection !== conn ||
                    effectiveClientId != action.clientId
                ) {
                    false
                } else if (desired == null) {
                    false
                } else {
                    val current = buildPayloadLocked(desired!!, action.clientId)
                    if (current != action.payload) {
                        false
                    } else {
                        lastActivityAttemptAtMonoMs = clock.monoMs
                        true
                    }
                }
            }
            if (!allowed) return false
            try {
                conn.writeAll(bytes, remainingMs(deadline))
            } catch (_: DiscordRpcTimeoutException) {
                applyConnectionLoss(conn, DiscordRpcStatus.TIMEOUT, corrupt = false)
                return false
            } catch (_: Throwable) {
                applyConnectionLoss(conn, DiscordRpcStatus.NO_PIPE, corrupt = false)
                return false
            }
            val outcome = awaitResponse(conn, receiver, nonce, deadline) {
                synchronized(stateLock) { closed || connection !== conn || !optIn || suspended }
            }
            when (outcome) {
                RequestOutcome.Acked -> {
                    synchronized(stateLock) {
                        if (connection === conn && !closed) {
                            lastSentPayload = action.payload
                            lastSentAtMonoMs = clock.monoMs
                            shownActivity = true
                            rejectedPayload = null
                            pendingSendAtMonoMs = null
                            pendingClearFailure = null
                            if (lifecycleEpoch == action.epoch && optIn && idValid && !suspended && desired != null) {
                                setStatusLocked(DiscordRpcStatus.SENT)
                            }
                        }
                    }
                }
                RequestOutcome.Rejected -> {
                    synchronized(stateLock) {
                        if (connection === conn && !closed) {
                            pendingSendAtMonoMs = null
                            rejectedPayload = action.payload
                            if (lifecycleEpoch == action.epoch && desired != null) {
                                setStatusLocked(DiscordRpcStatus.REJECTED)
                            }
                        }
                    }
                }
                RequestOutcome.Timeout -> applyConnectionLoss(conn, DiscordRpcStatus.TIMEOUT, corrupt = false)
                RequestOutcome.Closed -> applyConnectionLoss(conn, DiscordRpcStatus.NO_PIPE, corrupt = false)
                RequestOutcome.Corrupt -> applyConnectionLoss(conn, DiscordRpcStatus.REJECTED, corrupt = true)
                RequestOutcome.Cancelled -> { }
            }
            return outcome == RequestOutcome.Acked || outcome == RequestOutcome.Rejected
        } finally {
            synchronized(stateLock) {
                if (activeIoConnection === conn) activeIoConnection = null
            }
        }
    }

    private fun performClear(action: IoAction.Clear): Boolean {
        val conn = action.connection
        val transitionEpoch = action.transitionEpoch
        val started = synchronized(stateLock) {
            if (closed || connection !== conn) {
                false
            } else if (activeIoConnection != null) {
                false
            } else {
                activeIoConnection = conn
                true
            }
        }
        if (!started) return false
        try {
            if (!stopIdleMonitorFor(conn)) {
                handleMonitorStopFailure(conn)
                return false
            }
            val receiver = synchronized(stateLock) {
                if (connection !== conn) return false
                connectionReceiver ?: ConnectionReceiveState().also { connectionReceiver = it }
            }
            val deadline = clock.monoMs + DiscordRpcProtocol.REQUEST_TIMEOUT_MS
            when (drainBufferedFrames(conn, receiver, deadline)) {
                BufferedDrainResult.OK -> { }
                BufferedDrainResult.TIMEOUT -> {
                    applyClearFailure(conn, DiscordRpcStatus.TIMEOUT, transitionEpoch)
                    return false
                }
                BufferedDrainResult.CLOSED -> {
                    applyClearFailure(conn, DiscordRpcStatus.NO_PIPE, transitionEpoch)
                    return false
                }
                BufferedDrainResult.CORRUPT -> {
                    applyConnectionLoss(conn, DiscordRpcStatus.REJECTED, corrupt = true)
                    return false
                }
            }
            val nonce = nextNonce()
            val frame = DiscordRpcProtocol.buildSetActivityClear(selfPid, nonce)
            val bytes = DiscordRpcProtocol.encodeFrame(frame)
            val allowed = synchronized(stateLock) {
                if (closed || connection !== conn) {
                    false
                } else {
                    pendingSendAtMonoMs = null
                    lastActivityAttemptAtMonoMs = clock.monoMs
                    true
                }
            }
            if (!allowed) return false
            try {
                conn.writeAll(bytes, remainingMs(deadline))
            } catch (_: DiscordRpcTimeoutException) {
                applyClearFailure(conn, DiscordRpcStatus.TIMEOUT, transitionEpoch)
                return false
            } catch (_: Throwable) {
                applyClearFailure(conn, DiscordRpcStatus.NO_PIPE, transitionEpoch)
                return false
            }
            val outcome = awaitResponse(conn, receiver, nonce, deadline) {
                synchronized(stateLock) { closed || connection !== conn }
            }
            when (outcome) {
                RequestOutcome.Acked -> {
                    synchronized(stateLock) {
                        if (connection === conn) {
                            shownActivity = false
                            lastSentPayload = null
                            lastSentAtMonoMs = clock.monoMs
                            rejectedPayload = null
                            pendingClearFailure = null
                            if (desired == null) setStatusLocked(DiscordRpcStatus.CLEARED)
                        }
                    }
                    return true
                }
                RequestOutcome.Rejected -> {
                    applyClearFailure(conn, DiscordRpcStatus.REJECTED, transitionEpoch)
                    return false
                }
                RequestOutcome.Timeout -> {
                    applyClearFailure(conn, DiscordRpcStatus.TIMEOUT, transitionEpoch)
                    return false
                }
                RequestOutcome.Closed -> {
                    applyClearFailure(conn, DiscordRpcStatus.NO_PIPE, transitionEpoch)
                    return false
                }
                RequestOutcome.Corrupt -> {
                    applyConnectionLoss(conn, DiscordRpcStatus.REJECTED, corrupt = true)
                    return false
                }
                RequestOutcome.Cancelled -> return false
            }
            return false
        } finally {
            synchronized(stateLock) {
                if (activeIoConnection === conn) activeIoConnection = null
            }
        }
    }

    private enum class BufferedDrainResult { OK, TIMEOUT, CLOSED, CORRUPT }

    private fun drainBufferedFrames(
        conn: DiscordRpcConnection,
        receiver: ConnectionReceiveState,
        deadlineMonoMs: Long,
    ): BufferedDrainResult {
        while (true) {
            when (receiver.terminal()) {
                ReceiveTerminal.CLOSE -> return BufferedDrainResult.CLOSED
                ReceiveTerminal.CORRUPT -> return BufferedDrainResult.CORRUPT
                null -> { }
            }
            val frame = receiver.pollFrame() ?: return BufferedDrainResult.OK
            when (frame.opcode) {
                DiscordRpcProtocol.OP_PING -> {
                    try {
                        val pong = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildPong(frame.payload))
                        conn.writeAll(pong, remainingMs(deadlineMonoMs))
                    } catch (_: DiscordRpcTimeoutException) {
                        return BufferedDrainResult.TIMEOUT
                    } catch (_: Throwable) {
                        return BufferedDrainResult.CLOSED
                    }
                }
                DiscordRpcProtocol.OP_PONG -> { }
                DiscordRpcProtocol.OP_CLOSE -> return BufferedDrainResult.CLOSED
                DiscordRpcProtocol.OP_FRAME -> {
                    if (DiscordRpcProtocol.parseEnvelope(frame.payload) == null) {
                        return BufferedDrainResult.CORRUPT
                    }
                }
                else -> return BufferedDrainResult.CORRUPT
            }
        }
    }

    private fun awaitResponse(
        conn: DiscordRpcConnection,
        receiver: ConnectionReceiveState,
        nonce: String,
        deadlineMonoMs: Long,
        isCancelled: () -> Boolean,
    ): RequestOutcome {
        while (true) {
            if (isCancelled()) return RequestOutcome.Cancelled
            if (clock.monoMs >= deadlineMonoMs) return RequestOutcome.Timeout
            when (val read = readFrame(conn, receiver, deadlineMonoMs)) {
                FrameRead.Timeout -> return if (isCancelled()) RequestOutcome.Cancelled else RequestOutcome.Timeout
                FrameRead.Closed -> return if (isCancelled()) RequestOutcome.Cancelled else RequestOutcome.Closed
                FrameRead.BadFrame -> return RequestOutcome.Corrupt
                is FrameRead.Frame -> {
                    if (isCancelled()) return RequestOutcome.Cancelled
                    if (clock.monoMs >= deadlineMonoMs) return RequestOutcome.Timeout
                    val frame = read.frame
                    when (frame.opcode) {
                        DiscordRpcProtocol.OP_PING -> {
                            try {
                                val pong = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildPong(frame.payload))
                                if (isCancelled()) return RequestOutcome.Cancelled
                                conn.writeAll(pong, remainingMs(deadlineMonoMs))
                            } catch (_: DiscordRpcTimeoutException) {
                                return if (isCancelled()) RequestOutcome.Cancelled else RequestOutcome.Timeout
                            } catch (_: Throwable) {
                                return if (isCancelled()) RequestOutcome.Cancelled else RequestOutcome.Closed
                            }
                        }
                        DiscordRpcProtocol.OP_PONG -> { }
                        DiscordRpcProtocol.OP_CLOSE -> {
                            return if (isCancelled()) RequestOutcome.Cancelled else RequestOutcome.Closed
                        }
                        DiscordRpcProtocol.OP_FRAME -> {
                            val envelope = DiscordRpcProtocol.parseEnvelope(frame.payload)
                                ?: return RequestOutcome.Corrupt
                            if (clock.monoMs >= deadlineMonoMs) return RequestOutcome.Timeout
                            if (envelope.evt == "ERROR" || envelope.hasError || envelope.success == false) {
                                if (envelope.nonce == null || envelope.nonce != nonce) continue
                                if (envelope.cmd != null && envelope.cmd != "SET_ACTIVITY") {
                                    return RequestOutcome.Corrupt
                                }
                                if (clock.monoMs >= deadlineMonoMs) return RequestOutcome.Timeout
                                return RequestOutcome.Rejected
                            }
                            if (envelope.nonce == null || envelope.nonce != nonce) continue
                            if (envelope.cmd != "SET_ACTIVITY" || envelope.evt != null) {
                                return RequestOutcome.Corrupt
                            }
                            if (clock.monoMs >= deadlineMonoMs) return RequestOutcome.Timeout
                            return RequestOutcome.Acked
                        }
                        else -> return RequestOutcome.Corrupt
                    }
                }
            }
        }
    }

    private fun readFrame(
        conn: DiscordRpcConnection,
        receiver: ConnectionReceiveState,
        deadlineMonoMs: Long,
    ): FrameRead {
        if (clock.monoMs >= deadlineMonoMs) return FrameRead.Timeout
        when (receiver.terminal()) {
            ReceiveTerminal.CLOSE -> return FrameRead.Closed
            ReceiveTerminal.CORRUPT -> return FrameRead.BadFrame
            null -> { }
        }
        receiver.pollFrame()?.let {
            return if (clock.monoMs >= deadlineMonoMs) FrameRead.Timeout else FrameRead.Frame(it)
        }
        if (receiver.hasPartialFrame()) {
            return readPartialFrame(conn, receiver, deadlineMonoMs)
        }
        val headerBytes = try {
            conn.readExact(DiscordRpcProtocol.HEADER_BYTES, remainingMs(deadlineMonoMs))
        } catch (_: DiscordRpcTimeoutException) {
            return FrameRead.Timeout
        } catch (_: Throwable) {
            return FrameRead.Closed
        }
        if (clock.monoMs >= deadlineMonoMs) return FrameRead.Timeout
        val header = try {
            DiscordRpcProtocol.decodeHeader(headerBytes)
        } catch (_: Throwable) {
            return FrameRead.BadFrame
        }
        try {
            receiver.feedChunk(headerBytes)
        } catch (_: Throwable) {
            return FrameRead.BadFrame
        }
        if (header.length > 0) {
            val payloadBytes = try {
                conn.readExact(header.length, remainingMs(deadlineMonoMs))
            } catch (_: DiscordRpcTimeoutException) {
                return FrameRead.Timeout
            } catch (_: Throwable) {
                return FrameRead.Closed
            }
            if (clock.monoMs >= deadlineMonoMs) return FrameRead.Timeout
            try {
                receiver.feedChunk(payloadBytes)
            } catch (_: Throwable) {
                return FrameRead.BadFrame
            }
        }
        if (clock.monoMs >= deadlineMonoMs) return FrameRead.Timeout
        return receiver.pollFrame()?.let { FrameRead.Frame(it) } ?: FrameRead.BadFrame
    }

    private fun readPartialFrame(
        conn: DiscordRpcConnection,
        receiver: ConnectionReceiveState,
        deadlineMonoMs: Long,
    ): FrameRead {
        while (true) {
            when (receiver.terminal()) {
                ReceiveTerminal.CLOSE -> return FrameRead.Closed
                ReceiveTerminal.CORRUPT -> return FrameRead.BadFrame
                null -> { }
            }
            receiver.pollFrame()?.let {
                return if (clock.monoMs >= deadlineMonoMs) FrameRead.Timeout else FrameRead.Frame(it)
            }
            val remaining = try {
                remainingMs(deadlineMonoMs)
            } catch (_: DiscordRpcTimeoutException) {
                return FrameRead.Timeout
            }
            val chunk = try {
                conn.readSome(4096, remaining)
            } catch (_: DiscordRpcTimeoutException) {
                return FrameRead.Timeout
            } catch (_: Throwable) {
                return FrameRead.Closed
            }
            if (clock.monoMs >= deadlineMonoMs) return FrameRead.Timeout
            if (chunk.isEmpty()) return FrameRead.Timeout
            try {
                receiver.feedChunk(chunk)
            } catch (_: Throwable) {
                return FrameRead.BadFrame
            }
        }
    }

    private fun applyConnectionLoss(conn: DiscordRpcConnection, status: DiscordRpcStatus, corrupt: Boolean) {
        var snap: DetachedConnectionState? = null
        synchronized(stateLock) {
            if (connection === conn) {
                snap = detachPutConnectionLocked()
                pendingSendAtMonoMs = null
                if (corrupt) {
                    retryAtMonoMs = null
                    retryConsumedForTransition = true
                    pendingClearFailure = DiscordRpcStatus.REJECTED
                    setStatusLocked(DiscordRpcStatus.REJECTED, null)
                } else {
                    pendingClearFailure = status
                    setStatusLocked(status, null)
                    scheduleLostSessionRetryLocked()
                }
            } else if (activeIoConnection === conn) {
                activeIoConnection = null
            }
        }
        closeDetachedWithoutClear(snap)
    }

    private fun applyClearFailure(conn: DiscordRpcConnection, status: DiscordRpcStatus, originatingTransition: Long) {
        var snap: DetachedConnectionState? = null
        synchronized(stateLock) {
            if (connection === conn) {
                val newerTransition = playbackTransitionEpoch != originatingTransition
                snap = detachPutConnectionLocked()
                pendingClearFailure = status
                setStatusLocked(status, null)
                if (!newerTransition) {
                    // Only the transition that originated this clear loses its retry eligibility.
                    retryAtMonoMs = null
                    retryConsumedForTransition = true
                }
            } else if (activeIoConnection === conn) {
                activeIoConnection = null
            }
        }
        closeDetachedWithoutClear(snap)
    }

    private fun handleMonitorStopFailure(conn: DiscordRpcConnection) {
        var snap: DetachedConnectionState? = null
        synchronized(stateLock) {
            if (activeIoConnection === conn) activeIoConnection = null
            if (connection === conn) {
                snap = detachPutConnectionLocked()
                pendingSendAtMonoMs = null
                pendingClearFailure = DiscordRpcStatus.NO_PIPE
                if (!closed && optIn && idValid && !suspended) {
                    setStatusLocked(DiscordRpcStatus.NO_PIPE, null)
                    scheduleLostSessionRetryLocked()
                }
            }
        }
        closeDetachedWithoutClear(snap)
    }

    private fun scheduleLostSessionRetryLocked() {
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

    private fun stopIdleMonitorFor(conn: DiscordRpcConnection): Boolean {
        var monitor: IdleReceiveMonitor? = null
        synchronized(stateLock) {
            val current = idleMonitor
            if (current != null && current.connection === conn) {
                idleMonitor = null
                monitor = current
            }
        }
        val running = monitor ?: return true
        return running.stop()
    }

    private fun startIdleMonitor(conn: DiscordRpcConnection, receiver: ConnectionReceiveState?) {
        var monitorToStart: IdleReceiveMonitor? = null
        synchronized(stateLock) {
            if (closed || connection !== conn || idleMonitor != null) return
            val shared = receiver ?: connectionReceiver ?: ConnectionReceiveState().also { connectionReceiver = it }
            val monitor = IdleReceiveMonitor(conn, shared, onLost = { corrupt -> onIdleSessionLost(conn, corrupt) })
            configureMonitorForTest?.invoke(monitor)
            idleMonitor = monitor
            monitorToStart = monitor
        }
        monitorToStart?.start()
    }

    private fun onIdleSessionLost(conn: DiscordRpcConnection, corrupt: Boolean) {
        synchronized(stateLock) {
            val monitor = idleMonitor
            if (monitor != null && monitor.connection === conn) idleMonitor = null
            if (connection === conn) {
                detachPutConnectionLocked()
                if (activeIoConnection === conn) activeIoConnection = null
                closeRaw(conn)
                pendingClearFailure = if (corrupt) DiscordRpcStatus.REJECTED else DiscordRpcStatus.NO_PIPE
                if (!closed && optIn && idValid && !suspended) {
                    pendingSendAtMonoMs = null
                    if (corrupt) {
                        retryAtMonoMs = null
                        retryConsumedForTransition = true
                        setStatusLocked(DiscordRpcStatus.REJECTED, null)
                    } else {
                        setStatusLocked(DiscordRpcStatus.NO_PIPE, null)
                        scheduleLostSessionRetryLocked()
                    }
                }
            } else {
                closeRaw(conn)
            }
        }
    }

    private fun detachForLifecycleLocked(): LifecycleDetach? {
        val active = activeIoConnection
        activeIoConnection = null
        val conn = connection
        val monitor = idleMonitor
        val receiver = connectionReceiver
        val shown = shownActivity
        val connectedId = connectedClientId
        val effectiveId = effectiveClientId
        connection = null
        connectionReceiver = null
        idleMonitor = null
        connectedPeer = null
        connectedClientId = null
        activePipeIndex = null
        shownActivity = false
        lastSentPayload = null
        pendingSendAtMonoMs = null
        rejectedPayload = null
        if (conn == null) {
            return when {
                active != null -> LifecycleDetach(monitor, null, active)
                monitor != null -> LifecycleDetach(monitor, null, null)
                else -> null
            }
        }
        if (active === conn) {
            return LifecycleDetach(monitor, null, active)
        }
        val clearable = DetachedConnectionState(conn, monitor, receiver, shown, connectedId, effectiveId)
        return LifecycleDetach(monitor, clearable, active)
    }

    private fun detachPutConnectionLocked(): DetachedConnectionState? {
        val conn = connection ?: return null
        val monitor = idleMonitor
        val receiver = connectionReceiver
        val snap = DetachedConnectionState(conn, monitor, receiver, shownActivity, connectedClientId, effectiveClientId)
        connection = null
        connectionReceiver = null
        idleMonitor = null
        connectedPeer = null
        connectedClientId = null
        activePipeIndex = null
        shownActivity = false
        lastSentPayload = null
        pendingSendAtMonoMs = null
        rejectedPayload = null
        if (activeIoConnection === conn) activeIoConnection = null
        return snap
    }

    private fun applyLifecycleDetach(detach: LifecycleDetach, attemptClear: Boolean, sendCloseFrame: Boolean) {
        var monitorStopped = true
        val monitor = detach.monitor
        if (monitor != null) monitorStopped = monitor.stop()
        detach.cancelledConnection?.let { conn -> closeRaw(conn) }
        val clearable = detach.clearable ?: return
        val conn = clearable.connection
        val receiver = clearable.receiver ?: ConnectionReceiveState()
        val clientId = clearable.connectedClientId ?: clearable.effectiveClientId
        if (monitorStopped && attemptClear && clearable.shownActivity && clientId != null) {
            sendDetachedClear(conn, receiver)
        }
        if (monitorStopped && sendCloseFrame) {
            try {
                val close = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildClose(clientId))
                conn.writeAll(close, DiscordRpcProtocol.CLOSE_TIMEOUT_MS.toInt())
            } catch (_: Throwable) {
                // Best effort close notification; the handle is closed below.
            }
        }
        closeRaw(conn)
    }

    private fun sendDetachedClear(conn: DiscordRpcConnection, receiver: ConnectionReceiveState) {
        val nonce = nextNonce()
        try {
            val frame = DiscordRpcProtocol.buildSetActivityClear(selfPid, nonce)
            val bytes = DiscordRpcProtocol.encodeFrame(frame)
            val deadline = clock.monoMs + DiscordRpcProtocol.REQUEST_TIMEOUT_MS
            when (drainBufferedFrames(conn, receiver, deadline)) {
                BufferedDrainResult.OK -> { }
                else -> return
            }
            synchronized(stateLock) {
                lastActivityAttemptAtMonoMs = clock.monoMs
            }
            conn.writeAll(bytes, remainingMs(deadline))
            val outcome = awaitResponse(conn, receiver, nonce, deadline) { false }
            if (outcome == RequestOutcome.Acked) {
                synchronized(stateLock) {
                    lastSentAtMonoMs = clock.monoMs
                }
            }
        } catch (_: Throwable) {
            // Best effort: the detached handle is always closed by the caller.
        }
    }

    private fun closeDetachedWithoutClear(snap: DetachedConnectionState?) {
        if (snap == null) return
        val monitor = snap.monitor
        if (monitor != null) monitor.stop()
        closeRaw(snap.connection)
    }

    private fun closeRaw(conn: DiscordRpcConnection) {
        try {
            conn.close()
        } catch (_: Throwable) {
            // Already closed/broken pipes are ignored.
        }
    }

    private fun nextNonce(): String {
        val value = nonceSequence.incrementAndGet()
        return "xmusic-$value"
    }

    private fun incarnationKeyOf(sample: DiscordPlaybackSample): String {
        val track = sample.track
        val explicitKey = boundedIdentityPart(sample.playbackKey, 256).takeIf { it.isNotEmpty() }
        val videoKey = boundedIdentityPart(track.videoId, 128).takeIf { it.isNotEmpty() }
        val identity = explicitKey ?: videoKey ?: boundedPlaybackIdentity(track)
        return "$identity\u0001${sample.seekRevision}"
    }

    private fun boundedIdentityPart(raw: String?, maxScalars: Int): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val prefix = DiscordPresencePayloadBuilder.truncateScalars(trimmed, maxScalars)
        if (prefix.length == trimmed.length) return trimmed
        // Never treat a truncated identifier as a unique identity; bind the full value with a digest.
        val digest = try {
            val bytes = MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
            buildString(67) {
                append("sha256:")
                for (byte in bytes) {
                    val value = byte.toInt() and 0xFF
                    append(HEX_DIGITS[value ushr 4])
                    append(HEX_DIGITS[value and 0x0F])
                }
            }
        } catch (_: Throwable) {
            "len:${trimmed.length}:${trimmed.hashCode()}"
        }
        return digest
    }

    private fun boundedPlaybackIdentity(track: DiscordTrackMetadata): String {
        val out = StringBuilder()
        out.append(boundedIdentityPart(track.title, 128))
        out.append('\u0000')
        out.append(track.artists.size)
        var considered = 0
        for (artist in track.artists) {
            if (considered >= MAX_IDENTITY_ARTISTS) break
            considered++
            out.append('\u0000')
            out.append(boundedIdentityPart(artist, 128))
        }
        return out.toString()
    }

    private fun transitionKeyOf(sample: DiscordPlaybackSample): String {
        return incarnationKeyOf(sample) + "\u0001${sample.focusActive}"
    }

    private fun setStatusLocked(status: DiscordRpcStatus, pipeIndex: Int? = activePipeIndex) {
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

    private sealed interface IoAction {
        data class Connect(val clientId: String, val epoch: Long, val idleOnly: Boolean) : IoAction
        data class Send(
            val connection: DiscordRpcConnection,
            val payload: JsonObject,
            val clientId: String,
            val epoch: Long,
        ) : IoAction
        data class Clear(
            val connection: DiscordRpcConnection,
            val epoch: Long,
            val transitionEpoch: Long,
        ) : IoAction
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
        data object Corrupt : RequestOutcome
        data object Cancelled : RequestOutcome
    }

    private sealed interface HandshakeResult {
        data object Ready : HandshakeResult
        data object Timeout : HandshakeResult
        data object Rejected : HandshakeResult
        data object Closed : HandshakeResult
        data object Cancelled : HandshakeResult
    }
}
