package win.milmanart.xmusic.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import win.milmanart.xmusic.BuildConfig
import win.milmanart.xmusic.app.update.Resume
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.ui.App
import win.milmanart.xmusic.xlog

class MainActivity : ComponentActivity() {
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as XMusicApp
        // Dev builds only: an intent extra points the app at the local broker (`ws://10.0.2.2:8095/v1/ws`).
        // The cleartext rule for 10.0.2.2 comes from androidApp/debug-net (or dev-ca), not from here.
        if (BuildConfig.DEV_EXTRAS) {
            intent?.getStringExtra("connect_url")?.takeIf { it.isNotBlank() }?.let { app.prefs.put(XMusicApp.PREF_URL, it) }
        }
        // Idempotent: creates the link, attaches the player and starts the connection on first use.
        app.connect.start()
        // The Focus host role survives restarts: with the pref on it re-claims the caps WITHOUT a takeover, so a
        // stale setting never steals the role from another device (the broker answers host.release and we switch off).
        app.focusHost.start()
        if (BuildConfig.DEV_EXTRAS) {
            // QA only: the separator answers 0.5 × the window centre without the model; `focus_host=1|0` acts like the
            // settings switch (1 = takeover).
            if (intent?.getStringExtra("focus_host_mock") == "1") app.localFocus.focusHostMock = true
            startFocusTap(intent)
            when (intent?.getStringExtra("focus_host")) {
                "1" -> app.focusHost.enable(byUser = true)
                "0" -> app.focusHost.disable(byUser = true)
            }
        }
        // U1: if the MY_PACKAGE_REPLACED receiver did not run, the queue saved before the update comes back here.
        Resume.restore(app, afterUpdate = false)
        // Dev builds only, until the Connect settings card exists: `--es connect_pair <code>` links this device.
        // The code is never logged; only the outcome is.
        if (BuildConfig.DEV_EXTRAS) {
            intent?.getStringExtra("solver_probe")?.takeIf { it.isNotBlank() }?.let { app.debugSolverProbe(it) }
            intent?.getStringExtra("connect_pair")?.takeIf { it.isNotBlank() }?.let { code ->
                lifecycleScope.launch {
                    val r = app.connect.pair(code)
                    xlog("connect: debug pair ${if (r.isSuccess) "ok" else "failed (${r.exceptionOrNull()?.message})"}")
                }
            }
        }
        setContent {
            val focusHostUi by app.focusHost.ui.collectAsState()
            val focusState by app.localFocus.state.collectAsState()
            // The host lives in a foreground service; its «Выключить» notification needs the permission too.
            LaunchedEffect(focusHostUi.enabled) { if (focusHostUi.enabled) askNotificationsOnce() }
            App(
                yt = app.yt,
                player = app.player,
                prefs = app.prefs,
                version = app.version,
                updates = app.updates,
                connect = app.connect,
                focusHost = focusHostUi,
                onFocusHostToggle = { on ->
                    if (on) app.focusHost.enable(byUser = true) else app.focusHost.disable(byUser = true)
                },
                focusModelOffer = (focusState as? LocalFocusState.NeedsConsent)?.offer,
                onFocusModelAnswer = { app.localFocus.answerModelOffer(it) },
                onGoogleSignIn = { signInWithGoogle(this@MainActivity) },
                onYouTubeSignIn = { startActivity(Intent(this@MainActivity, YouTubeLoginActivity::class.java)) },
                onYouTubeSignOut = { app.saveYouTubeCookie(null) },
                onQrYouTubeSync = { scanAndSyncYouTube(this@MainActivity, app) },
                onCopyText = { text ->
                    val clipboard = getSystemService(ClipboardManager::class.java)
                    runCatching {
                        clipboard?.setPrimaryClip(ClipData.newPlainText("xMusic", text))
                        clipboard != null
                    }.getOrDefault(false)
                },
                onCopyFocusDiagnostics = {
                    val clipboard = getSystemService(ClipboardManager::class.java)
                    val report = buildString {
                        append(app.localFocus.diagnosticsReport(app.version, app.offload.focusBadge()))
                        app.offload.hostDiagnosticsReport().takeIf(String::isNotBlank)?.let {
                            appendLine()
                            appendLine("Буфер Focus с ПК:")
                            append(it)
                        }
                    }
                    runCatching {
                        clipboard?.setPrimaryClip(ClipData.newPlainText("xMusic Focus", report))
                        clipboard != null
                    }.getOrDefault(false)
                },
            )
        }

        // The media notification (and background playback / active Connect session) starts when playback begins.
        lifecycleScope.launch {
            app.player.ui.map { (it.wantPlay || it.remoteDevice != null) && it.current != null }.distinctUntilChanged().collect { active ->
                if (active) {
                    askNotificationsOnce()
                    PlaybackService.start(this@MainActivity)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (BuildConfig.DEV_EXTRAS) startFocusTap(intent)
    }

    /** Echo hunt (dev builds): `--es focus_tap <seconds>` records what goes to the speaker into files/focus_tap.f32. */
    private fun startFocusTap(i: Intent?) {
        val secs = i?.getStringExtra("focus_tap")?.toIntOrNull()?.takeIf { it in 1..120 } ?: return
        lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val frames = secs * 48_000
            win.milmanart.xmusic.audio.EngineTap.start(frames.toLong())
            xlog("focusTap: recording $secs s")
            var data: FloatArray? = null
            while (data == null) {
                kotlinx.coroutines.delay(500)
                data = win.milmanart.xmusic.audio.EngineTap.read(frames)
            }
            val buf = java.nio.ByteBuffer.allocate(data.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            buf.asFloatBuffer().put(data)
            java.io.File(filesDir, "focus_tap.f32").writeBytes(buf.array())
            xlog("focusTap: saved ${data.size / 6} frames")
        }
    }

    override fun onResume() {
        super.onResume()
        // The language may have been changed in the system settings while the app was in the background.
        win.milmanart.xmusic.AppLanguage.refresh()
        val app = application as XMusicApp
        app.connect.onForeground()
        // A foreground host service start that Android refused in the background gets its second chance here.
        app.focusHost.onForeground()
        app.updates.onForeground(this)
        // Same for the playback service: Android may have refused the background start while music was queued.
        PlaybackService.retryPending(this)
    }

    override fun onPause() {
        (application as XMusicApp).updates.onBackground(this)
        super.onPause()
    }

    private fun askNotificationsOnce() {
        if (Build.VERSION.SDK_INT < 33) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        if (prefs.getBoolean("asked_notifications", false)) return
        prefs.edit().putBoolean("asked_notifications", true).apply()
        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
