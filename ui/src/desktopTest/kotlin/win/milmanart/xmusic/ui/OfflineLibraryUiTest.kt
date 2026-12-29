package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Download
import win.milmanart.xmusic.player.DownloadState
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.HostDeviceKind
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.OfflineList
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class OfflineLibraryUiTest {
    private val alpha = Song("vid-off-a", "Alpha Song", listOf("Artist Alpha"), listOf("UCa"), durationMs = 120_000)
    private val beta = Song("vid-off-b", "Beta Song", listOf("Artist Beta"), listOf("UCb"), durationMs = 130_000)
    private val gamma = Song("vid-off-c", "Gamma Song", listOf("Artist Gamma"), listOf("UCc"), durationMs = 140_000)
    private val delta = Song("vid-off-d", "Delta Song", listOf("Artist Delta"), listOf("UCd"), durationMs = 150_000)

    private fun downloadsState(): DownloadState = DownloadState(
        smart = true,
        saved = listOf(
            Download(alpha, 1_024, manual = true),
            Download(beta, 2_048, manual = false),
            Download(gamma, 3_072, manual = true),
            Download(delta, 4_096, manual = false),
        ),
        groups = mapOf("group-1" to OfflineList("Road Trip", listOf(gamma.videoId, alpha.videoId))),
        smartBytes = 6_144,
        manualBytes = 4_096,
        manualCount = 2,
        unavailableIds = setOf(beta.videoId),
    )

    private class FakeDownloads(initial: DownloadState) : Downloads {
        val mutable = MutableStateFlow(initial)
        override val state: StateFlow<DownloadState> get() = mutable
        val removed = mutableListOf<String>()
        override fun refreshStorage() = Unit
        override fun smart(enabled: Boolean) = Unit
        override fun setMaxBytes(bytes: Long) = Unit
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) { removed.add(id) }
        override fun heard(song: Song) = Unit
        override fun heard(song: Song, allowNetwork: Boolean) = Unit
        override fun open(id: String): OfflineFile? = null
    }

    private class OfflineTestEngine : AudioEngine {
        override val version: String = "offline-library-test"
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

    private fun desktopBindings(): DesktopUiBindings = DesktopUiBindings(
        audio = DesktopAudioUi(),
        account = DesktopAccountUi(signedIn = true),
        hotkeys = null,
        quality = Quality.AUTO,
        onQualityChange = {},
        onOpenExternalLink = {},
        onThemeChanged = {},
        previewArtist = { null },
        folder = DesktopFolderActions(
            choose = {},
            clear = {},
            rescan = {},
            setNetworkFallback = {},
            name = "Music",
            status = FolderStatus.READY,
        ),
    )

    @Test
    fun unavailableRowStaysVisibleWithReasonAndFiltersKeepDownloadsContext() = runDesktopComposeUiTest(
        width = 1000,
        height = 900,
    ) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, OfflineTestEngine(), hostDeviceKind = HostDeviceKind.PC)
        val downloads = FakeDownloads(downloadsState())
        player.downloads = downloads
        val cache = PageCache().apply { libraryTab = 1 }
        val desktop = desktopBindings()
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { TrackMedia() },
            writeLike = { _, _ -> true },
            signedIn = true,
        )
        try {
            setContent {
                OfflineLibraryTheme {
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
                                cache = cache,
                                yt = InnerTube(http),
                                ytSignedIn = true,
                                player = player,
                                ui = PlayerUi(),
                                open = {},
                                onOpenArtist = { _, _ -> },
                                downloadsEnabled = true,
                                onDesktopAccount = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // All filter: unavailable row remains visible with a localized reason and its remove action stays.
            onNodeWithText("Alpha Song").assertExists()
            onNodeWithText("Beta Song").assertExists()
            onNodeWithText("Gamma Song").assertExists()
            onNodeWithText("Delta Song").assertExists()
            onAllNodesWithTag("offline-unavailable", useUnmergedTree = true).assertCountEquals(1)
            onNodeWithText("Недоступно — декодер для этого формата недоступен").assertExists()
            onNodeWithTag("offline-unavailable", useUnmergedTree = true).assertExists()

            // Clicking the unavailable row does not open/play it.
            onNodeWithText("Beta Song").performClick()
            waitForIdle()
            assertTrue(player.ui.value.queue.isEmpty(), "unavailable row must not open")
            assertEquals(-1, player.ui.value.index)

            // Unavailable removal remains available.
            onNodeWithTag("offline-remove-${beta.videoId}", useUnmergedTree = true).performClick()
            waitForIdle()
            assertEquals(listOf(beta.videoId), downloads.removed)

            // All filter: clicking an available row keeps the visible list order and PC downloads context.
            onNodeWithText("Gamma Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.queue.map { it.videoId } ==
                    listOf(alpha.videoId, beta.videoId, gamma.videoId, delta.videoId)
            }
            assertEquals(2, player.ui.value.index)

            // Smart filter: only non-manual rows (Beta unavailable + Delta available).
            onNodeWithText("Умные загрузки").performClick()
            waitForIdle()
            onNodeWithText("Beta Song").assertExists()
            onNodeWithText("Delta Song").assertExists()
            onNodeWithText("Alpha Song").assertDoesNotExist()
            onNodeWithText("Gamma Song").assertDoesNotExist()
            onAllNodesWithTag("offline-unavailable", useUnmergedTree = true).assertCountEquals(1)
            onNodeWithText("Beta Song").performClick()
            waitForIdle()
            assertEquals(
                listOf(alpha.videoId, beta.videoId, gamma.videoId, delta.videoId),
                player.ui.value.queue.map { it.videoId },
                "clicking unavailable smart row must not change the queue",
            )
            onNodeWithText("Delta Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.queue.map { it.videoId } == listOf(beta.videoId, delta.videoId)
            }
            assertEquals(1, player.ui.value.index)

            // Group filter: group order is preserved and maps the clicked row to its filtered index.
            onNodeWithText("Road Trip").performClick()
            waitForIdle()
            onNodeWithText("Gamma Song").assertExists()
            onNodeWithText("Alpha Song").assertExists()
            onNodeWithText("Beta Song").assertDoesNotExist()
            onAllNodesWithTag("offline-unavailable", useUnmergedTree = true).assertCountEquals(0)
            onNodeWithText("Alpha Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.queue.map { it.videoId } == listOf(gamma.videoId, alpha.videoId)
            }
            assertEquals(1, player.ui.value.index)
        } finally {
            provider.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun signedOutDownloadsWorkAndRemovedGroupFilterFallsBackToAll() = runDesktopComposeUiTest(
        width = 1000,
        height = 900,
    ) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, OfflineTestEngine(), hostDeviceKind = HostDeviceKind.PC)
        val downloads = FakeDownloads(downloadsState())
        player.downloads = downloads
        val cache = PageCache().apply { libraryTab = 1 }
        val desktop = desktopBindings()
        try {
            setContent {
                OfflineLibraryTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            LibraryPage(
                                cache = cache,
                                yt = InnerTube(http),
                                ytSignedIn = false,
                                player = player,
                                ui = PlayerUi(),
                                open = {},
                                onOpenArtist = { _, _ -> },
                                downloadsEnabled = true,
                            )
                        }
                    }
                }
            }
            waitForIdle()

            // Signed-out guests can still open Downloads and play with the downloads context.
            onNodeWithText("Alpha Song").assertExists()
            onNodeWithText("Умные загрузки").assertExists()
            onNodeWithText("Все · 0 МБ").assertExists()
            onNodeWithText("Alpha Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.queue.map { it.videoId } ==
                    listOf(alpha.videoId, beta.videoId, gamma.videoId, delta.videoId)
            }
            assertEquals(0, player.ui.value.index)

            // Select a group, then remove it live: the filter falls back to All and preserves playback order.
            onNodeWithText("Road Trip").performClick()
            waitForIdle()
            onNodeWithText("Gamma Song").assertExists()
            onNodeWithText("Delta Song").assertDoesNotExist()
            runOnUiThread {
                downloads.mutable.value = downloads.mutable.value.copy(groups = emptyMap())
            }
            waitForIdle()
            onNodeWithText("Alpha Song").assertExists()
            onNodeWithText("Beta Song").assertExists()
            onNodeWithText("Gamma Song").assertExists()
            onNodeWithText("Delta Song").assertExists()
            onNodeWithText("Delta Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.index == 3 &&
                    player.ui.value.queue.map { it.videoId } ==
                    listOf(alpha.videoId, beta.videoId, gamma.videoId, delta.videoId)
            }
            assertEquals(3, player.ui.value.index)
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }
}

@Composable
private fun OfflineLibraryTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
