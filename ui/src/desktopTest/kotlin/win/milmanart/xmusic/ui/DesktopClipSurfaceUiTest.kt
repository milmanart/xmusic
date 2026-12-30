package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.player.Progress
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopClipSurfaceUiTest {

    private class FakeClipSession : ClipSession {
        val mutable = MutableStateFlow(ClipSessionState(opened = true, videoWidth = 2, videoHeight = 2, durationMs = 10_000))
        override val state: StateFlow<ClipSessionState> = mutable
        val calls = mutableListOf<String>()
        var openResult = true
        var closed = false
        var closeCount = 0

        override suspend fun open(): Boolean {
            calls += "open"
            if (!openResult) {
                mutable.update { it.copy(error = "video runtime unavailable") }
                return false
            }
            return true
        }

        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun seek(ms: Long) { calls += "seek:$ms" }
        override fun setRate(rate: Double) {
            val milli = (rate * 1000.0).roundToInt()
            if (calls.lastOrNull() != "rate:$milli") calls += "rate:$milli"
        }
        override fun close() {
            closed = true
            closeCount++
            calls += "close"
        }

        fun emitFrame(epoch: Int, ptsMs: Long, width: Int = 2, height: Int = 2) {
            val pixels = ByteArray(width * height * 4) { i -> if (i % 4 == 2) 200.toByte() else 50.toByte() }
            val frame = ClipFrame(epoch, ptsMs, width, height, width * 4, pixels)
            mutable.update { it.copy(frame = frame, ended = false) }
        }

        fun fail(message: String = "decode failed") {
            mutable.update { it.copy(error = message, ended = true) }
        }
    }

    private fun clip() = TrackClip("https://example.test/clip", "xMusic-Test/1.0")

    @Test
    fun posterFallbackUntilFrameThenErrorHidesVideoAndTeardownClosesSession() = runDesktopComposeUiTest(width = 400, height = 300) {
        val session = FakeClipSession()
        val now = AtomicLong(1000)
        val progress = MutableStateFlow(Progress(positionMs = 0, durationMs = 10_000, seekRevision = 0, atMs = 1000))
        val deps = ClipSurfaceDeps(clock = { now.get() }, createSession = { session })
        var unavailable = 0
        var show by mutableStateOf(true)
        setContent {
            ClipTestTheme {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().testTag("poster"))
                    if (show) {
                        DesktopClipSurface(
                            clip = clip(),
                            progress = progress,
                            playing = false,
                            modifier = Modifier.fillMaxSize(),
                            onUnavailable = { unavailable++ },
                            deps = deps,
                        )
                    }
                }
            }
        }
        waitForIdle()
        waitUntil(timeoutMillis = 3_000) { session.calls.contains("open") }
        // While loading / without a frame the poster underneath remains visible and no video node exists.
        onNodeWithTag("clip-video").assertDoesNotExist()
        onNodeWithTag("poster").assertExists()

        session.emitFrame(0, 0)
        waitUntil(timeoutMillis = 3_000) {
            onAllNodesWithTag("clip-video").fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        onNodeWithTag("clip-video").assertExists()

        session.fail()
        waitUntil(timeoutMillis = 3_000) { unavailable == 1 }
        waitForIdle()
        onNodeWithTag("clip-video").assertDoesNotExist()
        onNodeWithTag("poster").assertExists()
        assertEquals(1, unavailable, "onUnavailable must fire once per failed clip")

        runOnUiThread { show = false }
        waitForIdle()
        waitUntil(timeoutMillis = 1_000) { session.closed }
        assertTrue(session.closed)
        assertEquals(1, session.closeCount)
        assertTrue(session.calls.contains("open"))
    }

    @Test
    fun unavailableOpenReportsUnavailableHonestlyWithoutVideo() = runDesktopComposeUiTest(width = 400, height = 300) {
        val failing = FakeClipSession().apply { openResult = false }
        val progress = MutableStateFlow(Progress(positionMs = 0, durationMs = 10_000, atMs = 0))
        val deps = ClipSurfaceDeps(clock = { 0L }, createSession = { failing })
        var unavailable = 0
        setContent {
            ClipTestTheme {
                DesktopClipSurface(
                    clip = clip(),
                    progress = progress,
                    playing = false,
                    modifier = Modifier.fillMaxSize(),
                    onUnavailable = { unavailable++ },
                    deps = deps,
                )
            }
        }
        waitUntil(timeoutMillis = 3_000) { unavailable == 1 && failing.calls.contains("open") }
        waitForIdle()
        onNodeWithTag("clip-video").assertDoesNotExist()
        assertEquals(1, unavailable)
    }

    @Test
    fun throwingSessionFactoryReportsUnavailableWithoutCrashing() = runDesktopComposeUiTest(width = 400, height = 300) {
        val progress = MutableStateFlow(Progress(positionMs = 0, durationMs = 10_000, atMs = 0))
        val throwingDeps = ClipSurfaceDeps(
            clock = { 0L },
            createSession = { throw IllegalStateException("worker missing") },
        )
        var unavailable = 0
        setContent {
            ClipTestTheme {
                DesktopClipSurface(
                    clip = clip(),
                    progress = progress,
                    playing = false,
                    modifier = Modifier.fillMaxSize(),
                    onUnavailable = { unavailable++ },
                    deps = throwingDeps,
                )
            }
        }
        waitUntil(timeoutMillis = 3_000) { unavailable == 1 }
        waitForIdle()
        onNodeWithTag("clip-video").assertDoesNotExist()
        assertEquals(1, unavailable)
    }

    @Test
    fun syncsLatencyEqSeekAndPauseThroughSessionCommands() = runDesktopComposeUiTest(width = 400, height = 300) {
        val session = FakeClipSession()
        val now = AtomicLong(1000)
        val progress = MutableStateFlow(
            Progress(positionMs = 1000, durationMs = 10_000, latencyMs = 100, atMs = 1000, seekRevision = 0),
        )
        val deps = ClipSurfaceDeps(clock = { now.get() }, createSession = { session }, eqDelayMs = 40)
        var playing by mutableStateOf(false)
        setContent {
            ClipTestTheme {
                DesktopClipSurface(
                    clip = clip(),
                    progress = progress,
                    playing = playing,
                    modifier = Modifier.fillMaxSize(),
                    onUnavailable = {},
                    deps = deps,
                )
            }
        }
        waitUntil(timeoutMillis = 3_000) { session.calls.contains("open") }

        // Paused at 1000 - 100 output latency - 40 EQ delay = 860 heard. Clip frame at 0 -> seek to 860.
        session.emitFrame(0, 0)
        waitUntil(timeoutMillis = 3_000) { session.calls.contains("seek:860") }
        session.emitFrame(1, 860)
        waitUntil(timeoutMillis = 3_000) {
            onAllNodesWithTag("clip-video").fetchSemanticsNodes().isNotEmpty()
        }

        // Resume playing at a new progress epoch: latency/EQ-adjusted target and play/rate commands flow.
        runOnUiThread {
            now.set(2000)
            progress.value = Progress(
                positionMs = 1000, durationMs = 10_000, latencyMs = 100, atMs = 2000, seekRevision = 1,
            )
            playing = true
        }
        waitUntil(timeoutMillis = 3_000) { session.calls.contains("play") && session.calls.any { it.startsWith("seek:") && it != "seek:860" } }
        val firstSeek = session.calls.last { it.startsWith("seek:") }
        assertEquals("seek:1110", firstSeek, "explicit seek should aim heard+lead")

        // Land the seek at the target; next sync pulls the small drift in with playback rate.
        session.emitFrame(2, 1110)
        waitUntil(timeoutMillis = 3_000) { session.calls.contains("rate:800") }

        // Pausing re-seeks to the audible position (2000 - 100 latency - 40 EQ = 1860) and resets the rate.
        runOnUiThread {
            now.set(3000)
            progress.value = Progress(
                positionMs = 2000, durationMs = 10_000, latencyMs = 100, atMs = 3000, seekRevision = 1,
            )
            playing = false
        }
        waitUntil(timeoutMillis = 3_000) {
            session.calls.contains("pause") && session.calls.contains("seek:1860")
        }
        waitForIdle()
        assertTrue(session.calls.contains("rate:1000"))
    }

    @Test
    fun bgraFrameDecodesToImageBitmapWithValidatedDimensions() {
        val pixels = ByteArray(2 * 2 * 4) { i ->
            when (i % 4) {
                0 -> 10.toByte()
                1 -> 20.toByte()
                2 -> 30.toByte()
                else -> 255.toByte()
            }
        }
        val frame = ClipFrame(0, 0, 2, 2, 8, pixels)
        val bitmap = decodeBgraToImageBitmap(frame)
        assertNotNull(bitmap)
        assertEquals(2, bitmap.width)
        assertEquals(2, bitmap.height)
        assertEquals(null, decodeBgraToImageBitmap(ClipFrame(0, 0, 0, 2, 8, pixels)))
        assertEquals(null, decodeBgraToImageBitmap(ClipFrame(0, 0, 2, 2, 4, pixels)))
    }
}

@Composable
private fun ClipTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
