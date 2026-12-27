package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.chrisbanes.haze.rememberHazeState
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
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TrackRowLikeSyncTest {

    @Test
    fun rowPaneAndExpandedPlayerShareLike() = runDesktopComposeUiTest(width = 1600, height = 1000) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val yt = InnerTube(http)
        val player = Player(yt, http, LikeTestEngine())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val reads = mutableMapOf<String, Int>()
        val writes = mutableListOf<Pair<String, Boolean>>()
        val invalidations = mutableListOf<String>()
        val notices = mutableListOf<String>()
        var writeDeferred = CompletableDeferred<Boolean>()
        val interactions = TrackInteractions(
            scope = scope,
            readMedia = { id ->
                reads[id] = (reads[id] ?: 0) + 1
                TrackMedia(liked = false)
            },
            writeLike = { id, liked ->
                writes.add(id to liked)
                writeDeferred.await()
            },
            onNotice = { notices.add(it) },
            onLibraryInvalidated = { invalidations.add("library") },
            signedIn = true,
        )
        val song = Song("vid-shared", "Shared Track", listOf("Artist"), emptyList(), durationMs = 180_000)
        val ui = PlayerUi(queue = listOf(song), index = 0, wantPlay = false, playing = false, volume = 0.7f)
        try {
            setContent {
                LikeTestTheme {
                    CompositionLocalProvider(
                        LocalTrackInteractions provides interactions,
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.MEDIUM,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        Row(Modifier.fillMaxSize()) {
                            Column(Modifier.width(360.dp).fillMaxHeight()) {
                                Box(Modifier.fillMaxWidth().height(64.dp).testTag("row-1")) {
                                    TrackRow(n = 1, song = song, current = true, onLongPress = {}) {}
                                }
                                Box(Modifier.fillMaxWidth().height(64.dp).testTag("row-2")) {
                                    TrackRow(n = 2, song = song, current = true, onLongPress = {}) {}
                                }
                            }
                            Box(Modifier.width(380.dp).fillMaxHeight()) {
                                NowPlayingPane(
                                    ui = ui,
                                    player = player,
                                    onOpenArtist = { _, _ -> },
                                    onCopyText = null,
                                    onSongLongPress = {},
                                    signedIn = true,
                                    compactArtwork = true,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            }
                            Box(Modifier.width(500.dp).fillMaxHeight()) {
                                androidx.compose.animation.SharedTransitionLayout {
                                    PlayerOverlay(
                                        ui = ui,
                                        player = player,
                                        expanded = true,
                                        bottom = 0.dp,
                                        chrome = ChromeState(),
                                        haze = rememberHazeState(),
                                        onExpand = {},
                                        onCollapse = {},
                                        onOpenArtist = { _, _ -> },
                                        onOpenAlbum = { _, _ -> },
                                        onCopyText = null,
                                        signedIn = true,
                                        onSignIn = null,
                                        onLikeChanged = {},
                                        onOpenQueue = {},
                                        capabilities = null,
                                        onSongContextMenu = null,
                                        onAccountSettings = null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            waitForIdle()
            runBlocking { interactions.awaitIdle() }
            waitForIdle()

            // Panels and both rows share one deduplicated read.
            assertEquals(1, reads["vid-shared"])
            assertFalse(interactions.likeState("vid-shared").liked == true)
            // Two rows + side pane title + side pane queue row + expanded player title.
            onAllNodesWithText("Shared Track", useUnmergedTree = true).assertCountEquals(5)
            onNodeWithTag("side-pane-like").assertIsDisplayed()
            // Both panels show the unknown/not-liked outline state, not a stale fallback.
            assertTrue(
                onAllNodesWithTag("track-like").fetchSemanticsNodes().isNotEmpty(),
                "panels must expose the track-like heart even before the liked state is known",
            )

            // Hovering the first row reveals its heart next to trailing; click it.
            onNodeWithTag("row-1").performMouseInput { moveTo(center) }
            waitForIdle()
            onAllNodesWithTag("track-like").assertCountEquals(2) // row-1 + expanded player
            // Click the row heart (first track-like in composition order).
            onAllNodesWithTag("track-like")[0].performClick()
            waitForIdle()

            // Optimistic write: every copy updates immediately and a second click is blocked while pending.
            assertEquals(listOf("vid-shared" to true), writes)
            assertTrue(interactions.likeState("vid-shared").liked == true)
            assertTrue(interactions.likeState("vid-shared").pending)
            // Both rows, the side-pane queue row and the expanded player copy all show the known true state.
            onAllNodesWithTag("track-like").assertCountEquals(4)
            assertTrue(
                onAllNodesWithContentDescription("Убрать из понравившихся").fetchSemanticsNodes().isNotEmpty(),
                "filled hearts describe Remove from liked across copies",
            )
            // Pending blocks another request from any copy.
            onNodeWithTag("side-pane-like").performClick()
            waitForIdle()
            assertEquals(1, writes.size)

            // Success invalidates the library once; all copies stay liked.
            writeDeferred.complete(true)
            waitForIdle()
            assertEquals(1, invalidations.size)
            assertTrue(interactions.likeState("vid-shared").liked == true)
            assertFalse(interactions.likeState("vid-shared").pending)
            assertEquals(1, reads["vid-shared"])

            // Unlike from the side pane: same shared state, optimistic then confirmed.
            writeDeferred = CompletableDeferred()
            onNodeWithTag("side-pane-like").performClick()
            waitForIdle()
            assertEquals(listOf("vid-shared" to true, "vid-shared" to false), writes)
            assertFalse(interactions.likeState("vid-shared").liked == true)
            assertTrue(interactions.likeState("vid-shared").pending)
            // Pending keeps every copy's heart visible until the write settles.
            onAllNodesWithTag("track-like").assertCountEquals(4)
            writeDeferred.complete(true)
            waitForIdle()
            assertEquals(2, invalidations.size)
            assertEquals(emptyList(), notices)
            assertFalse(interactions.likeState("vid-shared").liked == true)
            assertFalse(interactions.likeState("vid-shared").pending)
            // Known false collapses both rows and the queue row; only the expanded player heart remains tagged.
            onAllNodesWithTag("track-like").assertCountEquals(1)
        } finally {
            interactions.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun failureRollsBackOnceAndLateReadLoses() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val notices = mutableListOf<String>()
        val writes = mutableListOf<Pair<String, Boolean>>()
        var invalidations = 0
        var readAttempts = 0
        var readShouldFail = true
        val lateRead = CompletableDeferred<TrackMedia>()
        val writeResults = ArrayDeque<Boolean>()
        lateinit var interactions: TrackInteractions
        interactions = TrackInteractions(
            scope = scope,
            readMedia = { id ->
                readAttempts++
                if (readShouldFail) throw IllegalStateException("offline")
                if (readAttempts >= 3) lateRead.await() else TrackMedia(liked = false)
            },
            writeLike = { id, liked ->
                writes.add(id to liked)
                writeResults.removeFirstOrNull() ?: true
            },
            onNotice = { notices.add(it) },
            onLibraryInvalidated = { invalidations++ },
            signedIn = true,
        )
        try {
            // A failed read keeps the state unknown (never false) and gives no toast.
            interactions.requestLike("id-a")
            runBlocking { interactions.awaitIdle() }
            assertNull(interactions.likeState("id-a").liked)
            assertTrue(notices.isEmpty())
            assertEquals(1, readAttempts)

            // Retry succeeds with "not liked"; reference state becomes known.
            readShouldFail = false
            interactions.requestLike("id-a")
            runBlocking { interactions.awaitIdle() }
            assertEquals(false, interactions.likeState("id-a").liked)
            assertEquals(2, readAttempts)

            // Failed write: optimistic true shown then rolled back, one POST, one notice.
            writeResults.addLast(false)
            interactions.toggleLike("id-a")
            runBlocking { interactions.awaitIdle() }
            assertEquals(listOf("id-a" to true), writes)
            assertEquals(false, interactions.likeState("id-a").liked)
            assertFalse(interactions.likeState("id-a").pending)
            assertEquals(1, notices.size)
            assertEquals("Не удалось изменить отметку", notices.single())
            assertEquals(0, invalidations)

            // Retry succeeds: a second POST, library invalidated once, no extra notice.
            writeResults.addLast(true)
            interactions.toggleLike("id-a")
            runBlocking { interactions.awaitIdle() }
            assertEquals(listOf("id-a" to true, "id-a" to true), writes)
            assertEquals(true, interactions.likeState("id-a").liked)
            assertEquals(1, notices.size)
            assertEquals(1, invalidations)

            // Late GET: start a slow refresh, then commit an unlike before it completes.
            interactions.refreshLike("id-a")
            assertEquals(3, readAttempts)
            interactions.toggleLike("id-a")
            assertEquals(false, interactions.likeState("id-a").liked)
            assertEquals(2, invalidations)
            lateRead.complete(TrackMedia(liked = true)) // stale value from before the user's choice
            runBlocking { interactions.awaitIdle() }
            // The late GET must not resurrect the old like mark.
            assertEquals(false, interactions.likeState("id-a").liked)
            assertEquals(2, invalidations)
            assertEquals(1, notices.size)
            assertEquals(3, writes.size)
        } finally {
            interactions.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun logoutDropsPendingResultAndQueueRemoveSurvives() {
        // --- Session isolation: closing the previous session drops its pending write and never toasts ---
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val oldNotices = mutableListOf<String>()
        val oldInvalidations = mutableListOf<Unit>()
        var oldWrites = 0
        val pendingWrite = CompletableDeferred<Boolean>()
        val oldSession = TrackInteractions(
            scope = scope,
            readMedia = { TrackMedia(liked = false) },
            writeLike = { _, _ -> oldWrites++; pendingWrite.await() },
            onNotice = { oldNotices.add(it) },
            onLibraryInvalidated = { oldInvalidations.add(Unit) },
            signedIn = true,
        )
        oldSession.requestLike("track-1")
        runBlocking { oldSession.awaitIdle() }
        oldSession.toggleLike("track-1")
        assertEquals(1, oldWrites)
        assertTrue(oldSession.likeState("track-1").pending)
        // Logout / 401 / session replacement closes the old instance.
        oldSession.close()
        pendingWrite.complete(false)
        runBlocking { oldSession.awaitIdle() }
        assertTrue(oldNotices.isEmpty(), "a cancelled previous session must not show an error")
        assertTrue(oldInvalidations.isEmpty())
        assertNull(oldSession.likeState("track-1").liked)
        val newSession = TrackInteractions(
            scope = scope,
            readMedia = { TrackMedia(liked = false) },
            writeLike = { _, _ -> true },
            onNotice = { error("new session must stay clean") },
            signedIn = true,
        )
        try {
            newSession.requestLike("track-1")
            runBlocking { newSession.awaitIdle() }
            assertEquals(false, newSession.likeState("track-1").liked)
            assertFalse(newSession.likeState("track-1").pending)
        } finally {
            newSession.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }

        // --- QueueContent keeps index-based removal with duplicate video ids and trailing actions ---
        runDesktopComposeUiTest(width = 900, height = 800) {
            val http = HttpClient().apply { close() }
            val player = Player(InnerTube(http), http, LikeTestEngine())
            val queueProvider = TrackInteractions(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
                readMedia = { TrackMedia(liked = false) },
                writeLike = { _, _ -> true },
                signedIn = true,
            )
            try {
                val songs = listOf(
                    Song("dup-id", "First Dup", listOf("A")),
                    Song("dup-id", "Second Dup", listOf("B")),
                    Song("other-id", "Other Track", listOf("C")),
                )
                player.playQueue(songs, 0)
                waitUntil(timeoutMillis = 5_000) { player.ui.value.queue.size == 3 }
                setContent {
                    LikeTestTheme {
                        CompositionLocalProvider(LocalTrackInteractions provides queueProvider) {
                            val liveUi by player.ui.collectAsStateWithLifecycle()
                            QueueContent(
                                ui = liveUi,
                                player = player,
                                modifier = Modifier.width(500.dp).fillMaxHeight(),
                                listModifier = Modifier.fillMaxWidth().height(400.dp),
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("First Dup").assertIsDisplayed()
                onNodeWithText("Second Dup").assertIsDisplayed()
                onNodeWithText("Other Track").assertIsDisplayed()
                // Two removable rows (index 1 and 2), each keeps its trailing Remove action.
                onAllNodesWithContentDescription("Удалить").assertCountEquals(2)

                // Remove the middle row by index; duplicate videoId duplicates stay addressable.
                onAllNodesWithContentDescription("Удалить")[0].performClick()
                waitUntil(timeoutMillis = 5_000) { player.ui.value.queue.size == 2 }
                waitForIdle()
                val remaining = player.ui.value.queue.map { it.title }
                assertEquals(listOf("First Dup", "Other Track"), remaining)
                onAllNodesWithText("Second Dup").assertCountEquals(0)
                onNodeWithText("First Dup").assertIsDisplayed()
                onNodeWithText("Other Track").assertIsDisplayed()
                // Only one non-current row remains.
                onAllNodesWithContentDescription("Удалить").assertCountEquals(1)
            } finally {
                queueProvider.close()
                runBlocking { player.shutdown() }
                http.close()
            }
        }
    }
}

private class LikeTestEngine : AudioEngine {
    override val version: String = "like-test"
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
private fun LikeTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
