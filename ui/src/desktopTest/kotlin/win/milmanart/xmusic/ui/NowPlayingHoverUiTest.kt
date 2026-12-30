package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.MutableStateFlow
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.player.Progress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class NowPlayingHoverUiTest {

    private fun testSong(id: String, title: String = "Song $id") =
        Song(videoId = id, title = title, artists = listOf("Artist"))

    @Test
    fun hoverOpensImmediatelyWaits190msForClipAndKeepsPointerTransitionGrace() = runDesktopComposeUiTest(width = 900, height = 600) {
        val clipCalls = mutableListOf<String>()
        var mounts = 0
        var disposals = 0
        var opened = 0
        val progress = MutableStateFlow(Progress(positionMs = 1000, durationMs = 10_000, atMs = 0))
        setContent {
            HoverTestTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    NowPlayingHoverHost(
                        song = testSong("song-1"),
                        progress = progress,
                        playing = false,
                        clipLoader = { s ->
                            clipCalls += s.videoId
                            TrackClip("https://example.test/${s.videoId}", "UA")
                        },
                        onOpen = { opened++ },
                        videoAvailable = true,
                        videoSlot = { clip, _ ->
                            DisposableEffect(clip.url) {
                                mounts++
                                onDispose { disposals++ }
                            }
                            Box(Modifier.fillMaxSize().testTag("fake-hover-video"))
                        },
                        modifier = Modifier.width(360.dp).padding(bottom = 24.dp),
                    ) { targets ->
                        Box(Modifier.width(120.dp).height(44.dp).testTag("hover-trigger").then(targets.primary))
                    }
                }
            }
        }
        waitForIdle()
        onAllNodesWithTag("now-playing-hover").assertCountEquals(0)
        assertEquals(emptyList(), clipCalls)
        assertEquals(190L, NOW_PLAYING_HOVER_DELAY_MS)
        assertEquals(220L, NOW_PLAYING_HOVER_HIDE_MS)

        onNodeWithTag("hover-trigger").performMouseInput { moveTo(center) }
        waitForIdle()
        // Card appears immediately with poster; clip resolution waits for the 190 ms hover delay.
        onNodeWithTag("now-playing-hover").assertExists()
        assertEquals(0, clipCalls.size, "clip must not load before the hover delay")
        waitUntil(timeoutMillis = 3_000) { clipCalls == listOf("song-1") }
        waitUntil(timeoutMillis = 3_000) {
            onAllNodesWithTag("fake-hover-video", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        assertEquals(1, mounts)
        assertEquals(0, disposals)

        // Pointer travels from the trigger into the card within the hide grace period; card survives past 220 ms.
        onNodeWithTag("hover-trigger").performMouseInput { exit() }
        waitForIdle()
        onNodeWithTag("now-playing-hover").assertExists()
        onNodeWithTag("now-playing-hover").performMouseInput { moveTo(center) }
        waitForIdle()
        val graceStart = mainClock.currentTime
        waitUntil(timeoutMillis = 2_000) { mainClock.currentTime - graceStart >= 350 }
        waitForIdle()
        onNodeWithTag("now-playing-hover").assertExists()

        // Clicking the card opens the player and dismisses/tears down the hover clip.
        onNodeWithTag("now-playing-hover").performClick()
        waitForIdle()
        assertEquals(1, opened)
        onAllNodesWithTag("now-playing-hover").assertCountEquals(0)
        waitUntil(timeoutMillis = 1_000) { disposals == 1 }
        assertEquals(1, disposals)
    }

    @Test
    fun focusOpensEscapeDismissesSongChangeResetsClipAndDisposeTearsDown() = runDesktopComposeUiTest(width = 900, height = 600) {
        val clipCalls = mutableListOf<String>()
        var mounts = 0
        var disposals = 0
        var currentSong by mutableStateOf(testSong("song-1"))
        var show by mutableStateOf(true)
        val progress = MutableStateFlow(Progress(positionMs = 0, durationMs = 10_000, atMs = 0))
        setContent {
            HoverTestTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    if (show) {
                        NowPlayingHoverHost(
                            song = currentSong,
                            progress = progress,
                            playing = false,
                            clipLoader = { s ->
                                clipCalls += s.videoId
                                TrackClip("https://example.test/${s.videoId}", "UA")
                            },
                            onOpen = {},
                            videoAvailable = true,
                            videoSlot = { clip, _ ->
                                DisposableEffect(clip.url) {
                                    mounts++
                                    onDispose { disposals++ }
                                }
                                Box(Modifier.fillMaxSize().testTag("fake-hover-video"))
                            },
                            modifier = Modifier.width(360.dp).padding(bottom = 24.dp),
                        ) { targets ->
                            Box(Modifier.width(120.dp).height(44.dp).testTag("hover-trigger").then(targets.primary))
                        }
                    }
                }
            }
        }
        waitForIdle()
        // Keyboard focus opens the hover card.
        onNodeWithTag("hover-trigger").performSemanticsAction(SemanticsActions.RequestFocus)
        waitForIdle()
        onNodeWithTag("now-playing-hover").assertExists()
        waitUntil(timeoutMillis = 3_000) { clipCalls == listOf("song-1") }
        waitUntil(timeoutMillis = 3_000) {
            onAllNodesWithTag("fake-hover-video", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        waitForIdle()
        // Escape dismisses and tears down the clip.
        onNodeWithTag("hover-trigger").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onAllNodesWithTag("now-playing-hover").assertCountEquals(0)
        waitUntil(timeoutMillis = 1_000) { disposals == 1 }

        // Re-open by hover, then change the song: old clip is disposed and the new one loads after the delay.
        onNodeWithTag("hover-trigger").performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithTag("now-playing-hover").assertExists()
        waitUntil(timeoutMillis = 3_000) { clipCalls == listOf("song-1", "song-1") }
        waitUntil(timeoutMillis = 3_000) { mounts == 2 }
        runOnUiThread { currentSong = testSong("song-2", "Second Song") }
        waitUntil(timeoutMillis = 3_000) { clipCalls == listOf("song-1", "song-1", "song-2") }
        waitUntil(timeoutMillis = 3_000) { mounts == 3 && disposals == 2 }
        onNodeWithTag("now-playing-hover").assertExists()

        // Leaving composition (popup removed) tears down the clip without leaking a player/audio.
        runOnUiThread { show = false }
        waitForIdle()
        onAllNodesWithTag("now-playing-hover").assertCountEquals(0)
        waitUntil(timeoutMillis = 1_000) { disposals == 3 }
    }

    @Test
    fun unavailableVideoKeepsPosterCardWithoutLoadingClip() = runDesktopComposeUiTest(width = 900, height = 600) {
        var clipCalls = 0
        val progress = MutableStateFlow(Progress(positionMs = 0, durationMs = 10_000, atMs = 0))
        setContent {
            HoverTestTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    NowPlayingHoverHost(
                        song = testSong("song-1"),
                        progress = progress,
                        playing = false,
                        clipLoader = {
                            clipCalls++
                            TrackClip("https://example.test/clip", "UA")
                        },
                        onOpen = {},
                        videoAvailable = false,
                        modifier = Modifier.width(360.dp).padding(bottom = 24.dp),
                    ) { targets ->
                        Box(Modifier.width(120.dp).height(44.dp).testTag("hover-trigger").then(targets.primary))
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithTag("hover-trigger").performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithTag("now-playing-hover").assertExists()
        val start = mainClock.currentTime
        waitUntil(timeoutMillis = 2_000) { mainClock.currentTime - start >= 300 }
        waitForIdle()
        assertEquals(0, clipCalls, "unavailable video must not resolve a clip or touch the network")
        onAllNodesWithTag("now-playing-hover-video-slot").assertCountEquals(0)
        onNodeWithTag("now-playing-hover").assertExists()
    }

    @Test
    fun videoUnavailableCallbackFallsBackToPosterCard() = runDesktopComposeUiTest(width = 900, height = 600) {
        var mounts = 0
        var disposals = 0
        val progress = MutableStateFlow(Progress(positionMs = 0, durationMs = 10_000, atMs = 0))
        setContent {
            HoverTestTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    NowPlayingHoverHost(
                        song = testSong("song-1"),
                        progress = progress,
                        playing = false,
                        clipLoader = { TrackClip("https://example.test/clip", "UA") },
                        onOpen = {},
                        videoAvailable = true,
                        videoSlot = { _, unavailable ->
                            DisposableEffect(Unit) {
                                mounts++
                                onDispose { disposals++ }
                            }
                            LaunchedEffect(Unit) { unavailable() }
                            Box(Modifier.fillMaxSize().testTag("fake-hover-video"))
                        },
                        modifier = Modifier.width(360.dp).padding(bottom = 24.dp),
                    ) { targets ->
                        Box(Modifier.width(120.dp).height(44.dp).testTag("hover-trigger").then(targets.primary))
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithTag("hover-trigger").performMouseInput { moveTo(center) }
        waitUntil(timeoutMillis = 3_000) { mounts == 1 }
        waitUntil(timeoutMillis = 3_000) { disposals == 1 }
        waitForIdle()
        onAllNodesWithTag("fake-hover-video", useUnmergedTree = true).assertCountEquals(0)
        // Poster fallback card stays open and usable after the video runtime reports unavailable.
        onNodeWithTag("now-playing-hover").assertExists()
        assertTrue(mounts == 1 && disposals == 1)
    }
}

@Composable
private fun HoverTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
