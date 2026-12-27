package win.milmanart.xmusic.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.ui.LocalShortcutState
import win.milmanart.xmusic.ui.ShortcutState
import win.milmanart.xmusic.ui.XTheme
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopSettingsCardTest {
    private class NullEngine : AudioEngine {
        override val version: String = "null-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun brokerUrlFieldTracksTextInputFocusSoWindowShortcutsAreSuppressed() {
        val dir = Files.createTempDirectory("xmusic-settings-card-test-")
        val graph = DesktopGraph.create(
            profileDir = dir,
            audioEngineFactory = { NullEngine() },
            connectConfig = DesktopConnectConfig.Disabled,
        )
        try {
            val shortcuts = ShortcutState()
            runDesktopComposeUiTest(width = 900, height = 760) {
                setContent {
                    XTheme("dark") {
                        CompositionLocalProvider(LocalShortcutState provides shortcuts) {
                            DesktopSettingsCard(graph)
                        }
                    }
                }
                waitForIdle()
                assertFalse(shortcuts.textInputFocused, "no text field is focused initially")
                onNodeWithTag("desktop-connect-url").performClick()
                waitForIdle()
                assertTrue(shortcuts.textInputFocused, "focusing the broker URL field must mark text input focus")
                onNodeWithTag("desktop-connect-url").performTextInput("wss://example.test/v1/ws")
                waitForIdle()
                assertTrue(shortcuts.textInputFocused, "typing in the URL field keeps shortcuts suppressed")
                onNodeWithTag("desktop-capability-MEDIA_SESSION").assertExists()
                onNodeWithTag("desktop-capability-SLEEP_INHIBIT").assertExists()
            }
        } finally {
            graph.shutdownBlocking()
            deleteRecursively(dir)
        }
    }
}
