package win.milmanart.xmusic.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.AppLanguage
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.ml.UnwiredWindowsDirectMlBridge
import win.milmanart.xmusic.ml.WindowsDirectMlBridgeFactory
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.personalization.HomeRecommendationUi
import win.milmanart.xmusic.personalization.HomeSessionCoordinator
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.App
import win.milmanart.xmusic.ui.BackupPasswordDialog
import win.milmanart.xmusic.ui.DarkX
import win.milmanart.xmusic.ui.DesktopAccountUi
import win.milmanart.xmusic.ui.DesktopAudioUi
import win.milmanart.xmusic.ui.DesktopFocusUi
import win.milmanart.xmusic.ui.DesktopFolderActions
import win.milmanart.xmusic.ui.DesktopUiBindings
import win.milmanart.xmusic.ui.FocusHostUi
import win.milmanart.xmusic.ui.IconBtn
import win.milmanart.xmusic.ui.LightX
import win.milmanart.xmusic.ui.LocalX
import win.milmanart.xmusic.ui.ModelsDevCard
import win.milmanart.xmusic.ui.Page
import win.milmanart.xmusic.ui.PersonalizationSettingsCard
import win.milmanart.xmusic.ui.WindowKeyDispatcher
import win.milmanart.xmusic.ui.XIcons
import win.milmanart.xmusic.ui.XTheme
import win.milmanart.xmusic.ui.YtSyncOfferUi
import win.milmanart.xmusic.ui.canGoNext
import win.milmanart.xmusic.ui.glass
import win.milmanart.xmusic.ui.t
import java.awt.Color as AwtColor
import java.awt.Dimension
import java.awt.GraphicsEnvironment
import java.awt.Toolkit
import androidx.compose.ui.awt.ComposeWindow
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.JOptionPane
import javax.swing.SwingUtilities
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * Parsed smoke-exit configuration of the desktop app.
 *
 * `--smoke-exit-ms=<N>` on the command line and/or `-Dxmusic.smokeExitMs=<N>` make the app open the real
 * window, render the first frame, wait [MIN_SMOKE_EXIT_MS]..[MAX_SMOKE_EXIT_MS] ms, print one JSON metrics
 * line to stdout, shut down cleanly and exit with code 0.
 */
object DesktopSmokeArgs {
    const val ARG_PREFIX = "--smoke-exit-ms="
    const val PROPERTY = "xmusic.smokeExitMs"
    const val MIN_SMOKE_EXIT_MS = 250L
    const val MAX_SMOKE_EXIT_MS = 600_000L

    /**
     * Returns the requested smoke delay in milliseconds, or null when smoke mode is off.
     * Invalid values (non-numeric, missing value, <= 0) are ignored; valid values are clamped into
     * [MIN_SMOKE_EXIT_MS]..[MAX_SMOKE_EXIT_MS]. A valid command-line argument wins over the system property.
     */
    fun parse(args: Array<String>, systemProperty: String? = System.getProperty(PROPERTY)): Long? {
        val fromArgs = args.asSequence()
            .filter { it.startsWith(ARG_PREFIX) }
            .mapNotNull { it.substring(ARG_PREFIX.length).trim().toLongOrNull() }
            .firstOrNull { it > 0L }
        val raw = fromArgs
            ?: systemProperty?.trim()?.toLongOrNull()?.takeIf { it > 0L }
            ?: return null
        return raw.coerceIn(MIN_SMOKE_EXIT_MS, MAX_SMOKE_EXIT_MS)
    }
}

/** Budget used by Main's single cleanup path when waiting for the graph's independent shutdown job. */
internal const val DESKTOP_CLEANUP_SHUTDOWN_TIMEOUT_MS = DesktopGraph.DEFAULT_SHUTDOWN_TIMEOUT_MS

/**
 * Entry point `win.milmanart.xmusic.desktop.MainKt` of the unified desktop client.
 *
 * Default launch: guest catalog with opt-in, separate Connect and YouTube Music sessions (`updates = null`), durable
 * offline downloads, audio device/EQ restoration, auto-save/resume of the queue, single-instance guard on the
 * resolved profile, Windows tray/Prev/tooltip + controlled global hotkeys + sleep inhibition + SMTC media session +
 * suspend/resume handling, dynamic window title/DWM theme and durable local personalization (SQLite history, Home
 * recommendations with desktop mood ranking, shadow models, encrypted backup export/import, action log export).
 * Connect is enabled by default with the production broker in the Windows release app image (`-Dxmusic.release=1`);
 * dev/test runs stay opt-in via profile settings or `XMUSIC_CONNECT_URL`. Personalization sync/analytics upload
 * start only when that session is ready, and no production update endpoint is contacted at startup. Smoke mode opens
 * its own disposable profile before anything else, disables Connect, resume, auth, Deno, device selection, DWM and OS
 * integration, starts on an empty Search page and exits with one metrics line.
 */
fun main(args: Array<String>) {
    // Headless installer/uninstaller/migration/confirmation commands invoked by the shipped native wrappers and
    // the Windows release lifecycle gate; never open a window or touch the user profile in these modes.
    DesktopInstallerCli.run(args)?.let { exitCode -> exitProcess(exitCode) }
    // Captured as early as possible for first-frame / uptime metrics.
    val startedAtNanos = System.nanoTime()
    // FIRST: on Windows trust the OS root store before any TLS/HTTP client is created (Norton/enterprise
    // interception on this PC would otherwise make OkHttp fail with SSLHandshakeException).
    configureWindowsTrustStore()

    val smokeMs = DesktopSmokeArgs.parse(args)
    val smoke = smokeMs != null
    val afterUpdate = DesktopRelaunch.parseAfterUpdate(args)
    // Stable AppUserModelID (xMusic.Player) before any window exists; skipped in smoke/non-Windows (no-op).
    WindowsShellIntegration.applyProcessIdentity(smoke)
    // Open the run profile before lock, AppLanguage, graph or Compose (smoke gets a disposable tree).
    val runProfile: DesktopRunProfile = try {
        DesktopRunProfile.open(smoke)
    } catch (t: Throwable) {
        System.err.println(tr("Не удалось подготовить профиль", "Could not prepare profile"))
        System.err.flush()
        exitProcess(1)
    }
    val smokePrinted = AtomicBoolean(false)
    val exitCode: Int = try {
        if (smoke) {
            withSmokeProfileOverride(runProfile) {
                runDesktopApp(smokeMs, runProfile, startedAtNanos, smokePrinted, afterUpdate)
            }
        } else {
            runDesktopApp(smokeMs, runProfile, startedAtNanos, smokePrinted, afterUpdate)
        }
    } catch (t: Throwable) {
        System.err.println("xMusic: failed (${t::class.simpleName ?: "error"})")
        System.err.flush()
        1
    }
    System.out.flush()
    System.err.flush()
    exitProcess(exitCode)
}

/**
 * Redirects `DesktopProfile.PROFILE_DIR_PROPERTY` (also read by [AppLanguage]) to the disposable smoke directory
 * for the whole run and restores the previous value afterwards, on success and on thrown construction.
 */
internal fun <T> withSmokeProfileOverride(profile: DesktopRunProfile, block: () -> T): T {
    val previous = System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
    System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, profile.dir.toString())
    try {
        return block()
    } finally {
        if (previous == null) System.clearProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
        else System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, previous)
    }
}

/** Builds the graph on the launch thread; if invoked from the EDT it runs on IO instead of blocking the UI thread. */
internal fun <T> runOnLaunchThread(block: () -> T): T =
    if (SwingUtilities.isEventDispatchThread()) runBlocking(Dispatchers.IO) { block() } else block()

private fun runDesktopApp(
    smokeMs: Long?,
    runProfile: DesktopRunProfile,
    startedAtNanos: Long,
    smokePrinted: AtomicBoolean,
    afterUpdate: Boolean,
): Int {
    val smoke = smokeMs != null
    val windowSizeRef = AtomicReference<DpSize?>(null)
    var exitCode = 0
    var instanceLock: SingleInstanceLock? = null
    var graph: DesktopGraph? = null
    var shutdownHook: Thread? = null
    try {
        // AppLanguage may read language.txt from the resolved profile (smoke override is already active).
        AppLanguage.refresh()
        var proceed = true
        if (!smoke) {
            // Production: single-instance guard on the same resolved profile directory. Only contention returns 0;
            // acquisition/open errors are reported and exit non-zero without creating a graph.
            val lock = try {
                SingleInstanceLock(runProfile.dir, afterUpdate = afterUpdate)
            } catch (t: Throwable) {
                showStartupFailure(tr("Не удалось заблокировать профиль", "Could not lock profile"), t)
                exitCode = 1
                null
            }
            if (lock == null) {
                proceed = false
            } else {
                var acquireError: Throwable? = null
                val acquired: Boolean? = try {
                    lock.tryAcquire()
                } catch (t: Throwable) {
                    acquireError = t
                    null
                }
                when (acquired) {
                    null -> {
                        runCatching { lock.close() }
                        showStartupFailure(tr("Не удалось заблокировать профиль", "Could not lock profile"), acquireError)
                        exitCode = 1
                        proceed = false
                    }
                    false -> {
                        // Another instance owns the profile; it was signalled to restore its window and we exit.
                        runCatching { lock.close() }
                        proceed = false
                    }
                    true -> {
                        instanceLock = lock
                    }
                }
            }
        }
        if (proceed) {
            val created = try {
                runOnLaunchThread {
                    DesktopGraph.create(
                        profileDir = runProfile.dir,
                        connectConfig = if (smoke) DesktopConnectConfig.Disabled else null,
                        integrationFactory = { if (smoke) DesktopIntegration.noop() else DesktopIntegration.forCurrentOs() },
                        restoreResume = !smoke,
                        smoke = smoke,
                        afterUpdate = afterUpdate,
                        installRoot = runProfile.installedLaunch?.root,
                        runningVersion = runProfile.installedLaunch?.runningVersion,
                        // Production Focus uses the packaged/configured worker bridge; smoke stays unwired and quiet.
                        focusBridge = if (smoke) UnwiredWindowsDirectMlBridge else WindowsDirectMlBridgeFactory.default(),
                    )
                }
            } catch (t: Throwable) {
                showStartupFailure(tr("Не удалось запустить приложение", "Could not start the application"), t)
                exitCode = 1
                null
            }
            if (created != null) {
                graph = created
                val hook = Thread({ created.shutdownBlocking() }, "xmusic-desktop-shutdown")
                shutdownHook = hook
                runCatching { Runtime.getRuntime().addShutdownHook(hook) }
                try {
                    // exitProcessOnExit = false: cleanup and exit code are owned by the guarded path below.
                    application(exitProcessOnExit = false) {
                        DesktopApplicationContent(
                            graph = created,
                            smokeMs = smokeMs,
                            startedAtNanos = startedAtNanos,
                            smokePrinted = smokePrinted,
                            instanceLock = instanceLock,
                            windowSizeRef = windowSizeRef,
                            installedLaunch = runProfile.installedLaunch,
                            exitApp = { exitApplication() },
                        )
                    }
                } catch (t: Throwable) {
                    showStartupFailure(tr("Не удалось запустить приложение", "Could not start the application"), t)
                    exitCode = 1
                }
            }
        }
    } catch (t: Throwable) {
        if (exitCode == 0) exitCode = 1
        showStartupFailure(tr("Не удалось запустить приложение", "Could not start the application"), t)
    } finally {
        // One guarded cleanup path for UI close, startup failure, hook and normal return.
        val g = graph
        var finished = true
        var shutdownOk = true
        var timedOut = false
        if (g != null) {
            val size = windowSizeRef.get()
            if (size != null) {
                runCatching { runBlocking(Dispatchers.IO) { saveWindowSizeFromDp(g.prefs, size) } }
            }
            val ok = try {
                g.shutdownBlocking(DESKTOP_CLEANUP_SHUTDOWN_TIMEOUT_MS)
            } catch (t: Throwable) {
                false
            }
            finished = g.isShutdownFinished
            timedOut = !finished
            shutdownOk = ok && finished
            if (!shutdownOk) {
                exitCode = 1
                if (timedOut) {
                    System.err.println(tr("Работа не завершена корректно", "Shutdown incomplete"))
                } else {
                    System.err.println(tr("Работа завершена с ошибкой", "Shutdown failed"))
                }
                System.err.flush()
            }
        }
        if (smoke) {
            // Finish smoke only after teardown: successful shutdown deletes the disposable tree; construction
            // failure after unwinding does too. A failed/expired shutdown leaves the live profile untouched.
            val finishOk = try {
                if (g == null) runProfile.finish(true) else runProfile.finish(shutdownOk)
            } catch (t: Throwable) {
                false
            }
            if (g != null && shutdownOk && !finishOk) {
                exitCode = 1
                System.err.println(tr("Не удалось удалить временный профиль", "Could not remove temporary profile"))
                System.err.flush()
            }
        }
        val lock = instanceLock
        if (lock != null) {
            val live = g != null && !finished
            if (!live) {
                runCatching { lock.close() }
            }
            // While resources are still live the production lock stays held (never delete a live profile).
        }
        shutdownHook?.let { hook -> runCatching { Runtime.getRuntime().removeShutdownHook(hook) } }
        System.out.flush()
        System.err.flush()
    }
    return exitCode
}

private fun showStartupFailure(message: String, cause: Throwable? = null) {
    // Never print raw exception messages/stack traces at startup: they can embed paths or provider text.
    val cls = cause?.let { it::class.simpleName ?: "error" }
    System.err.println(if (cls == null) message else "$message ($cls)")
    System.err.flush()
}

/** Shared window visibility transition: samples `isVisible && !isMinimized` on the EDT. */
internal fun sampleWindowVisibility(graph: DesktopGraph, win: ComposeWindow) {
    val apply = Runnable {
        val visible = runCatching { win.isVisible && !win.isMinimized }.getOrDefault(false)
        if (visible) graph.onWindowVisible() else graph.onBackground()
    }
    if (SwingUtilities.isEventDispatchThread()) apply.run() else runCatching { SwingUtilities.invokeLater(apply) }
}

/** Tray Show / single-instance restore: restores the window and runs the shared visibility transition. */
internal fun restoreMainWindow(graph: DesktopGraph, win: ComposeWindow) {
    val apply = Runnable {
        runCatching {
            win.isVisible = true
            win.isMinimized = false
            win.toFront()
            win.requestFocus()
        }
        sampleWindowVisibility(graph, win)
    }
    if (SwingUtilities.isEventDispatchThread()) apply.run() else runCatching { SwingUtilities.invokeLater(apply) }
}

/** Close-to-tray hide: hides the window and runs the shared visibility transition. */
internal fun hideMainWindowToTray(graph: DesktopGraph, win: ComposeWindow) {
    val apply = Runnable {
        runCatching { win.isVisible = false }
        sampleWindowVisibility(graph, win)
    }
    if (SwingUtilities.isEventDispatchThread()) apply.run() else runCatching { SwingUtilities.invokeLater(apply) }
}

@Composable
private fun DesktopApplicationContent(
    graph: DesktopGraph,
    smokeMs: Long?,
    startedAtNanos: Long,
    smokePrinted: AtomicBoolean,
    instanceLock: SingleInstanceLock?,
    windowSizeRef: AtomicReference<DpSize?>,
    installedLaunch: InstalledLaunch?,
    exitApp: () -> Unit,
) {
    val smoke = smokeMs != null
    val scope = rememberCoroutineScope()
    val closing = remember { AtomicBoolean(false) }
    fun exitOnce() {
        if (closing.compareAndSet(false, true)) exitApp()
    }
    // Updater/relaunch shutdown flow requests a clean application exit through this handler (EDT marshalled).
    DisposableEffect(graph) {
        graph.setExitRequest { SwingUtilities.invokeLater { exitOnce() } }
        onDispose { graph.setExitRequest(null) }
    }

    val initialSize = remember(graph) {
        val restored = DesktopWindowSize.restore(graph.prefs)
        DpSize(restored.width.dp, restored.height.dp)
    }
    val windowState = rememberWindowState(size = initialSize)
    SideEffect { windowSizeRef.set(windowState.size) }
    val windowIcon = remember { loadWindowIcon() }
    val keyDispatcher = remember { WindowKeyDispatcher() }
    val awtWindowRef = remember { AtomicReference<ComposeWindow?>(null) }
    val playerUi by graph.player.ui.collectAsState()
    val sampleSystemDark = DesktopOs.current() == DesktopOs.WINDOWS && !smoke
    var themePref by remember(graph) { mutableStateOf(graph.prefs.get("ui.theme") ?: "system") }
    var sampledSystemDark by remember(graph) { mutableStateOf<Boolean?>(null) }
    val systemDarkForUi: Boolean? = if (sampleSystemDark) sampledSystemDark else null
    val effectiveDark = desktopEffectiveDark(themePref, sampledSystemDark ?: true)

    fun requestClose() {
        // Close-to-tray is always active when the tray icon is really installed (no user setting); otherwise
        // closing exits through the normal bounded cleanup path. Explicit quit stays in the tray menu.
        val win = awtWindowRef.get()
        val hideToTray = graph.shouldHideWindowToTray(
            trayInstalled = graph.integration.tray.isInstalled,
            windowAvailable = win != null,
        )
        if (hideToTray && win != null) {
            hideMainWindowToTray(graph, win)
            return
        }
        exitOnce()
    }

    Window(
        onCloseRequest = { requestClose() },
        state = windowState,
        title = desktopWindowTitle(playerUi),
        icon = windowIcon,
        onPreviewKeyEvent = keyDispatcher::dispatch,
    ) {
        val composeWindow = window
        val composeWindowRef = composeWindow
        DisposableEffect(composeWindowRef) {
            awtWindowRef.set(composeWindowRef)
            val restoreHandler: () -> Unit = { runCatching { restoreMainWindow(graph, composeWindowRef) } }
            graph.accounts?.onLinkPromptRestore = restoreHandler
            instanceLock?.setActivateHandler { runCatching { restoreMainWindow(graph, composeWindowRef) } }
            val componentListener = object : ComponentAdapter() {
                override fun componentShown(e: ComponentEvent?) { sampleWindowVisibility(graph, composeWindowRef) }
                override fun componentHidden(e: ComponentEvent?) { sampleWindowVisibility(graph, composeWindowRef) }
            }
            val windowListener = object : WindowAdapter() {
                override fun windowIconified(e: WindowEvent?) { sampleWindowVisibility(graph, composeWindowRef) }
                override fun windowDeiconified(e: WindowEvent?) { sampleWindowVisibility(graph, composeWindowRef) }
            }
            // Ordinary focus gain refreshes network/Connect only; never starts a new Home session.
            val focusListener = object : WindowAdapter() {
                override fun windowGainedFocus(e: WindowEvent?) {
                    graph.onForeground()
                    if (sampleSystemDark) {
                        scope.launch {
                            val dark = withContext(Dispatchers.IO) { isWindowsSystemDark() }
                            sampledSystemDark = dark
                        }
                    }
                }
            }
            composeWindowRef.addComponentListener(componentListener)
            composeWindowRef.addWindowListener(windowListener)
            composeWindowRef.addWindowFocusListener(focusListener)
            onDispose {
                if (graph.accounts?.onLinkPromptRestore === restoreHandler) graph.accounts.onLinkPromptRestore = null
                instanceLock?.setActivateHandler(null)
                composeWindowRef.removeComponentListener(componentListener)
                composeWindowRef.removeWindowListener(windowListener)
                composeWindowRef.removeWindowFocusListener(focusListener)
                if (awtWindowRef.get() === composeWindowRef) awtWindowRef.set(null)
            }
        }
        // Sample Windows' system theme off the EDT on focus and while the window is visible (2 s registry cache).
        LaunchedEffect(composeWindowRef, sampleSystemDark) {
            if (!sampleSystemDark) return@LaunchedEffect
            while (isActive) {
                val visible = runCatching { composeWindowRef.isVisible && !composeWindowRef.isMinimized }.getOrDefault(false)
                if (visible) {
                    val dark = withContext(Dispatchers.IO) { isWindowsSystemDark() }
                    sampledSystemDark = dark
                }
                delay(1_000)
            }
        }
        // OS integration activation is skipped in smoke runs (nothing registered with the OS).
        LaunchedEffect(composeWindowRef) {
            if (smoke) return@LaunchedEffect
            val integration = graph.integration
            if (integration.tray.isSupported) {
                integration.tray.install(
                    onShow = { runCatching { restoreMainWindow(graph, composeWindowRef) } },
                    onQuit = { SwingUtilities.invokeLater { exitOnce() } },
                    onTogglePlay = { graph.trayTogglePlay() },
                    onNext = { graph.trayNext() },
                    onPrev = { graph.trayPrev() },
                )
            }
            if (integration.tray.isInstalled) {
                launch {
                    combine(graph.player.ui, snapshotFlow { Lang.current }) { ui, lang -> trayTooltip(ui, lang) }
                        .distinctUntilChanged()
                        .collect { tip -> runCatching { integration.tray.setTooltip(tip) } }
                }
                launch {
                    combine(graph.player.ui, snapshotFlow { Lang.current }) { ui, lang ->
                        Triple(ui.playing && ui.wantPlay, canGoNext(ui), lang)
                    }
                        .distinctUntilChanged()
                        .collect { (playing, canNext, lang) ->
                            runCatching { integration.tray.updateMenu(playing, canNext, lang) }
                        }
                }
            }
            graph.refreshIntegrationCapabilities()
        }
        LaunchedEffect(composeWindowRef, themePref, sampledSystemDark) {
            composeWindowRef.minimumSize = Dimension(DesktopWindowSize.MIN_WIDTH, DesktopWindowSize.MIN_HEIGHT)
            // Match AWT window background to the theme and apply the Windows title bar theme (best effort).
            val dark = desktopEffectiveDark(themePref, sampledSystemDark ?: true)
            val bgColor = if (dark) DarkX.bg else LightX.bg
            composeWindowRef.background = AwtColor(bgColor.toArgb(), true)
            if (!smoke && DesktopOs.current() == DesktopOs.WINDOWS) {
                runCatching { applyWindowTheme(composeWindowRef, dark) }
            }
        }
        // Re-publish localized capability messages immediately when the user switches language in Settings.
        LaunchedEffect(Lang.current) {
            graph.refreshCapabilitiesForLanguage()
        }
        // Persist user resizes (debounced); the initial size is not re-written on every launch.
        LaunchedEffect(windowState) {
            snapshotFlow { windowState.size }
                .drop(1)
                .collectLatest { size ->
                    delay(600)
                    withContext(Dispatchers.IO) { saveWindowSizeFromDp(graph.prefs, size) }
                }
        }
        // First rendered frame: confirm a pending launcher start only after the graph and window are ready,
        // measure startup and drive the smoke-exit metrics line.
        LaunchedEffect(Unit) {
            withFrameNanos { }
            val firstFrameMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
            if (!smoke && installedLaunch != null) {
                val confirm = withContext(Dispatchers.IO) {
                    runCatching { DesktopLauncherProtocol.confirmStarted(installedLaunch) }
                        .getOrElse { t -> ConfirmStartedOutcome(ok = false, error = t::class.simpleName ?: "error") }
                }
                if (!confirm.ok && confirm.error != null) {
                    System.err.println("xMusic: launcher state not confirmed: ${confirm.error}")
                    System.err.flush()
                }
                runCatching { graph.updater.onLauncherConfirmed(confirm) }
            }
            if (smokeMs != null) {
                delay(smokeMs)
                val json = buildSmokeJson(
                    pid = ProcessHandle.current().pid(),
                    firstFrameMs = firstFrameMs,
                    smokeMs = smokeMs,
                    startedAtNanos = startedAtNanos,
                    graph = graph,
                )
                if (smokePrinted.compareAndSet(false, true)) {
                    println(json)
                    System.out.flush()
                }
                exitOnce()
            }
        }

        // Durable personalization state (Settings -> Personalization card, shadow model summary, Home recs).
        var passwordDialogMode by remember { mutableStateOf<String?>(null) }
        val historyStatus by graph.personalization.status.collectAsState()
        val confirmedErase by graph.personalization.confirmedErase.collectAsState()
        val homeCoordinator by graph.personalization.home.collectAsState()
        val currentHome = homeCoordinator
        val generation = historyStatus.generation
        // Key collection by coordinator instance + generation; a new coordinator immediately drops old card,
        // metrics and snapshot instead of waiting for the first emission of the new flow.
        val homeRecState = remember(currentHome, generation) { mutableStateOf(currentHome.ui.value) }
        val shadowMetricsState = remember(currentHome, generation) { mutableStateOf(currentHome.metrics.value) }
        val lastSnapshotState = remember(currentHome, generation) { mutableStateOf(currentHome.lastSnapshot.value) }
        LaunchedEffect(currentHome, generation) {
            currentHome.ui.collect { homeRecState.value = it }
        }
        LaunchedEffect(currentHome, generation) {
            currentHome.metrics.collect { shadowMetricsState.value = it }
        }
        LaunchedEffect(currentHome, generation) {
            currentHome.lastSnapshot.collect { lastSnapshotState.value = it }
        }
        val homeRec = homeRecState.value
        val shadowMetrics = shadowMetricsState.value
        val lastSnapshot = lastSnapshotState.value

        // Desktop mood enrichment: keyed by the live Home boundary and live inputs (no progress ticks). A key change
        // immediately resets the previous map; while the first calculation is pending the UI gets a neutral state so
        // temporary-order impressions are never recorded.
        val connectUiFlowForMood = remember(graph) { graph.connect?.ui ?: MutableStateFlow(ConnectUi()) }
        val connectUiForMood by connectUiFlowForMood.collectAsState()
        val moodDeviceKey = if (graph.connect != null && connectUiForMood.linked) {
            connectUiForMood.deviceId.orEmpty()
        } else {
            "local-desktop"
        }
        val moodKey = DesktopMoodWiringKey(
            home = currentHome,
            generation = generation,
            ready = homeRec.ready,
            sessionId = homeRec.sessionId,
            predictionId = homeRec.predictionId,
            historyEnabled = historyStatus.enabled,
            storageHealthy = historyStatus.persistent && !historyStatus.failed,
            deviceKey = moodDeviceKey,
            focusMode = playerUi.vocalOff,
        )
        val desktopProbsState = remember(moodKey) { mutableStateOf<Map<String, Double>?>(null) }
        val moodSettledState = remember(moodKey) { mutableStateOf(false) }
        LaunchedEffect(moodKey) {
            val key = moodKey
            val targetHome = key.home
            if (!key.historyEnabled || !key.storageHealthy || !key.ready || key.predictionId == null) {
                moodSettledState.value = true
                return@LaunchedEffect
            }
            val recNow = targetHome.ui.value
            if (recNow.predictionId != key.predictionId || recNow.sessionId != key.sessionId) {
                // The live recommendation already moved past this key; the next key will start a fresh calculation.
                return@LaunchedEffect
            }
            val probs = withContext(Dispatchers.IO) {
                graph.personalization.desktopMood(targetHome, key.generation, key.focusMode)
            }
            if (!isActive) return@LaunchedEffect
            val liveHome = graph.personalization.home.value
            val liveStatus = graph.personalization.status.value
            if (liveHome !== targetHome || liveStatus.generation != key.generation) return@LaunchedEffect
            val liveRec = liveHome.ui.value
            if (!liveRec.ready || liveRec.predictionId != key.predictionId || liveRec.sessionId != key.sessionId) {
                return@LaunchedEffect
            }
            if (!liveStatus.enabled || !liveStatus.persistent || liveStatus.failed) return@LaunchedEffect
            val currentConnect = graph.connect?.ui?.value
            val currentDevice = if (graph.connect != null && currentConnect?.linked == true) {
                currentConnect.deviceId.orEmpty()
            } else {
                "local-desktop"
            }
            if (currentDevice != key.deviceKey || graph.player.ui.value.vocalOff != key.focusMode) {
                return@LaunchedEffect
            }
            desktopProbsState.value = probs
            moodSettledState.value = true
        }
        val moodSettled = moodSettledState.value
        val desktopProbs = desktopProbsState.value
        val homeRecForUi: HomeRecommendationUi? = if (!moodSettled) {
            null
        } else {
            DesktopMoodScorer.applyToRecommendation(homeRec, desktopProbs.orEmpty())
        }

        var observedPendingGen by remember(historyStatus.generation) {
            mutableStateOf(
                historyStatus.generation.takeIf {
                    historyStatus.persistent && !historyStatus.failed && historyStatus.pending
                },
            )
        }
        var locallyErasedGen by remember { mutableStateOf<Long?>(null) }
        LaunchedEffect(historyStatus.generation, historyStatus.pending, historyStatus.persistent, historyStatus.failed, confirmedErase) {
            if (historyStatus.persistent && !historyStatus.failed && historyStatus.pending) {
                observedPendingGen = historyStatus.generation
            }
        }
        val cardUi = desktopPersonalizationCard(
            status = historyStatus,
            confirmedErase = confirmedErase,
            observedPendingGeneration = observedPendingGen,
            locallyErasedGeneration = locallyErasedGen,
            ru = Lang.isRu,
        )
        LaunchedEffect(cardUi.storageAvailable) {
            if (!cardUi.storageAvailable) passwordDialogMode = null
        }

        if (passwordDialogMode != null && cardUi.storageAvailable) {
            val mode = passwordDialogMode!!
            BackupPasswordDialog(
                isExport = mode == "export",
                onDismiss = { passwordDialogMode = null },
                onConfirm = { pwText ->
                    passwordDialogMode = null
                    val pw = pwText.toCharArray()
                    val ru = Lang.isRu
                    scope.launch {
                        try {
                            withContext(Dispatchers.IO) {
                                if (mode == "export") {
                                    val chosen = chooseSaveFile(
                                        tr("Сохранить копию истории", "Save history backup"),
                                        "xmusic-analytics.xmbk",
                                    ) ?: return@withContext
                                    val result = runCatching {
                                        DesktopExportFiles.write(
                                            profile = graph.profileDir,
                                            destination = chosen,
                                            confirm = { path -> confirmReplaceExistingFile(path) },
                                            emit = { out ->
                                                val bytes = graph.personalization.exportBackup(pw).getOrThrow()
                                                out.write(bytes)
                                                bytes.size
                                            },
                                        )
                                    }
                                    result
                                        .onSuccess { written ->
                                            if (written != null) {
                                                graph.player.showToast(
                                                    tr("Копия истории сохранена", "History backup saved"),
                                                )
                                            }
                                        }
                                        .onFailure { err ->
                                            graph.player.showToast(backupExportErrorMessage(err, ru))
                                        }
                                } else {
                                    val chosen = chooseOpenFile(
                                        tr("Выбрать копию истории", "Choose history backup"),
                                    ) ?: return@withContext
                                    val result = runCatching {
                                        val bytes = DesktopExportFiles.readBackup(chosen)
                                        graph.personalization.importBackup(bytes, pw).getOrThrow()
                                    }
                                    result
                                        .onSuccess { imported ->
                                            graph.player.showToast(
                                                tr(
                                                    "Импортировано: ${imported.added} (дублей: ${imported.skippedDuplicates})",
                                                    "Imported: ${imported.added} (skipped: ${imported.skippedDuplicates})",
                                                ),
                                            )
                                        }
                                        .onFailure { err ->
                                            graph.player.showToast(backupImportErrorMessage(err, ru))
                                        }
                                }
                            }
                        } finally {
                            pw.fill('\u0000')
                        }
                    }
                },
            )
        }

        // Live host bindings for the shared desktop UI contract.
        val audioState by graph.audioSettings.state.collectAsState()
        val accounts = graph.accounts
        val accountUiFlow = remember(graph) { accounts?.accountUi ?: MutableStateFlow(DesktopAccountUi()) }
        val accountUiValue by accountUiFlow.collectAsState()
        val keysUiState by graph.hotkeyController.keysUi.collectAsState()
        val playbackQuality by graph.playbackQuality.collectAsState()
        val decoderMask by graph.decoderMask.collectAsState()
        val folderSnapshot by graph.folderSnapshot.collectAsState()
        // Immutable snapshot for this composition: controls built from an older snapshot capture its exact generation.
        val folderUiSnapshot = folderSnapshot
        // Folder commands are enqueued directly into the graph-owned ordered queue, so closing the Compose UI
        // cannot discard accepted clicks and graph shutdown drains them before rejecting folder submissions.
        val folderPickerRegistration = remember(graph) { DesktopFolderPickerRegistration() }
        val cancelFolderPicker: () -> Unit = remember(graph, folderPickerRegistration) {
            {
                folderPickerRegistration.invalidate()
                graph.invalidateFolderSelection()
            }
        }
        DisposableEffect(graph, cancelFolderPicker) {
            graph.onShutdownStart = cancelFolderPicker
            onDispose {
                if (graph.onShutdownStart === cancelFolderPicker) graph.onShutdownStart = null
                cancelFolderPicker()
            }
        }
        val focusLocalDiagnostics by remember(graph) {
            graph.focusLocal?.diagnostics ?: MutableStateFlow(DesktopFocusDiagnostics())
        }.collectAsState()
        val focusHostDiagnostics by remember(graph) {
            graph.focusHost?.diagnostics ?: MutableStateFlow(DesktopFocusHostDiagnostics())
        }.collectAsState()
        val focusHostUi by remember(graph) {
            graph.focusHostUi ?: MutableStateFlow(FocusHostUi())
        }.collectAsState()
        val focusHostCaps by remember(graph) {
            graph.focusHost?.capsState ?: MutableStateFlow(DesktopFocusHostCaps())
        }.collectAsState()
        val focusModelOffer by remember(graph) {
            graph.focusModelOffer ?: MutableStateFlow<win.milmanart.xmusic.offload.FocusModelOffer?>(null)
        }.collectAsState()
        var focusConfig by remember(graph) { mutableStateOf(graph.focusConfig) }
        val ytSyncOfferFlow = remember(graph) { accounts?.ytSyncOffer ?: MutableStateFlow(YtSyncOfferUi()) }
        val ytSyncOffer by ytSyncOfferFlow.collectAsState()
        val audioControlsAvailable = graph.engine !is UnavailableAudioEngine && !smoke
        val openExternal: (String) -> Unit = remember(graph, scope) {
            { raw ->
                scope.launch {
                    val ok = withContext(Dispatchers.IO) {
                        openCatalogLink(raw) { url -> openExternalUrl(url) }
                    }
                    if (!ok) graph.player.showToast(tr("Не удалось открыть ссылку", "Could not open link"))
                }
            }
        }
        val desktopBindings = DesktopUiBindings(
            audio = DesktopAudioUi(
                outputDevices = audioState.outputDevices,
                selectedOutputDeviceId = audioState.selectedOutputDeviceId,
                deviceBusy = audioState.deviceBusy,
                deviceNotice = audioState.deviceNotice,
                onRefreshDevices = if (audioControlsAvailable) ({ graph.audioSettings.refreshDevices() }) else null,
                onSelectOutputDevice = if (audioControlsAvailable) {
                    ({ id: String? -> graph.audioSettings.selectDevice(id) })
                } else null,
                eqProfile = audioState.eqProfile,
                onEqProfileChange = if (audioState.eqState is FeatureState.Ready) {
                    ({ profile -> graph.audioSettings.changeEq(profile) })
                } else null,
                onRetryEq = if (audioControlsAvailable) ({ graph.audioSettings.retryEq() }) else null,
            ),
            account = accountUiValue,
            hotkeys = if (graph.integration.hotkeys.isSupported && !smoke) keysUiState else null,
            quality = playbackQuality,
            onQualityChange = { q: Quality ->
                if (q != graph.player.quality) graph.player.setQuality(q, applyNow = true)
            },
            onOpenExternalLink = openExternal,
            onThemeChanged = { next -> themePref = next },
            systemDark = systemDarkForUi,
            formats = desktopFormatLabels(decoderMask, graph.decoderAdapterAvailable),
            formatNotice = desktopFormatNotice(decoderMask, graph.decoderAdapterAvailable),
            previewArtist = { artistId -> graph.previewArtist(artistId) },
            folder = DesktopFolderActions(
                choose = {
                    if (!smoke && !graph.shutdownInProgress && !graph.isShutdownFinished &&
                        !folderPickerRegistration.hasActive()
                    ) {
                        val title = tr("Выбрать папку с музыкой", "Choose music folder")
                        val requestId = folderPickerRegistration.beginAttempt()
                        val selectionToken = graph.folderSelectionToken()
                        val expectedGeneration = folderUiSnapshot.generation
                        val handleRef = AtomicReference<DesktopFolderPickerRequest?>(null)
                        val request = openMusicFolderPicker(title) { picked ->
                            handleRef.get()?.let { handle ->
                                folderPickerRegistration.release(handle)
                            }
                            if (picked != null) {
                                graph.enqueueFolderCommand {
                                    // Re-check and bind at the actual mutation, not only before dispatch:
                                    // the graph validates the token/generation atomically under its command lock.
                                    if (folderPickerRegistration.isCurrent(requestId) &&
                                        !graph.shutdownInProgress && !graph.isShutdownFinished
                                    ) {
                                        runCatching {
                                            graph.submitSelectMusicFolder(
                                                picked,
                                                expectedGeneration = expectedGeneration,
                                                selectionToken = selectionToken,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (request != null) {
                            handleRef.set(request)
                            // Registration is serialized with cancellation/shutdown and revalidates after setting
                            // the handle; a rejected registration cancels the owned dialog.
                            val accepted = folderPickerRegistration.register(request, requestId) {
                                graph.shutdownInProgress || graph.isShutdownFinished
                            }
                            if (!accepted) handleRef.compareAndSet(request, null)
                        }
                    }
                },
                clear = {
                    if (!smoke) {
                        // Disconnect invalidates any outstanding picker request/generation immediately; the stale
                        // control is bound to the generation it was constructed from.
                        val expectedGeneration = folderUiSnapshot.generation
                        cancelFolderPicker()
                        graph.enqueueFolderCommand {
                            runCatching { graph.submitClearMusicFolder(expectedGeneration = expectedGeneration) }
                        }
                    }
                },
                rescan = {
                    if (!smoke) {
                        val expectedGeneration = folderUiSnapshot.generation
                        graph.enqueueFolderCommand {
                            runCatching { graph.submitRescanMusicFolder(expectedGeneration = expectedGeneration) }
                        }
                    }
                },
                setNetworkFallback = { enabled ->
                    if (!smoke) {
                        val expectedGeneration = folderUiSnapshot.generation
                        graph.enqueueFolderCommand {
                            runCatching {
                                graph.submitSetFolderNetworkFallback(enabled, expectedGeneration = expectedGeneration)
                            }
                        }
                    }
                },
                name = folderUiSnapshot.folder.name,
                status = folderUiSnapshot.folder.status,
                networkFallback = folderUiSnapshot.folder.networkFallback,
                networkFallbackRequested = folderUiSnapshot.folder.networkFallbackRequested,
                issue = folderUiSnapshot.folder.issue,
                sessionOnly = folderUiSnapshot.sessionOnly,
                notice = folderUiSnapshot.notice,
                generation = folderUiSnapshot.generation,
            ),
            focus = DesktopFocusUi(
                preset = focusConfig.preset.value,
                device = focusConfig.device.value,
                lowLoad = focusConfig.lowLoad,
                hostEnabled = focusHostUi.enabled,
                hostSupported = focusHostUi.supported,
                hostBusy = focusHostCaps.busy,
                hostOtherName = focusHostUi.otherHostName,
                diagnostics = focusLocalDiagnostics.lines() + focusHostDiagnostics.lines(),
                onPreset = { value ->
                    val next = focusConfig.copy(preset = DesktopFocusPreset.from(value))
                    focusConfig = next
                    graph.updateFocusConfig(next)
                },
                onDevice = { value ->
                    val next = focusConfig.copy(device = DesktopFocusDevice.from(value))
                    focusConfig = next
                    graph.updateFocusConfig(next)
                },
                onLowLoad = { on ->
                    val next = focusConfig.copy(lowLoad = on)
                    focusConfig = next
                    graph.updateFocusConfig(next)
                },
                onHostToggle = if (!smoke) ({ on -> graph.setFocusHostEnabled(on) }) else null,
            ),
        )
        val googleSignInCallback: (suspend (String?) -> Result<String>)? = if (
            accounts != null && graph.connect != null && accounts.googleConfigured
        ) {
            { nonce -> accounts.signInWithGoogle(nonce) }
        } else null

        var bannerDismissed by remember { mutableStateOf(false) }
        val engineReason = graph.audioEngineUnavailableReason
        Column(Modifier.fillMaxSize()) {
            if (engineReason != null && !bannerDismissed) {
                XTheme(if (effectiveDark) "dark" else "light") {
                    AudioEngineUnavailableBanner(
                        reason = engineReason,
                        onDismiss = { bannerDismissed = true },
                    )
                }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                App(
                    yt = graph.yt,
                    player = graph.player,
                    prefs = graph.prefs,
                    version = DesktopGraph.APP_VERSION,
                    updates = graph.updater,
                    connect = graph.connect,
                    onGoogleSignIn = googleSignInCallback,
                    ytSyncOffer = ytSyncOffer,
                    onShowYtSyncQr = accounts?.let { a -> { a.showQr() } },
                    onRefreshYtSyncQr = accounts?.let { a -> { a.refreshQr() } },
                    onCloseYtSyncQr = accounts?.let { a -> { a.cancelQr() } },
                    onCloseManualLinkQr = accounts?.let { a -> { a.cancelManualQr() } },
                    onCancelAutomaticLinkQr = accounts?.let { a -> { rid: String? -> a.cancelAutomaticQr(rid) } },
                    onLinkModalBusyChanged = accounts?.let { a -> { busy: Boolean -> a.setLinkModalBusy(busy) } },
                    windowVisibleForQr = { runCatching { composeWindowRef.isVisible && !composeWindowRef.isMinimized }.getOrDefault(false) },
                    onShowAutomaticLinkQr = accounts?.let {
                        {
                            _: String, _: String, _: Long ->
                            // DesktopAccountRuntime already restored the window and started the targeted offer;
                            // keep this recomposition-side callback as an idempotent restore fallback only.
                            runCatching { restoreMainWindow(graph, composeWindowRef) }
                        }
                    },
                    onCopyText = ::copyToDesktopClipboard,
                    // Honest capability snapshot: the UI hides/blocks features that are not usable in this slice.
                    capabilities = graph.capabilities,
                    windowKeyDispatcher = keyDispatcher,
                    // Smoke runs open Search (empty query) so no catalog request fires on boot.
                    initialPage = if (smoke) Page.SEARCH else Page.HOME,
                    desktopSettingsCard = { developerMode -> DesktopSettingsCard(graph, developerMode) },
                    focusHost = focusHostUi,
                    onFocusHostToggle = if (!smoke) ({ on -> graph.setFocusHostEnabled(on) }) else null,
                    focusModelOffer = focusModelOffer,
                    onFocusModelAnswer = { accept ->
                        graph.focusLocal?.answerModelOffer(accept)
                        Unit
                    },
                    onCopyFocusDiagnostics = {
                        copyToDesktopClipboard(
                            buildString {
                                append("xMusic ").append(DesktopGraph.APP_VERSION).append(" | focus\n")
                                val lines = graph.focusDiagnosticsLines()
                                append(lines.joinToString("\n").ifBlank {
                                    if (Lang.isRu) "Пока нет данных" else "No focus data yet"
                                })
                            },
                        )
                    },
                    homeRec = homeRecForUi,
                    onRecImpression = { pid ->
                        if (moodSettled) {
                            val target = currentHome
                            val targetGen = generation
                            val live = graph.personalization.home.value
                            if (target === live &&
                                graph.personalization.status.value.generation == targetGen &&
                                live.ui.value.predictionId == pid
                            ) {
                                graph.personalization.launch {
                                    val now = graph.personalization.home.value
                                    if (now === target &&
                                        graph.personalization.status.value.generation == targetGen &&
                                        now.ui.value.predictionId == pid
                                    ) {
                                        now.markImpression(pid)
                                    }
                                }
                            }
                        }
                    },
                    onMoodChipsVisible = { sid, items ->
                        if (moodSettled) {
                            val target = currentHome
                            val targetGen = generation
                            val live = graph.personalization.home.value
                            if (target === live &&
                                graph.personalization.status.value.generation == targetGen &&
                                live.ui.value.sessionId == sid
                            ) {
                                graph.personalization.launch {
                                    val now = graph.personalization.home.value
                                    if (now === target &&
                                        graph.personalization.status.value.generation == targetGen &&
                                        now.ui.value.sessionId == sid
                                    ) {
                                        graph.personalization.recordMoodImpressions(sid, items)
                                    }
                                }
                            }
                        }
                    },
                    onCuratedTracks = { moodId, playlistId, trackIds ->
                        graph.personalization.recordCuratedTracks(moodId, playlistId, trackIds)
                    },
                    onCandidatesDiscovered = { items ->
                        graph.personalization.launch {
                            graph.personalization.recordCandidates(items)
                            runCatching { graph.personalization.home.value.refreshIfEmpty() }
                        }
                    },
                    personalizationCard = {
                        PersonalizationSettingsCard(
                            historyEnabled = historyStatus.enabled,
                            onHistoryToggle = { on ->
                                val deferred = graph.personalization.requestHistory(on)
                                scope.launch {
                                    val result = deferred.await()
                                    if (result.isFailure) {
                                        graph.player.showToast(
                                            tr("Хранилище истории недоступно", "History storage unavailable"),
                                        )
                                    }
                                }
                            },
                            onEraseHistory = {
                                val deferred = graph.personalization.requestErase()
                                val ru = Lang.isRu
                                scope.launch {
                                    val result = deferred.await()
                                    result.onSuccess { gen ->
                                        locallyErasedGen = gen
                                        val statusNow = graph.personalization.status.value
                                        val cardNow = desktopPersonalizationCard(
                                            status = statusNow,
                                            confirmedErase = graph.personalization.confirmedErase.value,
                                            observedPendingGeneration = observedPendingGen,
                                            locallyErasedGeneration = gen,
                                            ru = ru,
                                        )
                                        val text = if (!cardNow.storageAvailable) {
                                            if (ru) "Хранилище истории недоступно" else "History storage unavailable"
                                        } else {
                                            cardNow.eraseLines.joinToString(" · ").ifBlank {
                                                if (ru) "История удалена на этом устройстве"
                                                else "History erased on this device"
                                            }
                                        }
                                        graph.player.showToast(text)
                                    }.onFailure {
                                        graph.player.showToast(
                                            if (ru) "Хранилище истории недоступно" else "History storage unavailable",
                                        )
                                    }
                                }
                            },
                            onExportBackup = if (cardUi.storageAvailable) {
                                { passwordDialogMode = "export" }
                            } else null,
                            onImportBackup = if (cardUi.storageAvailable) {
                                { passwordDialogMode = "import" }
                            } else null,
                            onExportActionLog = if (cardUi.storageAvailable) {
                                {
                                    val ru = Lang.isRu
                                    scope.launch {
                                        withContext(Dispatchers.IO) {
                                            val chosen = chooseSaveFile(
                                                tr("Сохранить журнал действий", "Save action log"),
                                                "xmusic-action-log.jsonl",
                                            ) ?: return@withContext
                                            val result = runCatching {
                                                DesktopExportFiles.write(
                                                    profile = graph.profileDir,
                                                    destination = chosen,
                                                    confirm = { path -> confirmReplaceExistingFile(path) },
                                                    emit = { out -> graph.personalization.exportActionLog(out) },
                                                )
                                            }
                                            result
                                                .onSuccess { n ->
                                                    if (n != null) {
                                                        graph.player.showToast(
                                                            tr("Логи экспортированы ($n)", "Action logs exported ($n)"),
                                                        )
                                                    }
                                                }
                                                .onFailure {
                                                    graph.player.showToast(
                                                        if (ru) "Ошибка экспорта логов" else "Action log export failed",
                                                    )
                                                }
                                        }
                                    }
                                }
                            } else null,
                            statusText = cardUi.statusText,
                            storageAvailable = cardUi.storageAvailable,
                            eraseDetail = cardUi.eraseDetail,
                        )
                    },
                    modelsDevCard = {
                        ModelsDevCard(
                            metrics = shadowMetrics,
                            dataGeneration = generation,
                            lastSnapshot = lastSnapshot,
                        )
                    },
                    desktop = desktopBindings,
                )
            }
        }
    }
}

/** Live inputs that define one desktop mood calculation boundary (never includes player progress). */
internal data class DesktopMoodWiringKey(
    val home: HomeSessionCoordinator,
    val generation: Long,
    val ready: Boolean,
    val sessionId: String?,
    val predictionId: String?,
    val historyEnabled: Boolean,
    val storageHealthy: Boolean,
    val deviceKey: String,
    val focusMode: Boolean,
)

/** Copies plain text to the desktop system clipboard; safely returns false in headless environments. */
internal fun copyToDesktopClipboard(text: String): Boolean {
    if (text.isBlank()) return false
    return runCatching {
        val selection = StringSelection(text)
        Toolkit.getDefaultToolkit().systemClipboard.setContents(selection, null)
        true
    }.getOrDefault(false)
}

/** Loads the bundled graphite xMusic window icon from classpath resources, or null if unavailable. */
internal fun loadWindowIcon(): Painter? = runCatching {
    val stream = Thread.currentThread().contextClassLoader?.getResourceAsStream("xmusic-logo.png")
        ?: DesktopSmokeArgs::class.java.classLoader?.getResourceAsStream("xmusic-logo.png")
        ?: return null
    stream.use { input ->
        val buffered = ImageIO.read(input) ?: return null
        BitmapPainter(buffered.toComposeImageBitmap())
    }
}.getOrNull()

/** Sets the Windows root trust store before any HTTP/TLS usage, unless the launcher already specified one. */
internal fun configureWindowsTrustStore() {
    if (DesktopOs.current() != DesktopOs.WINDOWS) return
    val key = "javax.net.ssl.trustStoreType"
    val current = System.getProperty(key)?.trim().orEmpty()
    if (current.isNotEmpty() && !current.equals("Windows-ROOT", ignoreCase = true)) return
    val available = try {
        java.security.KeyStore.getInstance("Windows-ROOT").load(null, null)
        true
    } catch (_: Throwable) {
        false
    }
    if (available) {
        if (current.isEmpty()) System.setProperty(key, "Windows-ROOT")
    } else if (current.equals("Windows-ROOT", ignoreCase = true)) {
        // Trimmed packaged runtimes can lack jdk.crypto.mscapi: fall back to the default trust store instead of
        // failing every HTTPS client (and startup) with "Windows-ROOT not found".
        System.clearProperty(key)
    }
}

/**
 * Non-overlapping diagnostic top bar styled with xMusic's error glass tokens (Onest font, errContainer/err,
 * dismissible) shown above the app scaffold when xcore is unavailable; catalog browsing still works.
 */
@Composable
private fun AudioEngineUnavailableBanner(reason: String, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val x = LocalX.current
    val text = DesktopGraph.audioEngineUnavailableMessage(reason)
    Box(modifier.fillMaxWidth().background(x.bg).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 4.dp)) {
        Row(
            Modifier.fillMaxWidth()
                .glass(RoundedCornerShape(14.dp), x.errContainer)
                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = text,
                style = t(13, FontWeight.Medium, x.err),
                modifier = Modifier.weight(1f),
            )
            IconBtn(
                icon = XIcons.Close,
                desc = tr("Скрыть", "Dismiss"),
                size = 32.dp,
                iconSize = 17.dp,
                onClick = onDismiss,
            )
        }
    }
}

private fun saveWindowSizeFromDp(prefs: Prefs, size: DpSize) {
    val width = size.width.value
    val height = size.height.value
    if (!width.isFinite() || !height.isFinite()) return
    DesktopWindowSize.save(prefs, width.roundToInt(), height.roundToInt())
}

/**
 * Builds the single-line smoke metrics JSON. Contains only process/metrics/profile-path data — never secrets,
 * tokens, cookies or URLs.
 */
internal fun buildSmokeJson(
    pid: Long,
    firstFrameMs: Long,
    smokeMs: Long,
    startedAtNanos: Long,
    graph: DesktopGraph,
    nowNanos: Long = System.nanoTime(),
): String {
    val runtime = Runtime.getRuntime()
    val heapUsedMiB = round1((runtime.totalMemory() - runtime.freeMemory()) / 1_048_576.0)
    val heapMaxMiB = round1(runtime.maxMemory() / 1_048_576.0)
    val uptimeMs = (nowNanos - startedAtNanos) / 1_000_000L
    val audioEngine = if (graph.audioEngineState is FeatureState.Ready) "Ready" else "Unavailable"
    return buildJsonObject {
        put("event", "xmusic.desktop.smoke")
        put("pid", pid)
        put("firstFrameMs", firstFrameMs)
        put("smokeMs", smokeMs)
        put("uptimeMs", uptimeMs)
        put("heapUsedMiB", heapUsedMiB)
        put("heapMaxMiB", heapMaxMiB)
        put("xcoreVersion", graph.xcoreVersion)
        put("audioEngine", audioEngine)
        put("profileDir", graph.profileDir.toString())
    }.toString()
}

private fun round1(value: Double): Double = round(value * 10.0) / 10.0

/** Localized tray tooltip: xMusic + bounded title + remote/playing/paused state in the current language. */
internal fun trayTooltip(ui: PlayerUi, lang: String): String {
    val ru = lang == "ru"
    val title = ui.current?.title?.trim().orEmpty()
    val state = when {
        ui.remoteDevice != null -> " • ${ui.remoteDevice}"
        ui.playing -> " • " + if (ru) "воспроизводится" else "playing"
        ui.current != null -> " • " + if (ru) "на паузе" else "paused"
        else -> ""
    }
    return ("xMusic" + (if (title.isNotEmpty()) " — ${title.take(80)}" else "") + state).take(120)
}

/** Presentation model of the desktop Settings personalization card. */
internal data class DesktopPersonalizationCardUi(
    val statusText: String?,
    val storageAvailable: Boolean,
    val eraseDetail: String?,
    val eraseLines: List<String> = emptyList(),
)

/**
 * Derives the personalization card texts from the committed W3 status and tracked deletion confirmation.
 * Storage failure shows only the reason. Server confirmation is shown only when `confirmedErase` matches the
 * current generation and a pending state was observed for that same generation (or it followed our own local
 * erase), never from a missing ticket or pending disappearing on a scope switch.
 */
internal fun desktopPersonalizationCard(
    status: DesktopHistoryStatus,
    confirmedErase: Long?,
    observedPendingGeneration: Long?,
    locallyErasedGeneration: Long?,
    ru: Boolean,
): DesktopPersonalizationCardUi {
    fun msg(ruText: String, enText: String) = if (ru) ruText else enText
    if (!status.persistent || status.failed) {
        return DesktopPersonalizationCardUi(
            statusText = msg("Хранилище истории недоступно", "History storage unavailable"),
            storageAvailable = false,
            eraseDetail = null,
            eraseLines = emptyList(),
        )
    }
    val lines = ArrayList<String>()
    val confirmedNow = confirmedErase != null &&
        confirmedErase == status.generation &&
        !status.pending &&
        (observedPendingGeneration == status.generation || locallyErasedGeneration == status.generation)
    if (status.cleanupPending) {
        lines += msg("Локальная очистка не завершена", "Local cleanup incomplete")
    }
    if (status.pending) {
        lines += msg("На устройстве удалено. Ожидается подтверждение сервера", "Erased locally. Waiting for server confirmation")
    }
    if (status.pendingElsewhere) {
        lines += msg("Остался запрос на удаление для прежнего подключения", "A deletion request remains for a previous connection")
    }
    if (confirmedNow) {
        lines += msg("Сервер подтвердил удаление", "Server confirmed deletion")
    } else if (!status.pending && !status.cleanupPending && locallyErasedGeneration == status.generation) {
        lines += msg("История удалена на этом устройстве", "History erased on this device")
    }
    return DesktopPersonalizationCardUi(
        statusText = null,
        storageAvailable = true,
        eraseDetail = lines.joinToString("\n").ifEmpty { null },
        eraseLines = lines,
    )
}

private fun backupExportErrorMessage(err: Throwable, ru: Boolean): String = if (err is BackupTooLargeException) {
    if (ru) "Копия слишком большая" else "Backup too large"
} else {
    if (ru) "Ошибка экспорта копии" else "Backup export failed"
}

private fun backupImportErrorMessage(err: Throwable, ru: Boolean): String = if (err is BackupTooLargeException) {
    if (ru) "Копия слишком большая" else "Backup too large"
} else {
    if (ru) "Ошибка восстановления копии" else "Backup restore failed"
}

/** Asks on the EDT whether an existing export destination may be replaced; only an explicit Yes confirms. */
internal fun confirmReplaceExistingFile(path: Path): Boolean {
    if (GraphicsEnvironment.isHeadless()) return false
    var confirmed = false
    val task = Runnable {
        runCatching {
            val answer = JOptionPane.showConfirmDialog(
                null,
                tr("Заменить существующий файл?", "Replace the existing file?"),
                "xMusic",
                JOptionPane.YES_NO_OPTION,
                JOptionPane.WARNING_MESSAGE,
            )
            confirmed = answer == JOptionPane.YES_OPTION
        }
    }
    if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
    return confirmed
}

/** Shows a native save dialog on the EDT; returns null in headless environments or on cancel. */
internal fun chooseSaveFile(title: String, defaultName: String): Path? {
    if (GraphicsEnvironment.isHeadless()) return null
    var result: Path? = null
    val task = Runnable {
        runCatching {
            val chooser = JFileChooser()
            chooser.dialogTitle = title
            chooser.selectedFile = java.io.File(defaultName)
            if (chooser.showSaveDialog(null) == JFileChooser.APPROVE_OPTION) {
                result = chooser.selectedFile?.toPath()
            }
        }
    }
    if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
    return result
}

/** Shows a native open dialog on the EDT; returns null in headless environments or on cancel. */
internal fun chooseOpenFile(title: String): Path? {
    if (GraphicsEnvironment.isHeadless()) return null
    var result: Path? = null
    val task = Runnable {
        runCatching {
            val chooser = JFileChooser()
            chooser.dialogTitle = title
            if (chooser.showOpenDialog(null) == JFileChooser.APPROVE_OPTION) {
                result = chooser.selectedFile?.toPath()
            }
        }
    }
    if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
    return result
}
