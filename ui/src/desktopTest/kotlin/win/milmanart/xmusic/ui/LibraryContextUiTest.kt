package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Download
import win.milmanart.xmusic.player.DownloadState
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.HostDeviceKind
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.OfflineList
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class LibraryContextUiTest {

    private val alpha = Song("vid-lib-a", "Alpha Song", listOf("Artist Alpha"), listOf("UCa"), durationMs = 120_000)
    private val beta = Song("vid-lib-b", "Beta Song", listOf("Artist Beta"), listOf("UCb"), durationMs = 130_000)
    private val gamma = Song("vid-lib-c", "Gamma Song", listOf("Artist Gamma"), listOf("UCc"), durationMs = 140_000)

    private fun downloadsState(): DownloadState = DownloadState(
        smart = true,
        saved = listOf(
            Download(alpha, 1_024, manual = true),
            Download(beta, 2_048, manual = false),
            Download(gamma, 3_072, manual = true),
        ),
        groups = mapOf("group-1" to OfflineList("Road Trip", listOf(gamma.videoId, alpha.videoId))),
        smartBytes = 2_048,
        manualBytes = 4_096,
        manualCount = 2,
        unavailableIds = setOf("vid-lib-b"),
    )

    private class FakeDownloads(initial: DownloadState) : Downloads {
        val mutable = MutableStateFlow(initial)
        override val state: StateFlow<DownloadState> get() = mutable
        var heardCalls: MutableList<Pair<String, Boolean>> = mutableListOf()
        var removed = mutableListOf<String>()
        override fun refreshStorage() = Unit
        override fun smart(enabled: Boolean) = Unit
        override fun setMaxBytes(bytes: Long) = Unit
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) { removed.add(id) }
        override fun heard(song: Song) { heardCalls.add(song.videoId to true) }
        override fun heard(song: Song, allowNetwork: Boolean) { heardCalls.add(song.videoId to allowNetwork) }
        override fun open(id: String): OfflineFile? = null
    }

    private class LibTestEngine : AudioEngine {
        override val version: String = "library-test"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no audio")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status() = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
    }

    @Test
    fun groupSmartAndAllDownloadsPlayWithDesktopContextAndPreserveOrder() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, LibTestEngine(), hostDeviceKind = HostDeviceKind.PC)
        val downloads = FakeDownloads(downloadsState())
        player.downloads = downloads
        val cache = PageCache().apply { libraryTab = 1 }
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { TrackMedia() },
            writeLike = { _, _ -> true },
            signedIn = true,
        )
        val desktop = DesktopUiBindings(
            audio = DesktopAudioUi(),
            account = DesktopAccountUi(signedIn = true),
            hotkeys = null,
            quality = Quality.AUTO,
            onQualityChange = {},
            onOpenExternalLink = {},
            onThemeChanged = {},
            previewArtist = { null },
        )
        try {
            setContent {
                LibraryTestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalTrackInteractions provides provider,
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            LibraryPage(
                                cache = cache, yt = InnerTube(http), ytSignedIn = true,
                                player = player, ui = PlayerUi(), open = {},
                                onOpenArtist = { _, _ -> },
                                downloadsEnabled = true,
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // Group filter: order follows group ids (Gamma, Alpha); selecting the second row keeps index 1.
            onNodeWithText("Road Trip").performClick()
            waitForIdle()
            onNodeWithText("Gamma Song").assertExists()
            onNodeWithText("Alpha Song").assertExists()
            onNodeWithText("Beta Song").assertDoesNotExist()
            onNodeWithText("Alpha Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" && player.ui.value.queue.map { it.videoId } ==
                    listOf(gamma.videoId, alpha.videoId)
            }
            assertEquals(1, player.ui.value.index, "chosen row index must survive the group filter")
            assertEquals(listOf(gamma.videoId, alpha.videoId), player.ui.value.queue.map { it.videoId })

            // Smart filter: only non-manual rows (Beta); index 0 and downloads context.
            onNodeWithText("Умные загрузки").performClick()
            waitForIdle()
            onNodeWithText("Beta Song").assertExists()
            onNodeWithText("Alpha Song").assertDoesNotExist()
            onNodeWithText("Beta Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" && player.ui.value.queue.map { it.videoId } == listOf(beta.videoId)
            }
            assertEquals(0, player.ui.value.index)

            // All filter: original order Alpha, Beta, Gamma; choosing the third row keeps index 2.
            onNodeWithText("Все · 0 МБ").performClick()
            waitForIdle()
            onNodeWithText("Alpha Song").assertExists()
            onNodeWithText("Beta Song").assertExists()
            onNodeWithText("Gamma Song").assertExists()
            onNodeWithText("Gamma Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" && player.ui.value.queue.map { it.videoId } ==
                    listOf(alpha.videoId, beta.videoId, gamma.videoId)
            }
            assertEquals(2, player.ui.value.index)
        } finally {
            provider.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun offlineRowsSuppressAutomaticFetchesButKeepExplicitActions() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, LibTestEngine(), hostDeviceKind = HostDeviceKind.PC)
        val downloads = FakeDownloads(downloadsState())
        player.downloads = downloads
        val cache = PageCache().apply { libraryTab = 1 }
        val reads = mutableListOf<String>()
        val warm = mutableListOf<String>()
        val previewCalls = mutableListOf<String>()
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { id -> reads.add(id); TrackMedia(liked = false, clipId = "clip-cached") },
            writeLike = { _, _ -> true },
            warm = { id -> warm.add(id) },
            signedIn = true,
        )
        val desktop = DesktopUiBindings(
            audio = DesktopAudioUi(),
            account = DesktopAccountUi(signedIn = true),
            hotkeys = null,
            quality = Quality.AUTO,
            onQualityChange = {},
            onOpenExternalLink = {},
            onThemeChanged = {},
            previewArtist = { id ->
                previewCalls.add(id)
                TrackArtist(portrait = null, description = "Bio", name = "Artist Alpha")
            },
        )
        try {
            setContent {
                LibraryTestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalTrackInteractions provides provider,
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            LibraryPage(
                                cache = cache, yt = InnerTube(http), ytSignedIn = true,
                                player = player, ui = PlayerUi(), open = {},
                                onOpenArtist = { _, _ -> },
                                downloadsEnabled = true,
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // Hovering an offline row (title and artist line) never triggers media/like, warm or artist preview fetches.
            onNodeWithText("Alpha Song").performMouseInput { moveTo(center) }
            waitForIdle()
            mainClock.advanceTimeBy(400)
            waitForIdle()
            onNodeWithText("Artist Alpha").performMouseInput { moveTo(center) }
            waitForIdle()
            mainClock.advanceTimeBy(1_200)
            waitForIdle()
            assertTrue(reads.isEmpty(), "offline rows must not automatically fetch media/likes")
            assertTrue(warm.isEmpty(), "offline rows must not warm streams")
            assertTrue(previewCalls.isEmpty(), "offline rows must not fetch artist previews")
            onAllNodesWithTag("artist-preview").assertCountEquals(0)

            // Explicit like click is still allowed (cached state/explicit user action).
            onNodeWithText("Alpha Song").performMouseInput { moveTo(center) }
            waitForIdle()
            onAllNodesWithTag("track-like").assertCountEquals(1)
            onAllNodesWithTag("track-like")[0].performClick()
            waitUntil(timeoutMillis = 3_000) { reads.isNotEmpty() }
            assertEquals(listOf(alpha.videoId), reads)
            runBlocking { provider.awaitIdle() }
        } finally {
            provider.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun legacyHostKeepsRegularPlaybackWithoutDownloadsContext() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, LibTestEngine())
        val downloads = FakeDownloads(downloadsState())
        player.downloads = downloads
        val cache = PageCache().apply { libraryTab = 1 }
        try {
            setContent {
                LibraryTestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            LibraryPage(
                                cache = cache, yt = InnerTube(http), ytSignedIn = true,
                                player = player, ui = PlayerUi(), open = {},
                                onOpenArtist = { _, _ -> },
                                downloadsEnabled = true,
                            )
                        }
                    }
                }
            }
            waitForIdle()
            // No desktop bindings: clicking a downloads row plays the same list with no downloads context.
            onNodeWithText("Alpha Song").assertExists()
            onNodeWithText("Alpha Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queue.map { it.videoId } == listOf(alpha.videoId, beta.videoId, gamma.videoId)
            }
            assertEquals(0, player.ui.value.index)
            assertNull(player.ui.value.queueContext)
            onNodeWithText("Умные загрузки").performClick()
            waitForIdle()
            onNodeWithText("Beta Song").performClick()
            waitUntil(timeoutMillis = 5_000) { player.ui.value.queue.map { it.videoId } == listOf(beta.videoId) }
            assertNull(player.ui.value.queueContext, "legacy host must not receive the desktop downloads context")
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }
}

@Composable
private fun LibraryTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
