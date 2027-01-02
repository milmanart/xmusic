package win.milmanart.xmusic.app

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.BuildConfig
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.app.personalization.AnalyticsBackupCrypto
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.app.update.Resume
import win.milmanart.xmusic.diagnostics.DiagCode
import win.milmanart.xmusic.diagnostics.DiagSeverity
import win.milmanart.xmusic.diagnostics.StructuredLog
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.personalization.CandidateGenerator
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.App
import win.milmanart.xmusic.ui.BackupPasswordDialog
import win.milmanart.xmusic.ui.canToggleFocusHost
import win.milmanart.xmusic.ui.ModelsDevCard
import win.milmanart.xmusic.ui.PersonalizationSettingsCard
import win.milmanart.xmusic.xlog

/**
 * Holds the backup password between the password dialog and the SAF picker result. The pending copy is zeroed
 * on every exit path (picker cancellation or completion) so a cancelled file pick cannot leave it in memory.
 */
internal class PendingBackupPassword {
    private var value: CharArray? = null

    fun set(password: CharArray) {
        clear()
        value = password
    }

    fun consume(uriPresent: Boolean): CharArray? {
        val pw = value
        value = null
        if (!uriPresent || pw == null) {
            pw?.fill('\u0000')
            return null
        }
        return pw
    }

    fun clear() {
        value?.fill('\u0000')
        value = null
    }
}

/**
 * Launches backup work that owns [password]; the array is wiped in a finally block and again from job completion
 * so cancellation before the coroutine body starts and throwing failure reporters cannot leave it in memory.
 */
internal fun launchBackupPasswordWork(
    scope: CoroutineScope,
    dispatcher: CoroutineDispatcher,
    password: CharArray,
    onFailure: (Throwable) -> Unit,
    block: suspend () -> Unit,
): Job {
    val job = try {
        scope.launch(dispatcher) {
            try {
                try {
                    block()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    runCatching { onFailure(t) }
                }
            } finally {
                password.fill('\u0000')
            }
        }
    } catch (t: Throwable) {
        password.fill('\u0000')
        throw t
    }
    job.invokeOnCompletion { password.fill('\u0000') }
    return job
}

/** Telemetry for failed analytics backup operations: class name only, never raw exception messages. */
internal fun backupFailureTelemetryPayload(err: Throwable) = buildJsonObject {
    put("errorType", err::class.simpleName)
}

class MainActivity : ComponentActivity() {
    private var focusPrewarm: Job? = null
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        Telemetry.log(
            "notification_permission",
            source = "SYSTEM",
            label = if (granted) "granted" else "denied",
            payload = buildJsonObject { put("granted", granted) },
        )
    }
    private val pendingBackupPassword = PendingBackupPassword()
    private val exportBackupLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val targetUri = uri
        val pw = pendingBackupPassword.consume(uriPresent = targetUri != null)
        if (pw == null || targetUri == null) return@registerForActivityResult
        val app = application as XMusicApp
        runCatching {
            launchBackupPasswordWork(
                scope = lifecycleScope,
                dispatcher = Dispatchers.IO,
                password = pw,
                onFailure = { err ->
                    Telemetry.log("backup_export", source = "SETTINGS", label = "failed", payload = backupFailureTelemetryPayload(err))
                    StructuredLog.record(DiagCode.BACKUP_ERR, DiagSeverity.ERROR, mapOf("stage" to "export", "cls" to (err::class.simpleName ?: "Err")), Platform.monoMs(), Platform.nowMs())
                    app.player.showToast(tr("Ошибка экспорта копии", "Backup export failed"))
                },
            ) {
                app.flushTelemetry()
                val snap = app.personalizationStore.exportSnapshot(Platform.nowMs())
                val enc = AnalyticsBackupCrypto.encrypt(snap, pw)
                contentResolver.openOutputStream(targetUri)?.use { it.write(enc) } ?: error("cannot open output stream")
                Telemetry.log("backup_export", source = "SETTINGS", label = "ok", payload = buildJsonObject {
                    put("bytes", enc.size)
                    put("events", snap.events.size)
                    put("choices", snap.choices.size)
                    put("predictions", snap.predictions.size)
                    put("examples", snap.trainingExamples.size)
                })
                app.player.showToast(tr("Копия истории сохранена", "History backup saved"))
            }
        }.onFailure { pw.fill('\u0000') }
    }
    private val importBackupLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val targetUri = uri
        val pw = pendingBackupPassword.consume(uriPresent = targetUri != null)
        if (pw == null || targetUri == null) return@registerForActivityResult
        val app = application as XMusicApp
        runCatching {
            launchBackupPasswordWork(
                scope = lifecycleScope,
                dispatcher = Dispatchers.IO,
                password = pw,
                onFailure = { err ->
                    Telemetry.log("backup_import", source = "SETTINGS", label = "failed", payload = backupFailureTelemetryPayload(err))
                    StructuredLog.record(DiagCode.BACKUP_ERR, DiagSeverity.ERROR, mapOf("stage" to "import", "cls" to (err::class.simpleName ?: "Err")), Platform.monoMs(), Platform.nowMs())
                    app.player.showToast(tr("Ошибка восстановления копии", "Backup restore failed"))
                },
            ) {
                app.flushTelemetry()
                val bytes = contentResolver.openInputStream(targetUri)?.use { it.readBytes() } ?: error("cannot open input stream")
                val snap = AnalyticsBackupCrypto.decrypt(bytes, pw)
                val res = app.personalizationStore.importSnapshot(snap)
                app.homeSession.resetModelsToShadow()
                Telemetry.log("backup_import", source = "SETTINGS", label = "ok", payload = buildJsonObject {
                    put("bytes", bytes.size)
                    put("added", res.added)
                    put("skippedDuplicates", res.skippedDuplicates)
                    put("events", snap.events.size)
                    put("choices", snap.choices.size)
                })
                app.player.showToast(tr("Импортировано: ${res.added} (дублей: ${res.skippedDuplicates})", "Imported: ${res.added} (skipped: ${res.skippedDuplicates})"))
            }
        }.onFailure { pw.fill('\u0000') }
    }
    private val exportActionLogLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-ndjson")) { uri ->
        if (uri == null) return@registerForActivityResult
        val app = application as XMusicApp
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching {
                app.flushTelemetry()
                val stream = contentResolver.openOutputStream(uri) ?: error("cannot open output stream")
                val events = stream.use { app.personalizationStore.exportEventsJsonl(it) }
                Telemetry.log("action_log_export", source = "DEV_PANEL", label = "ok", payload = buildJsonObject {
                    put("events", events)
                })
                app.player.showToast(tr("Логи экспортированы ($events)", "Action logs exported ($events)"))
            }.onFailure {
                Telemetry.log("action_log_export", source = "DEV_PANEL", label = "failed")
                app.player.showToast(tr("Ошибка экспорта логов", "Action log export failed"))
            }
        }
    }

    override fun onDestroy() {
        // Leaving the activity while the SAF picker is outstanding must not retain the pending password.
        pendingBackupPassword.clear()
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        volumeControlStream = AudioManager.STREAM_MUSIC
        val app = application as XMusicApp
        // Debug-only WebView cookie probe: run the probe without bringing up the full app UI/connect/Google flows.
        if (BuildConfig.DEV_EXTRAS) {
            intent?.getStringExtra("cookie_cleanup_probe")?.takeIf { it.isNotBlank() }?.let { mode ->
                val probeWebView = android.webkit.WebView(this)
                val probeRoot = android.widget.FrameLayout(this)
                probeRoot.addView(
                    probeWebView,
                    android.widget.FrameLayout.LayoutParams(
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                        android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
                setContentView(probeRoot)
                app.debugWebViewCookieCleanupProbe(mode, probeWebView)
                return
            }
        }
        // Dev builds only: an intent extra points the app at the local broker (`ws://10.0.2.2:8095/v1/ws`).
        // The cleartext rule for 10.0.2.2 comes from androidApp/debug-net (or dev-ca), not from here.
        if (BuildConfig.DEV_EXTRAS) {
            intent?.getStringExtra("connect_url")?.takeIf { it.isNotBlank() }?.let { raw ->
                val valid = AndroidConnectConfig.validateUrl(raw)
                if (valid != null) app.prefs.put(XMusicApp.PREF_URL, valid)
                else xlog("connect: rejected invalid debug broker URL")
            }
        }
        // Idempotent: creates the link, attaches the player and starts the connection on first use.
        app.connect.start()
        // The phone as the sender of its YouTube session: the handlers must be on the link before any QR is shown.
        app.ytSyncHost.start()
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
            intent?.getStringExtra("playback_probe")?.takeIf { it.isNotBlank() }?.let { app.debugPlaybackProbe(it) }
            intent?.getStringExtra("solver_probe")?.takeIf { it.isNotBlank() }?.let { app.debugSolverProbe(it) }
            intent?.getStringExtra("connect_pair")?.takeIf { it.isNotBlank() }?.let { code ->
                lifecycleScope.launch {
                    val r = app.connect.pair(code)
                    val tag = if (r.isSuccess) "ok" else r.exceptionOrNull()?.let { it::class.simpleName } ?: "error"
                    xlog("connect: debug pair $tag")
                }
            }
        }
        val forceColdSignIn = intent?.getBooleanExtra("force_cold_signin", false) == true
        val hasDevProbeExtras = BuildConfig.DEV_EXTRAS && listOf(
            "cookie_cleanup_probe", "solver_probe", "connect_pair", "focus_host_mock", "focus_host",
            "playback_probe",
        ).any { intent?.hasExtra(it) == true }
        val allowColdStartGoogleEntry = isAndroidColdStartEntryAllowed(
            devExtras = BuildConfig.DEV_EXTRAS,
            debugBuild = BuildConfig.DEBUG,
            forceRequested = forceColdSignIn,
            hasProbeExtras = hasDevProbeExtras,
        )
        setContent {
            val coldStartForeground by app.activityForegroundFlow.collectAsState()
            val coldStartNetworkAvailable by app.networkValidatedFlow.collectAsState()
            val focusHostUi by app.focusHost.ui.collectAsState()
            val focusState by app.localFocus.state.collectAsState()
            val ytSyncOffer by app.ytSyncHost.ui.collectAsState()
            val homeRec by app.homeSession.ui.collectAsState()
            val shadowMetrics by app.homeSession.metrics.collectAsState()
            val lastSnapshot by app.homeSession.lastSnapshot.collectAsState()
            val historyEnabled by app.historyEnabledFlow.collectAsState()
            var dataGen by remember { mutableStateOf(app.personalizationStore.dataGeneration()) }
            var passwordDialogMode by remember { mutableStateOf<String?>(null) }
            // The module question is asked once, at the first launch; «Да» starts the background probe that pins
            // this phone's Focus model.
            val focusModuleChoice by app.localFocus.moduleChoice.collectAsState()
            // The host lives in a foreground service; its «Выключить» notification needs the permission too.
            LaunchedEffect(focusHostUi.enabled) { if (focusHostUi.enabled) askNotificationsOnce() }
            val onFocusHostToggle: (Boolean) -> Unit = toggle@{ on ->
                if (on) {
                    val hostUi = app.focusHost.ui.value
                    val connectUi = app.connect.ui.value
                    val state = app.capabilities.snapshot.value[FeatureKey.FOCUS_HOST]
                    val devMode = app.prefs.get("ui.developer_mode") == "1"
                    val allowed = canToggleFocusHost(
                        state = state,
                        host = hostUi.copy(enabled = false),
                        developerMode = devMode,
                        wired = true,
                        moduleOn = focusModuleChoice == "1",
                        connected = connectUi.linked && connectUi.ready,
                    )
                    if (!allowed) {
                        when {
                            focusModuleChoice != "1" -> app.player.showToast(
                                tr("Сначала включите модуль шумоподавления", "Turn on the noise-cancelling module first"),
                            )
                            !(connectUi.linked && connectUi.ready) -> app.player.showToast(
                                tr("Привяжите устройство к Connect", "Pair this device with Connect"),
                            )
                        }
                        return@toggle
                    }
                }
                Telemetry.log(
                    "focus_host_toggle",
                    source = "CONNECT",
                    label = if (on) "on" else "off",
                    payload = buildJsonObject { put("enabled", on) },
                )
                if (on) app.focusHost.enable(byUser = true) else app.focusHost.disable(byUser = true)
            }
            passwordDialogMode?.let { mode ->
                BackupPasswordDialog(
                    isExport = mode == "export",
                    onDismiss = { passwordDialogMode = null },
                    onConfirm = { pwText ->
                        val chars = pwText.toCharArray()
                        pendingBackupPassword.set(chars)
                        passwordDialogMode = null
                        runCatching {
                            if (mode == "export") exportBackupLauncher.launch("xmusic-analytics.xmbk")
                            else importBackupLauncher.launch(arrayOf("*/*"))
                        }.onFailure { err ->
                            pendingBackupPassword.clear()
                            chars.fill('\u0000')
                            xlog("backup picker launch failed (${err::class.simpleName ?: "error"})")
                        }
                    },
                )
            }
            App(
                yt = app.yt,
                player = app.player,
                prefs = app.prefs,
                version = app.version,
                updates = app.updates,
                connect = app.connect,
                focusHost = focusHostUi,
                onFocusHostToggle = onFocusHostToggle,
                focusModelOffer = (focusState as? LocalFocusState.NeedsConsent)?.offer,
                onFocusModelAnswer = { yes ->
                    Telemetry.log("focus_model_answer", source = "FOCUS", label = if (yes) "yes" else "no")
                    app.localFocus.answerModelOffer(yes)
                },
                onRecheckFocusModel = {
                    Telemetry.log("focus_model_recheck", source = "SETTINGS")
                    app.localFocus.recheckModel()
                },
                focusModuleUndecided = focusModuleChoice == null,
                onFocusModuleAnswer = { yes ->
                    Telemetry.log("focus_module_answer", source = "FOCUS", label = if (yes) "yes" else "no")
                    app.localFocus.setModuleEnabled(yes)
                },
                focusModuleOn = focusModuleChoice == "1",
                onFocusModuleToggle = { on -> app.localFocus.setModuleEnabled(on) },
                onGoogleSignIn = { nonce -> signInWithGoogle(this@MainActivity, nonce) },
                onYouTubeSignIn = {
                    Telemetry.log("youtube_sign_in_open", source = "CONNECT")
                    startActivity(Intent(this@MainActivity, YouTubeLoginActivity::class.java))
                },
                onYouTubeSignOut = {
                    Telemetry.log("youtube_sign_out", source = "CONNECT")
                    if (!app.saveYouTubeCookie(null)) {
                        Telemetry.log("youtube_sign_out", source = "CONNECT", label = "failed")
                        throw IllegalStateException("youtube sign-out failed")
                    }
                },
                onReceiveYtSyncUri = { raw -> syncYouTubeFromUri(raw, app) },
                onReceiveLinkUri = { raw, rid, sender ->
                    syncYouTubeFromUri(
                        raw,
                        app,
                        expectedLinkId = rid,
                        expectedSender = sender,
                    )
                },
                onShowAutomaticLinkQr = { rid, from, expiresTs ->
                    app.ytSyncHost.showAutomatic(rid, from, expiresTs)
                },
                onCloseManualLinkQr = { app.ytSyncHost.cancelManual() },
                onCancelAutomaticLinkQr = { rid -> app.ytSyncHost.cancelAutomatic(rid) },
                onLinkModalBusyChanged = { busy -> app.setLinkModalBusy(busy) },
                windowVisibleForQr = { app.isActivityForeground() },
                coldStartForeground = coldStartForeground,
                coldStartNetworkAvailable = coldStartNetworkAvailable,
                claimColdStartSignIn = if (allowColdStartGoogleEntry) {
                    { app.claimColdEntrySignIn() }
                } else null,
                isOnline = { app.hasValidatedNetwork() },
                ytSyncOffer = ytSyncOffer,
                onShowYtSyncQr = {
                    Telemetry.log("yt_qr_host_show", source = "CONNECT")
                    app.ytSyncHost.show()
                },
                onRefreshYtSyncQr = {
                    Telemetry.log("yt_qr_host_refresh", source = "CONNECT")
                    app.ytSyncHost.show()
                },
                onCloseYtSyncQr = {
                    Telemetry.log("yt_qr_host_cancel", source = "CONNECT")
                    app.ytSyncHost.cancel()
                },
                onCopyText = { text ->
                    val clipboard = getSystemService(ClipboardManager::class.java)
                    runCatching {
                        val clip = ClipData.newPlainText("xMusic", text)
                        if (Build.VERSION.SDK_INT >= 33) {
                            clip.description.extras = PersistableBundle().apply {
                                putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                        clipboard?.setPrimaryClip(clip)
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
                    homeRec = homeRec,
                    onRecImpression = { pid ->
                        lifecycleScope.launch(app.personalizationDispatcher) { app.homeSession.markImpression(pid) }
                    },
                    onMoodChipsVisible = { sid, items ->
                        // Capture account/broker + generation at UI acceptance, before the dispatcher can queue.
                        val acceptance = app.capturePersonalizationAcceptance()
                        lifecycleScope.launch(app.personalizationDispatcher) {
                            val now = Platform.nowMs()
                            var added = false
                            for ((key, rank) in items) {
                                if (app.personalizationStore.recordMoodImpressionIfAccepted(
                                        sid,
                                        key,
                                        rank,
                                        now,
                                        acceptance,
                                    )
                                ) {
                                    added = true
                                }
                            }
                            if (added) app.pushPrefsNow()
                        }
                    },
                    onCuratedTracks = { moodId, playlistId, trackIds ->
                        val now = Platform.nowMs()
                        val theme = CandidateGenerator.moodThemeHint(moodId)
                        lifecycleScope.launch(Dispatchers.IO) {
                            val gen = app.personalizationStore.dataGeneration()
                            for (tid in trackIds) {
                                app.personalizationStore.saveCuratedLabel(
                                    TrackCuratedLabel(
                                        trackId = tid,
                                        moodCategoryId = moodId,
                                        playlistId = playlistId,
                                        theme = theme,
                                        firstSeenUtcMs = now,
                                        lastSeenUtcMs = now,
                                    ),
                                    gen,
                                )
                            }
                        }
                    },
                    onCandidatesDiscovered = { items ->
                        lifecycleScope.launch(app.personalizationDispatcher) {
                            app.recordCandidates(items)
                            runCatching { app.homeSession.refreshIfEmpty() }
                        }
                    },
                    personalizationCard = {
                        PersonalizationSettingsCard(
                            historyEnabled = historyEnabled,
                            onHistoryToggle = { on ->
                                if (on) {
                                    app.personalizationStore.setHistoryEnabled(true)
                                    Telemetry.log("setting_history_enabled", source = "SETTINGS", label = "on", payload = buildJsonObject {
                                        put("enabled", true)
                                    })
                                    app.refreshHistoryEnabled()
                                } else {
                                    Telemetry.log("setting_history_enabled", source = "SETTINGS", label = "off", payload = buildJsonObject {
                                        put("enabled", false)
                                    })
                                    app.flushTelemetry()
                                    app.personalizationStore.setHistoryEnabled(false)
                                    app.refreshHistoryEnabled()
                                }
                            },
                            onEraseHistory = {
                                val request = app.acceptHistoryErase()
                                lifecycleScope.launch(app.personalizationDispatcher) {
                                    val erased = app.runHistoryErase(request)
                                    if (erased) {
                                        withContext(Dispatchers.Main) {
                                            dataGen = app.personalizationStore.dataGeneration()
                                            app.player.showToast(tr("История очищена", "History erased"))
                                        }
                                    }
                                }
                            },
                            onExportBackup = { passwordDialogMode = "export" },
                            onImportBackup = { passwordDialogMode = "import" },
                            onExportActionLog = { exportActionLogLauncher.launch("xmusic-action-log.jsonl") },
                        )
                    },
                    modelsDevCard = {
                        ModelsDevCard(
                            metrics = shadowMetrics,
                            dataGeneration = dataGen,
                            lastSnapshot = lastSnapshot,
                        )
                    },
                    capabilities = app.capabilities,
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

    /**
     * While another Connect device plays, the phone's volume keys control that active playback's volume
     * (10% per press, with a compact in-app HUD) instead of the phone's own STREAM_MUSIC. Local playback keeps
     * the native system behaviour: STREAM_MUSIC is the shared volume and changes are mirrored by AndroidVolumeBridge.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val app = application as XMusicApp
        if (app.player.ui.value.remoteDevice != null) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        val delta = if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) VOLUME_KEY_STEP else -VOLUME_KEY_STEP
                        app.player.adjustVolume(delta)
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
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

    private var foregroundStartedAtMono = 0L

    override fun onStart() {
        super.onStart()
        foregroundStartedAtMono = Platform.monoMs()
        val app = application as XMusicApp
        Telemetry.log(
            "app_foreground",
            source = "LIFECYCLE",
            payload = buildJsonObject {
                put("detailed", Telemetry.isDetailed())
                put("historyEnabled", app.personalizationStore.historyEnabled())
            },
        )
    }

    override fun onStop() {
        val elapsed = if (foregroundStartedAtMono > 0L) Platform.monoMs() - foregroundStartedAtMono else 0L
        val app = application as XMusicApp
        Telemetry.log(
            "app_background",
            source = "LIFECYCLE",
            payload = buildJsonObject {
                put("foregroundDurationMs", elapsed.coerceAtLeast(0L))
                put("playing", app.player.ui.value.playing)
            },
        )
        app.flushTelemetry()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // The language may have been changed in the system settings while the app was in the background.
        win.milmanart.xmusic.AppLanguage.refresh()
        val app = application as XMusicApp
        app.setActivityForeground(true)
        app.refreshValidatedNetwork()
        app.connect.onForeground()
        // A foreground host service start that Android refused in the background gets its second chance here.
        app.focusHost.onForeground()
        app.updates.onForeground(this)
        // Same for the playback service: Android may have refused the background start while music was queued.
        PlaybackService.retryPending(this)
        app.localFocus.setPrewarmForeground(true)
        app.localFocus.refreshRuntime()
        focusPrewarm?.cancel()
        focusPrewarm = lifecycleScope.launch {
            // Render the first screen before opening a native model. A linked account gets a
            // brief chance to report a PC host, even though no track or Focus toggle is required.
            delay(200L)
            if (app.connect.ui.value.linked && !app.connect.ui.value.ready) {
                withTimeoutOrNull(600L) { app.connect.ui.first { it.ready || !it.linked } }
            }
            app.localFocus.prewarmCachedFocus {
                !app.connect.ui.value.remoteActive && !app.offload.hasViableHost()
            }
        }
        // Fresh Home session snapshot & score on each foreground return (no 30-min lock), off the main thread.
        lifecycleScope.launch(app.personalizationDispatcher) {
            runCatching { app.homeSession.startFreshSession() }
            runCatching { app.homeSession.maybeRetrain(force = false) }
        }
    }

    override fun onPause() {
        focusPrewarm?.cancel()
        focusPrewarm = null
        (application as XMusicApp).setActivityForeground(false)
        (application as XMusicApp).localFocus.setPrewarmForeground(false)
        (application as XMusicApp).homeSession.onBackground()
        (application as XMusicApp).updates.onBackground(this)
        super.onPause()
    }

    private companion object {
        // 10% per press: safely crosses one step on 7-, 10- and 15-step STREAM_MUSIC devices (0.05 can round back).
    const val VOLUME_KEY_STEP = 0.1f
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
