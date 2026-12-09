package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.PlaybackFocus
import win.milmanart.xmusic.connect.PlaybackMetadata
import win.milmanart.xmusic.connect.PlaybackStream
import win.milmanart.xmusic.connect.RemoteQueue
import win.milmanart.xmusic.connect.remoteTrackIndex
import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.innertube.AudioNetworkSpeed
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.InnerTubeException
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.offload.OffloadClient
import win.milmanart.xmusic.offload.OffloadNow
import win.milmanart.xmusic.topFrame
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

/** What the stream is doing right now; the player bar shows it in place of the artist line (as on the PC). */
sealed interface Load {
    data object Idle : Load
    data object Resolving : Load
    data class Ad(val secondsLeft: Int) : Load
    data object Waiting : Load
    data object YouTubeSignInRequired : Load
    data class Error(val message: String) : Load
}

/** Everything except the position (that one ticks 10×/s and lives in [Player.progress]). */
data class PlayerUi(
    val queue: List<Song> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val wantPlay: Boolean = false,
    val load: Load = Load.Idle,
    val badge: String? = null,       // «Opus 160», like the desktop's quality badge
    val premium: Boolean = false,
    /** Set while another device of the account plays: the queue and the position are the remote ones. */
    val remoteDevice: String? = null,
    /** Vocal removal is on (a mode, as on the PC: it stays on across tracks). */
    val vocalOff: Boolean = false,
    /** The engine is playing the instrumental, not the original (its `vocalMix` reached the top). */
    val vocalReady: Boolean = false,
    /** 0..100 while the on-device M4 model is downloading for the first time, else null. */
    val vocalDownloadPct: Int? = null,
    /** Focus on and the phone's NPU compiling the model for the first time. */
    val vocalPreparing: Boolean = false,
    /** Short source badge while Focus mode is active (`НПУ`, `CPU`, `Транс с компа`), else null. */
    val focusBadge: String? = null,
) {
    val current: Song? get() = queue.getOrNull(index)
}

data class Progress(
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val loaded: Float = 0f,
    val seekRevision: Long = 0,
    /** Device output latency (written -> heard), ms: the audible position is [positionMs] minus this. */
    val latencyMs: Int = 0,
    /** Monotonic time [positionMs] was read (playing: the position keeps moving from here). */
    val atMs: Long = 0,
)

/** The playback point carried across an in-app update (U1): queue, index, position and whether it was playing. */
@Serializable
data class ResumePoint(
    val queue: List<Song>,
    val index: Int,
    val positionMs: Long,
    val playing: Boolean,
)

/**
 * Queue, transport and preloading. All state changes run on one serial dispatcher, so the class needs no locks.
 * RAM rule (docs/ARCHITECTURE.md §4.5): the current track plus the beginning of the next one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Player(private val yt: InnerTube, private val http: HttpClient, private val engine: AudioEngine) {
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial + crashLogger("player"))
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("player"))
    private val audioNetwork = AudioNetworkSpeed()

    fun onNetworkChanged() {
        audioNetwork.reset()
        scope.launch { if (quality == Quality.AUTO) dropNext() }
    }

    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui.asStateFlow()
    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()
    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Errors for the toast row (as on the PC). */
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    /** One user-facing line in the same toast row (e.g. the Focus host role moved elsewhere). */
    fun showToast(msg: String) {
        _toasts.tryEmit(msg)
    }

    internal suspend fun trackMedia(videoId: String) = yt.trackMedia(videoId)
    internal suspend fun trackClip(videoId: String) = yt.trackClip(videoId)
    internal suspend fun trackArtist(artistId: String) = yt.trackArtist(artistId)
    internal suspend fun setTrackLike(videoId: String, liked: Boolean) = yt.setTrackLike(videoId, liked)
    internal suspend fun trackCaptions(videoId: String, clipId: String?) = yt.trackCaptions(videoId, clipId)
    internal suspend fun trackLyrics(lyricsId: String) = yt.trackLyrics(lyricsId)

    @Volatile
    var quality: Quality = Quality.AUTO
        set(value) {
            if (field == value) return
            field = value
            scope.launch {
                if (nxt?.quality?.let { it != quality } == true || preloading?.isActive == true) dropNext()
            }
        }

    private class Slot(
        val song: Song,
        val stream: StreamInfo,
        val track: AudioTrack,
        val loader: StreamLoader,
        val quality: Quality,
    ) {
        fun close() {
            loader.cancel()
            track.release()  // the engine keeps its own reference while it still plays it
        }
    }

    // Read from the offload client's own thread too (§7), so the slots are published, not copied.
    @Volatile private var cur: Slot? = null
    @Volatile private var nxt: Slot? = null
    private var preloading: Job? = null
    private var preloadDeniedSongId: String? = null
    private var opening: Job? = null
    private var radioFor: String? = null

    // Connect (phase M2): the link itself is in ConnectClient; here only the player side of it.
    private val connectJson = Json { encodeDefaults = true; explicitNulls = false }
    private var connect: ConnectClient? = null
    private var remoteMirror = false
    private var localSnapshot: Pair<PlayerUi, Progress>? = null
    private var publishedQueueIds: List<String> = emptyList()
    private var publishedWindowStart = 0
    /** The account's saved place is taken at most once per process: a reconnect's `welcome` never moves the player. */
    private var serverResumeChecked = false
    private var lastPublishAt = 0L
    private var lastPublishedBuffering = false
    private var lastPublishedMetadata: PlaybackMetadata? = null
    private data class RemoteSeek(val device: String?, val track: String, val rev: Int, val target: Long, val at: Long)
    private var remoteSeek: RemoteSeek? = null
    private var remoteRevision = -1

    // Vocal removal (phase M3): the mode lives here, the offload link lives in OffloadClient.
    private var offload: OffloadClient? = null
    private var vocalOff = false
    private var vocalOnAt = 0L       // when the mode went on (for the «instrumental after N ms» log line)

    // measurements for the logcat checks
    private var openedAt = 0L
    private var firstAudioPending = false
    private var seekAt = 0L
    private var seekTarget = -1L
    private var seekApplied = true
    private var lastStatLog = 0L

    init {
        scope.launch {
            var lastFailureLog = 0L
            while (isActive) {
                try {
                    tick()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    // One bad tick must not kill the loop (and with it the whole player); logs are rate-limited.
                    val now = Platform.monoMs()
                    if (now - lastFailureLog >= 10_000) {
                        lastFailureLog = now
                        xlog("player: tick failed (${t::class.simpleName} at ${t.topFrame()})")
                    }
                }
                delay(if (_ui.value.playing) 100 else 250)
            }
        }
    }

    // ---- Connect (phase M2) ----

    /** Wires the Connect link: remote control in, our own playback out (docs/ARCHITECTURE.md §6). */
    /**
     * False while a local save that wins over the account's place is pending (the queue saved right before an in-app
     * update): the platform sets it.
     */
    var serverResumeAllowed: () -> Boolean = { true }

    fun attachConnect(c: ConnectClient) {
        connect = c
        c.onCmd = { action, args -> handleConnectCmd(action, args) }
        c.onYield = { handleConnectYield() }
        c.onTake = { state, queue, play -> handleConnectTake(state, queue, play) }
        scope.launch {
            var wasReady = false
            c.ui.collect { presence ->
                syncRemoteMirror()
                if (presence.ready && !wasReady && !serverResumeChecked) {
                    serverResumeChecked = true
                    resumeFromServer(c)
                }
                if (remoteMirror) {
                    tickRemote(c)
                } else if (presence.ready && !wasReady && _ui.value.wantPlay && _ui.value.current != null) {
                    publishedQueueIds = emptyList()
                    publishState(positionMs = _progress.value.positionMs, playingOverride = true)
                }
                wasReady = presence.ready
            }
        }
    }

    private fun isRemote(): Boolean = connect?.ui?.value?.remoteActive == true

    /**
     * Wires the vocal-removal offload (phase M3): the client reads what is playing here and feeds the instrumental
     * back into the current track (docs/ARCHITECTURE.md §5, §7).
     */
    fun attachOffload(o: OffloadClient) {
        offload = o
        o.now = { offloadNow() }
        o.toast = { message -> _toasts.tryEmit(message) }
        if (vocalOff) o.setEnabled(true)
    }

    /** What the offload client needs to know about the current track, or null while nothing is open. */
    private fun offloadNow(): OffloadNow? {
        val slot = cur ?: return null
        val st = engine.status()
        if (st.trackId != slot.track.id) return null
        val info = slot.track.info()
        if (!info.headerReady) return null
        val pre = nxt?.takeIf { it.track.info().headerReady }
        return OffloadNow(
            track = slot.track,
            trackId = slot.song.videoId,
            itag = slot.stream.itag.toString(),
            durationSamples = info.durationSamples,
            cursor = st.cursor.coerceAtLeast(0),
            playing = st.state == PlayState.PLAYING,
            next = pre?.track,
            nextTrackId = pre?.song?.videoId.orEmpty(),
            nextItag = pre?.stream?.itag?.toString().orEmpty(),
            nextDurationSamples = pre?.track?.info()?.durationSamples ?: 0,
        )
    }

    /** The mic button: local mode flips the engine and the offload; a remote player gets a `set_vocal_off` (§5). */
    fun toggleVocal() {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("set_vocal_off", buildJsonObject { put("on", !c.state.value.vocalOff) })
            return
        }
        scope.launch { setVocalMode(!vocalOff) }
    }

    /** Set by the app: the Focus mode changed (it is persisted so a restart or an update never drops it). */
    var onVocalModeChanged: ((Boolean) -> Unit)? = null

    /** Restores the persisted Focus mode at start (no publish: Connect gets it with the next state). */
    fun restoreVocalMode(on: Boolean) {
        if (on) scope.launch { setVocalMode(true, publish = false) }
    }

    private fun setVocalMode(on: Boolean, publish: Boolean = true) {
        if (on == vocalOff) {
            if (on) offload?.setEnabled(true)
            return
        }
        vocalOff = on
        vocalOnAt = if (on) Platform.monoMs() else 0L
        engine.setVocalOff(on)
        offload?.setEnabled(on)
        _ui.update { it.copy(vocalOff = on, vocalReady = on && engine.status().vocalMix >= 1000, focusBadge = null) }
        xlog("vocal off: ${if (on) "on" else "off"}")
        onVocalModeChanged?.invoke(on)
        if (publish) publishState()
    }

    private fun playbackMetadata(ui: PlayerUi): PlaybackMetadata? {
        val stream = cur?.takeIf { it.song.videoId == ui.current?.videoId && ui.badge != null }?.stream?.let {
            PlaybackStream("Opus", it.kbps, it.itag == 774)
        }
        val focus = ui.focusBadge?.takeIf { vocalOff }?.let { PlaybackFocus(it, ui.vocalReady) }
        val duration = _progress.value.durationMs.takeIf { it > 0 && ui.current != null }
        return if (stream == null && focus == null && duration == null) null else PlaybackMetadata(stream, focus, duration)
    }

    private fun transportPosition(u: PlayerUi, st: EngineStatus): Long =
        (if (seekTarget >= 0 && !seekApplied) seekTarget / 48
        else if (cur?.track?.id == st.trackId && cur?.song?.videoId == u.current?.videoId) st.cursor / 48
        else _progress.value.positionMs).coerceAtLeast(0)

    /**
     * `state.put` (§6.4): makes this device the active one when nobody plays. The queue goes along whenever the list
     * changed since the last publish.
     */
    private fun publishState(positionMs: Long? = null, playingOverride: Boolean? = null) {
        val c = connect ?: return
        if (!c.ui.value.ready || c.ui.value.remoteActive) return
        val u = _ui.value
        val st = engine.status()
        val playing = playingOverride ?: (st.state == PlayState.PLAYING)
        val buffering = playing && (st.buffering || u.load == Load.Resolving || u.load is Load.Ad)
        val metadata = if (c.supportsPlaybackMetadata) playbackMetadata(u) else null
        val window = connectQueueWindow(u.queue, u.index, publishedWindowStart)
        val patch = buildJsonObject {
            put("track_id", u.current?.videoId)
            put("index", u.index - window.start)
            put("position_ms", (positionMs ?: transportPosition(u, st)).coerceAtLeast(0))
            put("is_playing", playing)
            if (c.supportsBufferingClock) put("is_buffering", buffering)
            put("volume", 1.0)
            put("vocal_off", vocalOff)
            put("quality", qualityName())
            if (c.supportsPlaybackMetadata) {
                put("playback_meta", metadata?.let { connectJson.encodeToJsonElement(PlaybackMetadata.serializer(), it) }
                    ?: kotlinx.serialization.json.JsonNull)
            }
        }
        val ids = window.items.map { it.videoId }
        val queue = if (ids == publishedQueueIds) {
            null
        } else {
            publishedQueueIds = ids
            publishedWindowStart = window.start
            RemoteQueue(context = null, items = window.items)
        }
        c.publish(patch, queue)
        lastPublishedBuffering = buffering
        lastPublishedMetadata = metadata
        lastPublishAt = Platform.monoMs()
    }

    private fun qualityName(): String = when (quality) {
        Quality.HIGH -> "high"
        Quality.LOW -> "low"
        Quality.AUTO -> "auto"
    }

    private fun takeOver(c: ConnectClient) {
        val me = c.ui.value.deviceId ?: return
        scope.launch {
            c.transfer(me, play = true).onFailure { e ->
                val msg = e.message ?: tr("Не удалось перевести воспроизведение", "Could not transfer playback")
                _toasts.tryEmit(msg)
            }
        }
    }

    private fun sendSetQueue(
        c: ConnectClient,
        items: List<Song>,
        index: Int,
        positionMs: Long,
        play: Boolean,
        context: String?,
        onUnavailable: () -> Unit,
    ) {
        if (items.isEmpty()) return
        val at = index.coerceIn(0, items.lastIndex)
        val window = connectQueueWindow(items, at, prevStart = null)
        c.sendCmd(
            "set_queue",
            buildJsonObject {
                put(
                    "queue",
                    buildJsonObject {
                        if (context != null) put("context", context)
                        put("items", connectJson.encodeToJsonElement(ListSerializer(Song.serializer()), window.items))
                    },
                )
                put("index", at - window.start)
                put("position_ms", positionMs.coerceAtLeast(0))
                put("play", play)
            },
            onUnavailable,
        )
    }

    // ---- commands (any thread) ----

    /** Plays [song] and continues with YouTube Music's radio for it. */
    fun playSong(song: Song) {
        val playHere: () -> Unit = {
            scope.launch {
                syncRemoteMirror()
                if (!remoteMirror) {
                    setQueue(listOf(song), 0)
                    radioFor = song.videoId
                    launchRadio(song.videoId)
                }
            }
        }
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            sendSetQueue(c, listOf(song), 0, 0, play = true, context = "radio", onUnavailable = playHere)
        } else {
            playHere()
        }
    }

    fun playQueue(songs: List<Song>, index: Int) {
        val playHere: () -> Unit = {
            scope.launch {
                syncRemoteMirror()
                if (!remoteMirror) {
                    radioFor = null
                    setQueue(songs, index)
                }
            }
        }
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            sendSetQueue(c, songs, index, 0, play = true, context = null, onUnavailable = playHere)
        } else {
            playHere()
        }
    }

    fun toggle() {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd(if (c.state.value.isPlaying) "pause" else "play")
            return
        }
        scope.launch { if (_ui.value.wantPlay) pauseNow() else playNow() }
    }

    /** Pressing play while another device plays but is paused takes playback over here (§6.6). */
    fun play() {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            if (!c.state.value.isPlaying) takeOver(c)
            return
        }
        scope.launch { playNow() }
    }

    fun pause() {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("pause")
            return
        }
        scope.launch { pauseNow() }
    }

    fun seekTo(ms: Long) {
        val songId = _ui.value.current?.videoId ?: return
        val remoteDevice = _ui.value.remoteDevice
        scope.launch {
            if (_ui.value.current?.videoId != songId || _ui.value.remoteDevice != remoteDevice) return@launch
            val c = connect
            if (c != null && c.ui.value.remoteActive) {
                val st = c.state.value
                if (st.trackId != songId || remoteDevice == null) return@launch
                val target = seekPosition(ms)
                remoteSeek = RemoteSeek(st.activeDeviceId, songId, st.rev, target, Platform.monoMs())
                showSeek(target)
                c.sendCmd("seek", buildJsonObject {
                    put("position_ms", target)
                    put("track_id", songId)
                })
            } else if (remoteDevice == null) {
                seekNow(ms)
            }
        }
    }

    fun next() {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("next")
            return
        }
        scope.launch { nextNow() }
    }

    fun prev() {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("prev")
            return
        }
        scope.launch { prevNow() }
    }

    fun jump(index: Int) {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("jump", buildJsonObject { put("index", index) })
            return
        }
        scope.launch { jumpNow(index) }
    }

    // ---- in-app update (U1): the point to come back to after the APK is replaced ----

    /** The current queue and the engine's cursor, or null while nothing is queued. */
    fun resumePoint(): ResumePoint? {
        val u = _ui.value
        if (u.queue.isEmpty()) return null
        // A parked track (shown, not loaded) has no engine cursor: its place is the displayed position.
        val posMs = if (cur != null) (engine.status().cursor / 48).coerceAtLeast(0) else _progress.value.positionMs
        return ResumePoint(u.queue, u.index.coerceIn(0, u.queue.lastIndex), posMs, u.wantPlay)
    }

    /** Puts the saved queue back and starts it at the saved index and position ([ResumePoint.playing] decides autoplay). */
    fun restore(p: ResumePoint) {
        if (p.queue.isEmpty()) return
        val index = p.index.coerceIn(0, p.queue.lastIndex)
        scope.launch {
            if (!p.playing) {
                // Paused: shown at its place, nothing downloaded or published until «play».
                park(p.queue, index, p.positionMs.coerceAtLeast(0))
                return@launch
            }
            radioFor = null
            setQueue(p.queue, index, p.positionMs.coerceAtLeast(0), p.playing)
        }
    }

    // ---- the account's saved place (cold start) ----

    /**
     * Cold start, first `welcome`: an empty player continues from the account's track, queue and position, paused.
     * Nothing is published, so this phone does not become the active device (and never interrupts another one).
     */
    private fun resumeFromServer(c: ConnectClient) {
        val u = _ui.value
        if (remoteMirror || u.current != null || u.queue.isNotEmpty() || opening?.isActive == true) return
        if (!serverResumeAllowed()) return
        val presence = c.ui.value
        val online = presence.devices.filter { it.online }.map { it.deviceId }.toSet()
        val plan = serverResumePlan(c.state.value, c.queue.value.items, presence.deviceId, online) ?: return
        xlog("resume: track ${plan.index + 1} of ${plan.items.size} at ${plan.positionMs} ms from the account (paused)")
        park(plan.items, plan.index, plan.positionMs)
    }

    /**
     * Shows [songs] at [index] and [posMs] without loading the stream: «play» opens it there ([playNow] with no slot),
     * next/prev/jump work on this queue as usual. Nothing goes to Connect from here.
     */
    private fun park(songs: List<Song>, index: Int, posMs: Long) {
        if (songs.isEmpty()) return
        opening?.cancel()
        opening = null
        val old = cur
        cur = null
        dropNext()
        if (old != null) {
            engine.setTrack(null, 0)
            old.close()
            offload?.onTrackClosed()
        }
        radioFor = null
        val i = index.coerceIn(0, songs.lastIndex)
        _ui.update {
            it.copy(queue = songs, index = i, wantPlay = false, playing = false, load = Load.Idle, badge = null,
                premium = false, focusBadge = null, vocalReady = false)
        }
        _progress.update {
            Progress(positionMs = posMs, durationMs = songs[i].durationMs, seekRevision = it.seekRevision + 1,
                atMs = Platform.monoMs())
        }
    }

    // ---- internals (serial dispatcher) ----

    private fun setQueue(songs: List<Song>, index: Int, posMs: Long = 0, autoplay: Boolean = true) {
        _ui.update { it.copy(queue = songs, index = index) }
        dropNext()
        startAt(index, posMs, autoplay)
    }

    private fun seekPosition(ms: Long): Long {
        val duration = _progress.value.durationMs
        return if (duration > 0) ms.coerceIn(0, (duration - 200).coerceAtLeast(0)) else ms.coerceAtLeast(0)
    }

    private fun showSeek(positionMs: Long) {
        _progress.update { it.copy(positionMs = positionMs, seekRevision = it.seekRevision + 1, atMs = Platform.monoMs()) }
    }

    private fun seekNow(ms: Long): Boolean {
        val song = _ui.value.current ?: return false
        val target = seekPosition(ms)
        if (cur == null && opening?.isActive != true && !_ui.value.wantPlay) {
            // A parked track: only the place moves; «play» opens the stream there.
            showSeek(target)
            return true
        }
        if (_ui.value.load == Load.Resolving) {
            showSeek(target)
            publishState(positionMs = target, playingOverride = _ui.value.wantPlay)
            return true
        }
        val slot = cur?.takeIf { it.song.videoId == song.videoId && it.track.id == engine.status().trackId }
            ?: return false
        seekAt = Platform.monoMs()
        seekTarget = target * 48
        seekApplied = false
        xlog("seek -> $target ms (in RAM before: ${slot.track.info().bytesResident} of ${slot.stream.contentLength} bytes)")
        engine.seek(seekTarget)
        slot.loader.kick()
        showSeek(target)
        publishState(positionMs = target)
        return true
    }

    private fun nextNow() {
        val u = _ui.value
        if (u.index + 1 < u.queue.size) startAt(u.index + 1, 0)
    }

    private fun prevNow() {
        val u = _ui.value
        if (_progress.value.positionMs > 3000 || u.index <= 0) {
            seekNow(0)
        } else {
            startAt(u.index - 1, 0)
        }
    }

    private fun jumpNow(index: Int) {
        if (index in _ui.value.queue.indices) startAt(index, 0)
    }

    private fun playNow() {
        _ui.update { it.copy(wantPlay = true) }
        val slot = cur
        if (slot != null) {
            val current = engine.status()
            if (current.trackId == slot.track.id && current.state == PlayState.ENDED) {
                startAt(_ui.value.index, 0)
                return
            }
        }
        if (slot == null) {
            val u = _ui.value
            if (u.index >= 0) startAt(u.index, _progress.value.positionMs)
            return
        }
        engine.play(15)
        publishState(playingOverride = true)
    }

    private fun pauseNow() {
        _ui.update { it.copy(wantPlay = false) }
        engine.pause(120)
        publishState(playingOverride = false)
    }

    private fun startAt(
        index: Int, posMs: Long, autoplay: Boolean = true, replacement: StreamInfo? = null,
        automatic: Boolean = false,
    ) {
        val song = _ui.value.queue.getOrNull(index) ?: return
        opening?.cancel()
        openedAt = Platform.monoMs()
        seekTarget = -1
        seekApplied = true
        firstAudioPending = true
        xlog("open ${song.videoId} \"${song.title}\" at $posMs ms")
        _ui.update { it.copy(index = index, load = Load.Resolving, wantPlay = autoplay, badge = null,
            premium = false, focusBadge = null, vocalReady = false) }
        _progress.value = Progress(posMs, song.durationMs, 0f)
        if (automatic && preloadDeniedSongId == song.videoId) {
            stopForYouTubeSignIn()
            return
        }
        publishState(positionMs = posMs, playingOverride = autoplay)
        val pre = nxt?.takeIf { replacement == null && it.song.videoId == song.videoId && it.quality == quality }
        if (pre != null) {
            nxt = null
            install(pre, posMs)
            return
        }
        dropNext()
        opening = scope.launch {
            try {
                val slot = open(song, fetchLimitMs = 0, replacement)
                install(slot, _progress.value.positionMs)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is InnerTubeException && e.loginRequired) {
                    stopForYouTubeSignIn()
                    return@launch
                }
                val msg = e.message ?: e.toString()
                _ui.update { it.copy(load = Load.Error(msg)) }
                _toasts.tryEmit(msg)
                delay(2500)
                val u = _ui.value
                if (u.index == index && index + 1 < u.queue.size) startAt(index + 1, 0)
            }
        }
    }

    private fun stopForYouTubeSignIn() {
        val old = cur
        cur = null
        dropNext()
        engine.setTrack(null, 0)
        old?.close()
        offload?.onTrackClosed()
        yt.playbackEvent("playback paused: LOGIN_REQUIRED")
        _ui.update { it.copy(load = Load.YouTubeSignInRequired, wantPlay = false, playing = false, badge = null, premium = false) }
        publishState(positionMs = _progress.value.positionMs, playingOverride = false)
    }

    private fun install(slot: Slot, posMs: Long) {
        xlog("stream ${slot.song.videoId}: client=${slot.stream.client} itag=${slot.stream.itag} " +
            "${slot.stream.kbps} kbps len=${slot.stream.contentLength} resolved in ${Platform.monoMs() - openedAt} ms")
        val old = cur
        cur = slot
        slot.track.setFetchLimitMs(0)
        slot.loader.kick()
        engine.setTrack(slot.track, posMs * 48)
        engine.setNext(null)
        if (_ui.value.wantPlay) engine.play(15)
        if (old !== slot) old?.close()
        _ui.update { it.copy(load = Load.Waiting, badge = slot.stream.label, premium = slot.stream.itag == 774) }
        if (slot.stream.durationMs > 0) _progress.update { it.copy(durationMs = slot.stream.durationMs) }
        offload?.onTrackClosed()  // the offload client reopens a job for the new track on its next tick
    }

    private suspend fun open(song: Song, fetchLimitMs: Long, replacement: StreamInfo? = null): Slot {
        val requestedQuality = quality
        val s = replacement ?: yt.stream(song.videoId, requestedQuality, audioNetwork.tier(requestedQuality))
        val t = engine.createTrack(s.contentLength, s.indexEnd)
        if (fetchLimitMs > 0) t.setFetchLimitMs(fetchLimitMs)
        val loader = StreamLoader(
            http, yt, s, t, ioScope, requestedQuality, audioNetwork,
            onFatal = { e ->
                if (e is InnerTubeException && e.loginRequired) {
                    scope.launch {
                        if (cur?.track === t && !remoteMirror && opening?.isActive != true) {
                            stopForYouTubeSignIn()
                        } else if (nxt?.track === t) {
                            dropNext()
                            preloadDeniedSongId = song.videoId
                        }
                    }
                } else {
                    _toasts.tryEmit(e.message ?: e.toString())
                }
            },
            onReplacement = { fresh ->
                scope.launch {
                    val u = _ui.value
                    val current = engine.status()
                    if (cur?.track === t && !remoteMirror && opening?.isActive != true &&
                        u.current?.videoId == song.videoId) {
                        val raw = if (current.trackId == t.id) current.cursor / 48 else _progress.value.positionMs
                        val maxPosition = if (fresh.durationMs > 0) fresh.durationMs - 1 else Long.MAX_VALUE
                        val position = raw.coerceIn(0, maxPosition)
                        xlog("stream representation changed: itag ${s.itag} → ${fresh.itag}; reopening at ${position}ms")
                        startAt(u.index, position, u.wantPlay, fresh)
                    } else if (nxt?.track === t) {
                        dropNext()
                    }
                }
            },
        )
        loader.start()
        return Slot(song, s, t, loader, requestedQuality)
    }

    private fun dropNext() {
        preloading?.cancel()
        preloading = null
        preloadDeniedSongId = null
        nxt?.close()
        nxt = null
        engine.setNext(null)
    }

    /** The next track is resolved and its first seconds decoded 20 s before the end (§3), for a gapless switch. */
    private fun maybePreload(posMs: Long, durMs: Long) {
        val u = _ui.value
        val slot = cur ?: return
        if (nxt != null || preloading?.isActive == true || opening?.isActive == true) return
        val nextSong = u.queue.getOrNull(u.index + 1) ?: return
        if (nextSong.videoId == preloadDeniedSongId || durMs <= 0 || durMs - posMs > 30_000) return
        preloading = scope.launch {
            try {
                val s = open(nextSong, fetchLimitMs = 30_000)
                if (_ui.value.queue.getOrNull(_ui.value.index + 1)?.videoId == nextSong.videoId &&
                    cur === slot && s.quality == quality
                ) {
                    nxt = s
                    engine.setNext(s.track)
                } else {
                    s.close()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is InnerTubeException && e.loginRequired) preloadDeniedSongId = nextSong.videoId
            }
        }
    }

    private fun launchRadio(videoId: String) {
        ioScope.launch {
            val more = runCatching { yt.radio(videoId) }.getOrDefault(emptyList())
            scope.launch {
                if (radioFor != videoId && _ui.value.queue.lastOrNull()?.videoId != videoId) return@launch
                val have = _ui.value.queue.map { it.videoId }.toSet()
                val add = more.filter { it.videoId !in have }
                if (add.isNotEmpty()) {
                    // One atomic change: a radio appends forever, so the played tail is dropped in the same update.
                    _ui.update {
                        val (queue, index) = trimPlayed(it.queue + add, it.index, RADIO_KEEP_PLAYED)
                        it.copy(queue = queue, index = index)
                    }
                    if (_ui.value.current != null) publishState()
                }
            }
        }
    }

    // ---- Connect queue window (AC34) ----

    /** The slice of the queue that goes to Connect: at most 200 items, halved while its JSON is over the broker cap. */
    private fun connectQueueWindow(queue: List<Song>, index: Int, prevStart: Int?): QueueWindow {
        var max = CONNECT_QUEUE_ITEMS
        var start = connectWindow(queue.size, index, prevStart, max)
        while (true) {
            val items = queue.subList(start, minOf(queue.size, start + max)).toList()
            if (max <= CONNECT_QUEUE_MIN_ITEMS ||
                connectJson.encodeToJsonElement(ListSerializer(Song.serializer()), items)
                    .toString().encodeToByteArray().size <= CONNECT_QUEUE_MAX_BYTES
            ) {
                return QueueWindow(start, items)
            }
            max = (max / 2).coerceAtLeast(CONNECT_QUEUE_MIN_ITEMS)
            // The smaller window must still hold the current track: centre it on the index.
            start = (index - max / 2).coerceIn(0, (queue.size - max).coerceAtLeast(0))
        }
    }

    // ---- Connect: handler hooks (the active device executes remote commands) ----

    private suspend fun handleConnectCmd(action: String, args: JsonObject): Boolean = withContext(serial) {
        when (action) {
            "play" -> {
                if (cur == null) {
                    val u = _ui.value
                    if (u.index < 0) return@withContext false
                    startAt(u.index, _progress.value.positionMs)
                } else {
                    playNow()
                }
                true
            }
            "pause" -> {
                pauseNow()
                true
            }
            "seek" -> {
                val trackId = args.optString("track_id")
                if (trackId != null && trackId != _ui.value.current?.videoId) return@withContext false
                seekNow(args.optLong("position_ms") ?: 0)
            }
            "next" -> {
                nextNow()
                true
            }
            "prev" -> {
                prevNow()
                true
            }
            "jump" -> {
                val i = args.optInt("index") ?: return@withContext false
                // The sender counted inside the queue window we published, not in this full queue.
                val full = i + publishedWindowStart
                if (full !in _ui.value.queue.indices) return@withContext false
                jumpNow(full)
                true
            }
            "set_queue" -> {
                val items = parseItems(args["queue"] as? JsonObject)
                if (items.isEmpty()) return@withContext false
                val idx = (args.optInt("index") ?: 0).coerceIn(0, items.lastIndex)
                setQueue(items, idx, (args.optLong("position_ms") ?: 0).coerceAtLeast(0), args.optBool("play") ?: true)
                true
            }
            "enqueue" -> insertConnectItem(args["item"], asNext = false)
            "play_next" -> insertConnectItem(args["item"], asNext = true)
            "remove" -> {
                // As with "jump": the index is relative to the published window.
                removeNow((args.optInt("index") ?: return@withContext false) + publishedWindowStart)
                true
            }
            "set_volume" -> {
                val v = args.optDouble("volume") ?: return@withContext false
                engine.setVolume(v.toFloat().coerceIn(0f, 1f))
                true
            }
            "set_quality" -> {
                val q = when (args.optString("quality")) {
                    "high" -> Quality.HIGH
                    "low" -> Quality.LOW
                    "auto" -> Quality.AUTO
                    else -> return@withContext false
                }
                quality = q
                publishState()
                true
            }
            "set_vocal_off" -> {
                // Without an explicit "on" the command is refused: Focus is never switched off by a default.
                val on = args.optBool("on") ?: return@withContext false
                setVocalMode(on)
                true
            }
            else -> false
        }
    }

    private fun insertConnectItem(el: JsonElement?, asNext: Boolean): Boolean {
        val song = parseSong(el) ?: return false
        val u = _ui.value
        if (u.queue.isEmpty()) {
            setQueue(listOf(song), 0)
            return true
        }
        val q = u.queue.toMutableList()
        val at = (if (asNext) u.index + 1 else q.size).coerceIn(0, q.size)
        q.add(at, song)
        _ui.update { it.copy(queue = q) }
        publishState()
        return true
    }

    private fun removeNow(i: Int) {
        val u = _ui.value
        if (i !in u.queue.indices || i == u.index) return
        val q = u.queue.toMutableList().also { it.removeAt(i) }
        val idx = if (i < u.index) u.index - 1 else u.index
        _ui.update { it.copy(queue = q, index = idx) }
        dropNext()
        publishState()
    }

    /** Another device takes over: report exact position + track/queue at once and fade out without blocking yield (§6.6). */
    private suspend fun handleConnectYield(): JsonObject = withContext(serial) {
        val u = _ui.value
        val song = u.current ?: return@withContext buildJsonObject { }
        val pos = transportPosition(u, engine.status())
        val window = connectQueueWindow(u.queue, u.index, publishedWindowStart)
        if (!remoteMirror) localSnapshot = u to _progress.value.copy(positionMs = pos)
        opening?.cancel()
        _ui.update { it.copy(wantPlay = false, playing = false, load = Load.Idle) }
        _progress.update { it.copy(positionMs = pos) }
        lastPublishAt = Platform.monoMs()
        if (engine.status().state == PlayState.PLAYING) {
            engine.pause(150)
        }
        val old = cur
        cur = null
        dropNext()
        offload?.onTrackClosed()
        scope.launch {
            delay(160)
            withContext(serial) {
                if (cur == null) engine.setTrack(null, 0)
                old?.close()
            }
        }
        buildJsonObject {
            put("position_ms", pos)
            put("is_playing", false)
            put("track_id", song.videoId)
            put("index", u.index - window.start)
            if (u.queue.isNotEmpty()) {
                put("queue", buildJsonObject {
                    put("items", connectJson.encodeToJsonElement(ListSerializer(Song.serializer()), window.items))
                })
            }
        }
    }

    /** We take over: the shared queue, the shared index and the position the broker froze (§6.6, step 6). */
    private suspend fun handleConnectTake(state: RemoteState, queue: RemoteQueue, play: Boolean) = withContext(serial) {
        val shared = queue.items
        val current = _ui.value.queue
        val items = shared.takeIf { it.remoteTrackIndex(state) >= 0 } ?: current
        val idx = items.remoteTrackIndex(state)
        if (idx < 0) return@withContext
        val elapsed = if (state.isPlaying && !state.isBuffering && state.serverTs > 0) {
            ((connect?.serverNowMs() ?: Platform.nowMs()) - state.serverTs).coerceAtLeast(0)
        } else {
            0L
        }
        val pos = (state.positionMs + elapsed).coerceAtLeast(0)
        remoteMirror = false
        localSnapshot = null
        publishedQueueIds = emptyList()
        _ui.update { it.copy(queue = items, index = idx, remoteDevice = null, badge = null, premium = false,
            focusBadge = null, vocalOff = state.vocalOff, vocalReady = false) }
        setVocalMode(state.vocalOff, publish = false)
        dropNext()
        startAt(idx, pos, play)
    }

    // ---- ticks ----

    private fun tick() {
        syncRemoteMirror()
        val c = connect
        if (remoteMirror && c != null) {
            tickRemote(c)
            return
        }
        while (true) {
            when (val ev = engine.pollEvent() ?: break) {
                is EngineEvent.TrackChanged -> {
                    // The preloaded next track started gaplessly inside the engine.
                    val n = nxt
                    if (n != null && n.track.id == ev.trackId) {
                        val old = cur
                        cur = n
                        nxt = null
                        seekTarget = -1
                        seekApplied = true
                        n.track.setFetchLimitMs(0)
                        n.loader.kick()
                        old?.close()
                        offload?.onTrackChanged(n.track.id)
                        _ui.update { it.copy(index = it.index + 1, badge = n.stream.label, premium = n.stream.itag == 774) }
                        _progress.value = Progress(0, n.stream.durationMs, 0f)
                        publishState(positionMs = 0, playingOverride = true)
                    }
                }
                is EngineEvent.TrackEnded -> {
                    val u = _ui.value
                    if (cur?.track?.id == ev.trackId && opening?.isActive != true && u.wantPlay) {
                        if (u.index + 1 < u.queue.size) {
                            startAt(u.index + 1, 0, automatic = true)
                        } else {
                            _ui.update { it.copy(wantPlay = false) }
                            publishState(positionMs = maxOf(0L, engine.status().cursor / 48), playingOverride = false)
                        }
                    }
                }
                is EngineEvent.Buffering -> xlog("buffering ${if (ev.on) "on" else "off"}")
                is EngineEvent.DeviceError -> xlog("audio device error")
            }
        }
        val st = engine.status()
        val slot = cur
        if (slot == null || st.trackId != slot.track.id || slot.song.videoId != _ui.value.current?.videoId ||
            _ui.value.load == Load.Resolving) {
            _ui.update { it.copy(playing = st.state == PlayState.PLAYING && slot != null) }
            return
        }
        val info = slot.track.info()
        val now = Platform.monoMs()
        val audible = st.state == PlayState.PLAYING && !st.buffering
        if (firstAudioPending && audible && st.framesPlayed > 0) {
            firstAudioPending = false
            xlog("first audio ${slot.song.videoId}: ${now - openedAt} ms after tap (loader: ${slot.loader.requests} requests)")
        }
        if (seekTarget >= 0 && !seekApplied) {
            if (st.cursor in (seekTarget - 48)..(seekTarget + 12_000)) {
                seekApplied = true
                // Focus must use the destination cursor from the native callback.
                offload?.onSeek()
            } else if (now - seekAt >= 1200) {
                seekApplied = true
                seekTarget = -1
            }
        }
        if (seekTarget >= 0 && seekApplied && audible && st.cursor in seekTarget..(seekTarget + 2 * 48000)) {
            xlog("seek ready after ${now - seekAt} ms (target ${seekTarget / 48} ms, cursor ${st.cursor / 48} ms)")
            seekTarget = -1
        }
        if (now - lastStatLog > 10_000 && st.state == PlayState.PLAYING) {
            lastStatLog = now
            xlog("stat pos=${st.cursor / 48}ms/${info.durationSamples / 48}ms underruns=${st.underruns} softPauses=${st.softPauses} " +
                "ram=${info.bytesResident}/${info.contentLength}B pcm=${info.pcmBytes}B decodedUntil=${info.decodedUntil / 48}ms")
        }
        val durMs = if (info.headerReady && info.durationSamples > 0) info.durationSamples / 48 else _progress.value.durationMs
        val loaded = if (info.contentLength > 0) info.bytesResident.toFloat() / info.contentLength else 0f
        // 4 updates per second are enough for the bar and the clock; jumps (seek, new track) go out at once.
        val prev = _progress.value
        val posMs = if (seekTarget >= 0 && !seekApplied) seekTarget / 48 else st.cursor / 48
        if (kotlin.math.abs(posMs - prev.positionMs) >= 250 || posMs < prev.positionMs || durMs != prev.durationMs ||
            kotlin.math.abs(loaded - prev.loaded) >= 0.01f) {
            _progress.value = prev.copy(positionMs = posMs, durationMs = durMs, loaded = loaded.coerceIn(0f, 1f),
                latencyMs = st.outputLatencyMs.coerceAtLeast(0), atMs = Platform.monoMs())
        }
        val load = when {
            slot.loader.adSecondsLeft > 0 -> Load.Ad(slot.loader.adSecondsLeft)
            (st.buffering || !info.headerReady) && _ui.value.wantPlay -> Load.Waiting
            else -> Load.Idle
        }
        val vocalReady = vocalOff && st.vocalMix >= 1000
        if (vocalReady && vocalOnAt > 0) {
            xlog("vocal off: instrumental after ${now - vocalOnAt} ms")
            vocalOnAt = 0L
        }
        val dlPct = (offload?.localState?.value as? win.milmanart.xmusic.offload.LocalFocusState.Downloading)?.pct
        val preparing = offload?.localState?.value == win.milmanart.xmusic.offload.LocalFocusState.Compiling
        val fBadge = if (vocalOff) offload?.focusBadge() else null
        _ui.update {
            it.copy(
                playing = st.state == PlayState.PLAYING,
                load = load,
                vocalReady = vocalReady,
                vocalDownloadPct = if (vocalOff) dlPct else null,
                vocalPreparing = vocalOff && preparing && !vocalReady,
                focusBadge = fBadge,
            )
        }
        // Checkpoint every 30 s while playing (§6.4); nothing is published while another device is active.
        val buffering = st.buffering || load is Load.Ad
        val bufferingChanged = c?.supportsBufferingClock == true && buffering != lastPublishedBuffering
        if (c != null) {
            val metadataChanged = c.supportsPlaybackMetadata && playbackMetadata(_ui.value) != lastPublishedMetadata
            val activeHere = c.ui.value.activeDeviceId != null && c.ui.value.activeDeviceId == c.ui.value.deviceId
            if ((activeHere && metadataChanged) || (st.state == PlayState.PLAYING && _ui.value.wantPlay &&
                    (metadataChanged || bufferingChanged || now - lastPublishAt >= 30_000))) {
                publishState()
            }
        }
        maybePreload(st.cursor / 48, durMs)
        val u = _ui.value
        if (radioFor != null && u.index >= u.queue.size - 3) {
            u.queue.lastOrNull()?.videoId?.takeIf { it != radioFor }?.let {
                radioFor = it
                launchRadio(it)
            }
        }
    }

    /** Another device started playing: stop ours and show its queue, track and position. */
    private fun syncRemoteMirror() {
        val remote = isRemote()
        if (remote == remoteMirror) return
        remoteMirror = remote
        remoteSeek = null
        remoteRevision = -1
        if (remote) {
            if (localSnapshot == null) localSnapshot = _ui.value to _progress.value
            opening?.cancel()
            engine.pause(120)
            _ui.update { it.copy(playing = false, wantPlay = false) }
        } else {
            val presence = connect?.ui?.value
            val takingOver = presence?.activeDeviceId != null && presence.activeDeviceId == presence.deviceId
            val displayed = _ui.value to _progress.value
            val (local, progress) = if (takingOver) displayed
                else localSnapshot?.takeIf { it.first.current != null } ?: displayed
            localSnapshot = null
            _ui.value = local.copy(
                remoteDevice = null, vocalOff = vocalOff, playing = false, wantPlay = false, load = Load.Idle,
            )
            _progress.value = progress
            publishedQueueIds = emptyList()
        }
    }

    private fun tickRemote(c: ConnectClient) {
        while (engine.pollEvent() != null) {
            // Our engine is not playing; its events are stale.
        }
        val st = c.state.value
        val shown = _ui.value
        val shared = c.queue.value.items
        val items = shared.takeIf { it.remoteTrackIndex(st) >= 0 } ?: shown.queue
        val idx = items.remoteTrackIndex(st)
        if (idx < 0) {
            // The state and its queue arrive separately. Keep the last track and its clock until they agree.
            _ui.update { it.copy(remoteDevice = c.ui.value.remoteDeviceName, playing = false, wantPlay = false) }
            return
        }
        val song = items[idx]
        val dur = st.playbackMeta?.durationMs ?: song.durationMs.takeIf { it > 0 }
            ?: _progress.value.durationMs.takeIf { shown.current?.videoId == song.videoId } ?: 0
        val stream = st.playbackMeta?.stream
        val focus = st.playbackMeta?.focus?.takeIf { st.vocalOff }
        val next = shown.copy(
            queue = items,
            index = idx,
            playing = st.isPlaying,
            wantPlay = st.isPlaying,
            remoteDevice = c.ui.value.remoteDeviceName,
            load = if (st.isBuffering) Load.Waiting else Load.Idle,
            badge = stream?.label,
            premium = stream?.premium == true,
            vocalOff = st.vocalOff,
            vocalReady = focus?.ready == true,
            vocalDownloadPct = null,
            vocalPreparing = false,
            focusBadge = focus?.label,
        )
        if (next != _ui.value) _ui.value = next
        val pending = remoteSeek
        if (pending != null && (
                pending.track != st.trackId || pending.device != st.activeDeviceId ||
                    Platform.monoMs() - pending.at >= 2500 ||
                    (st.rev != pending.rev && kotlin.math.abs(st.positionMs - pending.target) < 1500)
                )) {
            remoteSeek = null
        }
        val prev = _progress.value
        var pos = remoteSeek?.target ?: c.positionNowMs(st)
        if (dur > 0) pos = pos.coerceIn(0, dur)
        val settled = pending != null && remoteSeek == null
        val jumped = settled || (st.rev != remoteRevision && kotlin.math.abs(pos - prev.positionMs) > 400)
        remoteRevision = st.rev
        _progress.value = Progress(pos, dur, seekRevision = prev.seekRevision + if (jumped) 1 else 0)
    }
}

private fun JsonObject.optInt(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.optLong(key: String): Long? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

private fun JsonObject.optDouble(key: String): Double? =
    (this[key] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()

private fun JsonObject.optBool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

private fun JsonObject.optString(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

private fun parseSong(el: JsonElement?): Song? = (el as? JsonObject)?.let {
    runCatching { PlayerJson.decodeFromJsonElement(Song.serializer(), it) }.getOrNull()
}

private fun parseItems(q: JsonObject?): List<Song> {
    val arr = q?.get("items") as? JsonArray ?: return emptyList()
    return arr.mapNotNull { parseSong(it) }
}

private val PlayerJson = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false }

/** One queue slice sent to Connect: [start] is its offset in the full queue. */
private class QueueWindow(val start: Int, val items: List<Song>)

/** Connect carries at most this many queue items; the broker refuses a `state.put` whose queue JSON is over the cap. */
private const val CONNECT_QUEUE_ITEMS = 200
/** A shrunk window never goes below this, so the receiver keeps some context around the current track. */
private const val CONNECT_QUEUE_MIN_ITEMS = 20
private const val CONNECT_QUEUE_MAX_BYTES = 200_000
/** Played tracks kept behind the current one when a radio grows the queue. */
private const val RADIO_KEEP_PLAYED = 100
