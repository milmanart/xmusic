package win.milmanart.xmusic.app

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.VolumeProviderCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.R
import win.milmanart.xmusic.app.update.Resume
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import java.io.ByteArrayOutputStream

/** The most cover bytes we hold in memory for the notification. */
private const val MAX_ART_BYTES = 2 * 1024 * 1024
/** The larger cover side after downsampling; the notification never shows more. */
private const val MAX_ART_SIDE = 512

/** Power-of-two `inSampleSize` so both decoded cover sides fit in [max]; 1 for a 0×0 (failed) bounds read. */
internal fun artSampleSize(width: Int, height: Int, max: Int = MAX_ART_SIDE): Int {
    if (width <= 0 || height <= 0) return 1
    var sample = 1
    while (width / sample > max || height / sample > max) sample *= 2
    return sample
}

/**
 * Foreground media service: keeps playback alive with the screen off, shows the media notification,
 * owns audio focus and pauses when headphones are unplugged.
 */
class PlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + crashLogger("playback"))
    private lateinit var session: MediaSessionCompat
    private lateinit var audio: AudioManager
    private var focus: AudioFocusRequest? = null
    private var foreground = false
    private var art: Pair<String, Bitmap?>? = null
    private var duckedPause = false
    private var detachJob: Job? = null
    private var volumeProvider: VolumeProviderCompat? = null
    private var volumeModeRemote: Boolean? = null

    private val player get() = (application as XMusicApp).player
    /** False while another device of the account plays (Connect): this phone is only a remote then, so audio
     *  focus, calls and unplugged headphones must not pause the other device. */
    private val local get() = player.ui.value.remoteDevice == null

    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && local) player.pauseLocal()
        }
    }

    override fun onCreate() {
        super.onCreate()
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Воспроизведение", "Playback"), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
        session = MediaSessionCompat(this, "xMusic").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() { player.play() }
                override fun onPause() { player.pause() }
                override fun onSkipToNext() { player.next() }
                override fun onSkipToPrevious() { player.prev() }
                override fun onSeekTo(pos: Long) { player.seekTo(pos) }
                override fun onStop() { player.pause() }
            })
            setSessionActivity(openAppIntent())
            isActive = true
        }
        ContextCompat.registerReceiver(this, noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED)

        scope.launch {
            // The UI state ticks 10x/s; the notification only needs track/state changes (+ a position resync every 10 s).
            kotlinx.coroutines.flow.combine(
                player.ui.map { u -> listOf(u.current?.videoId, u.wantPlay, u.playing, u.load::class, u.remoteDevice) }.distinctUntilChanged(),
                player.progress.map { p -> Triple(p.durationMs, p.positionMs / 10_000, p.seekRevision) }.distinctUntilChanged(),
            ) { a, b -> a to b }
                .distinctUntilChanged()
                .collectLatest { render(player.ui.value) }
        }
        scope.launch {
            // The like mark lives outside PlayerUi (the UI keeps its own copy), so the notification and the widget
            // follow it separately, and a track change reloads it.
            player.liked.collect { render(player.ui.value) }
        }
        scope.launch {
            player.ui
                .map { (it.remoteDevice != null) to ((it.volume * 100f + 0.5f).toInt().coerceIn(0, 100)) }
                .distinctUntilChanged()
                .collect { (remote, pct) -> applyVolumeMode(remote, pct) }
        }
        scope.launch {
            player.ui.map { it.current?.videoId }.distinctUntilChanged().collect { player.refreshLiked() }
        }
        scope.launch {
            player.ui.map { it.wantPlay to (it.remoteDevice == null) }.distinctUntilChanged().collect { (want, isLocal) ->
                // A pause the user asked for drops the focus; a transient loss keeps it for the automatic resume.
                if (!isLocal) abandonFocus() else if (want) requestFocus() else if (!duckedPause) abandonFocus()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_TOGGLE -> player.toggle()
            ACTION_NEXT -> player.next()
            ACTION_PREV -> player.prev()
            ACTION_LIKE -> player.toggleLike()
            ACTION_FOCUS -> player.toggleVocal()
        }
        render(player.ui.value)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away while paused ends the session; while playing, music keeps going.
        saveAuto()
        if (!player.ui.value.wantPlay) stopSelf()
    }

    override fun onDestroy() {
        saveAuto()
        scope.cancel()
        unregisterReceiver(noisy)
        focus?.let { audio.abandonAudioFocusRequest(it) }
        session.release()
        super.onDestroy()
    }

    /** The queue survives the process: only the owning device saves, and never while another one plays. */
    private fun saveAuto() {
        if (!local) return
        val app = application as XMusicApp
        runCatching { player.resumePoint()?.let { Resume.saveAuto(app.prefs, it) } }
            .onFailure { xlog("playback: auto-save failed (${it::class.simpleName})") }
    }

    private fun abandonFocus() {
        duckedPause = false
        focus?.let { audio.abandonAudioFocusRequest(it) }
    }

    private fun requestFocus() {
        val req = focus ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        duckedPause = false
                        if (local) player.pauseLocal()
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (local && player.ui.value.wantPlay) {
                        duckedPause = true
                        player.pauseLocal()
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> if (duckedPause && local) {
                        duckedPause = false
                        player.play()
                    }
                }
            }
            .build().also { focus = it }
        if (audio.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_FAILED && local) {
            player.pauseLocal()
        }
    }

    private fun render(ui: PlayerUi) {
        val song = ui.current
        if (song == null) {
            PlayerWidget.render(this, null)
            if (foreground) stopForegroundCompat()
            return
        }
        val playing = ui.wantPlay
        val keepAlive = playing || ui.remoteDevice != null
        val pr = player.progress.value
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                    PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                    PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or PlaybackStateCompat.ACTION_SEEK_TO)
                .setState(
                    when {
                        ui.load !is Load.Idle && playing -> PlaybackStateCompat.STATE_BUFFERING
                        playing -> PlaybackStateCompat.STATE_PLAYING
                        else -> PlaybackStateCompat.STATE_PAUSED
                    },
                    pr.positionMs, if (ui.playing && ui.load is Load.Idle) 1f else 0f,
                ).build(),
        )
        val bmp = artFor(song.thumb)
        PlayerWidget.render(this, widgetCover(bmp))
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, song.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, song.artistLine)
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, pr.durationMs)
                .apply { if (bmp != null) putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, bmp) }
                .build(),
        )
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(song.title)
            .setContentText(song.artistLine)
            .setLargeIcon(bmp)
            .setContentIntent(openAppIntent())
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(keepAlive)
            .addAction(R.drawable.ic_w_prev, tr("Назад", "Previous"), action(ACTION_PREV))
            .addAction(if (playing) R.drawable.ic_w_pause else R.drawable.ic_w_play,
                if (playing) tr("Пауза", "Pause") else tr("Играть", "Play"), action(ACTION_TOGGLE))
            .addAction(R.drawable.ic_w_next, tr("Вперёд", "Next"), action(ACTION_NEXT))
            .addAction(if (player.liked.value) R.drawable.ic_w_heart else R.drawable.ic_w_heart_outline,
                tr("Нравится", "Like"), action(ACTION_LIKE))
            .addAction(if (ui.vocalOff) R.drawable.ic_w_focus_on else R.drawable.ic_w_focus,
                tr("Фокус", "Focus"), action(ACTION_FOCUS))
            .setStyle(androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(session.sessionToken).setShowActionsInCompactView(0, 1, 2))
            .build()
        if (keepAlive) {
            detachJob?.cancel()
            detachJob = null
        }
        if (!foreground) {
            try {
                ServiceCompat.startForeground(this, NOTIF_ID, n,
                    if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0)
                foreground = true
            } catch (e: Exception) {
                // Android 12+ refuses the foreground promotion in the background; a service started for foreground
                // that never calls startForeground would be killed with ForegroundServiceDidNotStartInTimeException.
                xlog("playback: foreground rejected (${e::class.simpleName})")
                pendingStart = true
                stopSelf()
                return
            }
        } else {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, n)
        }
        if (!keepAlive && foreground && detachJob == null) {
            // Keep foreground briefly so Android's App Freezer does not sever Connect right after a pause or transfer.
            detachJob = scope.launch {
                delay(180_000L)
                detachJob = null
                if (foreground && !player.ui.value.wantPlay && player.ui.value.remoteDevice == null) {
                    ServiceCompat.stopForeground(this@PlaybackService, ServiceCompat.STOP_FOREGROUND_DETACH)
                    foreground = false
                }
            }
        }
    }

    /**
     * Local playback: volume keys adjust STREAM_MUSIC natively (shared by AndroidVolumeBridge).
     * Remote playback: route volume keys and the system volume panel to the active device via Connect.
     */
    private fun applyVolumeMode(remote: Boolean, pct: Int) {
        if (volumeModeRemote == remote) {
            if (remote) volumeProvider?.setCurrentVolume(pct)
            return
        }
        volumeModeRemote = remote
        if (remote) {
            val provider = object : VolumeProviderCompat(VOLUME_CONTROL_ABSOLUTE, 100, pct) {
                override fun onSetVolumeTo(volume: Int) {
                    player.setVolume(volume / 100f, commit = true)
                }

                override fun onAdjustVolume(direction: Int) {
                    // The system draws its own volume panel for this path, so no in-app HUD (hud = false).
                    // 10% per press works on 7/10/15-step media streams (0.05 can round back to the same step).
                    when {
                        direction > 0 -> player.adjustVolume(0.1f, hud = false)
                        direction < 0 -> player.adjustVolume(-0.1f, hud = false)
                    }
                }
            }
            volumeProvider = provider
            session.setPlaybackToRemote(provider)
        } else {
            volumeProvider = null
            session.setPlaybackToLocal(AudioManager.STREAM_MUSIC)
        }
    }

    private fun stopForegroundCompat() {
        detachJob?.cancel()
        detachJob = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foreground = false
    }

    /** The widget shows the cover at 44dp, so a 128 px copy is plenty and keeps the RemoteViews parcel small. */
    private fun widgetCover(bmp: Bitmap?): Bitmap? {
        if (bmp == null) return null
        val k = 128f / maxOf(bmp.width, bmp.height, 1)
        return Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt().coerceAtLeast(1), (bmp.height * k).toInt().coerceAtLeast(1), true)
    }

    /** Cover for the notification, fetched once per track into memory; bounded in size and type. */
    private fun artFor(url: String?): Bitmap? {
        if (url == null || !url.startsWith("https://")) return null
        art?.let { (u, b) -> if (u == url) return b }
        art = url to null
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { downloadArt(url) }
            if (art?.first == url) {
                art = url to bmp
                render(player.ui.value)
            }
        }
        return null
    }

    /** Reads at most [MAX_ART_BYTES] of a cover that claims an image type, then decodes it downsampled; any failure
     *  means no art. */
    private suspend fun downloadArt(url: String): Bitmap? = try {
        var bytes: ByteArray? = null
        Platform.httpClient().prepareGet(url).execute { resp ->
            if (resp.status.value !in 200..299) return@execute
            val type = resp.headers[HttpHeaders.ContentType]
            if (type != null && !type.trim().startsWith("image/", ignoreCase = true)) return@execute
            val length = resp.headers[HttpHeaders.ContentLength]?.toLongOrNull()
            if (length != null && length > MAX_ART_BYTES) return@execute
            val body = resp.bodyAsChannel()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = body.readAvailable(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                if (out.size() + n > MAX_ART_BYTES) return@execute
                out.write(buf, 0, n)
            }
            bytes = out.toByteArray()
        }
        val data = bytes ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = artSampleSize(bounds.outWidth, bounds.outHeight)
        }
        BitmapFactory.decodeByteArray(data, 0, data.size, opts)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        xlog("playback: art failed (${e::class.simpleName})")
        null
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun action(a: String): PendingIntent = PendingIntent.getService(
        this, a.hashCode(), Intent(this, PlaybackService::class.java).setAction(a),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        private const val CHANNEL = "playback"
        private const val NOTIF_ID = 1
        internal const val ACTION_TOGGLE = "xmusic.toggle"
        internal const val ACTION_NEXT = "xmusic.next"
        internal const val ACTION_PREV = "xmusic.prev"
        internal const val ACTION_LIKE = "xmusic.like"
        internal const val ACTION_FOCUS = "xmusic.focus"

        /** A foreground start Android refused; [MainActivity.onResume] asks again. */
        @Volatile var pendingStart = false

        fun start(c: Context): Boolean = try {
            ContextCompat.startForegroundService(c, Intent(c, PlaybackService::class.java))
            pendingStart = false
            true
        } catch (e: Exception) {
            // Android may refuse a background start (ForegroundServiceStartNotAllowedException): onResume retries.
            xlog("playback: foreground start deferred (${e::class.simpleName})")
            pendingStart = true
            false
        }

        /** Second chance from the foreground: only while something should really play. */
        fun retryPending(c: Context) {
            if (!pendingStart) return
            val u = (c.applicationContext as? XMusicApp)?.player?.ui?.value ?: return
            if (u.current != null && (u.wantPlay || u.remoteDevice != null)) start(c)
        }
    }
}
