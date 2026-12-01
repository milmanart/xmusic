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
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.RemoteQueue
import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.offload.OffloadClient
import win.milmanart.xmusic.offload.OffloadNow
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
    /** Set while another device of the account plays: the queue and the position are the remote ones. */
    val remoteDevice: String? = null,
    /** Vocal removal is on (a mode, as on the PC: it stays on across tracks). */
    val vocalOff: Boolean = false,
    /** The engine is playing the instrumental, not the original (its `vocalMix` reached the top). */
    val vocalReady: Boolean = false,
) {
    val current: Song? get() = queue.getOrNull(index)
}

data class Progress(val positionMs: Long = 0, val durationMs: Long = 0, val loaded: Float = 0f)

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

    // Read from the offload client's own thread too (§7), so the slots are published, not copied.
    @Volatile private var cur: Slot? = null
    @Volatile private var nxt: Slot? = null
    private var preloading: Job? = null
    private var opening: Job? = null
    private var radioFor: String? = null

    // Connect (phase M2): the link itself is in ConnectClient; here only the player side of it.
    private val connectJson = Json { encodeDefaults = true; explicitNulls = false }
    private var connect: ConnectClient? = null
    private var remoteMirror = false
    private var localSnapshot: PlayerUi? = null
    private var publishedQueueIds: List<String> = emptyList()
    private var lastPublishAt = 0L

    // Vocal removal (phase M3): the mode lives here, the offload link lives in OffloadClient.
    private var offload: OffloadClient? = null
    private var vocalOff = false
    private var vocalOnAt = 0L       // when the mode went on (for the «instrumental after N ms» log line)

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

    // ---- Connect (phase M2) ----

    /** Wires the Connect link: remote control in, our own playback out (docs/ARCHITECTURE.md §6). */
    fun attachConnect(c: ConnectClient) {
        connect = c
        c.onCmd = { action, args -> handleConnectCmd(action, args) }
        c.onYield = { handleConnectYield() }
        c.onTake = { state, queue, play -> handleConnectTake(state, queue, play) }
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

    private fun setVocalMode(on: Boolean) {
        if (on == vocalOff) {
            if (on) offload?.setEnabled(true)
            return
        }
        vocalOff = on
        vocalOnAt = if (on) Platform.monoMs() else 0L
        engine.setVocalOff(on)
        offload?.setEnabled(on)
        _ui.update { it.copy(vocalOff = on, vocalReady = on && engine.status().vocalMix >= 1000) }
        xlog("vocal off: ${if (on) "on" else "off"}")
        publishState()
    }

    /**
     * `state.put` (§6.4): makes this device the active one when nobody plays. The queue goes along whenever the list
     * changed since the last publish.
     */
    private fun publishState(positionMs: Long? = null, playingOverride: Boolean? = null) {
        val c = connect ?: return
        if (!c.ui.value.ready || c.ui.value.remoteActive) return
        val u = _ui.value
        val st = engine.status()
        val patch = buildJsonObject {
            put("track_id", u.current?.videoId)
            put("index", u.index)
            put("position_ms", positionMs ?: (st.cursor / 48).coerceAtLeast(0))
            put("is_playing", playingOverride ?: (st.state == PlayState.PLAYING))
            put("volume", 1.0)
            put("vocal_off", vocalOff)
            put("quality", qualityName())
        }
        val ids = u.queue.map { it.videoId }
        val queue = if (ids == publishedQueueIds) {
            null
        } else {
            publishedQueueIds = ids
            RemoteQueue(context = null, items = u.queue)
        }
        c.publish(patch, queue)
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
                _toasts.tryEmit(e.message ?: "Не удалось перевести воспроизведение")
            }
        }
    }

    /** Switches active Connect playback to this phone. */
    fun takeOverHere() {
        connect?.let { takeOver(it) }
    }

    private fun sendSetQueue(
        c: ConnectClient,
        items: List<Song>,
        index: Int,
        positionMs: Long,
        play: Boolean,
        context: String?,
    ) {
        if (items.isEmpty()) return
        c.sendCmd(
            "set_queue",
            buildJsonObject {
                put(
                    "queue",
                    buildJsonObject {
                        if (context != null) put("context", context)
                        put("items", connectJson.encodeToJsonElement(ListSerializer(Song.serializer()), items))
                    },
                )
                put("index", index.coerceIn(0, items.lastIndex))
                put("position_ms", positionMs.coerceAtLeast(0))
                put("play", play)
            },
        )
    }

    // ---- commands (any thread) ----

    /** Plays [song] and continues with YouTube Music's radio for it. */
    fun playSong(song: Song) {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            sendSetQueue(c, listOf(song), 0, 0, play = true, context = "radio")
            return
        }
        scope.launch {
            setQueue(listOf(song), 0)
            radioFor = song.videoId
            launchRadio(song.videoId)
        }
    }

    fun playQueue(songs: List<Song>, index: Int) {
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            sendSetQueue(c, songs, index, 0, play = true, context = null)
            return
        }
        scope.launch {
            radioFor = null
            setQueue(songs, index)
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
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("seek", buildJsonObject { put("position_ms", ms.coerceAtLeast(0)) })
            return
        }
        scope.launch { seekNow(ms) }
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
        val posMs = (engine.status().cursor / 48).coerceAtLeast(0)
        return ResumePoint(u.queue, u.index.coerceIn(0, u.queue.lastIndex), posMs, u.wantPlay)
    }

    /** Puts the saved queue back and starts it at the saved index and position ([ResumePoint.playing] decides autoplay). */
    fun restore(p: ResumePoint) {
        if (p.queue.isEmpty()) return
        val index = p.index.coerceIn(0, p.queue.lastIndex)
        scope.launch {
            radioFor = null
            setQueue(p.queue, index, p.positionMs.coerceAtLeast(0), p.playing)
        }
    }

    // ---- internals (serial dispatcher) ----

    private fun setQueue(songs: List<Song>, index: Int, posMs: Long = 0, autoplay: Boolean = true) {
        _ui.update { it.copy(queue = songs, index = index) }
        dropNext()
        startAt(index, posMs, autoplay)
    }

    private fun seekNow(ms: Long) {
        val slot = cur ?: return
        val dur = _progress.value.durationMs
        val target = if (dur > 0) ms.coerceIn(0, dur - 200) else ms.coerceAtLeast(0)
        seekAt = Platform.monoMs()
        seekTarget = target * 48
        xlog("seek -> $target ms (in RAM before: ${slot.track.info().bytesResident} of ${slot.stream.contentLength} bytes)")
        engine.seek(target * 48)
        offload?.onSeek()
        slot.loader.kick()
        _progress.update { it.copy(positionMs = target) }
        publishState(positionMs = target)
    }

    private fun nextNow() {
        val u = _ui.value
        if (u.index + 1 < u.queue.size) startAt(u.index + 1, 0)
    }

    private fun prevNow() {
        val u = _ui.value
        if (_progress.value.positionMs > 3000 || u.index <= 0) {
            engine.seek(0)
            offload?.onSeek()
            cur?.loader?.kick()
            _progress.update { it.copy(positionMs = 0) }
            publishState(positionMs = 0)
        } else {
            startAt(u.index - 1, 0)
        }
    }

    private fun jumpNow(index: Int) {
        if (index in _ui.value.queue.indices) startAt(index, 0)
    }

    private fun playNow() {
        _ui.update { it.copy(wantPlay = true) }
        if (cur == null) {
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

    private fun startAt(index: Int, posMs: Long, autoplay: Boolean = true) {
        val song = _ui.value.queue.getOrNull(index) ?: return
        opening?.cancel()
        openedAt = Platform.monoMs()
        firstAudioPending = true
        xlog("open ${song.videoId} \"${song.title}\" at $posMs ms")
        _ui.update { it.copy(index = index, load = Load.Resolving, wantPlay = autoplay, badge = null) }
        _progress.value = Progress(posMs, song.durationMs, 0f)
        publishState(positionMs = posMs, playingOverride = autoplay)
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
        offload?.onTrackClosed()  // the offload client reopens a job for the new track on its next tick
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
                if (add.isNotEmpty()) {
                    _ui.update { it.copy(queue = it.queue + add) }
                    if (_ui.value.current != null) publishState()
                }
            }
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
                seekNow(args.optLong("position_ms") ?: 0)
                true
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
                if (i !in _ui.value.queue.indices) return@withContext false
                jumpNow(i)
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
                removeNow(args.optInt("index") ?: return@withContext false)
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
                setVocalMode(args.optBool("on") ?: false)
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

    /** Another device takes over: fade out, report the exact position, and give the track's RAM back (§6.6). */
    private suspend fun handleConnectYield(): JsonObject = withContext(serial) {
        _ui.update { it.copy(wantPlay = false) }
        if (engine.status().state == PlayState.PLAYING) {
            engine.pause(150)
            delay(160)  // wait out the smooth fade
        }
        val pos = (engine.status().cursor / 48).coerceAtLeast(0)
        _progress.update { it.copy(positionMs = pos) }
        lastPublishAt = Platform.monoMs()
        val old = cur
        cur = null
        dropNext()
        engine.setTrack(null, 0)
        old?.close()
        offload?.onTrackClosed()
        _ui.update { it.copy(playing = false, wantPlay = false, load = Load.Idle) }
        buildJsonObject {
            put("position_ms", pos)
            put("is_playing", false)
        }
    }

    /** We take over: the shared queue, the shared index and the position the broker froze (§6.6, step 6). */
    private suspend fun handleConnectTake(state: RemoteState, queue: RemoteQueue, play: Boolean) = withContext(serial) {
        val items = queue.items
        if (items.isEmpty()) return@withContext
        val idx = state.index.coerceIn(0, items.lastIndex)
        val elapsed = if (state.isPlaying && state.serverTs > 0) {
            ((connect?.serverNowMs() ?: Platform.nowMs()) - state.serverTs).coerceAtLeast(0)
        } else {
            0L
        }
        val pos = (state.positionMs + elapsed).coerceAtLeast(0)
        localSnapshot = null
        publishedQueueIds = emptyList()
        _ui.update { it.copy(queue = items, index = idx, remoteDevice = null) }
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
        val vocalReady = vocalOff && st.vocalMix >= 1000
        if (vocalReady && vocalOnAt > 0) {
            xlog("vocal off: instrumental after ${now - vocalOnAt} ms")
            vocalOnAt = 0L
        }
        _ui.update {
            it.copy(
                playing = st.state == PlayState.PLAYING,
                load = load,
                vocalReady = vocalReady,
            )
        }
        // Checkpoint every 30 s while playing (§6.4); nothing is published while another device is active.
        if (connect != null && st.state == PlayState.PLAYING && _ui.value.wantPlay && now - lastPublishAt >= 30_000) {
            publishState()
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
        if (remote) {
            localSnapshot = _ui.value
            engine.pause(120)
            _ui.update { it.copy(playing = false, wantPlay = false) }
        } else {
            val snap = localSnapshot
            localSnapshot = null
            if (snap != null) _ui.update { it.copy(queue = snap.queue, index = snap.index, remoteDevice = null) }
            _ui.update { it.copy(vocalOff = vocalOff) }
            if (cur == null) _progress.value = Progress(0, _ui.value.current?.durationMs ?: 0, 0f)
        }
    }

    private fun tickRemote(c: ConnectClient) {
        while (engine.pollEvent() != null) {
            // Our engine is not playing; its events are stale.
        }
        val st = c.state.value
        val items = c.queue.value.items
        val idx = if (items.isEmpty()) -1 else st.index.coerceIn(0, items.lastIndex)
        val song = items.getOrNull(idx)
        val dur = song?.durationMs ?: 0
        val next = _ui.value.copy(
            queue = items,
            index = idx,
            playing = st.isPlaying,
            wantPlay = st.isPlaying,
            remoteDevice = c.ui.value.remoteDeviceName,
            load = Load.Idle,
            badge = null,
            vocalOff = st.vocalOff,
            vocalReady = false,
        )
        if (next != _ui.value) _ui.value = next
        var pos = c.positionNowMs()
        if (dur > 0) pos = pos.coerceIn(0, dur)
        val p = Progress(pos, if (dur > 0) dur else _progress.value.durationMs, 0f)
        if (p != _progress.value) _progress.value = p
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
