package win.milmanart.xmusic.ui

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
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
    private var frame = Progress()
    private var running = false
    private var prepared = false
    private var seeking = false
    private var appliedSeek = -1L
    private var drawn = false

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
                seeking = false
                reconcile(it)
            }
        }
        media.setOnVideoSizeChangedListener { _, videoWidth, videoHeight ->
            if (videoWidth > 0 && videoHeight > 0) onAspect(videoWidth.toFloat() / videoHeight)
        }
        try {
            media.setDataSource(context, Uri.parse(clip.url), mapOf("User-Agent" to clip.userAgent))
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

    private fun reconcile(media: MediaPlayer) {
        try {
            val position = frame.positionMs.coerceAtLeast(0)
            if (position >= media.duration && media.duration > 0) {
                if (media.isPlaying) media.pause()
                if (drawn) {
                    drawn = false
                    onFrame(false)
                }
                return
            }
            if (!running && media.isPlaying) media.pause()
            val drift = abs(position - media.currentPosition)
            val limit = if (running) 750 else 220
            if (!seeking) {
                val explicitSeek = frame.seekRevision != appliedSeek
                appliedSeek = frame.seekRevision
                if (drift > limit || (explicitSeek && drift > 80)) {
                    seeking = true
                    media.seekTo(position, MediaPlayer.SEEK_CLOSEST)
                }
            }
            if (running && !seeking && !media.isPlaying) media.start()
        } catch (_: IllegalStateException) {
            unavailable()
        }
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

    private fun releaseMedia() {
        prepared = false
        seeking = false
        drawn = false
        player?.release()
        player = null
        surface?.release()
        surface = null
    }
}
