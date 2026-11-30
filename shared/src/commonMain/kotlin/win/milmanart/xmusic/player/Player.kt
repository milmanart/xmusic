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
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.xlog

/** What the stream is doing right now; the player bar shows it in place of the artist line (as on the PC). */
sealed interface Load {
    data object Idle : Load
    data object Resolving : Load
    data class Ad(val secondsLeft: Int) : Load
    data object Waiting : Load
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
) {
    val current: Song? get() = queue.getOrNull(index)
}

data class Progress(val positionMs: Long = 0, val durationMs: Long = 0, val loaded: Float = 0f)

/**
 * Queue, transport and preloading. All state changes run on one serial dispatcher, so the class needs no locks.
 * RAM rule (docs/ARCHITECTURE.md §4.5): the current track plus the beginning of the next one.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Player(private val yt: InnerTube, private val http: HttpClient, private val engine: AudioEngine) {
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui.asStateFlow()
    private val _progress = MutableStateFlow(Progress())
    val progress: StateFlow<Progress> = _progress.asStateFlow()
    private val _toasts = MutableSharedFlow<String>(extraBufferCapacity = 4)
    /** Errors for the toast row (as on the PC). */
    val toasts: SharedFlow<String> = _toasts.asSharedFlow()

    var quality: Quality = Quality.AUTO

    private class Slot(val song: Song, val stream: StreamInfo, val track: AudioTrack, val loader: StreamLoader) {
        fun close() {
            loader.cancel()
            track.release()  // the engine keeps its own reference while it still plays it
        }
    }

    private var cur: Slot? = null
    private var nxt: Slot? = null
    private var preloading: Job? = null
    private var opening: Job? = null
    private var radioFor: String? = null

    // measurements for the logcat checks
    private var openedAt = 0L
    private var firstAudioPending = false
    private var seekAt = 0L
    private var seekTarget = -1L
    private var lastStatLog = 0L

    init {
        scope.launch {
            while (isActive) {
                tick()
                delay(if (_ui.value.playing) 100 else 250)
            }
        }
    }

    // ---- commands (any thread) ----

    /** Plays [song] and continues with YouTube Music's radio for it. */
    fun playSong(song: Song) = scope.launch {
        setQueue(listOf(song), 0)
        radioFor = song.videoId
        launchRadio(song.videoId)
    }

    fun playQueue(songs: List<Song>, index: Int) = scope.launch {
        radioFor = null
        setQueue(songs, index)
    }

    fun toggle() = scope.launch { if (_ui.value.wantPlay) pauseNow() else playNow() }
    fun play() = scope.launch { playNow() }
    fun pause() = scope.launch { pauseNow() }

    fun seekTo(ms: Long) = scope.launch {
        val slot = cur ?: return@launch
        val dur = _progress.value.durationMs
        val target = if (dur > 0) ms.coerceIn(0, dur - 200) else ms.coerceAtLeast(0)
        seekAt = Platform.monoMs()
        seekTarget = target * 48
        xlog("seek -> $target ms (in RAM before: ${slot.track.info().bytesResident} of ${slot.stream.contentLength} bytes)")
        engine.seek(target * 48)
        slot.loader.kick()
        _progress.update { it.copy(positionMs = target) }
    }

    fun next() = scope.launch {
        val u = _ui.value
        if (u.index + 1 < u.queue.size) startAt(u.index + 1, 0)
    }

    fun prev() = scope.launch {
        val u = _ui.value
        if (_progress.value.positionMs > 3000 || u.index <= 0) {
            engine.seek(0)
            cur?.loader?.kick()
            _progress.update { it.copy(positionMs = 0) }
        } else {
            startAt(u.index - 1, 0)
        }
    }

    fun jump(index: Int) = scope.launch {
        if (index in _ui.value.queue.indices) startAt(index, 0)
    }

    // ---- internals (serial dispatcher) ----

    private fun setQueue(songs: List<Song>, index: Int) {
        _ui.update { it.copy(queue = songs, index = index) }
        dropNext()
        startAt(index, 0)
    }

    private fun playNow() {
        _ui.update { it.copy(wantPlay = true) }
        if (cur == null) {
            val u = _ui.value
            if (u.index >= 0) startAt(u.index, _progress.value.positionMs)
            return
        }
        engine.play(15)
    }

    private fun pauseNow() {
        _ui.update { it.copy(wantPlay = false) }
        engine.pause(120)
    }

    private fun startAt(index: Int, posMs: Long) {
        val song = _ui.value.queue.getOrNull(index) ?: return
        opening?.cancel()
        openedAt = Platform.monoMs()
        firstAudioPending = true
        xlog("open ${song.videoId} \"${song.title}\" at $posMs ms")
        _ui.update { it.copy(index = index, load = Load.Resolving, wantPlay = true, badge = null) }
        _progress.value = Progress(posMs, song.durationMs, 0f)
        val pre = nxt?.takeIf { it.song.videoId == song.videoId }
        if (pre != null) {
            nxt = null
            install(pre, posMs)
            return
        }
        dropNext()
        opening = scope.launch {
            try {
                install(open(song, fetchLimitMs = 0), posMs)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: e.toString()
                _ui.update { it.copy(load = Load.Error(msg)) }
                _toasts.tryEmit(msg)
                delay(2500)
                val u = _ui.value
                if (u.index == index && index + 1 < u.queue.size) startAt(index + 1, 0)
            }
        }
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
    }

    private suspend fun open(song: Song, fetchLimitMs: Long): Slot {
        val s = yt.stream(song.videoId, quality = quality)
        val t = engine.createTrack(s.contentLength, s.indexEnd)
        if (fetchLimitMs > 0) t.setFetchLimitMs(fetchLimitMs)
        val loader = StreamLoader(http, yt, s, t, ioScope) { e ->
            _toasts.tryEmit(e.message ?: e.toString())
        }
        loader.start()
        return Slot(song, s, t, loader)
    }

    private fun dropNext() {
        preloading?.cancel()
        preloading = null
        nxt?.close()
        nxt = null
        engine.setNext(null)
    }

    /** The next track is resolved and its first seconds decoded 20 s before the end (§3), for a gapless switch. */
    private fun maybePreload(posMs: Long, durMs: Long) {
        val u = _ui.value
        val slot = cur ?: return
        if (nxt != null || preloading?.isActive == true) return
        val nextSong = u.queue.getOrNull(u.index + 1) ?: return
        if (durMs <= 0 || durMs - posMs > 30_000) return
        preloading = scope.launch {
            try {
                val s = open(nextSong, fetchLimitMs = 30_000)
                if (_ui.value.queue.getOrNull(_ui.value.index + 1)?.videoId == nextSong.videoId && cur === slot) {
                    nxt = s
                    engine.setNext(s.track)
                } else {
                    s.close()
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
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
                if (add.isNotEmpty()) _ui.update { it.copy(queue = it.queue + add) }
            }
        }
    }

    private fun tick() {
        while (true) {
            when (val ev = engine.pollEvent() ?: break) {
                is EngineEvent.TrackChanged -> {
                    // The preloaded next track started gaplessly inside the engine.
                    val n = nxt
                    if (n != null && n.track.id == ev.trackId) {
                        val old = cur
                        cur = n
                        nxt = null
                        n.track.setFetchLimitMs(0)
                        n.loader.kick()
                        old?.close()
                        _ui.update { it.copy(index = it.index + 1, badge = n.stream.label, premium = n.stream.itag == 774) }
                        _progress.value = Progress(0, n.stream.durationMs, 0f)
                    }
                }
                is EngineEvent.TrackEnded -> {
                    val u = _ui.value
                    if (cur?.track?.id == ev.trackId) {
                        if (u.index + 1 < u.queue.size) startAt(u.index + 1, 0)
                        else _ui.update { it.copy(wantPlay = false) }
                    }
                }
                is EngineEvent.Buffering -> xlog("buffering ${if (ev.on) "on" else "off"}")
                is EngineEvent.DeviceError -> xlog("audio device error")
            }
        }
        val st = engine.status()
        val slot = cur
        if (slot == null || st.trackId != slot.track.id) {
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
        if (seekTarget >= 0 && audible && st.cursor in seekTarget..(seekTarget + 2 * 48000)) {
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
        val posMs = st.cursor / 48
        if (kotlin.math.abs(posMs - prev.positionMs) >= 250 || posMs < prev.positionMs || durMs != prev.durationMs ||
            kotlin.math.abs(loaded - prev.loaded) >= 0.01f) {
            _progress.value = Progress(posMs, durMs, loaded.coerceIn(0f, 1f))
        }
        val load = when {
            slot.loader.adSecondsLeft > 0 -> Load.Ad(slot.loader.adSecondsLeft)
            (st.buffering || !info.headerReady) && _ui.value.wantPlay -> Load.Waiting
            else -> Load.Idle
        }
        _ui.update { it.copy(playing = st.state == PlayState.PLAYING, load = load) }
        maybePreload(st.cursor / 48, durMs)
        val u = _ui.value
        if (radioFor != null && u.index >= u.queue.size - 3) {
            u.queue.lastOrNull()?.videoId?.takeIf { it != radioFor }?.let {
                radioFor = it
                launchRadio(it)
            }
        }
    }
}
