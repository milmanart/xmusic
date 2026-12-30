package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.network.ktor3.KtorNetworkFetcherFactory
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import java.util.concurrent.atomic.AtomicInteger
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
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, DelicateCoilApi::class)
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

            // All filter: unavailable rows are excluded from playback; the clicked row maps into the playable list.
            onNodeWithText("Gamma Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.queue.map { it.videoId } ==
                    listOf(alpha.videoId, gamma.videoId, delta.videoId)
            }
            assertEquals(1, player.ui.value.index)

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
                listOf(alpha.videoId, gamma.videoId, delta.videoId),
                player.ui.value.queue.map { it.videoId },
                "clicking unavailable smart row must not change the queue",
            )
            onNodeWithText("Delta Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.queue.map { it.videoId } == listOf(delta.videoId)
            }
            assertEquals(0, player.ui.value.index)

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
                    listOf(alpha.videoId, gamma.videoId, delta.videoId)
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
                    player.ui.value.index == 2 &&
                    player.ui.value.queue.map { it.videoId } ==
                    listOf(alpha.videoId, gamma.videoId, delta.videoId)
            }
            assertEquals(2, player.ui.value.index)
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun downloadsRowsAndPlaybackNeverRequestRemoteArtworkFromColdCoilCache() = runDesktopComposeUiTest(
        width = 1000,
        height = 900,
    ) {
        val previous = Lang.current
        Lang.set("ru")
        val requests = AtomicInteger()
        val countingHttp = HttpClient(OkHttp) {
            engine {
                addInterceptor { _ ->
                    requests.incrementAndGet()
                    throw java.io.IOException("offline artwork guard")
                }
            }
        }
        SingletonImageLoader.setUnsafe { context ->
            ImageLoader.Builder(context)
                .components { add(KtorNetworkFetcherFactory(httpClient = { countingHttp })) }
                .build()
        }
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, OfflineTestEngine(), hostDeviceKind = HostDeviceKind.PC)
        val state = downloadsState()
        val withThumbs = state.copy(
            saved = state.saved.map { row ->
                row.copy(song = row.song.copy(thumb = "https://offline.invalid/thumb-${row.song.videoId}.jpg"))
            },
        )
        val downloads = FakeDownloads(withThumbs)
        player.downloads = downloads
        val cache = PageCache().apply { libraryTab = 1 }
        val desktop = desktopBindings()
        try {
            var mode by mutableStateOf(0)
            val catalogLive = Song(
                "catalog-live", "Catalog Live", listOf("Artist"), listOf("UC"), durationMs = 90_000,
                thumb = "https://offline.invalid/thumb-catalog-live.jpg",
            )
            val catalogNext = Song(
                "catalog-next", "Catalog Next", listOf("Artist"), listOf("UC"), durationMs = 95_000,
                thumb = "https://offline.invalid/thumb-catalog-next.jpg",
            )
            setContent {
                OfflineLibraryTheme {
                    when (mode) {
                        0 -> Art("https://offline.invalid/control.jpg", Modifier.size(24.dp), 0.dp)
                        1 -> CompositionLocalProvider(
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
                        else -> {
                            val ui by player.ui.collectAsState()
                            CompositionLocalProvider(
                                LocalChrome provides ChromeState(),
                                LocalWindowLayout provides WindowLayout.EXPANDED,
                                LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                                LocalUriHandler provides object : UriHandler {
                                    override fun openUri(uri: String) = Unit
                                },
                            ) {
                                Box(Modifier.fillMaxSize()) {
                                    QueueContent(ui = ui, player = player)
                                }
                            }
                        }
                    }
                }
            }
            // Prove the Coil HTTP instrumentation is live, then clear the cold cache before Downloads renders.
            waitUntil(timeoutMillis = 5_000) { requests.get() >= 1 }
            runBlocking { delay(150) }
            waitForIdle()
            val baseline = requests.get()
            runOnUiThread { mode = 1 }
            waitForIdle()
            runBlocking { delay(250) }
            waitForIdle()
            assertEquals(baseline, requests.get(), "Downloads rows must not request remote thumbnails")
            onNodeWithText("Beta Song").assertExists()
            onNodeWithText("Gamma Song").assertExists()

            onNodeWithText("Gamma Song").performClick()
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queueContext == "downloads" &&
                    player.ui.value.queue.map { it.videoId } ==
                    listOf(alpha.videoId, gamma.videoId, delta.videoId)
            }
            assertTrue(
                player.ui.value.queue.all { it.thumb == null },
                "playback queue must carry no remote artwork URLs: ${player.ui.value.queue.map { it.thumb }}",
            )
            assertTrue(player.ui.value.current?.thumb == null)
            assertEquals(baseline, requests.get(), "downloads-context playback must not fetch artwork")

            // Live queue mutations from the Downloads context keep the context and drop catalog artwork.
            player.enqueue(catalogLive)
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queue.any { it.videoId == catalogLive.videoId }
            }
            player.playNext(catalogNext)
            waitUntil(timeoutMillis = 5_000) {
                player.ui.value.queue.any { it.videoId == catalogNext.videoId }
            }
            assertEquals("downloads", player.ui.value.queueContext)
            assertTrue(
                player.ui.value.queue.all { it.thumb == null },
                "mutated downloads queue must carry no remote artwork URLs: ${player.ui.value.queue.map { it.thumb }}",
            )
            assertEquals(baseline, requests.get(), "live downloads queue mutations must not fetch artwork")

            // The queue panel itself renders those mutated rows without remote artwork requests.
            runOnUiThread { mode = 2 }
            waitForIdle()
            runBlocking { delay(250) }
            waitForIdle()
            onNodeWithText("Catalog Live").assertExists()
            onNodeWithText("Catalog Next").assertExists()
            assertEquals(baseline, requests.get(), "queue panel must not request downloads-context artwork")
        } finally {
            SingletonImageLoader.reset()
            countingHttp.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun downloadsContextMenuActionsStartEmptyQueueInDownloadsContextWithoutArtwork() = runBlocking {
        val alphaWithThumb = alpha.copy(thumb = "https://offline.invalid/thumb-alpha.jpg")
        suspend fun awaitQueue(player: Player, size: Int) {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (player.ui.value.queue.size != size && System.nanoTime() < deadline) delay(10)
            assertEquals(size, player.ui.value.queue.size)
        }
        for (usePlayNext in listOf(true, false)) {
            val http = HttpClient().apply { close() }
            val player = Player(InnerTube(http), http, OfflineTestEngine(), hostDeviceKind = HostDeviceKind.PC)
            player.downloads = FakeDownloads(downloadsState())
            try {
                if (usePlayNext) player.playNext(alphaWithThumb, context = "downloads")
                else player.enqueue(alphaWithThumb, context = "downloads")
                awaitQueue(player, 1)
                assertEquals("downloads", player.ui.value.queueContext)
                assertEquals(0, player.ui.value.index)
                assertTrue(
                    player.ui.value.queue.single().thumb == null,
                    "starting playback from Downloads menu must sanitize artwork",
                )
            } finally {
                player.shutdown()
                http.close()
            }
        }
    }

    @Test
    fun unavailableSongActionsDisablePlaybackEntries() = runDesktopComposeUiTest(width = 800, height = 600) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var playNext = 0
            var enqueue = 0
            var closed = 0
            setContent {
                OfflineLibraryTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SongActionsSheet(
                            song = alpha,
                            onPlayNext = { playNext++ },
                            onEnqueue = { enqueue++ },
                            playbackEnabled = false,
                            onClose = { closed++ },
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Добавить в плейлист").assertExists().assertIsNotEnabled()
            onNodeWithText("В конец очереди").assertExists().assertIsNotEnabled()
            waitForIdle()
            assertEquals(0, playNext, "disabled Play Next must not commit")
            assertEquals(0, enqueue, "disabled Enqueue must not commit")
            assertEquals(0, closed)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun downloadsFilterTelemetryUsesOnlyFixedCategories() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, OfflineTestEngine(), hostDeviceKind = HostDeviceKind.PC)
        val downloads = FakeDownloads(downloadsState())
        player.downloads = downloads
        val cache = PageCache().apply { libraryTab = 1 }
        val desktop = desktopBindings()
        val events = mutableListOf<AnalyticsEvent>()
        Telemetry.install(Telemetry.Config(writer = { events.add(it) }))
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
            onNodeWithText("Road Trip").performClick()
            waitForIdle()
            onNodeWithText("Умные загрузки").performClick()
            waitForIdle()
            onNodeWithText("Все · 0 МБ").performClick()
            waitForIdle()
            val filters = events.filter { it.type == "download_filter" }
            assertEquals(listOf("group", "smart", "all"), filters.map { it.label })
            for (event in filters) {
                assertTrue(event.label in setOf("all", "smart", "group"))
                val payload = event.payloadJson.orEmpty()
                assertFalse(payload.contains("Road Trip"), "group title leaked: $payload")
                assertFalse(payload.contains("group-1"), "group key leaked: $payload")
                assertTrue(
                    payload.contains("\"from\":\"all\"") ||
                        payload.contains("\"from\":\"smart\"") ||
                        payload.contains("\"from\":\"group\""),
                    "payload must use fixed categories only: $payload",
                )
            }
        } finally {
            Telemetry.uninstall()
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
