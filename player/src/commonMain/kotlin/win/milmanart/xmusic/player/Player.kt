package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlin.concurrent.Volatile
import kotlin.random.Random
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked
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
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.InnerTubeException
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.innertube.dedupeSongs
import win.milmanart.xmusic.offload.OffloadClient
import win.milmanart.xmusic.offload.OffloadNow
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.telemetryJson
import win.milmanart.xmusic.topFrame
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

/** Which device hosts this player: PC local choices are recorded as [ChoiceOrigin.PC_LOCAL], phones keep the old origin. */
enum class HostDeviceKind { PHONE, PC }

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
    val repeat: String = "off",
    val shuffle: Boolean = false,
    /** Shared volume of the active playback, 0..1 (this phone's or the remote active device's). */
    val volume: Float = 1f,
    /** Short-lived indicator shown after hardware volume keys change a remote device («Galaxy Tab · 43%»). */
    val volumeHud: String? = null,
    /** Last audio output device error code from the engine, or null when playback output is healthy. */
    val audioDeviceError: Int? = null,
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
class Player(
    private val yt: InnerTube,
    private val http: HttpClient,
    private val engine: AudioEngine,
    private val hostDeviceKind: HostDeviceKind = HostDeviceKind.PHONE,
) {
    var downloads: Downloads? = null
    private val listens = ListenMeter()
    private val serial = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + serial + crashLogger("player"))
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("player"))
    internal val audioNetwork = AudioNetworkSpeed()

    /** Local choices (play, queue start, autoplay, local take-over) carry the host's origin. */
    private fun localOrigin(): ChoiceOrigin =
        if (hostDeviceKind == HostDeviceKind.PC) ChoiceOrigin.PC_LOCAL else ChoiceOrigin.PHONE_LOCAL
    private val shutdownLock = Any()
    @Volatile private var closed = false

    /**
     * Stops accepting commands and loads, cancels every player coroutine/loop (ticker, opening, preloading, radio,
     * stream loaders), clears the engine's next/current tracks and releases the current/preloaded slots.
     * Does not close [engine]: the owner closes the engine after this returns. Idempotent and bounded (~2 s max).
     */
    suspend fun shutdown() {
        val alreadyClosed = platformLocked(shutdownLock) {
            if (closed) true else {
                closed = true
                false
            }
        }
        if (alreadyClosed) return
        // Cleanup must finish even if the caller is cancelled mid-join; the whole block stays bounded (~2 s).
        withContext(NonCancellable) {
            opening?.cancel()
            opening = null
            preloading?.cancel()
            preloading = null
            remoteVolumeJob?.cancel()
            remoteVolumeJob = null
            volumeHudJob?.cancel()
            volumeHudJob = null
            volumePublishJob?.cancel()
            volumePublishJob = null
            val oldWarm = platformLocked(warmLock) {
                val j = warmJob
                warmJob = null
                warmVideoId = null
                warmAtMs = 0L
                j
            }
            oldWarm?.cancel()
            val scopeJob = scope.coroutineContext[Job]
            val ioJob = ioScope.coroutineContext[Job]
            scopeJob?.cancel()
            ioJob?.cancel()
            withTimeoutOrNull(2_000) {
                scopeJob?.join()
                ioJob?.join()
            }
            val oldCur = cur
            val oldNxt = nxt
            cur = null
            nxt = null
            engine.setNext(null)
            engine.setTrack(null, 0)
            oldNxt?.close()
            oldCur?.close()
            val hadError = _ui.value.audioDeviceError != null
            _ui.update {
                it.copy(
                    playing = false, wantPlay = false, load = Load.Idle, vocalReady = false,
                    focusBadge = null, vocalDownloadPct = null, vocalPreparing = false,
                    audioDeviceError = null,
                )
            }
            if (hadError) runCatching { onAudioDeviceError?.invoke(null) }
        }
    }

    fun onNetworkChanged() {
        if (closed) return
        audioNetwork.reset()
        scope.launch { if (quality == Quality.AUTO) dropNext() }
    }

    /** Optional resolver cache warmer (wired to InnerTube.warm in the host): best-effort, cancelled/replaced per track. */
    var streamWarmer: (suspend (videoId: String, quality: Quality, tier: AudioTier) -> Unit)? = null
    private val warmLock = Any()
    private var warmJob: Job? = null
    private var warmVideoId: String? = null
    private var warmAtMs = 0L

    /** Warms the stream cache for [videoId] in the background; the same id within 30 s is ignored, a new one cancels the old. */
    fun warmTrack(videoId: String) {
        if (closed) return
        val id = videoId.trim()
        if (id.isEmpty()) return
        val warmer = streamWarmer ?: return
        val now = Platform.monoMs()
        val q = quality
        platformLocked(warmLock) {
            if (closed) return@platformLocked
            if (id == warmVideoId && now - warmAtMs < 30_000L) return@platformLocked
            warmJob?.cancel()
            warmVideoId = id
            warmAtMs = now
            warmJob = ioScope.launch {
                runCatching { warmer(id, q, audioNetwork.tier(q)) }
            }
        }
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

    /** Called with the engine error code when the audio output fails, and with null when playback recovers. */
    var onAudioDeviceError: ((Int?) -> Unit)? = null

    private fun setAudioDeviceError(code: Int?) {
        if (_ui.value.audioDeviceError == code) return
        _ui.update { it.copy(audioDeviceError = code) }
        runCatching { onAudioDeviceError?.invoke(code) }
    }

    /**
     * Re-tries opening the audio output after a device error. Runs on the serial player dispatcher
     * (blocking device init must not run on the UI thread); the error clears only after playback is confirmed.
     */
    fun retryAudioDevice() {
        if (closed) return
        scope.launch { retryAudioDeviceNow() }
    }

    private fun retryAudioDeviceNow() {
        if (closed) return
        val slot = cur ?: return
        val status = engine.status()
        if (status.trackId != slot.track.id) engine.setTrack(slot.track, status.cursor.coerceAtLeast(0L))
        _ui.update { it.copy(wantPlay = true) }
        engine.play(15)
        publishState(playingOverride = true)
    }

    suspend fun trackMedia(videoId: String) = yt.trackMedia(videoId)
    suspend fun trackClip(videoId: String) = yt.trackClip(videoId)
    suspend fun trackArtist(artistId: String) = yt.trackArtist(artistId)
    suspend fun setTrackLike(videoId: String, liked: Boolean) = yt.setTrackLike(videoId, liked)
    suspend fun trackCaptions(videoId: String, clipId: String?) = yt.trackCaptions(videoId, clipId)
    suspend fun trackLyrics(lyricsId: String) = yt.trackLyrics(lyricsId)

    /** The like mark of the current track for the media notification and the home-screen widget. */
    private val _liked = MutableStateFlow(false)
    val liked: StateFlow<Boolean> = _liked.asStateFlow()

    /** Loads the like mark of the current track into [liked]; no track, no sign-in or a failure leaves it false. */
    fun refreshLiked() {
        if (closed) return
        val id = _ui.value.current?.videoId
        if (id == null || !yt.signedIn.value) {
            _liked.value = false
            return
        }
        scope.launch {
            val liked = runCatching { yt.trackMedia(id).liked }.getOrNull() ?: return@launch
            if (_ui.value.current?.videoId == id) _liked.value = liked
        }
    }

    /** Flips the like mark of the current track; needs a YouTube Music sign-in. */
    fun toggleLike() {
        if (closed) return
        val id = _ui.value.current?.videoId ?: return
        if (!yt.signedIn.value) {
            showToast(tr("Войдите в YouTube Music", "Sign in to YouTube Music"))
            return
        }
        val next = !_liked.value
        val song = _ui.value.current
        _liked.value = next
        Telemetry.log(
            "like_toggle",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            label = if (next) "like" else "unlike",
            payload = buildJsonObject {
                put("videoId", id)
                put("title", song?.title)
                put("artists", song?.artists?.joinToString(", "))
                put("album", song?.album)
                put("liked", next)
                put("wasLiked", !next)
            },
        )
        scope.launch {
            if (runCatching { yt.setTrackLike(id, next) }.isFailure) {
                _liked.value = !next
                Telemetry.log(
                    "like_failed",
                    source = "PLAYER",
                    payload = buildJsonObject {
                        put("videoId", id)
                        put("requestedLiked", next)
                    },
                )
                showToast(tr("Не удалось изменить отметку", "Couldn't update the like"))
            }
        }
    }

    /** Explicit like toggle from the full player (awaited, logged with the active choice and current volume UI). */
    suspend fun setLike(videoId: String, liked: Boolean): Boolean {
        if (closed) return false
        val song = _ui.value.current?.takeIf { it.videoId == videoId }
            ?: _ui.value.queue.firstOrNull { it.videoId == videoId }
        Telemetry.log(
            "like_toggle",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            label = if (liked) "like" else "unlike",
            payload = buildJsonObject {
                put("videoId", videoId)
                put("title", song?.title)
                put("artists", song?.artists?.joinToString(", "))
                put("album", song?.album)
                put("liked", liked)
                put("wasLiked", !liked)
            },
        )
        val ok = runCatching { yt.setTrackLike(videoId, liked) }.isSuccess
        if (ok) {
            if (_ui.value.current?.videoId == videoId) _liked.value = liked
        } else {
            Telemetry.log(
                "like_failed",
                source = "PLAYER",
                choiceId = choiceTracker?.currentChoiceId(),
                payload = buildJsonObject {
                    put("videoId", videoId)
                    put("requestedLiked", liked)
                },
            )
        }
        return ok
    }

    @Volatile
    private var volume: Float = 1f

    /** Android system stream volume bridge; when set, the engine gain stays at 1.0. */
    var volumeBridge: LocalVolumeBridge? = null

    /** Persists the local output gain when this device is the active one (non-bridge hosts). */
    var onVolumeChanged: ((Float) -> Unit)? = null

    private data class PendingVolume(val target: Float, val rev: Int, val deviceId: String?, val atMono: Long)

    @Volatile
    private var dragRemoteVolume: Float? = null
    private var remoteVolumeJob: Job? = null
    @Volatile
    private var pendingVolume: PendingVolume? = null
    private var pendingRemoteDeviceId: String? = null
    private var lastRemoteSentVolume: Float? = null
    private var lastRemoteSentDevice: String? = null
    private var volumeHudJob: Job? = null
    private var lastLocalSetMono = 0L
    private var volumePublishJob: Job? = null

    /** Drops a slider drag / pending remote confirmation when the active device changes or remote mode ends. */
    private fun resetRemoteVolumeState(deviceId: String? = null) {
        dragRemoteVolume = null
        remoteVolumeJob?.cancel()
        remoteVolumeJob = null
        pendingVolume = null
        lastRemoteSentVolume = null
        lastRemoteSentDevice = deviceId
    }

    @Volatile
    var quality: Quality = Quality.AUTO
        set(value) {
            if (field == value) return
            val previous = field
            field = value
            Telemetry.log(
                "quality_change",
                source = "SETTINGS",
                payload = buildJsonObject {
                    put("from", previous.name)
                    put("to", value.name)
                },
            )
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
        /** Target index in the queue when this slot was created (gapless switch lands here, not at old index + 1). */
        var queueIndex: Int,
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
    @Volatile private var radioFor: String? = null
    private val radioGenerationLock = Any()
    private var radioGeneration = 0L
    private fun radioGenNow(): Long = platformLocked(radioGenerationLock) { radioGeneration }
    private fun bumpRadioGeneration(): Long = platformLocked(radioGenerationLock) { ++radioGeneration }
    /** Shuffle index chosen ahead for a gapless preload; cleared whenever the queue/next slot changes. */
    private var plannedShuffleNext: Int? = null
    /** Test seam for shuffle picks; when null the default Random is used. */
    internal var shufflePick: ((Int) -> Int)? = null
    private fun pickNextIndex(size: Int, index: Int, repeatMode: String, shuffleOn: Boolean): Int? =
        nextIndexFor(size, index, repeatMode, shuffleOn, shufflePick ?: { Random.nextInt(it) })
    @Volatile private var failedInRow = 0
    private var stallsInTrack = 0
    private var lastStallCountedMs = 0L
    /** Test seam for radio results; when null the real InnerTube.radio is used. */
    internal var radioProvider: (suspend (videoId: String) -> List<Song>)? = null
    /** Test seam for stream resolution; when null (and no offline file/replacement) the real InnerTube.stream is used. */
    internal var streamResolver: (suspend (videoId: String, quality: Quality, tier: AudioTier) -> StreamInfo)? = null

    // Connect (phase M2): the link itself is in ConnectClient; here only the player side of it.
    private val connectJson = Json { encodeDefaults = true; explicitNulls = false }
    private var connect: ConnectClient? = null
    private var remoteMirror = false
    /** The play button took the account's place: Focus stays as it is here (inheriting it would download a model). */
    @Volatile private var takeOverKeepsFocus = false
    @Volatile private var takeOverInFlight = false
    private var localSnapshot: Pair<PlayerUi, Progress>? = null
    private var publishedQueueIds: List<String> = emptyList()
    private var publishedContext: String? = null
    private var publishedWindowStart = 0
    /** The account's saved place is taken at most once per process: a reconnect's `welcome` never moves the player. */
    private var serverResumeChecked = false
    private var lastPublishAt = 0L
    private var lastPublishedBuffering = false
    private var lastPublishedMetadata: PlaybackMetadata? = null
    private var offlineActionTs = 0L
    private data class RemoteSeek(val device: String?, val track: String, val rev: Int, val target: Long, val at: Long)
    private var remoteSeek: RemoteSeek? = null
    private var remoteRevision = -1

    @Volatile private var repeatMode: String = "off"
    @Volatile private var shuffleOn: Boolean = false
    var onQualityChanged: ((Quality) -> Unit)? = null

    /** Current playback position in ms (engine cursor when this track is loaded, else the shown position). */
    private fun currentPositionMs(): Long =
        transportPosition(_ui.value, engine.status()).coerceAtLeast(0L)

    /**
     * Changes the audio quality. With [applyNow] the current local track is reopened at the current position so the new
     * quality takes effect immediately; a remote active device gets a `set_quality` command instead. Re-selecting the
     * same quality is a no-op unless [force] is set; offline files are never reopened because their quality is fixed.
     */
    fun setQuality(q: Quality, applyNow: Boolean = false, force: Boolean = false) {
        if (closed) return
        if (!force && q == quality) return
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("set_quality", buildJsonObject { put("quality", q.name.lowercase()) })
            quality = q
            onQualityChanged?.invoke(q)
            return
        }
        quality = q
        onQualityChanged?.invoke(q)
        if (!applyNow) return
        scope.launch {
            if (closed || quality != q) return@launch
            val u = _ui.value
            val slot = cur
            if (slot == null || remoteMirror || u.current == null) return@launch
            if (slot.stream.client == "offline") return@launch
            if (!force && slot.quality == q) return@launch
            val pos = currentPositionMs()
            startAt(u.index, pos, autoplay = u.wantPlay)
        }
    }

    // Vocal removal (phase M3): the mode lives here, the offload link lives in OffloadClient.
    private var offload: OffloadClient? = null
    private var vocalOff = false
    private var vocalOnAt = 0L       // when the mode went on (for the «instrumental after N ms» log line)

    // Personalization choice episode tracker (pure local analytics; optional).
    @Volatile private var choiceTracker: ChoiceTracker? = null
    fun attachChoiceTracker(tracker: ChoiceTracker) {
        choiceTracker = tracker
    }

    /** Safe read-only snapshot for the incremental AudioMood PCM reader (caller must yield while Focus is busy). */
    fun activePcmSource(): Triple<String, AudioTrack, Long>? {
        val slot = cur ?: return null
        val epoch = choiceTracker?.currentEpoch() ?: 0L
        return Triple(slot.song.videoId, slot.track, epoch)
    }

    /** Current playback position in ms for incremental PCM reading. */
    fun currentCursorMs(): Long = (engine.status().cursor / 48L).coerceAtLeast(0L)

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
        if (closed) return
        connect = c
        c.onCmd = { action, args -> handleConnectCmd(action, args) }
        c.onCmdEnvelope = { env -> handleConnectCmdEnvelope(env) }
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
                    publishedContext = null
                    val pendingTs = offlineActionTs
                    offlineActionTs = 0L
                    val force = pendingTs > c.state.value.lastActionTs
                    publishState(
                        positionMs = _progress.value.positionMs,
                        playingOverride = true,
                        actionTs = pendingTs.takeIf { it > 0L },
                        forceLastAction = force,
                    )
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
        if (closed) return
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
        if (closed) return
        // No offload/Focus path (desktop slice): Focus is unavailable locally and cannot be requested remotely.
        if (offload == null) return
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
        if (closed) return
        if (on) scope.launch { setVocalMode(true, publish = false) }
    }

    private fun setVocalMode(on: Boolean, publish: Boolean = true) {
        if (closed) return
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
        Telemetry.log(
            "focus_mode",
            source = "PLAYER",
            label = if (on) "on" else "off",
            payload = buildJsonObject {
                put("enabled", on)
                put("published", publish)
                put("trackId", _ui.value.current?.videoId)
                put("remote", isRemote())
            },
        )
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
    private fun publishState(
        positionMs: Long? = null,
        playingOverride: Boolean? = null,
        actionTs: Long? = null,
        forceLastAction: Boolean = false,
    ) {
        val c = connect ?: return
        if (!c.ui.value.ready || (c.ui.value.remoteActive && !forceLastAction)) return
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
            put("volume", volume.toDouble())
            put("vocal_off", if (offload == null) false else vocalOff)
            put("quality", qualityName())
            put("repeat", repeatMode)
            put("shuffle", shuffleOn)
            if (c.supportsPlaybackMetadata) {
                put("playback_meta", metadata?.let { connectJson.encodeToJsonElement(PlaybackMetadata.serializer(), it) }
                    ?: kotlinx.serialization.json.JsonNull)
            }
        }
        val ids = window.items.map { it.videoId }
        val context = remoteQueueContext()
        val queue = if (ids == publishedQueueIds && context == publishedContext) {
            null
        } else {
            publishedQueueIds = ids
            publishedContext = context
            publishedWindowStart = window.start
            RemoteQueue(context = context, items = window.items)
        }
        c.publish(
            patch,
            queue,
            actionTs = actionTs,
            forceLastAction = forceLastAction,
            onResult = if (queue != null) {
                { ok ->
                    if (!ok && publishedQueueIds == ids && publishedContext == context) {
                        publishedQueueIds = emptyList()
                        publishedContext = null
                    }
                }
            } else null,
        )
        lastPublishedBuffering = buffering
        lastPublishedMetadata = metadata
        lastPublishAt = Platform.monoMs()
    }

    /** Shared queue context: "radio" while this host is playing a song's radio, otherwise null. */
    internal fun remoteQueueContext(): String? = if (radioFor != null) "radio" else null

    /** Current radio request generation (bumped by playSong/playQueue/setQueue); stale responses are dropped. */
    internal fun radioGenerationNow(): Long = radioGenNow()

    private fun qualityName(): String = when (quality) {
        Quality.HIGH -> "high"
        Quality.LOW -> "low"
        Quality.AUTO -> "auto"
    }

    private fun copyVolumeToUi(target: Float, bridge: LocalVolumeBridge?) {
        if (bridge != null) {
            val actual = runCatching { bridge.set(target) }.getOrDefault(target)
                .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: target
            volume = actual
            engine.setVolume(1f)
            lastLocalSetMono = Platform.monoMs()
        } else {
            volume = target
            engine.setVolume(target)
        }
    }

    private fun takeOver(c: ConnectClient) {
        val me = c.ui.value.deviceId ?: return
        // A second tap while the first transfer is still pending would send a second take and restart the track.
        if (takeOverInFlight) return
        takeOverInFlight = true
        scope.launch {
            takeOverKeepsFocus = true
            try {
                c.transfer(me, play = true).onFailure { e ->
                    takeOverKeepsFocus = false
                    val msg = e.message ?: tr("Не удалось перевести воспроизведение", "Could not transfer playback")
                    _toasts.tryEmit(msg)
                }
            } finally {
                takeOverInFlight = false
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
    fun playSong(song: Song, selection: SelectionMeta = SelectionMeta(source = ChoiceSource.SEARCH)) {
        if (closed) return
        bumpRadioGeneration()
        failedInRow = 0
        val remoteActive = connect?.ui?.value?.remoteActive == true
        Telemetry.log(
            "play_song",
            source = selection.source.name,
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("videoId", song.videoId)
                put("title", song.title)
                put("artists", song.artists.joinToString(", "))
                put("album", song.album)
                put("durationMs", song.durationMs)
                put("source", selection.source.name)
                put("prompted", selection.prompted || selection.source == ChoiceSource.HOME_CHIP)
                put("playlistId", selection.playlistId)
                put("playlistTitle", selection.playlistTitle)
                put("shelfTitle", selection.shelfTitle)
                put("moodCategoryId", selection.moodCategoryId)
                put("predictionId", selection.predictionId)
                put("candidateId", selection.candidateId)
                put("remoteActive", remoteActive)
                if (Telemetry.isDetailed()) {
                    put("selection", telemetryJson.encodeToJsonElement(SelectionMeta.serializer(), selection))
                }
            },
        )
        val playHere: (Boolean) -> Unit = { recordChoice ->
            scope.launch {
                syncRemoteMirror()
                if (!remoteMirror) {
                    if (recordChoice) {
                        choiceTracker?.onChoice(song.videoId, song.title, song.durationMs, localOrigin(), selection)
                    }
                    failedInRow = 0
                    setQueue(listOf(song), 0)
                    radioFor = song.videoId
                    launchRadio(song.videoId, radioGenNow())
                }
            }
        }
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            choiceTracker?.onChoice(
                song.videoId, song.title, song.durationMs, ChoiceOrigin.PHONE_TO_PC, selection, remoteConfirmed = false,
            )
            sendSetQueue(c, listOf(song), 0, 0, play = true, context = "radio", onUnavailable = { playHere(true) })
        } else {
            playHere(true)
        }
    }

    fun playQueue(
        songs: List<Song>,
        index: Int,
        selection: SelectionMeta = SelectionMeta(source = ChoiceSource.PLAYLIST),
    ) {
        if (closed) return
        bumpRadioGeneration()
        failedInRow = 0
        val chosen = songs.getOrNull(index)
        Telemetry.log(
            "play_queue",
            source = selection.source.name,
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("queueSize", songs.size)
                put("index", index)
                put("videoId", chosen?.videoId)
                put("title", chosen?.title)
                put("artists", chosen?.artists?.joinToString(", "))
                put("source", selection.source.name)
                put("prompted", selection.prompted || selection.source == ChoiceSource.HOME_CHIP)
                put("playlistId", selection.playlistId)
                put("playlistTitle", selection.playlistTitle)
                put("shelfTitle", selection.shelfTitle)
                put("moodCategoryId", selection.moodCategoryId)
                put("predictionId", selection.predictionId)
                put("candidateId", selection.candidateId)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
                if (Telemetry.isDetailed()) {
                    put("selection", telemetryJson.encodeToJsonElement(SelectionMeta.serializer(), selection))
                    put("queueIds", buildJsonArray { songs.forEach { add(JsonPrimitive(it.videoId)) } })
                }
            },
        )
        val playHere: (Boolean) -> Unit = { recordChoice ->
            scope.launch {
                syncRemoteMirror()
                if (!remoteMirror) {
                    if (recordChoice && chosen != null) {
                        choiceTracker?.onChoice(chosen.videoId, chosen.title, chosen.durationMs, localOrigin(), selection)
                    }
                    failedInRow = 0
                    radioFor = null
                    setQueue(songs, index)
                }
            }
        }
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            if (chosen != null) {
                choiceTracker?.onChoice(
                    chosen.videoId, chosen.title, chosen.durationMs, ChoiceOrigin.PHONE_TO_PC, selection, remoteConfirmed = false,
                )
            }
            sendSetQueue(c, songs, index, 0, play = true, context = null, onUnavailable = { playHere(true) })
        } else {
            playHere(true)
        }
    }

    fun toggle() {
        if (closed) return
        val c = connect
        Telemetry.log(
            "play_toggle",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("trackId", _ui.value.current?.videoId)
                put("title", _ui.value.current?.title)
                put("wantPlay", _ui.value.wantPlay)
                put("positionMs", _progress.value.positionMs)
                put("remoteActive", c?.ui?.value?.remoteActive == true)
            },
        )
        if (c != null && c.ui.value.remoteActive) {
            // Nothing plays anywhere: the button pressed here plays here, not on the device that last played.
            if (c.state.value.isPlaying) c.sendCmd("pause") else takeOver(c)
            return
        }
        scope.launch { if (_ui.value.wantPlay) pauseNow() else playNow() }
    }

    /** Pressing play while another device plays but is paused takes playback over here (§6.6). */
    fun play() {
        if (closed) return
        failedInRow = 0
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            if (!c.state.value.isPlaying) takeOver(c)
            return
        }
        scope.launch { playNow() }
    }

    fun pause() {
        if (closed) return
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            Telemetry.log("pause", source = "PLAYER", choiceId = choiceTracker?.currentChoiceId(), payload = buildJsonObject {
                put("trackId", _ui.value.current?.videoId)
                put("title", _ui.value.current?.title)
                put("remote", true)
            })
            c.sendCmd("pause")
            return
        }
        scope.launch { pauseNow() }
    }

    /** Pause only local playback (audio focus / becoming noisy), never sending pause to a remote player. */
    fun pauseLocal() {
        if (closed) return
        scope.launch {
            if (!remoteMirror) {
                Telemetry.log(
                    "pause",
                    source = "PLAYER",
                    choiceId = choiceTracker?.currentChoiceId(),
                    label = "focus_or_noisy",
                    payload = buildJsonObject {
                        put("trackId", _ui.value.current?.videoId)
                        put("title", _ui.value.current?.title)
                        put("positionMs", _progress.value.positionMs)
                        put("durationMs", _progress.value.durationMs)
                        put("reason", "focus_or_noisy")
                    },
                )
                pauseNow()
            }
        }
    }

    fun seekTo(ms: Long) {
        if (closed) return
        val songId = _ui.value.current?.videoId ?: return
        val remoteDevice = _ui.value.remoteDevice
        Telemetry.log(
            "seek_request",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("trackId", songId)
                put("title", _ui.value.current?.title)
                put("requestedMs", ms)
                put("positionMs", _progress.value.positionMs)
                put("durationMs", _progress.value.durationMs)
                put("remoteDevice", remoteDevice)
            },
        )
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
        if (closed) return
        failedInRow = 0
        Telemetry.log(
            "skip_next",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("trackId", _ui.value.current?.videoId)
                put("title", _ui.value.current?.title)
                put("index", _ui.value.index)
                put("queueSize", _ui.value.queue.size)
                put("positionMs", _progress.value.positionMs)
                put("shuffle", shuffleOn)
                put("repeat", repeatMode)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("next")
            return
        }
        scope.launch { nextNow() }
    }

    fun prev() {
        if (closed) return
        failedInRow = 0
        Telemetry.log(
            "skip_prev",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("trackId", _ui.value.current?.videoId)
                put("title", _ui.value.current?.title)
                put("index", _ui.value.index)
                put("queueSize", _ui.value.queue.size)
                put("positionMs", _progress.value.positionMs)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("prev")
            return
        }
        scope.launch { prevNow() }
    }

    fun jump(index: Int) {
        if (closed) return
        failedInRow = 0
        Telemetry.log(
            "queue_jump",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("fromIndex", _ui.value.index)
                put("toIndex", index)
                put("trackId", _ui.value.queue.getOrNull(index)?.videoId)
                put("title", _ui.value.queue.getOrNull(index)?.title)
                put("queueSize", _ui.value.queue.size)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("jump", buildJsonObject {
                put("index", index)
                put("queue_ver", c.queue.value.ver)
            })
            return
        }
        noteOfflineAction()
        scope.launch { jumpNow(index) }
    }

    fun enqueue(song: Song) {
        if (closed) return
        Telemetry.log(
            "queue_enqueue",
            source = "PLAYER",
            payload = buildJsonObject {
                put("videoId", song.videoId)
                put("title", song.title)
                put("artists", song.artists.joinToString(", "))
                put("queueSize", _ui.value.queue.size)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("enqueue", buildJsonObject {
                put("item", connectJson.encodeToJsonElement(Song.serializer(), song))
            })
            return
        }
        noteOfflineAction()
        scope.launch {
            val u = _ui.value
            if (u.queue.isEmpty()) setQueue(listOf(song), 0)
            else {
                _ui.update { it.copy(queue = it.queue + song) }
                publishState()
            }
        }
    }

    /**
     * «Играть следующим»: the first track goes right after the current one, and every next one after those already
     * added this way — the rest of the queue stays behind them. The cursor is dropped when the track changes.
     */
    private var nextInsertAt: Int? = null
    private var nextInsertTrackId: String? = null

    fun playNext(song: Song) {
        if (closed) return
        Telemetry.log(
            "queue_play_next",
            source = "PLAYER",
            payload = buildJsonObject {
                put("videoId", song.videoId)
                put("title", song.title)
                put("artists", song.artists.joinToString(", "))
                put("queueSize", _ui.value.queue.size)
                put("currentTrackId", _ui.value.current?.videoId)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("play_next", buildJsonObject {
                put("item", connectJson.encodeToJsonElement(Song.serializer(), song))
            })
            return
        }
        noteOfflineAction()
        scope.launch { insertPlayNextLocal(song) }
    }

    /** Inserts [song] into the FIFO play-next cursor: the first goes after the current track, later ones after those. */
    private fun insertPlayNextLocal(song: Song) {
        val u = _ui.value
        if (u.queue.isEmpty()) {
            setQueue(listOf(song), 0)
            return
        }
        val trackId = u.current?.videoId
        val at = nextInsertAt?.takeIf { nextInsertTrackId == trackId && it in 0..u.queue.size }
            ?: (u.index + 1).coerceIn(0, u.queue.size)
        val q = u.queue.toMutableList().apply { add(at, song) }
        val newIndex = if (at <= u.index) u.index + 1 else u.index
        _ui.update { it.copy(queue = q, index = newIndex) }
        nextInsertAt = at + 1
        nextInsertTrackId = trackId
        if (at == u.index + 1) {
            dropNext()
        } else {
            // Inserting before/at the preloaded or planned next shifts its queue index by one.
            nxt?.let { slot -> if (at <= slot.queueIndex) slot.queueIndex += 1 }
            plannedShuffleNext = plannedShuffleNext?.let { if (at <= it) it + 1 else it }
        }
        publishState()
    }

    fun removeAt(index: Int) {
        if (closed) return
        Telemetry.log(
            "queue_remove",
            source = "PLAYER",
            payload = buildJsonObject {
                put("index", index)
                put("trackId", _ui.value.queue.getOrNull(index)?.videoId)
                put("title", _ui.value.queue.getOrNull(index)?.title)
                put("currentIndex", _ui.value.index)
                put("queueSize", _ui.value.queue.size)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("remove", buildJsonObject {
                put("index", index)
                put("queue_ver", c.queue.value.ver)
            })
            return
        }
        noteOfflineAction()
        scope.launch { removeNow(index) }
    }

    fun setRepeat(mode: String) {
        if (closed) return
        val clean = if (mode in listOf("off", "all", "one")) mode else "off"
        Telemetry.log(
            "repeat_set",
            source = "PLAYER",
            label = clean,
            payload = buildJsonObject {
                put("mode", clean)
                put("previous", repeatMode)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("set_repeat", buildJsonObject { put("mode", clean) })
            return
        }
        noteOfflineAction()
        scope.launch {
            repeatMode = clean
            _ui.update { it.copy(repeat = clean) }
            plannedShuffleNext = null
            dropNext()
            publishState()
        }
    }

    fun setShuffle(on: Boolean) {
        if (closed) return
        Telemetry.log(
            "shuffle_set",
            source = "PLAYER",
            label = if (on) "on" else "off",
            payload = buildJsonObject {
                put("on", on)
                put("previous", shuffleOn)
                put("queueSize", _ui.value.queue.size)
                put("remoteActive", connect?.ui?.value?.remoteActive == true)
            },
        )
        val c = connect
        if (c != null && c.ui.value.remoteActive) {
            c.sendCmd("set_shuffle", buildJsonObject { put("on", on) })
            return
        }
        noteOfflineAction()
        scope.launch {
            shuffleOn = on
            _ui.update { it.copy(shuffle = on) }
            plannedShuffleNext = null
            dropNext()
            publishState()
        }
    }

    /** Connects the Android system-volume bridge and initializes the shared volume from it. */
    fun attachVolumeBridge(bridge: LocalVolumeBridge) {
        if (closed) return
        volumeBridge = bridge
        val initial = runCatching { bridge.get() }.getOrNull()
            ?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: volume
        volume = initial
        engine.setVolume(1f)
        _ui.update { it.copy(volume = initial) }
    }

    /** Restores the persisted local engine volume without publishing it (hosts without a system bridge). */
    fun restoreVolume(v: Float) {
        if (closed) return
        val clean = v.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        volume = clean
        engine.setVolume(if (volumeBridge != null) 1f else clean)
        _ui.update { it.copy(volume = clean) }
    }

    /**
     * Changes the volume of the active playback: system/engine volume on this phone, or `set_volume` to the active
     * device when another Connect device plays. `commit=false` is a live slider drag: local sound follows at once,
     * a remote command is coalesced to ~8/s, and `commit=true` sends/publishes the final value.
     */
    fun setVolume(v: Float, commit: Boolean = true) {
        if (closed) return
        val target = v.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        val c = connect
        val remote = c != null && c.ui.value.remoteActive
        if (remote) {
            val cc = c!!
            val activeId = cc.ui.value.activeDeviceId
            val previous = _ui.value.volume
            if (target == previous && !commit && pendingVolume?.target == target) return
            _ui.update { it.copy(volume = target) }
            if (activeId != null && (target != previous || pendingVolume?.target != target)) {
                pendingVolume = PendingVolume(target, cc.state.value.rev, activeId, Platform.monoMs())
            }
            if (commit) {
                // The UI already shows the dragged value, so `target != previous` is false after a live drag:
                // remember whether the throttled send was still waiting, and always flush an unsent value.
                val hadPendingDrag = dragRemoteVolume != null
                dragRemoteVolume = null
                remoteVolumeJob?.cancel()
                remoteVolumeJob = null
                val alreadySent = !hadPendingDrag && lastRemoteSentDevice == activeId && lastRemoteSentVolume == target
                if (!alreadySent && (target != previous || hadPendingDrag || lastRemoteSentDevice != activeId ||
                        lastRemoteSentVolume != target)) {
                    sendRemoteVolume(cc, activeId, target, previous)
                }
            } else {
                dragRemoteVolume = target
                if (remoteVolumeJob?.isActive != true) {
                    val deviceId = activeId
                    remoteVolumeJob = scope.launch {
                        delay(120)
                        val pending = dragRemoteVolume
                        dragRemoteVolume = null
                        val cc2 = connect
                        if (pending != null && cc2 != null && cc2.ui.value.remoteActive &&
                            cc2.ui.value.activeDeviceId == deviceId) {
                            val shown = cc2.state.value.volume.toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: pending
                            sendRemoteVolume(cc2, deviceId, pending, shown)
                        }
                    }
                }
            }
            return
        }
        val previous = volume
        val bridge = volumeBridge
        if (bridge != null) {
            val actual = runCatching { bridge.set(target) }.getOrDefault(target)
                .takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: target
            engine.setVolume(1f)
            volume = actual
            lastLocalSetMono = Platform.monoMs()
            _ui.update { it.copy(volume = actual) }
            if (commit) {
                if (actual != previous) {
                    Telemetry.log(
                        "volume_change",
                        source = "PLAYER",
                        choiceId = choiceTracker?.currentChoiceId(),
                        payload = buildJsonObject {
                            put("from", previous.toDouble())
                            put("to", actual.toDouble())
                            put("remote", false)
                        },
                    )
                }
                scheduleVolumePublish(immediate = true)
            } else {
                scheduleVolumePublish(immediate = false)
            }
            return
        }
        volume = target
        engine.setVolume(target)
        _ui.update { it.copy(volume = target) }
        if (commit) {
            onVolumeChanged?.invoke(target)
            if (c != null && c.ui.value.ready && !c.ui.value.remoteActive) publishState()
            if (target != previous) {
                Telemetry.log(
                    "volume_change",
                    source = "PLAYER",
                    choiceId = choiceTracker?.currentChoiceId(),
                    payload = buildJsonObject {
                        put("from", previous.toDouble())
                        put("to", target.toDouble())
                        put("remote", false)
                    },
                )
            }
        }
    }

    private fun sendRemoteVolume(c: ConnectClient, deviceId: String?, target: Float, from: Float) {
        val args = buildJsonObject {
            put("volume", target.toDouble())
            if (deviceId != null) put("expected_device_id", deviceId)
        }
        c.sendCmd("set_volume", args)
        lastRemoteSentDevice = deviceId
        lastRemoteSentVolume = target
        Telemetry.log(
            "volume_change",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("from", from.toDouble())
                put("to", target.toDouble())
                put("remote", true)
            },
        )
    }

    /**
     * One hardware/remote volume-key press: ±[delta] of the active playback's volume.
     * In remote mode a compact indicator replaces the system panel that [MainActivity] swallows.
     */
    fun adjustVolume(delta: Float, hud: Boolean = true) {
        if (closed) return
        val remote = isRemote()
        val base = if (remote) _ui.value.volume else volume
        setVolume(base + delta, commit = true)
        if (remote && hud) {
            val name = _ui.value.remoteDevice
            if (name != null) {
                val pct = ((_ui.value.volume * 100f + 0.5f).toInt()).coerceIn(0, 100)
                volumeHudJob?.cancel()
                _ui.update { it.copy(volumeHud = "$name · $pct%") }
                volumeHudJob = scope.launch {
                    delay(1500)
                    _ui.update { it.copy(volumeHud = null) }
                }
            }
        }
    }

    /** System STREAM_MUSIC changed (hardware keys local, other apps): mirror it and publish if we are active. */
    fun onLocalVolumeChanged(value: Float) {
        if (closed) return
        val clean = value.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return
        if (volumeBridge == null) return
        if (Platform.monoMs() - lastLocalSetMono < 250L) return
        if (kotlin.math.abs(clean - volume) < 0.005f) return
        volume = clean
        engine.setVolume(1f)
        // While another device plays, the phone's own stream volume is only a local cache: never overwrite
        // the remote slider / pending command with it, and never publish it to Connect.
        if (connect?.ui?.value?.remoteActive == true) return
        _ui.update { it.copy(volume = clean) }
        scheduleVolumePublish(immediate = false)
    }

    /**
     * Publishes this phone's local volume to Connect only when this device is already the active one:
     * a state.put from an idle remote would steal the active role (server.py on_state_put).
     */
    private fun scheduleVolumePublish(immediate: Boolean) {
        val c = connect ?: return
        if (!c.ui.value.ready || c.ui.value.remoteActive) return
        val me = c.ui.value.deviceId ?: return
        if (c.state.value.activeDeviceId != me) return
        if (immediate) {
            volumePublishJob?.cancel()
            volumePublishJob = null
            publishState()
            return
        }
        if (volumePublishJob?.isActive == true) return
        volumePublishJob = scope.launch {
            delay(120)
            val cc = connect ?: return@launch
            if (cc.ui.value.ready && !cc.ui.value.remoteActive && cc.state.value.activeDeviceId == cc.ui.value.deviceId) {
                publishState()
            }
        }
    }

    private fun noteOfflineAction() {
        val c = connect
        if (c != null && c.ui.value.linked && !c.ui.value.ready) {
            offlineActionTs = Platform.nowMs()
        }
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

    /**
     * Local snapshot of the queue and place for persistence: null while closed, without a current track or while
     * another device owns playback. Runs on the serial dispatcher so the state is read together.
     */
    suspend fun localResumePoint(): ResumePoint? = withContext(serial) {
        if (closed) return@withContext null
        val u = _ui.value
        if (u.current == null || u.remoteDevice != null || remoteMirror || isRemote()) return@withContext null
        resumePoint()
    }

    /**
     * Parks [point] paused only when the player is fully idle, local and [allowed] still permits it. The last
     * eligibility check and [park] happen in one nonsuspending block on the serial dispatcher; any failed guard
     * leaves playback, a competing open/selection and remote ownership untouched.
     */
    suspend fun parkIfIdle(point: ResumePoint, allowed: () -> Boolean): Boolean = withContext(serial) {
        if (closed) return@withContext false
        if (point.queue.isEmpty()) return@withContext false
        val u = _ui.value
        if (u.current != null || u.queue.isNotEmpty() || cur != null || opening?.isActive == true) return@withContext false
        if (u.wantPlay || u.remoteDevice != null || remoteMirror || isRemote()) return@withContext false
        if (serverResumeChecked) return@withContext false
        if (!allowed()) return@withContext false
        val index = point.index.coerceIn(0, point.queue.lastIndex)
        val posMs = point.positionMs.coerceAtLeast(0L)
        park(point.queue, index, posMs)
        true
    }

    /** Puts the saved queue back and starts it at the saved index and position ([ResumePoint.playing] decides autoplay). */
    fun restore(p: ResumePoint) {
        if (closed) return
        if (p.queue.isEmpty()) return
        val index = p.index.coerceIn(0, p.queue.lastIndex)
        Telemetry.log(
            "queue_restore",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("queueSize", p.queue.size)
                put("index", index)
                put("positionMs", p.positionMs)
                put("playing", p.playing)
                put("trackId", p.queue.getOrNull(index)?.videoId)
                put("title", p.queue.getOrNull(index)?.title)
            },
        )
        bumpRadioGeneration()
        scope.launch {
            radioFor = null
            if (!p.playing) {
                // Paused: shown at its place, nothing downloaded or published until «play».
                park(p.queue, index, p.positionMs.coerceAtLeast(0))
                return@launch
            }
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
        bumpRadioGeneration()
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
        bumpRadioGeneration()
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
        choiceTracker?.onSeek()
        engine.seek(seekTarget)
        slot.loader.kick()
        showSeek(target)
        publishState(positionMs = target)
        return true
    }

    private fun nextNow() {
        failedInRow = 0
        val u = _ui.value
        val n = u.queue.size
        if (n <= 0 || u.index !in u.queue.indices) return
        val shuffled = if (shuffleOn && n > 1) {
            plannedShuffleNext?.takeIf { it in u.queue.indices && it != u.index }
                ?: pickNextIndex(n, u.index, repeatMode, true)
        } else {
            null
        }
        val nextIdx = when {
            shuffled != null -> shuffled
            u.index + 1 < n -> u.index + 1
            repeatMode == "all" -> 0
            else -> null
        } ?: return
        plannedShuffleNext = null
        choiceTracker?.onUserSkip()
        startAt(nextIdx, 0)
    }

    private fun prevNow() {
        failedInRow = 0
        val u = _ui.value
        if (_progress.value.positionMs > 3000 || u.index <= 0) {
            seekNow(0)
        } else {
            startAt(u.index - 1, 0)
        }
    }

    private fun jumpNow(index: Int) {
        failedInRow = 0
        if (index in _ui.value.queue.indices) startAt(index, 0)
    }

    private fun playNow() {
        if (closed) return
        failedInRow = 0
        Telemetry.log(
            "play",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("trackId", _ui.value.current?.videoId)
                put("title", _ui.value.current?.title)
                put("positionMs", _progress.value.positionMs)
                put("durationMs", _progress.value.durationMs)
                put("index", _ui.value.index)
                put("queueSize", _ui.value.queue.size)
                put("remote", false)
            },
        )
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
        if (closed) return
        Telemetry.log(
            "pause",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("trackId", _ui.value.current?.videoId)
                put("title", _ui.value.current?.title)
                put("positionMs", _progress.value.positionMs)
                put("durationMs", _progress.value.durationMs)
                put("index", _ui.value.index)
                put("queueSize", _ui.value.queue.size)
                put("remote", false)
            },
        )
        _ui.update { it.copy(wantPlay = false) }
        engine.pause(120)
        publishState(playingOverride = false)
    }

    private fun startAt(
        index: Int, posMs: Long, autoplay: Boolean = true, replacement: StreamInfo? = null,
        automatic: Boolean = false,
    ) {
        if (closed) return
        val song = _ui.value.queue.getOrNull(index) ?: return
        Telemetry.log(
            if (automatic) "autoplay_start" else "track_start",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            payload = buildJsonObject {
                put("videoId", song.videoId)
                put("title", song.title)
                put("artists", song.artists.joinToString(", "))
                put("album", song.album)
                put("durationMs", song.durationMs)
                put("index", index)
                put("queueSize", _ui.value.queue.size)
                put("positionMs", posMs)
                put("autoplay", autoplay)
                put("automatic", automatic)
                put("repeat", repeatMode)
                put("shuffle", shuffleOn)
                if (Telemetry.isDetailed()) {
                    put("queueIds", buildJsonArray { _ui.value.queue.forEach { add(JsonPrimitive(it.videoId)) } })
                }
            },
        )
        opening?.cancel()
        openedAt = Platform.monoMs()
        seekTarget = -1
        seekApplied = true
        firstAudioPending = true
        stallsInTrack = 0
        xlog("open ${song.videoId} \"${song.title}\" at $posMs ms")
        _ui.update { it.copy(index = index, load = Load.Resolving, wantPlay = autoplay, badge = null,
            premium = false, focusBadge = null, vocalReady = false) }
        _progress.value = Progress(posMs, song.durationMs, 0f)
        if (automatic && preloadDeniedSongId == song.videoId) {
            stopForYouTubeSignIn()
            return
        }
        if (automatic) {
            choiceTracker?.onChoice(
                song.videoId, song.title, song.durationMs,
                localOrigin(), SelectionMeta(source = ChoiceSource.AUTOPLAY),
            )
        }
        publishState(positionMs = posMs, playingOverride = autoplay)
        val pre = nxt?.takeIf { replacement == null && it.song.videoId == song.videoId && it.quality == quality }
        if (pre != null) {
            nxt = null
            pre.queueIndex = index
            install(pre, posMs)
            return
        }
        dropNext()
        opening = scope.launch {
            try {
                val slot = open(song, fetchLimitMs = 0, replacement, queueIndex = index)
                install(slot, _progress.value.positionMs)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (e is InnerTubeException && e.loginRequired) {
                    stopForYouTubeSignIn()
                    return@launch
                }
                if (closed || _ui.value.index != index) return@launch
                val msg = e.message ?: e.toString()
                Telemetry.log(
                    "track_error",
                    source = "PLAYER",
                    choiceId = choiceTracker?.currentChoiceId(),
                    payload = buildJsonObject {
                        put("videoId", song.videoId)
                        put("title", song.title)
                        put("index", index)
                        put("positionMs", _progress.value.positionMs)
                        put("errorType", e::class.simpleName)
                        if (Telemetry.isDetailed()) put("message", msg.take(300))
                    },
                )
                failedInRow++
                _ui.update { it.copy(load = Load.Error(msg)) }
                _toasts.tryEmit(msg)
                val auto = _ui.value.wantPlay
                val nextIdx = failureNextIndex(index)
                if (auto && failedInRow < MAX_FAILED_IN_ROW && nextIdx != null) {
                    delay(2500)
                    if (!closed && _ui.value.index == index) {
                        if (_ui.value.wantPlay) startAt(nextIdx, 0, autoplay = true, automatic = true)
                        else stopAfterTrackFailure(msg)
                    }
                } else {
                    stopAfterTrackFailure(msg)
                }
            }
        }
    }

    /**
     * Stops playback after a track failure: releases the current/preloaded slots and the engine's tracks so a later
     * «play» reopens through [startAt], keeps pause intent, and shows the brake toast only at [MAX_FAILED_IN_ROW].
     */
    private fun stopAfterTrackFailure(msg: String) {
        engine.pause(60)
        dropNext()
        val old = cur
        cur = null
        engine.setTrack(null, 0)
        old?.close()
        offload?.onTrackClosed()
        _ui.update { it.copy(wantPlay = false, load = Load.Error(msg)) }
        if (failedInRow >= MAX_FAILED_IN_ROW) {
            _toasts.tryEmit(tr(
                "Воспроизведение остановлено после нескольких ошибок подряд",
                "Playback stopped after consecutive track errors",
            ))
        }
        publishState(playingOverride = false)
    }

    /** Next queue index to skip to after a resolve/stream failure; repeat-one and the end of the queue stop instead. */
    private fun failureNextIndex(index: Int): Int? {
        val size = _ui.value.queue.size
        if (size <= 0 || repeatMode == "one") return null
        return pickNextIndex(size, index, repeatMode, shuffleOn)
    }

    private fun stopForYouTubeSignIn() {
        val old = cur
        Telemetry.log(
            "playback_stopped",
            source = "PLAYER",
            choiceId = choiceTracker?.currentChoiceId(),
            label = "login_required",
            payload = buildJsonObject {
                put("trackId", old?.song?.videoId)
                put("title", old?.song?.title)
                put("positionMs", _progress.value.positionMs)
                put("reason", "login_required")
            },
        )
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
        if (closed) {
            slot.close()
            return
        }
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

    private suspend fun open(
        song: Song,
        fetchLimitMs: Long,
        replacement: StreamInfo? = null,
        queueIndex: Int = -1,
    ): Slot {
        if (closed) throw CancellationException("player shut down")
        val requestedQuality = quality
        val local = if (replacement == null) downloads?.open(song.videoId) else null
        val s = if (local != null) StreamInfo(song.videoId, 0, "", local.length, 0, song.durationMs,
            0, "offline", "", 0, Long.MAX_VALUE, null)
        else replacement ?: streamResolver?.invoke(song.videoId, requestedQuality, audioNetwork.tier(requestedQuality))
            ?: yt.stream(song.videoId, requestedQuality, audioNetwork.tier(requestedQuality))
        val t = try { engine.createTrack(s.contentLength, s.indexEnd) } catch (e: Throwable) {
            local?.close()
            throw e
        }
        if (fetchLimitMs > 0) t.setFetchLimitMs(fetchLimitMs)
        val loader = StreamLoader(
            http, yt, s, t, ioScope, requestedQuality, audioNetwork,
            local = local,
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
                    scope.launch {
                        if (nxt?.track === t) {
                            dropNext()
                        } else if (cur?.track === t && !remoteMirror && opening?.isActive != true) {
                            val msg = e.message ?: e.toString()
                            xlog("stream_fatal ${song.videoId}: $msg")
                            _ui.update { it.copy(load = Load.Error(msg)) }
                            _toasts.tryEmit(msg)
                            failedInRow++
                            val auto = _ui.value.wantPlay
                            val nextIdx = failureNextIndex(_ui.value.index)
                            if (auto && failedInRow < MAX_FAILED_IN_ROW && nextIdx != null) {
                                startAt(nextIdx, 0, autoplay = true, automatic = true)
                            } else {
                                stopAfterTrackFailure(msg)
                            }
                        }
                    }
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
        return Slot(song, s, t, loader, requestedQuality, queueIndex)
    }

    private fun dropNext() {
        preloading?.cancel()
        preloading = null
        preloadDeniedSongId = null
        plannedShuffleNext = null
        nxt?.close()
        nxt = null
        engine.setNext(null)
    }

    /** The next track is resolved and its first seconds decoded 20 s before the end (§3), for a gapless switch. */
    private fun maybePreload(posMs: Long, durMs: Long) {
        if (closed) return
        val u = _ui.value
        val slot = cur ?: return
        if (nxt != null || preloading?.isActive == true || opening?.isActive == true) return
        if (u.queue.isEmpty()) return
        val nextIdx: Int = when {
            repeatMode == "one" -> u.index.takeIf { it in u.queue.indices }
            shuffleOn -> plannedShuffleNext?.takeIf { it in u.queue.indices && it != u.index }
                ?: pickNextIndex(u.queue.size, u.index, repeatMode, true)?.also { plannedShuffleNext = it }
            u.index + 1 < u.queue.size -> u.index + 1
            repeatMode == "all" -> 0
            else -> null
        } ?: return
        val nextSong = u.queue.getOrNull(nextIdx) ?: return
        if (nextSong.videoId == preloadDeniedSongId || durMs <= 0 || durMs - posMs > 30_000) return
        preloading = scope.launch {
            try {
                val s = open(nextSong, fetchLimitMs = 30_000, queueIndex = nextIdx)
                if (_ui.value.queue.getOrNull(nextIdx)?.videoId == nextSong.videoId &&
                    cur === slot && s.quality == quality && nxt == null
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

    private fun launchRadio(videoId: String, gen: Long = radioGenNow()) {
        if (closed) return
        val provider = radioProvider
        ioScope.launch {
            val more = runCatching {
                if (provider != null) provider(videoId) else yt.radio(videoId)
            }.getOrDefault(emptyList())
            scope.launch { applyRadioResult(videoId, gen, more) }
        }
    }

    /** Appends a radio result only while it belongs to the current playback generation and radio. */
    internal suspend fun applyRadioResult(videoId: String, gen: Long, more: List<Song>) = withContext(serial) {
        if (closed) return@withContext
        if (gen != radioGenNow()) return@withContext
        if (radioFor != videoId && _ui.value.queue.lastOrNull()?.videoId != videoId) return@withContext
        val add = more.dedupeSongs(existing = _ui.value.queue)
        if (add.isNotEmpty()) {
            // One atomic change: a radio appends forever, so the played tail is dropped in the same update.
            val old = _ui.value
            val (queue, index) = trimPlayed(old.queue + add, old.index, RADIO_KEEP_PLAYED)
            val drop = old.index - index
            if (drop > 0) shiftPreloadForTrim(drop)
            _ui.update { it.copy(queue = queue, index = index) }
            if (_ui.value.current != null) publishState()
        }
    }

    /**
     * Keeps a preloaded / planned next slot pointing at the same songs after [trimPlayed] removed [drop] queue items
     * from the front. A preloaded slot whose track was inside the dropped tail is released and re-preloaded later.
     */
    private fun shiftPreloadForTrim(drop: Int) {
        if (drop <= 0) return
        val slot = nxt
        if (slot != null && slot.queueIndex < drop) {
            dropNext()
            return
        }
        slot?.queueIndex = slot.queueIndex - drop
        plannedShuffleNext = plannedShuffleNext?.let { if (it >= drop) it - drop else null }
    }

    // ---- Connect queue window (AC34) ----

    /** The slice of the queue that goes to Connect: at most 200 items, halved while its JSON is over the broker cap. */
    private fun connectQueueWindow(queue: List<Song>, index: Int, prevStart: Int?): QueueWindow {
        val (start, items) = fitConnectWindow(
            queue = queue,
            index = index,
            prevStart = prevStart,
            maxItems = CONNECT_QUEUE_ITEMS,
            maxBytes = CONNECT_QUEUE_MAX_BYTES,
            measureBytes = { list ->
                connectJson.encodeToJsonElement(ListSerializer(Song.serializer()), list)
                    .toString().encodeToByteArray().size
            },
        )
        return QueueWindow(start, items)
    }

    // ---- Connect: handler hooks (the active device executes remote commands) ----

    private suspend fun handleConnectCmdEnvelope(env: ConnectClient.CmdEnvelope): Boolean {
        if (closed) return false
        val own = connect?.ui?.value?.deviceId
        val fromOther = !env.from.isNullOrBlank() && env.from != own
        Telemetry.log(
            "remote_command",
            source = "CONNECT",
            label = env.action,
            payload = buildJsonObject {
                put("action", env.action)
                put("fromOtherDevice", fromOther)
                put("from", env.from)
                put("hasSetQueue", env.args["queue"] is JsonObject)
                if (Telemetry.isDetailed()) put("args", env.args)
            },
        )
        if (fromOther && env.action == "set_queue") {
            val items = parseItems(env.args["queue"] as? JsonObject)
            val idx = (env.args.optInt("index") ?: 0).coerceIn(0, (items.size - 1).coerceAtLeast(0))
            val song = items.getOrNull(idx)
            if (song != null) {
                choiceTracker?.onChoice(
                    song.videoId, song.title, song.durationMs,
                    ChoiceOrigin.PC_REMOTE, SelectionMeta(source = ChoiceSource.REMOTE_PC),
                )
            }
        }
        return handleConnectCmd(env.action, env.args)
    }

    private suspend fun handleConnectCmd(action: String, args: JsonObject): Boolean = withContext(serial) {
        if (closed) return@withContext false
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
                val qv = args.optInt("queue_ver")
                if (qv != null && connect != null && qv != connect!!.queue.value.ver) return@withContext false
                val i = args.optInt("index") ?: return@withContext false
                // The sender counted inside the queue window we published, not in this full queue.
                val full = i + publishedWindowStart
                if (full !in _ui.value.queue.indices) return@withContext false
                jumpNow(full)
                true
            }
            "set_queue" -> {
                val qobj = args["queue"] as? JsonObject
                val items = parseItems(qobj)
                if (items.isEmpty()) return@withContext false
                val idx = (args.optInt("index") ?: 0).coerceIn(0, items.lastIndex)
                val ctx = qobj?.optString("context")
                radioFor = if (ctx == "radio") items.lastOrNull()?.videoId else null
                setQueue(items, idx, (args.optLong("position_ms") ?: 0).coerceAtLeast(0), args.optBool("play") ?: true)
                true
            }
            "enqueue" -> insertConnectItem(args["item"], asNext = false)
            "play_next" -> insertConnectItem(args["item"], asNext = true)
            "remove" -> {
                val qv = args.optInt("queue_ver")
                if (qv != null && connect != null && qv != connect!!.queue.value.ver) return@withContext false
                // As with "jump": the index is relative to the published window.
                val idx = args.optInt("index") ?: return@withContext false
                removeNow(idx + publishedWindowStart)
            }
            "set_volume" -> {
                val v = args.optDouble("volume") ?: return@withContext false
                if (!v.isFinite()) return@withContext false
                val previous = volume
                val target = v.toFloat().coerceIn(0f, 1f)
                val bridge = volumeBridge
                copyVolumeToUi(target, bridge)
                _ui.update { it.copy(volume = volume) }
                if (bridge == null) onVolumeChanged?.invoke(volume)
                if (volume != previous) {
                    Telemetry.log(
                        "volume_change",
                        source = "CONNECT",
                        choiceId = choiceTracker?.currentChoiceId(),
                        payload = buildJsonObject {
                            put("from", previous.toDouble())
                            put("to", volume.toDouble())
                            put("remote", true)
                        },
                    )
                }
                publishState()
                true
            }
            "set_quality" -> {
                val q = when (args.optString("quality")) {
                    "high" -> Quality.HIGH
                    "low" -> Quality.LOW
                    "auto" -> Quality.AUTO
                    else -> return@withContext false
                }
                setQuality(q, applyNow = cur != null)
                publishState()
                true
            }
            "set_repeat" -> {
                val mode = args.optString("mode")
                if (mode !in listOf("off", "all", "one")) return@withContext false
                repeatMode = mode!!
                _ui.update { it.copy(repeat = mode) }
                plannedShuffleNext = null
                dropNext()
                publishState()
                true
            }
            "set_shuffle" -> {
                val on = args.optBool("on") ?: return@withContext false
                shuffleOn = on
                _ui.update { it.copy(shuffle = on) }
                plannedShuffleNext = null
                dropNext()
                publishState()
                true
            }
            "set_vocal_off" -> {
                // A device without any Focus/offload path must not advertise or accept Focus commands.
                if (offload == null) return@withContext false
                // Without an explicit "on" the command is refused: Focus is never switched off by a default.
                val on = args.optBool("on") ?: return@withContext false
                setVocalMode(on)
                true
            }
            else -> false
        }
    }

    private fun insertConnectItem(el: JsonElement?, asNext: Boolean): Boolean {
        if (closed) return false
        val song = parseSong(el) ?: return false
        if (asNext) {
            insertPlayNextLocal(song)
            return true
        }
        val u = _ui.value
        if (u.queue.isEmpty()) {
            setQueue(listOf(song), 0)
            return true
        }
        val q = u.queue.toMutableList()
        val at = q.size
        q.add(at, song)
        _ui.update { it.copy(queue = q) }
        if (at == u.index + 1) dropNext()
        publishState()
        return true
    }

    private fun removeNow(i: Int): Boolean {
        if (closed) return false
        val u = _ui.value
        if (i !in u.queue.indices || i == u.index) return false
        val q = u.queue.toMutableList().also { it.removeAt(i) }
        val idx = if (i < u.index) u.index - 1 else u.index
        _ui.update { it.copy(queue = q, index = idx) }
        dropNext()
        publishState()
        return true
    }

    /** Another device takes over: report exact position + track/queue at once and fade out without blocking yield (§6.6). */
    private suspend fun handleConnectYield(): JsonObject = withContext(serial) {
        if (closed) return@withContext buildJsonObject { }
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
        choiceTracker?.onTransfer(ChoiceOrigin.PHONE_TO_PC, remoteConfirmed = false)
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
                val context = remoteQueueContext()
                put("queue", buildJsonObject {
                    if (context != null) put("context", context)
                    put("items", connectJson.encodeToJsonElement(ListSerializer(Song.serializer()), window.items))
                })
            }
        }
    }

    /** We take over: the shared queue, the shared index and the position the broker froze (§6.6, step 6). */
    private suspend fun handleConnectTake(state: RemoteState, queue: RemoteQueue, play: Boolean): Boolean = withContext(serial) {
        if (closed) return@withContext false
        val shared = queue.items
        val current = _ui.value.queue
        val sharedIdx = shared.remoteTrackIndex(state)
        val currentIdx = current.remoteTrackIndex(state)
        val frozenTrackId = state.trackId
        val items: List<Song>
        val idx: Int
        when {
            sharedIdx >= 0 -> {
                items = shared
                idx = sharedIdx
            }
            currentIdx >= 0 -> {
                items = current
                idx = currentIdx
            }
            frozenTrackId != null -> {
                // The queue did not carry the frozen track: synthesise a one-track queue so the take-over still works.
                items = listOf(
                    Song(videoId = frozenTrackId, title = frozenTrackId, durationMs = state.playbackMeta?.durationMs ?: 0L),
                )
                idx = 0
            }
            else -> return@withContext false
        }
        val elapsed = if (state.isPlaying && !state.isBuffering && state.serverTs > 0) {
            ((connect?.serverNowMs() ?: Platform.nowMs()) - state.serverTs).coerceAtLeast(0)
        } else {
            0L
        }
        val pos = (state.positionMs + elapsed).coerceAtLeast(0)
        remoteMirror = false
        localSnapshot = null
        publishedQueueIds = emptyList()
        publishedContext = null
        pendingRemoteDeviceId = null
        resetRemoteVolumeState()
        volumeHudJob?.cancel()
        // Ear safety: each device keeps its own output volume; do not copy the previous device's level here.
        val ownVolume = volumeBridge?.let { runCatching { it.get() }.getOrNull() } ?: volume
        volume = ownVolume.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        engine.setVolume(if (volumeBridge != null) 1f else volume)
        if (volumeBridge == null) onVolumeChanged?.invoke(volume)
        val rep = if (state.repeat in listOf("off", "all", "one")) state.repeat else "off"
        repeatMode = rep
        shuffleOn = state.shuffle
        // A transfer continues the session's Focus; the play button's own take-over must not switch it on here.
        // A device without offload/Focus support never inherits Focus from the shared session state.
        val keepFocus = takeOverKeepsFocus
        takeOverKeepsFocus = false
        val focusOn = if (offload == null) false else if (keepFocus) vocalOff else state.vocalOff
        _ui.update { it.copy(queue = items, index = idx, remoteDevice = null, badge = null, premium = false,
            focusBadge = null, vocalOff = focusOn, vocalReady = false, repeat = rep, shuffle = state.shuffle,
            volume = volume) }
        if (!keepFocus) setVocalMode(focusOn, publish = false)
        dropNext()
        bumpRadioGeneration()
        radioFor = if (queue.context == "radio") items.firstOrNull()?.videoId else null
        choiceTracker?.onTransfer(localOrigin())
        startAt(idx, pos, play)
        true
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
                        choiceTracker?.onChoice(
                            n.song.videoId, n.song.title, n.stream.durationMs,
                            localOrigin(), SelectionMeta(source = ChoiceSource.AUTOPLAY),
                        )
                        plannedShuffleNext = null
                        failedInRow = 0
                        stallsInTrack = 0
                        _ui.update { state ->
                            val landing = landingIndexFor(state.queue, n.queueIndex, n.song.videoId, state.index)
                            state.copy(index = landing, badge = n.stream.label, premium = n.stream.itag == 774)
                        }
                        _progress.value = Progress(0, n.stream.durationMs, 0f)
                        publishState(positionMs = 0, playingOverride = true)
                    }
                }
                is EngineEvent.TrackEnded -> {
                    val u = _ui.value
                    if (cur?.track?.id == ev.trackId) {
                        Telemetry.log(
                            "track_ended",
                            source = "PLAYER",
                            choiceId = choiceTracker?.currentChoiceId(),
                            payload = buildJsonObject {
                                put("trackId", u.current?.videoId)
                                put("title", u.current?.title)
                                put("index", u.index)
                                put("queueSize", u.queue.size)
                                put("durationMs", _progress.value.durationMs)
                                put("positionMs", _progress.value.positionMs)
                                put("wantPlay", u.wantPlay)
                                put("repeat", repeatMode)
                                put("shuffle", shuffleOn)
                            },
                        )
                    }
                    if (cur?.track?.id == ev.trackId && opening?.isActive != true && u.wantPlay) {
                        val n = u.queue.size
                        when {
                            repeatMode == "one" && u.index in 0 until n -> startAt(u.index, 0, automatic = true)
                            shuffleOn && n > 1 -> {
                                val nextIdx = plannedShuffleNext?.takeIf { it in u.queue.indices && it != u.index }
                                    ?: pickNextIndex(n, u.index, repeatMode, true)
                                    ?: u.queue.indices.first { it != u.index }
                                plannedShuffleNext = null
                                startAt(nextIdx, 0, automatic = true)
                            }
                            u.index + 1 < n -> startAt(u.index + 1, 0, automatic = true)
                            repeatMode == "all" && n > 0 -> startAt(0, 0, automatic = true)
                            else -> {
                                _ui.update { it.copy(wantPlay = false) }
                                publishState(positionMs = maxOf(0L, engine.status().cursor / 48), playingOverride = false)
                            }
                        }
                    }
                }
                is EngineEvent.Buffering -> {
                    xlog("buffering ${if (ev.on) "on" else "off"}")
                    if (ev.on && cur?.track?.id == ev.trackId && !remoteMirror && _ui.value.load == Load.Idle) {
                        stallsInTrack++
                        val nowMono = Platform.monoMs()
                        if (stallsInTrack >= 2 && (lastStallCountedMs == 0L || nowMono - lastStallCountedMs >= 5_000L)) {
                            stallsInTrack = 0
                            lastStallCountedMs = nowMono
                            audioNetwork.stall(audioNetwork.generation)
                        }
                    }
                }
                is EngineEvent.DeviceError -> {
                    xlog("audio device error (code ${ev.code})")
                    setAudioDeviceError(ev.code)
                }
            }
        }
        val st = engine.status()
        val slot = cur
        if (slot == null || st.trackId != slot.track.id || slot.song.videoId != _ui.value.current?.videoId ||
            _ui.value.load == Load.Resolving) {
            if (st.state == PlayState.PLAYING && st.trackId != 0L) setAudioDeviceError(null)
            _ui.update { it.copy(playing = st.state == PlayState.PLAYING && slot != null) }
            return
        }
        if (st.state == PlayState.PLAYING && !st.buffering) setAudioDeviceError(null)
        val info = slot.track.info()
        val now = Platform.monoMs()
        val audible = st.state == PlayState.PLAYING && !st.buffering
        downloads?.let { library ->
            if (listens.sample(slot.track.id, now, st.cursor / 48, slot.song.durationMs,
                    audible && library.state.value.smart)) library.heard(slot.song)
        }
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
        choiceTracker?.onTick(
            trackId = slot.song.videoId,
            playing = st.state == PlayState.PLAYING,
            buffering = st.buffering || !info.headerReady,
            volume = volume,
            cursorMs = (st.cursor / 48L).coerceAtLeast(0L),
            durationMs = durMs,
            nowMonoMs = now,
        )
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
        if (failedInRow > 0 && st.state == PlayState.PLAYING && (st.framesPlayed > 0 || load == Load.Idle)) {
            failedInRow = 0
        }
        val vocalReady = vocalOff && st.vocalMix >= 1000
        if (vocalReady && vocalOnAt > 0) {
            xlog("vocal off: instrumental after ${now - vocalOnAt} ms")
            Telemetry.log("focus_first_audible", source = "FOCUS", payload = buildJsonObject {
                put("elapsedMs", now - vocalOnAt)
                put("source", offload?.focusBadge())
            })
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
                launchRadio(it, radioGenNow())
            }
        }
    }

    /**
     * Index of [videoId] in [queue] for a gapless [EngineEvent.TrackChanged]: prefer the preloaded slot's queue index
     * when it still points at that song, otherwise fall back to the nearest matching videoId, then to [fallback].
     */
    private fun landingIndexFor(queue: List<Song>, candidate: Int, videoId: String, fallback: Int): Int {
        if (queue.isEmpty()) return fallback
        val clamped = candidate.coerceIn(0, queue.lastIndex)
        if (queue[clamped].videoId == videoId) return clamped
        var best = -1
        var bestDistance = Int.MAX_VALUE
        for (i in queue.indices) {
            if (queue[i].videoId == videoId) {
                val d = kotlin.math.abs(i - clamped)
                if (d < bestDistance) {
                    best = i
                    bestDistance = d
                }
            }
        }
        return if (best >= 0) best else clamped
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
            pendingRemoteDeviceId = null
            resetRemoteVolumeState()
            volumeHudJob?.cancel()
            _ui.update { it.copy(playing = false, wantPlay = false, volumeHud = null) }
        } else {
            val presence = connect?.ui?.value
            val takingOver = presence?.activeDeviceId != null && presence.activeDeviceId == presence.deviceId
            val displayed = _ui.value to _progress.value
            val (local, progress) = if (takingOver) displayed
                else localSnapshot?.takeIf { it.first.current != null } ?: displayed
            localSnapshot = null
            val localVolume = volumeBridge?.let { runCatching { it.get() }.getOrNull() } ?: volume
            volume = localVolume.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
            engine.setVolume(if (volumeBridge != null) 1f else volume)
            pendingRemoteDeviceId = null
            resetRemoteVolumeState()
            volumeHudJob?.cancel()
            _ui.value = local.copy(
                remoteDevice = null, vocalOff = vocalOff, playing = false, wantPlay = false, load = Load.Idle,
                volume = volume, volumeHud = null,
            )
            _progress.value = progress
            publishedQueueIds = emptyList()
            publishedContext = null
        }
    }

    private fun tickRemote(c: ConnectClient) {
        while (engine.pollEvent() != null) {
            // Our engine is not playing; its events are stale.
        }
        val st = c.state.value
        val activeId = c.ui.value.activeDeviceId
        if (activeId != pendingRemoteDeviceId) {
            // A slider drag, throttled send or pending confirmation belongs to one active device only.
            pendingRemoteDeviceId = activeId
            resetRemoteVolumeState(activeId)
            if (_ui.value.volumeHud != null) _ui.update { it.copy(volumeHud = null) }
        }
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
        val incomingVolume = st.volume.toFloat().takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: shown.volume
        val shownVolume = pendingVolume?.let { pending ->
            // Android rounds STREAM_MUSIC to its own step count (7/10/15 steps: up to ~±0.071 on 7 steps),
            // so compare with one full step of the coarsest media stream instead of a fixed 0.03.
            val confirmed = st.activeDeviceId == pending.deviceId && st.rev != pending.rev &&
                kotlin.math.abs(incomingVolume - pending.target) <= 0.08f
            val expired = Platform.monoMs() - pending.atMono > 1200L
            val deviceChanged = activeId != pending.deviceId
            if (confirmed || expired || deviceChanged) {
                pendingVolume = null
                incomingVolume
            } else pending.target
        } ?: incomingVolume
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
            repeat = st.repeat,
            shuffle = st.shuffle,
            volume = shownVolume,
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

/**
 * Pure next-track rule for gapless preload and failure retries: repeat-one stays on the same index, shuffle picks any
 * other index (never the current one), otherwise advance, wrap to 0 on repeat-all, or return null at the end.
 */
internal fun nextIndexFor(
    size: Int,
    index: Int,
    repeatMode: String,
    shuffleOn: Boolean,
    randomInt: (Int) -> Int = { Random.nextInt(it) },
): Int? {
    if (size <= 0) return null
    if (repeatMode == "one") return index.coerceIn(0, size - 1)
    val cur = index.coerceIn(0, size - 1)
    if (shuffleOn && size > 1) {
        val pick = randomInt(size - 1).coerceIn(0, size - 2)
        return if (pick < cur) pick else pick + 1
    }
    if (index + 1 < size) return index + 1
    if (repeatMode == "all") return 0
    return null
}

private val PlayerJson = Json { ignoreUnknownKeys = true; isLenient = true; explicitNulls = false }

/** One queue slice sent to Connect: [start] is its offset in the full queue. */
private class QueueWindow(val start: Int, val items: List<Song>)

/** Connect carries at most this many queue items; the broker refuses a `state.put` whose queue JSON is over the cap. */
private const val CONNECT_QUEUE_ITEMS = 200
private const val CONNECT_QUEUE_MAX_BYTES = 200_000
/** Consecutive resolve/stream failures after which automatic skipping stops and playback pauses. */
private const val MAX_FAILED_IN_ROW = 3
/** Played tracks kept behind the current one when a radio grows the queue. */
private const val RADIO_KEEP_PLAYED = 100
