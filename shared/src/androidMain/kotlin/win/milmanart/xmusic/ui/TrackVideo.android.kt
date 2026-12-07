package win.milmanart.xmusic.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.player.Progress
import win.milmanart.xmusic.xlog
import kotlin.math.abs

internal actual val trackVideoAvailable = true

@Composable
internal actual fun TrackVideo(
    clip: TrackClip,
    progress: StateFlow<Progress>,
    playing: Boolean,
    modifier: Modifier,
    onUnavailable: () -> Unit,
) = key(clip) {
    var aspect by remember { mutableFloatStateOf(16f / 9f) }
    var hasFrame by remember { mutableStateOf(false) }
    var foreground by remember { mutableStateOf(false) }
    val failure by rememberUpdatedState(onUnavailable)
    val frame by progress.collectAsStateWithLifecycle()
    var video by remember { mutableStateOf<ClipTexture?>(null) }

    LifecycleResumeEffect(clip) {
        foreground = true
        onPauseOrDispose {
            foreground = false
            video?.sync(frame, false)
        }
    }

    BoxWithConstraints(
        modifier.alpha(if (hasFrame && foreground) 1f else 0f).background(Color.Black),
        contentAlignment = Alignment.Center,
    ) {
        val width = minOf(maxWidth, maxHeight * aspect)
        AndroidView(
            modifier = Modifier.size(width, width / aspect),
            factory = { context ->
                ClipTexture(context, clip, { aspect = it }, { hasFrame = it }, { failure() })
                    .also { video = it }
            },
            onRelease = { it.close(); video = null },
            update = { it.sync(frame, playing && foreground) },
        )
    }
}

private class ClipTexture(
    context: Context,
    private val clip: TrackClip,
    private val onAspect: (Float) -> Unit,
    private val onFrame: (Boolean) -> Unit,
    private val onUnavailable: () -> Unit,
) : TextureView(context), TextureView.SurfaceTextureListener {
    private var surface: Surface? = null
    private var player: MediaPlayer? = null
    private var source: ChunkedClipSource? = null
    private var frame = Progress()
    private var running = false
    private var prepared = false
    private var seeking = false
    private var appliedSeek = -1L
    private var drawn = false
    private var leadMs = START_LEAD_MS
    private var seekStartedAt = 0L
    private var appliedSpeed = 1f
    private var speedRefused = false
    private var lastLogAt = 0L

    init {
        surfaceTextureListener = this
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface = Surface(texture)
        val media = MediaPlayer().also { player = it }
        media.setOnErrorListener { _, _, _ -> unavailable(); true }
        media.setOnInfoListener { source, event, _ ->
            if (source !== player || event != MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) false
            else {
                revealFrame()
                true
            }
        }
        media.setOnPreparedListener {
            if (player === it) {
                prepared = true
                reconcile(it)
            }
        }
        media.setOnSeekCompleteListener {
            if (player === it) {
                // The next seek aims ahead by what seeks take here (running average, 50 ms .. 1 s).
                if (running && seekStartedAt > 0) {
                    val took = SystemClock.elapsedRealtime() - seekStartedAt
                    leadMs = ((leadMs + took) / 2).coerceIn(MIN_LEAD_MS, MAX_LEAD_MS)
                }
                seekStartedAt = 0L
                seeking = false
                reconcile(it)
            }
        }
        media.setOnVideoSizeChangedListener { _, videoWidth, videoHeight ->
            if (videoWidth > 0 && videoHeight > 0) onAspect(videoWidth.toFloat() / videoHeight)
        }
        try {
            // Bounded pieces: an open-ended request is throttled to about the clip bitrate (10+ s to start).
            media.setDataSource(ChunkedClipSource(clip.url, clip.userAgent).also { source = it })
            media.setSurface(surface)
            media.setVolume(0f, 0f)
            media.prepareAsync()
        } catch (_: Exception) {
            unavailable()
        }
    }

    fun sync(progress: Progress, playing: Boolean) {
        frame = progress
        running = playing
        val media = player
        if (prepared && media != null) reconcile(media)
    }

    /**
     * Keeps the muted clip on the AUDIBLE position (engine position minus the device output latency, moved on by the
     * time since it was read), like the desktop's clipSurface.sync. Far off (or paused): one seek, aimed ahead by what
     * seeks have been taking. Close: the clip's speed nudges it in (no seek, so no stutter).
     */
    private fun reconcile(media: MediaPlayer) {
        try {
            val now = SystemClock.elapsedRealtime()
            val moving = running && frame.atMs > 0 && now - frame.atMs in 0..MAX_EXTRAPOLATE_MS
            val target = (frame.positionMs - frame.latencyMs + if (moving) now - frame.atMs else 0L).coerceAtLeast(0)
            if (frame.positionMs >= media.duration && media.duration > 0) {
                if (media.isPlaying) media.pause()
                if (drawn) {
                    drawn = false
                    onFrame(false)
                }
                return
            }
            if (!running && media.isPlaying) media.pause()
            if (seeking) return
            val d = media.currentPosition - target  // > 0: the clip is ahead of what is heard
            if (now - lastLogAt >= 5_000L) {
                lastLogAt = now
                xlog("video sync: d=${d}ms latency=${frame.latencyMs}ms speed=$appliedSpeed lead=${leadMs}ms")
            }
            val explicitSeek = frame.seekRevision != appliedSeek
            appliedSeek = frame.seekRevision
            if (!running) {
                if (abs(d) > PAUSED_TOLERANCE_MS || explicitSeek) seek(media, target)
                return
            }
            if (abs(d) > SEEK_THRESHOLD_MS || (explicitSeek && abs(d) > PAUSED_TOLERANCE_MS)) {
                seek(media, target + leadMs)
                return
            }
            if (!media.isPlaying) media.start()
            val speed = if (abs(d) <= IN_SYNC_MS) 1f else (1f - d / 1000f * SPEED_GAIN).coerceIn(MIN_SPEED, MAX_SPEED)
            if (!speedRefused && abs(speed - appliedSpeed) >= 0.01f) {
                // Only while playing: on a paused player setPlaybackParams would start it.
                media.playbackParams = media.playbackParams.setSpeed(speed)
                appliedSpeed = speed
            }
        } catch (_: IllegalStateException) {
            unavailable()
        } catch (_: IllegalArgumentException) {
            speedRefused = true  // this decoder refuses speed changes: stay at 1x, seeks still correct the drift
            appliedSpeed = 1f
        }
    }

    private fun seek(media: MediaPlayer, toMs: Long) {
        seeking = true
        seekStartedAt = SystemClock.elapsedRealtime()
        if (appliedSpeed != 1f && media.isPlaying) {
            media.playbackParams = media.playbackParams.setSpeed(1f)
            appliedSpeed = 1f
        }
        media.seekTo(toMs.coerceAtLeast(0), MediaPlayer.SEEK_CLOSEST)
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = revealFrame()

    private fun revealFrame() {
        if (prepared && !drawn) {
            drawn = true
            onFrame(true)
        }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        releaseMedia()
        return true
    }

    private fun unavailable() {
        if (player != null) {
            releaseMedia()
            onUnavailable()
        }
    }

    fun close() {
        surfaceTextureListener = null
        releaseMedia()
    }

    private companion object {
        const val SEEK_THRESHOLD_MS = 600L
        const val PAUSED_TOLERANCE_MS = 50L
        const val IN_SYNC_MS = 30L
        const val SPEED_GAIN = 1.5f
        const val MIN_SPEED = 0.8f
        const val MAX_SPEED = 1.25f
        const val START_LEAD_MS = 250L
        const val MIN_LEAD_MS = 50L
        const val MAX_LEAD_MS = 1000L
        const val MAX_EXTRAPOLATE_MS = 1500L
    }

    private fun releaseMedia() {
        prepared = false
        seeking = false
        drawn = false
        appliedSpeed = 1f
        seekStartedAt = 0L
        player?.release()
        player = null
        source?.close()
        source = null
        surface?.release()
        surface = null
    }
}
