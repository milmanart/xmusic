package win.milmanart.xmusic.app.personalization

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.personalization.AudioRoute
import win.milmanart.xmusic.personalization.ChargingState
import win.milmanart.xmusic.personalization.ChoiceTracker
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.DndState
import win.milmanart.xmusic.personalization.LightBucket
import win.milmanart.xmusic.personalization.MotionClass
import win.milmanart.xmusic.personalization.PoseClass
import win.milmanart.xmusic.personalization.Vec3
import win.milmanart.xmusic.personalization.classifyQuickMotion
import win.milmanart.xmusic.personalization.classifyQuickPose
import win.milmanart.xmusic.personalization.lightBucketOf
import win.milmanart.xmusic.personalization.localCalendarOf

/**
 * On-demand context probe (zero background polling, zero dangerous permissions, zero wake locks).
 * Reuses a cached snapshot up to 30 s unless [forceFresh] is true.
 * Sensor listeners are registered strictly for <=550 ms on a dedicated HandlerThread and always unregistered.
 */
class AndroidContextProbe(private val context: Context) {
    @Volatile private var cached: Pair<Long, ContextSnapshot>? = null
    private val lock = Any()

    fun cachedOrSystemOnly(): ContextSnapshot {
        val nowMono = Platform.monoMs()
        cached?.let { (at, snap) ->
            if (nowMono - at in 0L..REUSE_WINDOW_MS) return snap
        }
        return captureSystemOnly().also { cached = nowMono to it }
    }

    /** Captures a quick bounded burst (<=550 ms) on a background thread; safe to call off the main thread. */
    fun captureBurst(forceFresh: Boolean = false): ContextSnapshot {
        synchronized(lock) {
            val nowMono = Platform.monoMs()
            if (!forceFresh) {
                cached?.let { (at, snap) ->
                    if (nowMono - at in 0L..REUSE_WINDOW_MS) return snap
                }
            }
            val base = captureSystemOnly()
            val sm = context.getSystemService(SensorManager::class.java) ?: run {
                cached = nowMono to base
                return base
            }
            val accelerometer = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            val gravity = sm.getDefaultSensor(Sensor.TYPE_GRAVITY)
            val poseSensor = gravity ?: accelerometer
            val motionSensor = accelerometer
            val light = sm.getDefaultSensor(Sensor.TYPE_LIGHT)
            if (poseSensor == null && motionSensor == null && light == null) {
                cached = nowMono to base
                return base
            }

            val poseSamples = ArrayList<Vec3>(16)
            val motionSamples = ArrayList<Vec3>(24)
            var lastLux: Float? = null
            val latch = CountDownLatch(1)
            val ht = HandlerThread("xmusic-probe")
            ht.start()
            val handler = Handler(ht.looper)
            fun maybeDone() {
                val poseReady = poseSensor == null || synchronized(poseSamples) { poseSamples.size >= 10 }
                val motionReady = motionSensor == null || synchronized(motionSamples) { motionSamples.size >= 16 }
                if (poseReady && motionReady) latch.countDown()
            }
            val listener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent) {
                    when (event.sensor.type) {
                        Sensor.TYPE_GRAVITY -> {
                            if (event.values.size >= 3) {
                                synchronized(poseSamples) {
                                    poseSamples += Vec3(event.values[0], event.values[1], event.values[2])
                                }
                                maybeDone()
                            }
                        }
                        Sensor.TYPE_ACCELEROMETER -> {
                            if (event.values.size >= 3) {
                                val v = Vec3(event.values[0], event.values[1], event.values[2])
                                if (poseSensor?.type == Sensor.TYPE_ACCELEROMETER) {
                                    synchronized(poseSamples) { poseSamples += v }
                                }
                                synchronized(motionSamples) { motionSamples += v }
                                maybeDone()
                            }
                        }
                        Sensor.TYPE_LIGHT -> {
                            if (event.values.isNotEmpty() && event.values[0].isFinite() && event.values[0] >= 0f) {
                                lastLux = event.values[0]
                            }
                            maybeDone()
                        }
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
            }
            try {
                if (poseSensor != null) sm.registerListener(listener, poseSensor, SensorManager.SENSOR_DELAY_GAME, handler)
                if (motionSensor != null && motionSensor != poseSensor) {
                    sm.registerListener(listener, motionSensor, SensorManager.SENSOR_DELAY_GAME, handler)
                }
                if (light != null) sm.registerListener(listener, light, SensorManager.SENSOR_DELAY_NORMAL, handler)
                latch.await(BURST_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            } catch (_: Throwable) {
                // Keep system hints even if sensor registration fails on an unusual ROM.
            } finally {
                runCatching { sm.unregisterListener(listener) }
                ht.quitSafely()
            }

            val copySamples = synchronized(poseSamples) { poseSamples.toList() }
            val motionCopy = synchronized(motionSamples) { motionSamples.toList() }
            val poseRes = classifyQuickPose(copySamples)
            val motionClass = if (motionSensor != null) classifyQuickMotion(motionCopy) else MotionClass.UNKNOWN
            // Covered proximity/light sensor when screen faces down is treated as unreliable.
            val luxReliable = lastLux != null && poseRes.pose != PoseClass.FACE_DOWN
            val finalLux = if (luxReliable) lastLux else null
            val snap = base.copy(
                pose = poseRes.pose,
                poseAgeMs = 0L,
                poseQuality = poseRes.quality,
                poseMissing = poseRes.pose == PoseClass.UNKNOWN,
                lightLux = finalLux,
                lightBucket = lightBucketOf(finalLux),
                lightAgeMs = if (finalLux != null) 0L else base.lightAgeMs,
                lightMissing = finalLux == null,
                motion = motionClass,
                motionAgeMs = 0L,
                motionMissing = motionClass == MotionClass.UNKNOWN,
            )
            cached = Platform.monoMs() to snap
            return snap
        }
    }

    private fun captureSystemOnly(): ContextSnapshot {
        val nowUtc = Platform.nowMs()
        val tzOffsetMin = TimeZone.getDefault().getOffset(nowUtc) / 60_000
        val cal = localCalendarOf(nowUtc, tzOffsetMin)
        return ContextSnapshot(
            snapshotId = ChoiceTracker.newId("snap"),
            capturedUtcMs = nowUtc,
            tzOffsetMin = tzOffsetMin,
            localDate = cal.localDate,
            localHour = cal.localHour,
            localMinute = cal.localMinute,
            dayOfWeek = cal.dayOfWeek,
            isWeekend = cal.isWeekend,
            month = cal.month,
            season = cal.season,
            charging = readCharging(),
            audioRoute = readAudioRoute(),
            dnd = readDnd(),
            minutesToNextAlarm = readMinutesToNextAlarm(nowUtc),
            alarmMissing = readMinutesToNextAlarm(nowUtc) == null,
            screenBrightness = readBrightness(),
            autoBrightness = readAutoBrightness(),
            brightnessMissing = readBrightness() == null,
            lightBucket = LightBucket.UNKNOWN,
        )
    }

    private fun readCharging(): ChargingState = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        when (status) {
            BatteryManager.BATTERY_STATUS_CHARGING, BatteryManager.BATTERY_STATUS_FULL -> ChargingState.CHARGING
            BatteryManager.BATTERY_STATUS_DISCHARGING, BatteryManager.BATTERY_STATUS_NOT_CHARGING -> ChargingState.DISCHARGING
            else -> ChargingState.UNKNOWN
        }
    }.getOrDefault(ChargingState.UNKNOWN)

    private fun readAudioRoute(): AudioRoute = runCatching {
        val am = context.getSystemService(AudioManager::class.java) ?: return@runCatching AudioRoute.UNKNOWN
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        when {
            outs.any { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES } -> AudioRoute.WIRED_HEADSET
            outs.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET } -> AudioRoute.BLUETOOTH_A2DP
            outs.any { it.type == AudioDeviceInfo.TYPE_USB_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_DEVICE } -> AudioRoute.USB_AUDIO
            outs.any { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER } -> AudioRoute.SPEAKER
            else -> AudioRoute.UNKNOWN
        }
    }.getOrDefault(AudioRoute.UNKNOWN)

    private fun readDnd(): DndState = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return@runCatching DndState.UNKNOWN
        when (nm.currentInterruptionFilter) {
            NotificationManager.INTERRUPTION_FILTER_ALL -> DndState.NORMAL
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS,
            -> DndState.RESTRICTED
            else -> DndState.UNKNOWN
        }
    }.getOrDefault(DndState.UNKNOWN)

    private fun readMinutesToNextAlarm(nowUtc: Long): Int? = runCatching {
        val am = context.getSystemService(AlarmManager::class.java) ?: return@runCatching null
        val trigger = am.nextAlarmClock?.triggerTime ?: return@runCatching null
        val deltaMin = ((trigger - nowUtc) / 60_000L).toInt()
        if (deltaMin in 1..2880) deltaMin else null
    }.getOrNull()

    private fun readBrightness(): Float? = runCatching {
        val raw = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        (raw / 255f).coerceIn(0f, 1f)
    }.getOrNull()

    private fun readAutoBrightness(): Boolean = runCatching {
        val mode = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
        mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
    }.getOrDefault(false)

    companion object {
        const val REUSE_WINDOW_MS = 30_000L
        const val BURST_TIMEOUT_MS = 550L
    }
}
