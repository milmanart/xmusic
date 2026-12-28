package win.milmanart.xmusic.ui

import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.rememberHazeState
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.PlaybackDetails
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopPreviewUiTest {

    private data class PreviewCall(val id: String, val session: Long, val language: String, val atMs: Long)

    private fun previewBindings(
        session: Long,
        previewArtist: (suspend (String) -> TrackArtist?)?,
    ): DesktopUiBindings = DesktopUiBindings(
        audio = DesktopAudioUi(),
        account = DesktopAccountUi(signedIn = true, sessionGeneration = session),
        hotkeys = null,
        quality = Quality.AUTO,
        onQualityChange = {},
        onOpenExternalLink = {},
        onThemeChanged = {},
        previewArtist = previewArtist,
    )

    @Test
    fun loaderWaitsForDelayUsesExactIdSessionLanguageAndResetsOnTargetChange() = runDesktopComposeUiTest(width = 900, height = 600) {
        val previous = Lang.current
        Lang.set("ru")
        val calls = mutableListOf<PreviewCall>()
        val clock = mainClock
        var session by mutableStateOf(7L)
        var opened = 0
        val song = Song("vid-preview-1", "Preview Song", listOf("Ado", "Someone"), listOf("UC1", "UC2"))
        try {
            setContent {
                PreviewTestTheme {
                    val desktop = previewBindings(session) { id ->
                        calls.add(PreviewCall(id, session, Lang.current, clock.currentTime))
                        TrackArtist(
                            portrait = null,
                            description = "Bio for $id",
                            name = "Name $id",
                            audience = "1M listeners",
                        )
                    }
                    CompositionLocalProvider(LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {})) {
                        Column(Modifier.width(500.dp).padding(20.dp)) {
                            ArtistLine(
                                song = song,
                                color = DarkX.onSurface,
                                onOpenArtist = { _, _ -> opened++ },
                                modifier = Modifier.testTag("artist-line"),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            assertEquals(230L, TRACK_HOVER_WARM_DELAY_MS)
            assertEquals(800L, ARTIST_PREVIEW_GRACE_MS)

            // Hovering the second artist starts a delayed load; moving to the first artist before the delay
            // cancels the old target so only the new id is ever requested.
            val startedAt = clock.currentTime
            onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
            waitForIdle()
            onNodeWithTag("artist-line").performMouseInput { moveTo(Offset(width * 0.08f, height * 0.5f)) }
            waitForIdle()
            assertTrue(calls.isEmpty(), "preview must not load before the hover delay")
            waitUntil(timeoutMillis = 3_000) { calls.isNotEmpty() }
            assertEquals("UC1", calls.single().id)
            assertEquals(7L, calls.single().session)
            assertEquals("ru", calls.single().language)
            val elapsedMs = calls.single().atMs - startedAt
            assertTrue(elapsedMs >= 230, "preview load must wait for the 230 ms hover delay (was ${elapsedMs}ms)")
            assertTrue(calls.none { it.id == "UC2" }, "the canceled hover target must never load")

            // Move to the second artist: the target change resets the preview and loads the exact id.
            onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
            waitUntil(timeoutMillis = 3_000) { calls.any { it.id == "UC2" } }
            assertEquals(1, calls.count { it.id == "UC2" })
            assertEquals(0, opened)

            // Language is part of the load key: switching language reloads the same exact id.
            runOnUiThread { Lang.set("en") }
            waitUntil(timeoutMillis = 3_000) { calls.any { it.id == "UC2" && it.language == "en" } }
            // Session generation is part of the load key too (same id, repaired/new session reloads).
            runOnUiThread { session = 8L }
            waitUntil(timeoutMillis = 3_000) { calls.any { it.id == "UC2" && it.session == 8L } }
            assertEquals("UC2", calls.last().id)
            assertEquals(8L, calls.last().session)
            assertEquals("en", calls.last().language)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun hoverPreviewKeepsKeyboardFocusInMainWindow() = runDesktopComposeUiTest(width = 900, height = 600) {
        val previous = Lang.current
        Lang.set("ru")
        val requester = FocusRequester()
        try {
            setContent {
                PreviewTestTheme {
                    val desktop = previewBindings(1L) { TrackArtist(portrait = null, description = "Bio", name = "N") }
                    CompositionLocalProvider(LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {})) {
                        Column(Modifier.width(500.dp).padding(20.dp)) {
                            Box(Modifier.fillMaxWidth().padding(4.dp).focusRequester(requester).focusable().testTag("main-field"))
                            ArtistLine(
                                song = Song("v-focus", "Focus Song", listOf("Ado", "Someone"), listOf("UC1", "UC2")),
                                color = DarkX.onSurface,
                                onOpenArtist = { _, _ -> },
                                modifier = Modifier.testTag("artist-line"),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            runOnUiThread { requester.requestFocus() }
            waitForIdle()
            onNodeWithTag("main-field").assertIsFocused()
            onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithTag("artist-preview").fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            onNodeWithTag("main-field").assertIsFocused()
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun previewCardBoundsTextTracksAlbumsAndKeepsPointerPathIntoPopup() = runDesktopComposeUiTest(width = 900, height = 600) {
        val previous = Lang.current
        Lang.set("ru")
        val longDescription = "A".repeat(500)
        val artist = TrackArtist(
            portrait = null,
            description = longDescription,
            name = "Stage Name",
            audience = "1.2M listeners",
            songs = (1..5).map { Song("s$it", "Track $it", listOf("Stage Name")) },
            shelves = listOf(
                Shelf(
                    title = "Albums",
                    tiles = (1..4).map { Tile(Tile.Kind.ALBUM, "album-$it", "Album $it", "Stage Name", null) },
                ),
            ),
        )
        var calls = 0
        try {
            setContent {
                PreviewTestTheme {
                    val desktop = previewBindings(1L) { id ->
                        calls++
                        assertEquals("UC2", id)
                        artist
                    }
                    CompositionLocalProvider(LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {})) {
                        Column(Modifier.width(500.dp).padding(20.dp)) {
                            ArtistLine(
                                song = Song("v-card", "Card Song", listOf("Ado", "Someone"), listOf("UC1", "UC2")),
                                color = DarkX.onSurface,
                                onOpenArtist = { _, _ -> },
                                modifier = Modifier.testTag("artist-line"),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithTag("artist-preview").fetchSemanticsNodes().isNotEmpty() }
            waitForIdle()
            assertEquals(1, calls)
            onNodeWithText("Stage Name").assertIsDisplayed()
            onNodeWithText("1.2M listeners").assertIsDisplayed()
            val descriptionNode = onNodeWithTag("artist-preview-description").fetchSemanticsNode()
            val shownDescription = descriptionNode.config[SemanticsProperties.Text].joinToString("") { it.text }
            assertEquals(360, shownDescription.length, "long artist text must be bounded")
            // Up to three tracks and three albums.
            onAllNodesWithTag("artist-preview-track-0").assertCountEquals(1)
            onAllNodesWithTag("artist-preview-track-2").assertCountEquals(1)
            onAllNodesWithTag("artist-preview-track-3").assertCountEquals(0)
            onAllNodesWithTag("artist-preview-album-0").assertCountEquals(1)
            onAllNodesWithTag("artist-preview-album-2").assertCountEquals(1)
            onAllNodesWithTag("artist-preview-album-3").assertCountEquals(0)
            onNodeWithTag("artist-preview-portrait").assertDoesNotExist()

            // Pointer leaves the artist name; the popup must stay during the 800 ms grace period.
            onNodeWithTag("artist-line").performMouseInput { exit() }
            waitForIdle()
            onNodeWithTag("artist-preview").assertIsDisplayed()
            // Traveling into the popup keeps it alive beyond the grace period.
            onNodeWithTag("artist-preview").performMouseInput { moveTo(center) }
            waitForIdle()
            delay(1_000)
            waitForIdle()
            onNodeWithTag("artist-preview").assertIsDisplayed()

            // Leaving the popup closes it after the grace delay (~800 ms), not immediately.
            val leftAt = mainClock.currentTime
            onNodeWithTag("artist-preview").performMouseInput { exit() }
            waitForIdle()
            onNodeWithTag("artist-preview").assertIsDisplayed()
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithTag("artist-preview").fetchSemanticsNodes().isEmpty() }
            val closedMs = mainClock.currentTime - leftAt
            assertTrue(closedMs >= 800, "preview must respect the 800 ms grace before closing (was ${closedMs}ms)")
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun nullOrThrowingPreviewFallsBackToActionAndSecondaryClickCopies() = runDesktopComposeUiTest(width = 900, height = 600) {
        val previous = Lang.current
        Lang.set("ru")
        val calls = mutableListOf<String>()
        val opened = mutableListOf<Pair<String, String>>()
        val copied = mutableListOf<String>()
        val deferred = CompletableDeferred<TrackArtist?>()
        var loaderMode by mutableStateOf("deferred")
        val song = Song("v-fallback", "Fallback Song", listOf("Ado", "Someone"), listOf("UC1", "UC2"))
        try {
            setContent {
                PreviewTestTheme {
                    val desktop = previewBindings(1L) { id ->
                        calls.add(id)
                        when (loaderMode) {
                            "null" -> null
                            "throw" -> throw IllegalStateException("offline")
                            else -> deferred.await()
                        }
                    }
                    CompositionLocalProvider(LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {})) {
                        Column(Modifier.width(500.dp).padding(20.dp)) {
                            ArtistLine(
                                song = song,
                                color = DarkX.onSurface,
                                onOpenArtist = { id, name -> opened.add(id to name) },
                                onCopy = { line -> copied.add(line) },
                                modifier = Modifier.testTag("artist-line"),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
            waitUntil(timeoutMillis = 3_000) { onAllNodesWithTag("artist-preview-action").fetchSemanticsNodes().isNotEmpty() }
            // Loading state keeps the simple action available as fallback.
            onNodeWithTag("artist-preview-action").assertIsDisplayed()
            assertEquals(listOf("UC2"), calls)
            deferred.complete(null)
            waitForIdle()
            onNodeWithTag("artist-preview-action").assertIsDisplayed()

            // Keyboard Enter on the focused fallback action opens the exact artist and dismisses the preview.
            onNodeWithTag("artist-preview-action").performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            onNodeWithTag("artist-preview-action").performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(listOf("UC2" to "Someone"), opened)
            onNodeWithTag("artist-preview").assertDoesNotExist()

            // Throwing injected preview never falls back to another loader; the action still works.
            runOnUiThread { loaderMode = "throw" }
            onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
            waitUntil(timeoutMillis = 3_000) { calls.size >= 2 }
            waitForIdle()
            onNodeWithTag("artist-preview-action").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf("UC2" to "Someone", "UC2" to "Someone"), opened)
            onNodeWithTag("artist-preview").assertDoesNotExist()

            // Right-click copies the line and never opens the artist or plays the row tap.
            onNodeWithTag("artist-line").performMouseInput { rightClick() }
            waitForIdle()
            assertEquals(listOf("Ado, Someone"), copied)
            assertEquals(2, opened.size)
            assertFalse(onAllNodesWithTag("artist-preview").fetchSemanticsNodes().isNotEmpty())
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun bothPanelsUseInjectedPreviewSkipLegacyFallbackAndRespectDownloadsContext() = runDesktopComposeUiTest(width = 500, height = 900) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, PreviewTestEngine())
        val reads = mutableMapOf<String, Int>()
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { id ->
                reads[id] = (reads[id] ?: 0) + 1
                TrackMedia(year = "1999")
            },
            writeLike = { _, _ -> true },
            signedIn = true,
        )
        val previewCalls = mutableListOf<String>()
        val injected = TrackArtist(
            portrait = null,
            description = "Injected artist bio",
            name = "Injected Name",
            audience = "2M listeners",
        )
        var song by mutableStateOf(Song("vid-panel-1", "Panel Song", listOf("Artist"), listOf("UC-old")))
        var ui by mutableStateOf(
            PlayerUi(
                queue = listOf(song), index = 0, load = Load.Idle,
                badge = "Opus 160",
                details = PlaybackDetails(AudioFormat(codec = "opus", container = "webm", itag = 251, kbps = 160, sampleRateHz = 48000)),
            ),
        )
        try {
            setContent {
                PreviewTestTheme {
                    val desktop = previewBindings(1L) { id ->
                        previewCalls.add(id)
                        injected
                    }
                    CompositionLocalProvider(
                        LocalTrackInteractions provides provider,
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            NowPlayingPane(
                                ui = ui,
                                player = player,
                                onOpenArtist = { _, _ -> },
                                onCopyText = null,
                                onSongLongPress = {},
                                compactArtwork = true,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            runBlocking { provider.awaitIdle() }
            waitForIdle()
            // Media is requested once by the panel; the artist preview is lazy (Info tab only).
            assertEquals(1, reads["vid-panel-1"])
            assertFalse("UC-old" in previewCalls, "artist preview must not load while the Info tab is closed")

            onNodeWithText("О треке").performClick()
            waitUntil(timeoutMillis = 3_000) { "UC-old" in previewCalls }
            waitForIdle()
            onNodeWithText("Injected artist bio").assertIsDisplayed()
            assertEquals(1, previewCalls.count { it == "UC-old" })

            // Repaired artist ids on the same videoId refetch the exact new id.
            runOnUiThread {
                song = song.copy(artistIds = listOf("UC-repaired"))
                ui = ui.copy(queue = listOf(song))
            }
            waitUntil(timeoutMillis = 3_000) { "UC-repaired" in previewCalls }
            waitForIdle()
            onNodeWithText("Injected artist bio").assertIsDisplayed()

            // Downloads playback: no automatic media or artist fetch; only cached fields are used.
            runOnUiThread {
                val localSong = Song("vid-local-1", "Local Song", listOf("Local Artist"), listOf("UC-local"))
                song = localSong
                ui = ui.copy(queue = listOf(localSong), index = 0, queueContext = "downloads")
            }
            waitForIdle()
            runBlocking { provider.awaitIdle() }
            waitForIdle()
            assertFalse("UC-local" in previewCalls, "downloads playback must not fetch artist previews")
            assertFalse("vid-local-1" in reads, "downloads playback must not automatically fetch media/likes")
        } finally {
            provider.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun expandedPanelUsesInjectedPreviewAndCachedFieldsOnLocalOnly() = runDesktopComposeUiTest(width = 700, height = 900) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, PreviewTestEngine())
        val reads = mutableMapOf<String, Int>()
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { id ->
                reads[id] = (reads[id] ?: 0) + 1
                TrackMedia(year = "1999")
            },
            writeLike = { _, _ -> true },
            signedIn = true,
        )
        val previewCalls = mutableListOf<String>()
        val injected = TrackArtist(
            portrait = null,
            description = "Expanded injected bio",
            name = "Expanded Artist",
            audience = "3M listeners",
        )
        var song by mutableStateOf(Song("vid-exp-1", "Expanded Song", listOf("Artist"), listOf("UC-exp")))
        var ui by mutableStateOf(
            PlayerUi(
                queue = listOf(song), index = 0, load = Load.Idle,
                badge = "Opus 160",
                details = PlaybackDetails(AudioFormat(codec = "opus", container = "webm", itag = 251, kbps = 160, sampleRateHz = 48000)),
            ),
        )
        try {
            setContent {
                PreviewTestTheme {
                    val desktop = previewBindings(1L) { id ->
                        previewCalls.add(id)
                        injected
                    }
                    CompositionLocalProvider(
                        LocalTrackInteractions provides provider,
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                        LocalChrome provides ChromeState(),
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            SharedTransitionLayout {
                                PlayerOverlay(
                                    ui = ui, player = player, expanded = true, bottom = 0.dp,
                                    chrome = ChromeState(), haze = rememberHazeState(),
                                    onExpand = {}, onCollapse = {},
                                    onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> },
                                    onCopyText = null, signedIn = true, onSignIn = null,
                                    onLikeChanged = {}, onOpenQueue = {},
                                    onAccountSettings = null,
                                )
                            }
                        }
                    }
                }
            }
            waitUntil(timeoutMillis = 3_000) { "UC-exp" in previewCalls }
            waitForIdle()
            runBlocking { provider.awaitIdle() }
            waitForIdle()
            assertEquals(1, previewCalls.count { it == "UC-exp" })
            assertEquals(1, reads["vid-exp-1"])
            onNodeWithText("О треке").performClick()
            waitForIdle()
            onNodeWithText("Expanded injected bio").assertIsDisplayed()
            onNodeWithText("1999").assertIsDisplayed()

            // Seed cached media once; downloads playback must reuse it without a new read or artist fetch.
            runOnUiThread { provider.requestLike("vid-exp-local") }
            waitUntil(timeoutMillis = 3_000) { reads["vid-exp-local"] == 1 }
            runBlocking { provider.awaitIdle() }
            // Downloads context: no new media/artist fetch, cached fields remain, no legacy preview fallback.
            runOnUiThread {
                val localSong = Song("vid-exp-local", "Expanded Local", listOf("Local Artist"), listOf("UC-exp-local"))
                song = localSong
                ui = ui.copy(queue = listOf(localSong), index = 0, queueContext = "downloads")
            }
            waitForIdle()
            runBlocking { provider.awaitIdle() }
            waitForIdle()
            assertFalse("UC-exp-local" in previewCalls, "expanded downloads playback must not fetch previews")
            assertEquals(1, reads["vid-exp-local"], "expanded downloads playback must only use cached media")
            onAllNodesWithText("Expanded injected bio").assertCountEquals(0)
            onNodeWithText("1999").assertIsDisplayed()
        } finally {
            provider.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }
}

private class PreviewTestEngine : AudioEngine {
    override val version: String = "preview-test"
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

@Composable
private fun PreviewTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
