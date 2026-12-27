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
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.App
import win.milmanart.xmusic.ui.BackupPasswordDialog
import win.milmanart.xmusic.ui.DarkX
import win.milmanart.xmusic.ui.ModelsDevCard
import win.milmanart.xmusic.ui.Page
import win.milmanart.xmusic.ui.IconBtn
import win.milmanart.xmusic.ui.LightX
import win.milmanart.xmusic.ui.LocalX
import win.milmanart.xmusic.ui.PersonalizationSettingsCard
import win.milmanart.xmusic.ui.WindowKeyDispatcher
import win.milmanart.xmusic.ui.XIcons
import win.milmanart.xmusic.ui.XTheme
import win.milmanart.xmusic.ui.glass
import win.milmanart.xmusic.ui.t
import java.awt.Color as AwtColor
import java.awt.Dimension
import java.awt.Toolkit
import java.awt.Window as AwtWindow
import java.awt.datatransfer.StringSelection
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.JFileChooser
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

/**
 * Entry point `win.milmanart.xmusic.desktop.MainKt` of the unified desktop client.
 *
 * Default launch: guest catalog (no account, `updates = null`, no sign-in callbacks), durable offline downloads,
 * auto-save/resume of the queue, single-instance guard, Windows tray/Prev/tooltip + opt-in global hotkeys +
 * sleep inhibition + SMTC media session + suspend/resume handling, and durable local personalization (SQLite
 * history, Home recommendations, shadow models, encrypted backup export/import, action log export). Connect is
 * opt-in (profile settings or `XMUSIC_CONNECT_URL`, absent by default); personalization sync/analytics upload start
 * only when that session is ready, and no production broker or update endpoint is compiled in. Smoke mode disables
 * Connect, resume and OS integration, starts on an empty Search page and exits with one metrics line.
 */
fun main(args: Array<String>) {
    // Captured as early as possible for first-frame / uptime metrics.
    val startedAtNanos = System.nanoTime()
    // FIRST: on Windows trust the OS root store before any TLS/HTTP client is created (Norton/enterprise
    // interception on this PC would otherwise make OkHttp fail with SSLHandshakeException).
    configureWindowsTrustStore()

    val smokeMs = DesktopSmokeArgs.parse(args)
    val smokePrinted = AtomicBoolean(false)
    var createdGraph: DesktopGraph? = null
    // Production launches are single-instance per isolated profile; a second launch wakes the running window and
    // exits without creating a second graph (smoke runs intentionally bypass this test-harness guard).
    val instanceLock: SingleInstanceLock? = if (smokeMs == null) {
        runCatching { SingleInstanceLock(DesktopProfile.resolveProfileDir()) }.getOrNull()
    } else null
    if (instanceLock != null && !instanceLock.tryAcquire()) {
        return
    }
    val shutdownHook = Thread({ createdGraph?.shutdownBlocking() }, "xmusic-desktop-shutdown")
    runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }

    try {
        // exitProcessOnExit = false: we shut the graph down ourselves and exit with a deterministic code.
        application(exitProcessOnExit = false) {
            // Smoke runs never contact a Connect broker or register with the OS, even when the profile/environment
            // configures them; production uses the real Windows tray/hotkeys/sleep-inhibitor adapters.
            val graph = remember {
                DesktopGraph.create(
                    connectConfig = if (smokeMs != null) DesktopConnectConfig.Disabled else null,
                    integrationFactory = { if (smokeMs != null) DesktopIntegration.noop() else DesktopIntegration.forCurrentOs() },
                    restoreResume = smokeMs == null,
                ).also { createdGraph = it }
            }
            val initialSize = remember(graph) {
                val restored = DesktopWindowSize.restore(graph.prefs)
                DpSize(restored.width.dp, restored.height.dp)
            }
            val windowState = rememberWindowState(size = initialSize)
            val windowIcon = remember { loadWindowIcon() }
            val keyDispatcher = remember { WindowKeyDispatcher() }
            val scope = rememberCoroutineScope()
            val closing = remember { AtomicBoolean(false) }
            val awtWindowRef = remember { AtomicReference<AwtWindow?>(null) }

            fun shutdownAndExit() {
                if (!closing.compareAndSet(false, true)) return
                // Window-size persistence and bounded shutdown both run off the EDT.
                scope.launch {
                    withContext(Dispatchers.IO) {
                        saveWindowSizeFromDp(graph.prefs, windowState.size)
                        graph.shutdownBlocking()
                    }
                    exitApplication()
                }
            }

            fun requestClose() {
                // Close-to-tray needs both the explicit user preference and a really installed tray icon;
                // otherwise closing the window exits (and always performs the bounded shutdown).
                val win = awtWindowRef.get()
                val hideToTray = smokeMs == null &&
                    graph.prefs.get("ui.closeToTray") == "1" &&
                    graph.integration.tray.isInstalled &&
                    win != null
                if (hideToTray) {
                    SwingUtilities.invokeLater { runCatching { win.isVisible = false } }
                    return
                }
                shutdownAndExit()
            }

            Window(
                onCloseRequest = { requestClose() },
                state = windowState,
                title = "xMusic",
                icon = windowIcon,
                onPreviewKeyEvent = keyDispatcher::dispatch,
            ) {
                val composeWindow = window
                DisposableEffect(composeWindow) {
                    awtWindowRef.set(composeWindow)
                    instanceLock?.setActivateHandler {
                        SwingUtilities.invokeLater {
                            runCatching {
                                composeWindow.isVisible = true
                                composeWindow.isMinimized = false
                                composeWindow.toFront()
                                composeWindow.requestFocus()
                            }
                        }
                    }
                    val focusListener = object : WindowAdapter() {
                        override fun windowGainedFocus(e: WindowEvent?) { graph.onForeground() }
                    }
                    composeWindow.addWindowFocusListener(focusListener)
                    onDispose {
                        instanceLock?.setActivateHandler(null)
                        composeWindow.removeWindowFocusListener(focusListener)
                        if (awtWindowRef.get() === composeWindow) awtWindowRef.set(null)
                    }
                }
                // OS integration activation is skipped in smoke runs (nothing registered with the OS).
                LaunchedEffect(composeWindow) {
                    if (smokeMs != null) return@LaunchedEffect
                    val integration = graph.integration
                    if (integration.tray.isSupported) {
                        integration.tray.install(
                            onShow = {
                                SwingUtilities.invokeLater {
                                    runCatching {
                                        composeWindow.isVisible = true
                                        composeWindow.isMinimized = false
                                        composeWindow.toFront()
                                        composeWindow.requestFocus()
                                    }
                                }
                            },
                            onQuit = { SwingUtilities.invokeLater { shutdownAndExit() } },
                            onTogglePlay = { graph.player.toggle() },
                            onNext = { graph.player.next() },
                            onPrev = { graph.player.prev() },
                        )
                    }
                    if (integration.tray.isInstalled) {
                        launch {
                            graph.player.ui.map { ui ->
                                val title = ui.current?.title?.trim().orEmpty()
                                val state = when {
                                    ui.remoteDevice != null -> " • ${ui.remoteDevice}"
                                    ui.playing -> " • playing"
                                    ui.current != null -> " • paused"
                                    else -> ""
                                }
                                ("xMusic" + (if (title.isNotEmpty()) " — ${title.take(80)}" else "") + state).take(120)
                            }.distinctUntilChanged().collect { tip -> integration.tray.setTooltip(tip) }
                        }
                    }
                    // Global hotkeys are opt-in (prefs.json: hotkeys.enabled=1) to avoid surprising system-wide grabs.
                    // Registration waits on the message-loop thread, so keep it off the Compose/EDT thread.
                    if (graph.prefs.get("hotkeys.enabled") == "1") {
                        withContext(Dispatchers.IO) {
                            integration.hotkeys.register(
                                DESKTOP_HOTKEYS.mapValues { (_, action) -> action(graph.player) },
                            )
                        }
                    }
                    graph.refreshIntegrationCapabilities()
                }
                val savedTheme = remember(graph) { graph.prefs.get("ui.theme") ?: "system" }
                LaunchedEffect(composeWindow, savedTheme) {
                    composeWindow.minimumSize = Dimension(DesktopWindowSize.MIN_WIDTH, DesktopWindowSize.MIN_HEIGHT)
                    // Match AWT window background to the theme to eliminate white flash on launch/resize.
                    val bgColor = if (savedTheme == "light") LightX.bg else DarkX.bg
                    composeWindow.background = AwtColor(bgColor.toArgb(), true)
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
                // First rendered frame: measures startup and drives the smoke-exit metrics line.
                LaunchedEffect(Unit) {
                    withFrameNanos { }
                    val firstFrameMs = (System.nanoTime() - startedAtNanos) / 1_000_000L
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
                        withContext(Dispatchers.IO) { graph.shutdownBlocking() }
                        exitApplication()
                    }
                }
                // Durable personalization state (Settings → Personalization card, shadow model summary, Home recs).
                var passwordDialogMode by remember { mutableStateOf<String?>(null) }
                var historyEnabled by remember { mutableStateOf(graph.personalization.historyEnabled()) }
                var dataGen by remember { mutableStateOf(graph.personalization.dataGeneration()) }
                val homeRec by graph.personalization.homeSession.ui.collectAsState()
                val shadowMetrics by graph.personalization.homeSession.metrics.collectAsState()
                val lastSnapshot by graph.personalization.homeSession.lastSnapshot.collectAsState()
                passwordDialogMode?.let { mode ->
                    BackupPasswordDialog(
                        isExport = mode == "export",
                        onDismiss = { passwordDialogMode = null },
                        onConfirm = { pwText ->
                            passwordDialogMode = null
                            val pw = pwText.toCharArray()
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    try {
                                        if (mode == "export") {
                                            val chosen = chooseSaveFile(
                                                tr("Сохранить копию истории", "Save history backup"),
                                                "xmusic-analytics.xmbk",
                                            )
                                            if (chosen != null) {
                                                val bytes = graph.personalization.exportBackup(pw).getOrNull()
                                                if (bytes == null) {
                                                    graph.player.showToast(tr("Ошибка экспорта копии", "Backup export failed"))
                                                } else {
                                                    runCatching { Files.write(chosen, bytes) }
                                                        .onSuccess {
                                                            graph.player.showToast(
                                                                tr("Копия истории сохранена", "History backup saved"),
                                                            )
                                                        }
                                                        .onFailure {
                                                            graph.player.showToast(
                                                                tr("Ошибка экспорта копии", "Backup export failed"),
                                                            )
                                                        }
                                                }
                                            }
                                        } else {
                                            val chosen = chooseOpenFile(tr("Выбрать копию истории", "Choose history backup"))
                                            if (chosen != null) {
                                                val bytes = runCatching { Files.readAllBytes(chosen) }.getOrNull()
                                                val res = bytes?.let { graph.personalization.importBackup(it, pw) }
                                                val imported = res?.getOrNull()
                                                if (imported == null) {
                                                    graph.player.showToast(
                                                        tr("Ошибка восстановления копии", "Backup restore failed"),
                                                    )
                                                } else {
                                                    dataGen = graph.personalization.dataGeneration()
                                                    graph.player.showToast(
                                                        tr(
                                                            "Импортировано: ${imported.added} (дублей: ${imported.skippedDuplicates})",
                                                            "Imported: ${imported.added} (skipped: ${imported.skippedDuplicates})",
                                                        ),
                                                    )
                                                }
                                            }
                                        }
                                    } finally {
                                        pw.fill('\u0000')
                                    }
                                }
                            }
                        },
                    )
                }
                var bannerDismissed by remember { mutableStateOf(false) }
                val engineReason = graph.audioEngineUnavailableReason
                Column(Modifier.fillMaxSize()) {
                    if (engineReason != null && !bannerDismissed) {
                        XTheme(savedTheme) {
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
                            updates = null,
                            connect = graph.connect,
                            onCopyText = ::copyToDesktopClipboard,
                            // Honest capability snapshot: the UI hides/blocks features that are not usable in this slice.
                            capabilities = graph.capabilities,
                            windowKeyDispatcher = keyDispatcher,
                            // Smoke runs open Search (empty query) so no catalog request fires on boot.
                            initialPage = if (smokeMs != null) Page.SEARCH else Page.HOME,
                            desktopSettingsCard = { DesktopSettingsCard(graph) },
                            homeRec = homeRec,
                            onRecImpression = { pid ->
                                graph.personalization.launch { graph.personalization.homeSession.markImpression(pid) }
                            },
                            onMoodChipsVisible = { sid, items ->
                                graph.personalization.recordMoodImpressions(sid, items)
                            },
                            onCuratedTracks = { moodId, playlistId, trackIds ->
                                graph.personalization.recordCuratedTracks(moodId, playlistId, trackIds)
                            },
                            onCandidatesDiscovered = { items ->
                                graph.personalization.launch {
                                    graph.personalization.recordCandidates(items)
                                    runCatching { graph.personalization.homeSession.refreshIfEmpty() }
                                }
                            },
                            personalizationCard = {
                                PersonalizationSettingsCard(
                                    historyEnabled = historyEnabled,
                                    onHistoryToggle = { on ->
                                        historyEnabled = on
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                graph.personalization.setHistoryEnabled(on)
                                                graph.refreshPersonalizationCapability()
                                            }
                                        }
                                    },
                                    onEraseHistory = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                val gen = graph.personalization.eraseHistoryAndServer()
                                                withContext(Dispatchers.Main) {
                                                    dataGen = gen
                                                    graph.player.showToast(tr("История очищена", "History erased"))
                                                }
                                            }
                                        }
                                    },
                                    onExportBackup = { passwordDialogMode = "export" },
                                    onImportBackup = { passwordDialogMode = "import" },
                                    onExportActionLog = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                val chosen = chooseSaveFile(
                                                    tr("Сохранить журнал действий", "Save action log"),
                                                    "xmusic-action-log.jsonl",
                                                )
                                                if (chosen != null) {
                                                    val result = runCatching {
                                                        Files.newOutputStream(chosen).use { out ->
                                                            graph.personalization.exportActionLog(out)
                                                        }
                                                    }
                                                    result
                                                        .onSuccess { n ->
                                                            graph.player.showToast(
                                                                tr("Логи экспортированы ($n)", "Action logs exported ($n)"),
                                                            )
                                                        }
                                                        .onFailure {
                                                            graph.player.showToast(
                                                                tr("Ошибка экспорта логов", "Action log export failed"),
                                                            )
                                                        }
                                                }
                                            }
                                        }
                                    },
                                )
                            },
                            modelsDevCard = {
                                ModelsDevCard(
                                    metrics = shadowMetrics,
                                    dataGeneration = dataGen,
                                    lastSnapshot = lastSnapshot,
                                )
                            },
                        )
                    }
                }
            }
        }
    } finally {
        // Idempotent: normally shutdown already completed in requestClose/smoke; this covers crashes and
        // early exits. Bounded so a stuck component cannot keep the process alive.
        createdGraph?.shutdownBlocking()
        runCatching { instanceLock?.close() }
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        System.out.flush()
        System.err.flush()
    }
    // All cleanup is done and stdout is flushed; exit explicitly with code 0 so AWT/Swing helper threads
    // can never keep the smoke process alive.
    exitProcess(0)
}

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
    if (System.getProperty(key).isNullOrBlank()) {
        System.setProperty(key, "Windows-ROOT")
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

/** Shows a native save dialog on the EDT; returns null in headless environments or on cancel. */
internal fun chooseSaveFile(title: String, defaultName: String): Path? {
    if (java.awt.GraphicsEnvironment.isHeadless()) return null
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
    if (java.awt.GraphicsEnvironment.isHeadless()) return null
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
