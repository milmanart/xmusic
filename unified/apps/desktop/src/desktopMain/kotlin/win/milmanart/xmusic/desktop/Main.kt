package win.milmanart.xmusic.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.ui.App
import java.awt.Dimension
import java.util.concurrent.atomic.AtomicBoolean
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
 * Entry point `win.milmanart.xmusic.desktop.MainKt` of the first runnable unified desktop slice.
 *
 * Guest-only: the app browses YouTube Music without an account (`connect = null`, `updates = null`, no
 * sign-in callbacks), uses its own `xMusic-Unified` profile and never contacts the production Connect
 * broker or update feeds.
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
    val shutdownHook = Thread({ createdGraph?.shutdownBlocking() }, "xmusic-desktop-shutdown")
    runCatching { Runtime.getRuntime().addShutdownHook(shutdownHook) }

    try {
        // exitProcessOnExit = false: we shut the graph down ourselves and exit with a deterministic code.
        application(exitProcessOnExit = false) {
            val graph = remember { DesktopGraph.create().also { createdGraph = it } }
            val initialSize = remember(graph) {
                val restored = DesktopWindowSize.restore(graph.prefs)
                DpSize(restored.width.dp, restored.height.dp)
            }
            val windowState = rememberWindowState(size = initialSize)
            val scope = rememberCoroutineScope()
            val closing = remember { AtomicBoolean(false) }

            fun requestClose() {
                if (!closing.compareAndSet(false, true)) return
                // Persist the window size before tearing the graph down; shutdown runs off the EDT.
                saveWindowSizeFromDp(graph.prefs, windowState.size)
                scope.launch {
                    withContext(Dispatchers.IO) { graph.shutdownBlocking() }
                    exitApplication()
                }
            }

            Window(
                onCloseRequest = { requestClose() },
                state = windowState,
                title = "xMusic",
            ) {
                val composeWindow = window
                LaunchedEffect(composeWindow) {
                    composeWindow.minimumSize = Dimension(DesktopWindowSize.MIN_WIDTH, DesktopWindowSize.MIN_HEIGHT)
                }
                // Persist user resizes (debounced); the initial size is not re-written on every launch.
                LaunchedEffect(windowState) {
                    snapshotFlow { windowState.size }
                        .drop(1)
                        .collectLatest { size ->
                            delay(600)
                            saveWindowSizeFromDp(graph.prefs, size)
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
                Box(Modifier.fillMaxSize()) {
                    App(
                        yt = graph.yt,
                        player = graph.player,
                        prefs = graph.prefs,
                        version = DesktopGraph.APP_VERSION,
                        updates = null,
                        connect = null,
                        // Honest capability snapshot: the UI hides/blocks features that are not usable in this slice.
                        capabilities = graph.capabilities,
                    )
                    val engineReason = graph.audioEngineUnavailableReason
                    if (engineReason != null) {
                        AudioEngineUnavailableBanner(
                            reason = engineReason,
                            modifier = Modifier.align(Alignment.TopCenter),
                        )
                    }
                }
            }
        }
    } finally {
        // Idempotent: normally shutdown already completed in requestClose/smoke; this covers crashes and
        // early exits. Bounded so a stuck component cannot keep the process alive.
        createdGraph?.shutdownBlocking()
        runCatching { Runtime.getRuntime().removeShutdownHook(shutdownHook) }
        System.out.flush()
        System.err.flush()
    }
    // All cleanup is done and stdout is flushed; exit explicitly with code 0 so AWT/Swing helper threads
    // can never keep the smoke process alive.
    exitProcess(0)
}

/** Sets the Windows root trust store before any HTTP/TLS usage, unless the launcher already specified one. */
internal fun configureWindowsTrustStore() {
    if (DesktopOs.current() != DesktopOs.WINDOWS) return
    val key = "javax.net.ssl.trustStoreType"
    if (System.getProperty(key).isNullOrBlank()) {
        System.setProperty(key, "Windows-ROOT")
    }
}

/** Non-blocking diagnostic banner shown above the app when xcore is unavailable; catalog browsing still works. */
@Composable
private fun AudioEngineUnavailableBanner(reason: String, modifier: Modifier = Modifier) {
    val text = DesktopGraph.audioEngineUnavailableMessage(reason)
    MaterialTheme {
        Surface(
            modifier = modifier.padding(top = 10.dp, start = 16.dp, end = 16.dp),
            shape = RoundedCornerShape(12.dp),
            color = Color(0xFF8C1D18),
            contentColor = Color.White,
            tonalElevation = 0.dp,
            shadowElevation = 4.dp,
        ) {
            Text(
                text = text,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall,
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
