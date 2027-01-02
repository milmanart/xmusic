package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.HomeFeed
import win.milmanart.xmusic.innertube.HomeFilter
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.SearchResults
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.personalization.HomeRecommendationUi
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SearchAndTrackUxTest {

    @Test
    fun topVideoUsesUnicodeAndSixtyPercentOnlyInAll() = runDesktopComposeUiTest(width = 900, height = 1400) {
        val previous = Lang.current
        Lang.set("ru")
        // Pure rule: Unicode normalization, containment, 3/5 vs 2/5 tokens, empty strings.
        val cyrillic = Song("v0", "Привет мир сегодня")
        assertTrue(promoteVideos("привет мир", emptyList()).not())
        assertTrue(promoteVideos("привет мир", listOf(cyrillic)))
        assertTrue(promoteVideos("ПРИВЕТ, МИР!!!", listOf(cyrillic)))
        assertFalse(promoteVideos("", listOf(cyrillic)))
        assertFalse(promoteVideos("привет", listOf(Song("v0", "   "))))
        assertFalse(promoteVideos("привет", listOf(Song("v0", ""))))
        assertFalse(promoteVideos("", listOf(Song("v0", ""))))
        val fiveTokens = "alpha beta gamma delta epsilon"
        assertTrue(promoteVideos(fiveTokens, listOf(Song("v1", "alpha beta gamma")))) // 3/5 >= ceil(0.6*5)=3
        assertTrue(promoteVideos(fiveTokens, listOf(Song("v1", "Alpha, BETA gamma!"))))
        assertFalse(promoteVideos(fiveTokens, listOf(Song("v1", "alpha beta zeta")))) // 2/5 < 3, no containment
        // Short tokens (<= 2 chars) are not part of N.
        assertTrue(promoteVideos("go alpha to beta up", listOf(Song("v1", "alpha beta"))))
        // Only the first video is considered.
        assertTrue(promoteVideos("no-match", listOf(Song("v1", "completely different"), Song("v2", "no-match"))).not())

        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, SearchTestEngine())
        val video = Song("vidvidvid1", "Alpha Beta Gamma", listOf("VidArtist"), listOf("UCV"), durationMs = 200_000)
        val video2 = Song("vidvidvid2", "Second Video", listOf("VidArtist2"), durationMs = 100_000)
        val song = Song("song1234567", "Songsong", listOf("Artist"), listOf("UCS"), durationMs = 180_000)
        val cache = PageCache().apply {
            query = fiveTokens
            search = SearchResults(
                query = fiveTokens,
                songs = listOf(song),
                albums = emptyList(),
                playlists = emptyList(),
                videos = listOf(video, video2),
                artists = emptyList(),
            )
            searchFilter = SearchFilter.ALL
        }
        try {
            setContent {
                TestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SearchPage(cache, InnerTube(http), player, PlayerUi(), {}, { _, _ -> })
                    }
                }
            }
            waitForIdle()

            val titles = onAllNodesWithTag("track-title", useUnmergedTree = true)
            val firstTitle = titles[0].fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].first().text
            assertEquals("Alpha Beta Gamma", firstTitle, "Videos section should be promoted ahead of Songs in ALL")
            val secondTitle = titles[1].fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].first().text
            assertEquals("Second Video", secondTitle, "Order inside Videos must stay unchanged")
            val thirdTitle = titles[2].fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].first().text
            assertEquals("Songsong", thirdTitle, "Songs keep their own order after Videos")

            // Clicking the promoted video still plays the original video item with SEARCH meta.
            onNodeWithText("Alpha Beta Gamma").performClick()
            waitUntil(timeoutMillis = 3_000) { player.ui.value.current?.videoId == video.videoId }

            // Other filters are not reordered: Songs shows only songs, Videos shows only videos.
            runOnUiThread { cache.searchFilter = SearchFilter.SONGS }
            waitForIdle()
            onAllNodesWithTag("track-title", useUnmergedTree = true).assertCountEquals(1)
            runOnUiThread { cache.searchFilter = SearchFilter.VIDEOS }
            waitForIdle()
            onAllNodesWithTag("track-title", useUnmergedTree = true).assertCountEquals(2)

            // Back to ALL re-applies promotion.
            runOnUiThread { cache.searchFilter = SearchFilter.ALL }
            waitForIdle()
            onAllNodesWithTag("track-title", useUnmergedTree = true).assertCountEquals(3)
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun secondaryClickOpensOnceWithoutPlay() = runDesktopComposeUiTest(width = 800, height = 600) {
        var rowLong = 0
        var rowClick = 0
        var tileLong = 0
        var tileClick = 0
        val song = Song("vid12345678", "Secondary Song", listOf("A"), listOf("UC1"))
        setContent {
            TestTheme {
                Column(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxWidth()) {
                        TrackRow(n = 1, song = song, current = false, onLongPress = { rowLong++ }) { rowClick++ }
                    }
                    Box(Modifier.size(200.dp, 220.dp)) {
                        TileCard(
                            tile = Tile(Tile.Kind.ALBUM, "MPREb_album", "Album Tile", "Artist", null),
                            onLongPress = { tileLong++ },
                        ) { tileClick++ }
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithText("Secondary Song").performMouseInput { rightClick() }
        waitForIdle()
        assertEquals(1, rowLong)
        assertEquals(0, rowClick, "secondary click must not play")

        onNodeWithText("Album Tile").performMouseInput { rightClick() }
        waitForIdle()
        assertEquals(1, tileLong)
        assertEquals(0, tileClick, "secondary click must not open the tile")

        // Primary clicks still work.
        onNodeWithText("Secondary Song").performClick()
        waitForIdle()
        assertEquals(1, rowClick)
        onNodeWithText("Album Tile").performClick()
        waitForIdle()
        assertEquals(1, tileClick)
    }

    @Test
    fun hoverCancelsForReusedOfflineAndRemoteRows() = runDesktopComposeUiTest(width = 900, height = 800) {
        val guardChecks = mutableListOf<String>()
        val warmed = mutableListOf<String>()
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { TrackMedia(liked = false) },
            writeLike = { _, _ -> true },
            warm = { id -> warmed.add(id) },
            signedIn = true,
            warmAllowed = { id ->
                guardChecks.add(id)
                id != "vid-remote"
            },
        )
        try {
            var mainSong by mutableStateOf(Song("vid-a", "Track A"))
            setContent {
                TestTheme {
                    CompositionLocalProvider(LocalTrackInteractions provides provider) {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxWidth().height(64.dp)) {
                                TrackRow(n = 1, song = mainSong, current = false, warmEnabled = true) {}
                            }
                            Box(Modifier.fillMaxWidth().height(64.dp)) {
                                TrackRow(
                                    n = 2,
                                    song = Song("vid-offline", "Offline Track"),
                                    current = false,
                                    warmEnabled = false,
                                ) {}
                            }
                            Box(Modifier.fillMaxWidth().height(64.dp)) {
                                TrackRow(
                                    n = 3,
                                    song = Song("vid-remote", "Remote Track"),
                                    current = false,
                                    warmEnabled = true,
                                ) {}
                            }
                        }
                    }
                }
            }
            waitForIdle()

            // Offline row has no hover warm timer; remote row waits the 230 ms hover and is rejected by the guard.
            onNodeWithText("Offline Track").performMouseInput { moveTo(Offset(width * 0.5f, height * 0.5f)) }
            onNodeWithText("Remote Track").performMouseInput { moveTo(Offset(width * 0.5f, height * 0.5f)) }
            waitUntil(timeoutMillis = 2_500) { "vid-remote" in guardChecks }
            assertFalse("vid-offline" in guardChecks, "offline row must not schedule a warm request")
            assertTrue(warmed.isEmpty(), "remote playback guard must reject the warm")

            // Reusing the hovered row for another song cancels the old delay and warms only the new id, once.
            onNodeWithText("Track A").performMouseInput { moveTo(Offset(width * 0.5f, height * 0.5f)) }
            runOnUiThread { mainSong = Song("vid-b", "Track B") }
            waitUntil(timeoutMillis = 2_500) { "vid-b" in warmed }
            assertFalse("vid-a" in guardChecks, "reused row must cancel the previous warm delay")
            assertEquals(listOf("vid-b"), warmed)
        } finally {
            provider.close()
        }
    }

    @Test
    fun artistHoverKeepsSpanTarget() = runDesktopComposeUiTest(width = 800, height = 500) {
        val opened = mutableListOf<Pair<String, String>>()
        val song = Song("v", "Title", listOf("Ado", "Someone"), listOf("UC1", ""))
        setContent {
            TestTheme {
                Column(Modifier.fillMaxSize()) {
                    ArtistLine(
                        song = song,
                        color = DarkX.onSurface,
                        onOpenArtist = { id, name -> opened.add(id to name) },
                        modifier = Modifier.testTag("artist-line"),
                    )
                }
            }
        }
        waitForIdle()

        // Hover the second artist: after the 230 ms delay the preview names that span, not the first one.
        onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
        waitUntil(timeoutMillis = 4_000) {
            onAllNodesWithText("Someone", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithText("Someone", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("artist-preview-action").assertIsDisplayed()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitForIdle()
        onNodeWithTag("artist-preview").assertDoesNotExist()
        assertEquals(listOf("" to "Someone"), opened, "blank artist id keeps the name for lookup")

        // Move to the first artist: preview updates and opens with that span's own id/name.
        onNodeWithTag("artist-line").performMouseInput { moveTo(Offset(width * 0.08f, height * 0.5f)) }
        waitUntil(timeoutMillis = 4_000) {
            onAllNodesWithText("Ado", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("artist-preview-action").assertIsDisplayed()
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitForIdle()
        assertEquals(listOf("" to "Someone", "UC1" to "Ado"), opened)
    }

    @Test
    fun artistHoverPreviewIsReachableByMouse() = runDesktopComposeUiTest(width = 800, height = 500) {
        val opened = mutableListOf<Pair<String, String>>()
        val song = Song("v", "Title", listOf("Ado", "Someone"), listOf("UC1", "UC2"))
        setContent {
            TestTheme {
                Column(Modifier.fillMaxSize()) {
                    ArtistLine(
                        song = song,
                        color = DarkX.onSurface,
                        onOpenArtist = { id, name -> opened.add(id to name) },
                        modifier = Modifier.testTag("artist-line"),
                    )
                }
            }
        }
        waitForIdle()

        // Hover the second artist and wait for the preview pill after the 230 ms delay.
        onNodeWithTag("artist-line").performMouseInput { moveTo(center) }
        waitUntil(timeoutMillis = 4_000) {
            onAllNodesWithTag("artist-preview").fetchSemanticsNodes().isNotEmpty()
        }
        onNodeWithTag("artist-preview").assertIsDisplayed()

        // The pointer leaves the text while travelling to the pill (hoveredIdx becomes -1):
        // the pill must stay during the grace period instead of vanishing with the text exit.
        onNodeWithTag("artist-line").performMouseInput { exit() }
        waitForIdle()
        onNodeWithTag("artist-preview").assertIsDisplayed()
        onNodeWithTag("artist-preview-action").assertIsDisplayed()

        // Real mouse press/release on the action opens the artist and dismisses the pill.
        onNodeWithTag("artist-preview-action").performMouseInput {
            moveTo(center)
            press(MouseButton.Primary)
            release(MouseButton.Primary)
        }
        waitForIdle()
        onNodeWithTag("artist-preview").assertDoesNotExist()
        assertEquals(listOf("UC2" to "Someone"), opened)
    }

    @Test
    fun samePredictionNewMoodsRerankWithoutSecondImpression() = runDesktopComposeUiTest(width = 1000, height = 900) {
        val previous = Lang.current
        Lang.set("en")
        val http = HttpClient().apply { close() }
        try {
            val cache = PageCache().apply {
                publicHome = HomeFeed(
                    shelves = emptyList(),
                    filters = listOf(
                        HomeFilter("Relax", "p-relax"),
                        HomeFilter("Workout", "p-workout"),
                        HomeFilter("Sleep", "p-sleep"),
                    ),
                    continuation = null,
                    visitor = null,
                )
            }
            val first = HomeRecommendationUi(
                predictionId = "pred-1",
                ready = true,
                sessionId = "ses-1",
                moodProbs = mapOf("relax" to 0.9, "workout" to 0.05, "sleep" to 0.05),
            )
            var rec by mutableStateOf(first)
            val impressions = mutableListOf<Pair<String, List<Pair<String, Int>>>>()
            setContent {
                TestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                    ) {
                        HomePage(
                            cache = cache,
                            yt = InnerTube(http),
                            ytSignedIn = false,
                            open = {},
                            onPlay = {},
                            homeRec = rec,
                            onMoodChipsVisible = { sid, items -> impressions.add(sid to items) },
                        )
                    }
                }
            }
            waitForIdle()
            waitUntil(timeoutMillis = 4_000) { impressions.isNotEmpty() }
            assertTrue(cache.rankedFilters.isNotEmpty())
            assertEquals("pred-1", cache.lastFilterRankLoggedPredId)
            val relaxFirst = onNodeWithText("Relax").getUnclippedBoundsInRoot().left
            val workoutFirst = onNodeWithText("Workout").getUnclippedBoundsInRoot().left
            assertTrue(relaxFirst < workoutFirst, "initial order follows first mood map")

            // Same predictionId and sessionId, only moodProbs changed: ranking must recompute.
            runOnUiThread {
                rec = rec.copy(moodProbs = mapOf("sleep" to 0.9, "workout" to 0.05, "relax" to 0.05))
            }
            waitUntil(timeoutMillis = 3_000) { cache.rankedFiltersMoodProbs["sleep"] == 0.9 }
            waitForIdle()
            val sleepAfter = onNodeWithText("Sleep").getUnclippedBoundsInRoot().left
            val relaxAfter = onNodeWithText("Relax").getUnclippedBoundsInRoot().left
            assertTrue(sleepAfter < relaxAfter, "new moodProbs at the same predictionId must reorder filters")
            assertEquals("pred-1", rec.predictionId)
            // Chips already reported for this session/prediction are not reported a second time.
            assertEquals(1, impressions.size)
            assertEquals("ses-1", impressions.first().first)
        } finally {
            http.close()
            Lang.set(previous)
        }
    }
    private class FakeHomeTube : InnerTube(HttpClient().apply { close() }) {
        val calls = mutableListOf<Boolean>()
        var fail = false
        var gate: CompletableDeferred<Unit>? = null
        override suspend fun home(personalized: Boolean, filter: HomeFilter?): HomeFeed {
            calls.add(personalized)
            gate?.await()
            if (fail) throw IllegalStateException("personal home unavailable")
            val title = if (personalized) "Personal Mix" else "Public Mix"
            return HomeFeed(
                shelves = listOf(
                    Shelf(
                        title = if (personalized) "For you" else "Public",
                        tiles = listOf(Tile(Tile.Kind.PLAYLIST, "pl-$personalized", title, "sub", null)),
                    ),
                ),
                filters = emptyList(),
                continuation = null,
                visitor = null,
            )
        }
    }

    private fun publicHomeFeed(): HomeFeed = HomeFeed(
        shelves = listOf(
            Shelf("Public", listOf(Tile(Tile.Kind.PLAYLIST, "pl-public", "Public Mix", "sub", null))),
        ),
        filters = emptyList(),
        continuation = null,
        visitor = null,
    )

    @Test
    fun signedInHomeLoadsPersonalizedAndNeverShowsCachedPublicFeed() = runDesktopComposeUiTest(width = 1000, height = 1200) {
        val previous = Lang.current
        Lang.set("en")
        try {
            val tube = FakeHomeTube().apply { setCookie("SAPISID=1; __Secure-3PAPISID=2") }
            val gate = CompletableDeferred<Unit>()
            tube.gate = gate
            val cache = PageCache().apply { publicHome = publicHomeFeed() }
            setContent {
                TestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                    ) {
                        HomePage(cache = cache, yt = tube, ytSignedIn = true, open = {}, onPlay = {})
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { tube.calls.isNotEmpty() }
            assertEquals(listOf(true), tube.calls, "signed-in home must request only personalized=true")
            onNodeWithTag("home-loading").assertIsDisplayed()
            onAllNodesWithText("Public Mix").assertCountEquals(0)
            gate.complete(Unit)
            waitUntil(timeoutMillis = 5_000) { cache.home != null }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Personal Mix").fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("Public Mix").assertCountEquals(0)
            assertTrue(tube.calls.all { it }, "no public home request while signed in")
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun personalHomeErrorShowsRetryWithoutSilentPublicFallback() = runDesktopComposeUiTest(width = 1000, height = 1200) {
        val previous = Lang.current
        Lang.set("en")
        try {
            val tube = FakeHomeTube().apply {
                setCookie("SAPISID=1; __Secure-3PAPISID=2")
                fail = true
            }
            val cache = PageCache().apply { publicHome = publicHomeFeed() }
            setContent {
                TestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                    ) {
                        HomePage(cache = cache, yt = tube, ytSignedIn = true, open = {}, onPlay = {})
                    }
                }
            }
            waitUntil(timeoutMillis = 5_000) { cache.homeError != null }
            onNodeWithTag("home-personal-error").assertIsDisplayed()
            onNodeWithTag("home-personal-retry").assertIsDisplayed()
            onAllNodesWithText("Public Mix").assertCountEquals(0)
            tube.fail = false
            onNodeWithTag("home-personal-retry").performClick()
            waitUntil(timeoutMillis = 5_000) { cache.home != null && cache.homeError == null }
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithText("Personal Mix").fetchSemanticsNodes().isNotEmpty()
            }
            onAllNodesWithText("Public Mix").assertCountEquals(0)
            assertTrue(tube.calls.all { it }, "error/retry path never requests public home")
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun connectLinkedWithoutYoutubeShowsContinueSignInInsteadOfPublicFeed() = runDesktopComposeUiTest(width = 1000, height = 1200) {
        val previous = Lang.current
        Lang.set("en")
        try {
            val tube = FakeHomeTube()
            val cache = PageCache().apply { publicHome = publicHomeFeed() }
            var continueClicks = 0
            setContent {
                TestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                    ) {
                        HomePage(
                            cache = cache,
                            yt = tube,
                            ytSignedIn = false,
                            open = {},
                            onPlay = {},
                            connectLinked = true,
                            onContinueSignIn = { continueClicks++ },
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("home-continue-youtube-signin").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, continueClicks)
            onAllNodesWithText("Public Mix").assertCountEquals(0)
            assertTrue(tube.calls.isEmpty(), "connected-but-no-YouTube state must not load public feed")
            // Session reset drops cached public/personal feeds and the personal error.
            cache.homeError = "x"
            cache.resetForSession()
            assertEquals(null, cache.home)
            assertEquals(null, cache.publicHome)
            assertEquals(null, cache.homeError)
        } finally {
            Lang.set(previous)
        }
    }
}

private class SearchTestEngine : AudioEngine {
    override val version: String = "search-test"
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
private fun TestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
