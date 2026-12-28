package win.milmanart.xmusic.ui

import androidx.compose.animation.SharedTransitionLayout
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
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
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.PlaybackDetails
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class TrackRepairUiTest {

    @Test
    fun staleGetDuringPostSuccessNeverOverwritesCommittedLike() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var invalidations = 0
        var notices = 0
        val writeGate = CompletableDeferred<Boolean>()
        val initial = CompletableDeferred<TrackMedia>()
        val during = CompletableDeferred<TrackMedia>()
        val reads = ArrayDeque(listOf(initial, during))
        val interactions = TrackInteractions(
            scope = scope,
            readMedia = { reads.removeFirst().await() },
            writeLike = { _, _ -> writeGate.await() },
            onNotice = { notices++ },
            onLibraryInvalidated = { invalidations++ },
            signedIn = true,
        )
        try {
            interactions.requestLike("vid-during")
            initial.complete(TrackMedia(liked = false, clipId = "clip-old"))
            interactions.awaitIdle()
            assertEquals(false, interactions.likeState("vid-during").liked)

            // Optimistic write starts (pending, revision 1).
            interactions.toggleLike("vid-during")
            assertEquals(true, interactions.likeState("vid-during").liked)
            assertTrue(interactions.likeState("vid-during").pending)
            assertEquals(1L, interactions.likeState("vid-during").revision)

            // A GET starts while the write is pending; its startRevision equals the current revision.
            interactions.refreshLike("vid-during")
            // Write commits first (success keeps the same revision, only pending flips).
            writeGate.complete(true)
            assertEquals(true, interactions.likeState("vid-during").liked)
            assertFalse(interactions.likeState("vid-during").pending)
            assertEquals(1, invalidations)

            // The stale GET completes after the commit with an old liked=false value and new metadata.
            during.complete(TrackMedia(liked = false, clipId = "clip-new", year = "2020"))
            interactions.awaitIdle()
            assertEquals(true, interactions.likeState("vid-during").liked, "stale GET must not undo committed like")
            assertFalse(interactions.likeState("vid-during").pending)
            assertEquals("clip-new", interactions.media("vid-during")?.clipId, "non-like metadata still attaches")
            assertEquals("2020", interactions.media("vid-during")?.year)
            assertEquals(true, interactions.media("vid-during")?.liked)
            assertEquals(1, invalidations, "a read never invalidates the library")
            assertEquals(0, notices)
        } finally {
            interactions.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun staleGetDuringRollbackKeepsRolledBackLike() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var invalidations = 0
        val notices = mutableListOf<String>()
        val writeGate = CompletableDeferred<Boolean>()
        val initial = CompletableDeferred<TrackMedia>()
        val during = CompletableDeferred<TrackMedia>()
        val reads = ArrayDeque(listOf(initial, during))
        val interactions = TrackInteractions(
            scope = scope,
            readMedia = { reads.removeFirst().await() },
            writeLike = { _, _ -> writeGate.await() },
            onNotice = { notices.add(it) },
            onLibraryInvalidated = { invalidations++ },
            signedIn = true,
        )
        try {
            interactions.requestLike("vid-rollback")
            initial.complete(TrackMedia(liked = false, clipId = "clip-old"))
            interactions.awaitIdle()
            interactions.toggleLike("vid-rollback")
            assertTrue(interactions.likeState("vid-rollback").pending)
            interactions.refreshLike("vid-rollback")
            // Write fails: optimistic true rolls back to false and bumps the revision.
            writeGate.complete(false)
            assertEquals(false, interactions.likeState("vid-rollback").liked)
            assertFalse(interactions.likeState("vid-rollback").pending)
            assertEquals(2L, interactions.likeState("vid-rollback").revision)
            assertEquals(0, invalidations)
            assertEquals(1, notices.size)

            // The GET started during the pending write returns stale liked=true; it must not flip the mark.
            during.complete(TrackMedia(liked = true, clipId = "clip-rollback"))
            interactions.awaitIdle()
            assertEquals(false, interactions.likeState("vid-rollback").liked)
            assertEquals("clip-rollback", interactions.media("vid-rollback")?.clipId)
            assertEquals(false, interactions.media("vid-rollback")?.liked)
            assertEquals(0, invalidations, "failed write invalidates no list")
            assertEquals(1, notices.size)
        } finally {
            interactions.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun staleGetStartedBeforePostNeverOverwritesOptimisticLike() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var invalidations = 0
        var notices = 0
        val writeGate = CompletableDeferred<Boolean>()
        val initial = CompletableDeferred<TrackMedia>()
        val beforePost = CompletableDeferred<TrackMedia>()
        val reads = ArrayDeque(listOf(initial, beforePost))
        val interactions = TrackInteractions(
            scope = scope,
            readMedia = { reads.removeFirst().await() },
            writeLike = { _, _ -> writeGate.await() },
            onNotice = { notices++ },
            onLibraryInvalidated = { invalidations++ },
            signedIn = true,
        )
        try {
            interactions.requestLike("vid-before")
            initial.complete(TrackMedia(liked = false))
            interactions.awaitIdle()
            // GET starts before the POST (revision 0, pending false).
            interactions.refreshLike("vid-before")
            interactions.toggleLike("vid-before")
            assertEquals(true, interactions.likeState("vid-before").liked)
            assertTrue(interactions.likeState("vid-before").pending)
            // GET completes while the POST is still pending: metadata only, optimistic state stays.
            beforePost.complete(TrackMedia(liked = false, clipId = "clip-before"))
            assertTrue(interactions.likeState("vid-before").pending)
            assertEquals(true, interactions.likeState("vid-before").liked)
            assertEquals("clip-before", interactions.media("vid-before")?.clipId)
            // POST succeeds; exactly one invalidation total.
            writeGate.complete(true)
            interactions.awaitIdle()
            assertEquals(true, interactions.likeState("vid-before").liked)
            assertFalse(interactions.likeState("vid-before").pending)
            assertEquals(1, invalidations)
            assertEquals(0, notices)
        } finally {
            interactions.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun readFailureKeepsUnknownAndInvalidatesNothing() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var invalidations = 0
        val notices = mutableListOf<String>()
        val interactions = TrackInteractions(
            scope = scope,
            readMedia = { throw IllegalStateException("offline") },
            writeLike = { _, _ -> false },
            onNotice = { notices.add(it) },
            onLibraryInvalidated = { invalidations++ },
            signedIn = true,
        )
        try {
            interactions.requestLike("vid-fail")
            interactions.awaitIdle()
            assertNull(interactions.likeState("vid-fail").liked)
            assertEquals(0, invalidations)
            assertTrue(notices.isEmpty())
        } finally {
            interactions.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun sameIdSessionSwapDropsOldReadsAndWrites() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val oldNotices = mutableListOf<String>()
        var oldInvalidations = 0
        val oldRead = CompletableDeferred<TrackMedia>()
        val oldSession = TrackInteractions(
            scope = scope,
            readMedia = { oldRead.await() },
            writeLike = { _, _ -> true },
            onNotice = { oldNotices.add(it) },
            onLibraryInvalidated = { oldInvalidations++ },
            signedIn = true,
        )
        oldSession.requestLike("same-id")
        oldSession.close()
        oldRead.complete(TrackMedia(liked = true))
        oldSession.awaitIdle()
        assertNull(oldSession.likeState("same-id").liked, "old session result must not appear after rotation")
        assertTrue(oldNotices.isEmpty())
        assertEquals(0, oldInvalidations)

        // Old pending write also disappears without notice/invalidation on rotation.
        val oldWriteGate = CompletableDeferred<Boolean>()
        val oldWriteSession = TrackInteractions(
            scope = scope,
            readMedia = { TrackMedia(liked = false) },
            writeLike = { _, _ -> oldWriteGate.await() },
            onNotice = { oldNotices.add(it) },
            onLibraryInvalidated = { oldInvalidations++ },
            signedIn = true,
        )
        oldWriteSession.requestLike("same-id")
        oldWriteSession.awaitIdle()
        oldWriteSession.toggleLike("same-id")
        oldWriteSession.close()
        oldWriteGate.complete(false)
        oldWriteSession.awaitIdle()
        assertTrue(oldNotices.isEmpty())
        assertEquals(0, oldInvalidations)

        // New session with the exact same videoId starts clean and reads its own state.
        val freshInvalidations = mutableListOf<Unit>()
        val fresh = TrackInteractions(
            scope = scope,
            readMedia = { TrackMedia(liked = true) },
            writeLike = { _, _ -> true },
            onNotice = { error("fresh session must not see old notices") },
            onLibraryInvalidated = { freshInvalidations.add(Unit) },
            signedIn = true,
        )
        try {
            fresh.requestLike("same-id")
            fresh.awaitIdle()
            assertEquals(true, fresh.likeState("same-id").liked)
            assertFalse(fresh.likeState("same-id").pending)
            assertTrue(freshInvalidations.isEmpty())
        } finally {
            fresh.close()
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
        }
    }

    @Test
    fun bothPanelsAndDuplicateRowsShareCommittedLikeAfterStaleGet() = runDesktopComposeUiTest(width = 1600, height = 1000) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val yt = InnerTube(http)
        val player = Player(yt, http, RepairTestEngine())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val reads = mutableListOf<String>()
        val staleRead = CompletableDeferred<TrackMedia>()
        val writeGate = CompletableDeferred<Boolean>()
        val writes = mutableListOf<Pair<String, Boolean>>()
        val invalidations = mutableListOf<String>()
        val interactions = TrackInteractions(
            scope = scope,
            readMedia = { id ->
                reads.add(id)
                if (reads.size == 1) TrackMedia(liked = false, clipId = "clip-cached")
                else staleRead.await()
            },
            writeLike = { id, liked ->
                writes.add(id to liked)
                writeGate.await()
            },
            onLibraryInvalidated = { invalidations.add("library") },
            signedIn = true,
        )
        val song = Song("vid-dup-repair", "Repair Track", listOf("Artist"), listOf("UC1"), durationMs = 180_000)
        val ui = PlayerUi(
            queue = listOf(song), index = 0, load = Load.Idle,
            badge = "Opus 160",
            details = PlaybackDetails(AudioFormat(codec = "opus", container = "webm", itag = 251, kbps = 160, sampleRateHz = 48000)),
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
                RepairTestTheme {
                    CompositionLocalProvider(
                        LocalTrackInteractions provides interactions,
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.MEDIUM,
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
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
                                    ui = ui, player = player, onOpenArtist = { _, _ -> },
                                    onCopyText = null, onSongLongPress = {}, signedIn = true,
                                    compactArtwork = true, modifier = Modifier.fillMaxSize(),
                                )
                            }
                            Box(Modifier.width(500.dp).fillMaxHeight()) {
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
            }
            waitForIdle()
            runBlocking { interactions.awaitIdle() }
            waitForIdle()
            // Duplicate rows + both panels share one deduplicated read.
            assertEquals(listOf("vid-dup-repair"), reads)
            assertEquals(false, interactions.likeState(song.videoId).liked)

            // Optimistic like from the side pane; a stale GET starts while the POST is pending.
            onNodeWithTag("side-pane-like").performClick()
            waitForIdle()
            assertEquals(listOf(song.videoId to true), writes)
            assertTrue(interactions.likeState(song.videoId).pending)
            runOnUiThread { interactions.refreshLike(song.videoId) }
            waitForIdle()
            assertEquals(2, reads.size)
            // All copies (two duplicate rows, side pane header/queue row and expanded player) show the optimistic filled heart.
            onAllNodesWithContentDescription("Убрать из понравившихся").assertCountEquals(5)

            writeGate.complete(true)
            staleRead.complete(TrackMedia(liked = false, clipId = "clip-stale"))
            runBlocking { interactions.awaitIdle() }
            waitForIdle()
            // Committed like survives the stale GET started during the write; metadata attaches; one invalidation.
            assertEquals(true, interactions.likeState(song.videoId).liked)
            assertFalse(interactions.likeState(song.videoId).pending)
            assertEquals("clip-stale", interactions.media(song.videoId)?.clipId)
            assertEquals(1, invalidations.size)
            onAllNodesWithContentDescription("Убрать из понравившихся").assertCountEquals(5)
            onAllNodesWithContentDescription("Нравится").assertCountEquals(0)
            // Both duplicate rows keep their own heart hit target.
            onAllNodesWithTag("track-like").assertCountEquals(4)
        } finally {
            interactions.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }
}

private class RepairTestEngine : AudioEngine {
    override val version: String = "repair-test"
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
private fun RepairTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
