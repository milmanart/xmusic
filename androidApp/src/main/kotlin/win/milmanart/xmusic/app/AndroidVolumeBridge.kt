package win.milmanart.xmusic.app

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import win.milmanart.xmusic.player.LocalVolumeBridge

/** Maps Android's STREAM_MUSIC step index to/from the shared 0..1 volume. */
internal fun volumeFraction(index: Int, minIndex: Int, maxIndex: Int): Float {
    if (maxIndex <= minIndex) return 0f
    return ((index - minIndex).toFloat() / (maxIndex - minIndex).toFloat()).coerceIn(0f, 1f)
}

internal fun volumeIndex(fraction: Float, minIndex: Int, maxIndex: Int): Int {
    if (maxIndex <= minIndex) return maxIndex
    val f = fraction.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    return minIndex + kotlin.math.round(f * (maxIndex - minIndex)).toInt().coerceIn(0, maxIndex - minIndex)
}

/**
 * The phone's real media volume: STREAM_MUSIC. Hardware volume keys, Bluetooth absolute volume and the app's
 * shared remote slider all change this one value; the native audio engine stays at unity gain.
 */
class AndroidVolumeBridge(context: Context) : LocalVolumeBridge {
    private val app = context.applicationContext
    private val audio = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val handler = Handler(Looper.getMainLooper())
    private val minIndex: Int = if (Build.VERSION.SDK_INT >= 28) {
        audio.getStreamMinVolume(AudioManager.STREAM_MUSIC)
    } else {
        0
    }
    private val maxIndex: Int = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(minIndex + 1)
    private var receiver: BroadcastReceiver? = null
    private var observer: ContentObserver? = null
    private var deviceCallback: AudioDeviceCallback? = null

    override fun get(): Float =
        volumeFraction(audio.getStreamVolume(AudioManager.STREAM_MUSIC), minIndex, maxIndex)

    override fun set(volume: Float): Float {
        // Some outputs (HDMI/TV receivers, fixed-volume USB sinks) do not allow stream volume changes.
        if (audio.isVolumeFixed) return get()
        val clamped = volume.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: return get()
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        var target = volumeIndex(clamped, minIndex, maxIndex)
        // A rounded fraction can land on the current step and silently swallow a real change (7/10/15-step
        // streams); nudge one step in the requested direction when the desired move is at least ~half a step.
        if (target == current && kotlin.math.abs(clamped - volumeFraction(current, minIndex, maxIndex)) >= 0.04f) {
            target = if (clamped > volumeFraction(current, minIndex, maxIndex)) {
                (current + 1).coerceAtMost(maxIndex)
            } else {
                (current - 1).coerceAtLeast(minIndex)
            }
        }
        if (current != target) {
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0) }
        }
        return get()
    }

    /** Observes hardware/system media-volume changes and audio-route switches (BT, headset, HDMI). */
    fun observe(listener: (Float) -> Unit) {
        if (receiver != null) return
        val notify = { runCatching { listener(get()) } }
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val type = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
                if (type == -1 || type == AudioManager.STREAM_MUSIC) notify()
            }
        }
        runCatching {
            ContextCompat.registerReceiver(
                app, r, IntentFilter("android.media.VOLUME_CHANGED_ACTION"), ContextCompat.RECEIVER_EXPORTED,
            )
        }
        val o = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                notify()
            }
        }
        runCatching { app.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, o) }
        // Bluetooth / headset / HDMI switches often change the active stream or its step count asynchronously;
        // re-read once right away and twice more after the route settles.
        val cb = object : AudioDeviceCallback() {
            private fun recheck() {
                notify()
                handler.postDelayed({ notify() }, 350L)
                handler.postDelayed({ notify() }, 1000L)
            }

            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = recheck()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = recheck()
        }
        runCatching { audio.registerAudioDeviceCallback(cb, handler) }
        receiver = r
        observer = o
        deviceCallback = cb
    }
}
