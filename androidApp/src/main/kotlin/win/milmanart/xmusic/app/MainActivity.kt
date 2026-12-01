package win.milmanart.xmusic.app

import android.Manifest
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import win.milmanart.xmusic.app.update.Resume
import win.milmanart.xmusic.ui.App
import win.milmanart.xmusic.xlog

class MainActivity : ComponentActivity() {
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as XMusicApp
        // Debug builds only: an intent extra points the app at the local broker (`ws://10.0.2.2:8095/v1/ws`).
        // The cleartext rule for 10.0.2.2 comes from androidApp/debug-net (or dev-ca), not from here.
        if (isDebuggable()) {
            intent?.getStringExtra("connect_url")?.takeIf { it.isNotBlank() }?.let { app.prefs.put(XMusicApp.PREF_URL, it) }
        }
        // Idempotent: creates the link, attaches the player and starts the connection on first use.
        app.connect.start()
        // U1: if the MY_PACKAGE_REPLACED receiver did not run, the queue saved before the update comes back here.
        Resume.restore(app, afterUpdate = false)
        // Debug builds only, until the Connect settings card exists: `--es connect_pair <code>` links this device.
        // The code is never logged; only the outcome is.
        if (isDebuggable()) {
            intent?.getStringExtra("connect_pair")?.takeIf { it.isNotBlank() }?.let { code ->
                lifecycleScope.launch {
                    val r = app.connect.pair(code)
                    xlog("connect: debug pair ${if (r.isSuccess) "ok" else "failed (${r.exceptionOrNull()?.message})"}")
                }
            }
        }
        setContent { App(app.yt, app.player, app.prefs, app.version, app.updates, app.connect, { signInWithGoogle(this@MainActivity) }) }

        // The media notification (and background playback) starts with the first play.
        lifecycleScope.launch {
            app.player.ui.map { it.wantPlay && it.current != null && it.remoteDevice == null }.distinctUntilChanged().collect { playing ->
                if (playing) {
                    askNotificationsOnce()
                    PlaybackService.start(this@MainActivity)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // U1: finish an install the user allowed in the system settings; re-check after 10 minutes away.
        (application as XMusicApp).updates.onForeground()
    }

    private fun isDebuggable(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
