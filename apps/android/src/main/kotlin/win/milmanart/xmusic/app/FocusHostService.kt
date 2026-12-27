package win.milmanart.xmusic.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import win.milmanart.xmusic.R
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

/**
 * Keeps the phone serving the account's Focus while the screen is off (spec B4): the ongoing notification is the
 * user's off switch, and the partial wake lock + Wi-Fi low-latency lock are held only while host jobs exist.
 *
 * It serves other devices of the same account over the local network; no audio ever touches the disk.
 */
class FocusHostService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main + crashLogger("focusHostService"))
    private var foreground = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var lockRefreshJob: Job? = null

    private val controller: FocusHostController get() = (application as XMusicApp).focusHost

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(CHANNEL, tr("Хост Фокуса", "Focus host"), NotificationManager.IMPORTANCE_LOW).apply {
                setShowBadge(false)
            },
        )
        startForegroundCompat()
        if (!foreground) return
        // After a sticky restart by the system there is no activity: bring up Connect and the controller here
        // (both idempotent), otherwise the notification would stay while nothing serves.
        val app = application as XMusicApp
        app.connect.start()
        controller.start()
        scope.launch {
            controller.jobsActive.collect { jobs -> if (jobs > 0) acquireLocks() else releaseLocks() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!foreground) startForegroundCompat()
        else controller.markForeground(true)
        if (intent?.action == ACTION_DISABLE || !controller.isEnabled) {
            if (intent?.action == ACTION_DISABLE) controller.disableFromNotification()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        scope.cancel()
        releaseLocks()
        if (foreground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        (application as XMusicApp).focusHost.markForeground(false)
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
            foreground = true
            (application as XMusicApp).focusHost.markForeground(true)
        } catch (e: Exception) {
            // Android refused the promotion: the controller retries with the next onResume, and a service that never
            // reaches startForeground must stop itself or the process dies with a start timeout.
            xlog("focusHostService: foreground rejected (${e::class.simpleName})")
            (application as XMusicApp).focusHost.markServicePending()
            stopSelf()
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val off = PendingIntent.getService(
            this,
            1,
            Intent(this, FocusHostService::class.java).setAction(ACTION_DISABLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_note)
            .setContentTitle(tr("xMusic — хост Фокуса", "xMusic — Focus host"))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(R.drawable.ic_stat_note, tr("Выключить", "Turn off"), off)
            .build()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG)
                ?.apply { setReferenceCounted(false) }
        }
        runCatching { wakeLock?.acquire(LOCK_TIMEOUT_MS) }
        if (wifiLock == null) {
            val manager = applicationContext.getSystemService(WifiManager::class.java)
            val mode = if (Build.VERSION.SDK_INT >= 29) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = runCatching {
                manager?.createWifiLock(mode, LOCK_TAG)?.apply { setReferenceCounted(false) }
            }.getOrNull()
        }
        runCatching { if (wifiLock?.isHeld != true) wifiLock?.acquire() }
        if (lockRefreshJob?.isActive != true) {
            lockRefreshJob = scope.launch {
                while (isActive && controller.jobsActive.value > 0) {
                    delay(LOCK_REFRESH_MS)
                    if (controller.jobsActive.value > 0) {
                        runCatching { wakeLock?.acquire(LOCK_TIMEOUT_MS) }
                    }
                }
            }
        }
    }

    private fun releaseLocks() {
        lockRefreshJob?.cancel()
        lockRefreshJob = null
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wakeLock = null
        wifiLock = null
    }

    companion object {
        private const val CHANNEL = "focus_host"
        private const val NOTIF_ID = 2
        private const val ACTION_DISABLE = "xmusic.focus_host.disable"
        private const val LOCK_TAG = "xmusic:focus-host"
        private const val LOCK_TIMEOUT_MS = 10 * 60 * 1000L
        private const val LOCK_REFRESH_MS = 5 * 60 * 1000L

        fun start(c: Context) {
            ContextCompat.startForegroundService(c, Intent(c, FocusHostService::class.java))
        }
    }
}
