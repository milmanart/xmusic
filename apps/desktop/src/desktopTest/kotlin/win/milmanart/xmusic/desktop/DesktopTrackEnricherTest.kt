package win.milmanart.xmusic.desktop

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.needsRepair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopTrackEnricherTest {
    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun bumpMax(target: AtomicInteger, value: Int) {
        while (true) {
            val previous = target.get()
            if (value <= previous) return
            if (target.compareAndSet(previous, value)) return
        }
    }

    private fun String.hasControl(): Boolean = any { ch ->
        val code = ch.code
        code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\u2028' || ch == '\u2029'
    }

    @Test
    fun coalescesTwoConsumersAndMergesEachCallerSeparately() = runBlocking {
        val scope = scope()
        try {
            val gate = CompletableDeferred<Song?>()
            val entered = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = {
                    calls.incrementAndGet()
                    entered.complete(Unit)
                    gate.await()
                },
                artist = { null },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val songA = Song("vid00000001", "vid00000001", listOf("Artist"), listOf("UC1"), 123_000)
            val songB = Song("vid00000001", " ", listOf("Artist"), listOf("UC1"), 0, album = "Mine")
            assertTrue(songA.needsRepair())
            assertTrue(songB.needsRepair())

            val first = async(Dispatchers.Default) { enricher.enrich(songA) }
            withTimeout(3_000) { entered.await() }
            val secondStarted = CompletableDeferred<Unit>()
            val second = async(Dispatchers.Default) {
                secondStarted.complete(Unit)
                enricher.enrich(songB)
            }
            withTimeout(3_000) { secondStarted.await() }
            delay(120)
            assertEquals(1, calls.get(), "the second consumer must join the in-flight lookup")

            gate.complete(
                Song(
                    videoId = "vid00000001",
                    title = "Clean title",
                    artists = listOf("Artist"),
                    artistIds = listOf("UC1"),
                    durationMs = 200_000,
                    thumb = "https://lh3.googleusercontent.com/thumb",
                    album = "Album",
                    albumId = "MPREb_album",
                    counterpartId = "cp-candidate",
                ),
            )
            val mergedA = withTimeout(3_000) { first.await() }
            val mergedB = withTimeout(3_000) { second.await() }
            assertNotNull(mergedA)
            assertNotNull(mergedB)
            assertEquals(1, calls.get())

            assertEquals("Clean title", mergedA.title)
            assertEquals(123_000, mergedA.durationMs)
            assertEquals("Album", mergedA.album)
            assertEquals("MPREb_album", mergedA.albumId)

            assertEquals("Clean title", mergedB.title)
            assertEquals(200_000, mergedB.durationMs)
            assertEquals("Mine", mergedB.album)
            assertEquals(null, mergedB.albumId)
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun departingWaiterDoesNotCancelAnotherConsumer() = runBlocking {
        val scope = scope()
        try {
            val gate = CompletableDeferred<TrackArtist?>()
            val entered = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    calls.incrementAndGet()
                    entered.complete(Unit)
                    gate.await()
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val first = launch(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.await() }
            val second = async(Dispatchers.Default) { enricher.preview("UC1") }
            delay(150)
            first.cancelAndJoin()
            delay(50)
            assertEquals(1, calls.get())
            gate.complete(TrackArtist("https://portrait", "desc", name = "Artist"))
            val result = withTimeout(3_000) { second.await() }
            assertNotNull(result)
            assertEquals("Artist", result.name)
            assertEquals(1, calls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun negativeEntriesExpireAfterThirtySecondsAndPositiveAfterTenMinutes() = runBlocking {
        val scope = scope()
        try {
            var now = 1_000L
            val calls = AtomicInteger()
            var candidate: Song? = null
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = {
                    calls.incrementAndGet()
                    candidate
                },
                artist = { null },
                findArtist = { null },
                nowMs = { now },
            )
            val song = Song("vid00000001", "vid00000001")
            assertTrue(song.needsRepair())

            assertNull(enricher.enrich(song))
            assertEquals(1, calls.get())
            now += 29_999
            assertNull(enricher.enrich(song))
            assertEquals(1, calls.get(), "negative entry is still fresh after 29.999 s")
            now += 2
            assertNull(enricher.enrich(song))
            assertEquals(2, calls.get(), "expired negative entry triggers a new lookup")
            now += 30_001

            candidate = Song(
                videoId = "vid00000001",
                title = "Clean title",
                artists = listOf("Artist"),
                artistIds = listOf("UC1"),
                durationMs = 200_000,
                thumb = "https://img",
                album = "Album",
                albumId = "MPREb_album",
            )
            val positiveAt = now
            val merged = enricher.enrich(song)
            assertNotNull(merged)
            assertEquals("Clean title", merged.title)
            assertEquals(3, calls.get())

            now = positiveAt + 600_000 - 1
            val cached = enricher.enrich(song)
            assertNotNull(cached)
            assertEquals(3, calls.get(), "positive entry is cached for ten minutes")
            now = positiveAt + 600_000
            val refetched = enricher.enrich(song)
            assertNotNull(refetched)
            assertEquals(4, calls.get(), "expired positive entry triggers a new lookup")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun songAndArtistCachesAreBoundedAndEvictLeastRecentlyUsed() = runBlocking {
        val scope = scope()
        try {
            val songLookups = AtomicInteger()
            val artistLookups = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    songLookups.incrementAndGet()
                    Song(videoId = id, title = "Title $id")
                },
                artist = { id ->
                    artistLookups.incrementAndGet()
                    TrackArtist("https://portrait/$id", null, name = id)
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            for (i in 0 until 129) {
                val id = "vid" + i.toString().padStart(8, '0')
                assertNotNull(enricher.enrich(Song(id, id)))
            }
            assertEquals(129, songLookups.get())
            assertNotNull(enricher.enrich(Song("vid00000000", "vid00000000")))
            assertEquals(130, songLookups.get(), "oldest song entry was evicted at the 128 bound")

            for (i in 0 until 49) {
                val id = "UC" + i.toString().padStart(6, '0')
                assertNotNull(enricher.preview(id))
            }
            assertEquals(49, artistLookups.get())
            assertNotNull(enricher.preview("UC000000"))
            assertEquals(50, artistLookups.get(), "oldest artist entry was evicted at the 48 bound")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun languageAndSameAccountReplacementUseSeparateKeysAndClearCaches() = runBlocking {
        val scope = scope()
        try {
            var generation = 1L
            var language = "en"
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { generation },
                language = { language },
                lookup = { null },
                artist = {
                    calls.incrementAndGet()
                    TrackArtist("https://portrait", "desc-$generation-$language", name = "N-$generation-$language")
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val en = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("N-1-en", en?.name)
            assertEquals(1, calls.get())
            enricher.preview("UC1")
            assertEquals(1, calls.get(), "same key is cached")

            language = "ru"
            val ru = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("N-1-ru", ru?.name)
            assertEquals(2, calls.get(), "language is part of the cache key")
            language = "en"
            val enAgain = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("N-1-en", enAgain?.name)
            assertEquals(2, calls.get(), "other language entries stay cached separately")

            // Same-account replacement (true -> true) advances catalogGeneration.
            generation = 2L
            val replaced = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("N-2-en", replaced?.name)
            assertEquals(3, calls.get(), "a new generation never reuses the old cache")

            // Explicit invalidate clears the cache even when the generation value is unchanged.
            enricher.invalidate()
            val refreshed = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("N-2-en", refreshed?.name)
            assertEquals(4, calls.get(), "invalidate clears cached entries")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun staleCompletionAfterInvalidateCannotPopulateCacheOrResolveNewRequest() = runBlocking {
        val scope = scope()
        try {
            val calls = AtomicInteger()
            val gates = ConcurrentHashMap<Int, CompletableDeferred<TrackArtist?>>()
            val entered = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    val call = calls.incrementAndGet()
                    entered.getValue(call).complete(Unit)
                    try {
                        gates.getValue(call).await()
                    } catch (_: CancellationException) {
                        // Simulate a producer that ignores cancellation and returns stale data late.
                        TrackArtist("https://old", null, name = "OLD")
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            for (call in 1..2) {
                gates[call] = CompletableDeferred()
                entered[call] = CompletableDeferred()
            }

            val oldResult = async(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.getValue(1).await() }
            enricher.invalidate()
            val newResult = async(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.getValue(2).await() }
            gates.getValue(1).complete(TrackArtist("https://stale", null, name = "STALE"))

            assertNull(withTimeout(3_000) { oldResult.await() })
            delay(100)
            assertFalse(newResult.isCompleted, "late old completion must not resolve the reselected id")

            gates.getValue(2).complete(TrackArtist("https://new", null, name = "NEW"))
            val fresh = withTimeout(3_000) { newResult.await() }
            assertEquals("NEW", fresh?.name)
            assertEquals(2, calls.get())

            val cached = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("NEW", cached?.name)
            assertEquals(2, calls.get(), "stale completion did not overwrite the cache")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hangingRequestTimesOutAfterFiveSecondsAndCachesNegative() = runBlocking {
        val scope = scope()
        try {
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = {
                    calls.incrementAndGet()
                    awaitCancellation()
                },
                artist = { null },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val song = Song(
                videoId = "vid00000001",
                title = "Title",
                artists = listOf("Artist"),
                artistIds = listOf("UC1"),
                durationMs = 120_000,
                thumb = "https://img",
                album = null,
            )
            assertTrue(song.needsRepair())
            val started = System.nanoTime()
            val result = withTimeout(8_000) { enricher.enrich(song) }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertNull(result)
            assertTrue(elapsedMs >= 4_500, "request should run until the 5 s timeout, elapsed=$elapsedMs")
            assertEquals(1, calls.get())
            assertNull(withTimeout(1_000) { enricher.enrich(song) })
            assertEquals(1, calls.get(), "timeout is a negative entry for 30 s")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun closeAndJoinCancelsWorkAndRejectsLateOrNewRequests() = runBlocking {
        val scope = scope()
        try {
            val gate = CompletableDeferred<TrackArtist?>()
            val entered = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    calls.incrementAndGet()
                    entered.complete(Unit)
                    try {
                        gate.await()
                    } catch (_: CancellationException) {
                        TrackArtist("https://late", null, name = "LATE")
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val pending = async(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.await() }
            withTimeout(3_000) { enricher.closeAndJoin() }
            assertNull(withTimeout(1_000) { pending.await() })
            gate.complete(TrackArtist("https://late", null, name = "LATE"))
            assertNull(withTimeout(1_000) { enricher.preview("UC2") })
            assertEquals(1, calls.get(), "closed enricher never starts new requests")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun fallbackArtistLookupRunsOnceForMissingPrimaryIdAndNeedsExactName() = runBlocking {
        val scope = scope()
        try {
            val lookupCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            var findResult: String? = "UC_found"
            var artistResult: TrackArtist? = TrackArtist("https://portrait", "desc", name = "  ado  ")
            var lookupResult: (String) -> Song? = { id ->
                Song(
                    videoId = id,
                    title = "Catalog title",
                    artists = listOf("Ado", "Other"),
                    artistIds = listOf("", ""),
                    durationMs = 200_000,
                    thumb = "https://img",
                    album = "Album",
                    albumId = "MPRE1",
                )
            }
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = {
                    lookupCalls.incrementAndGet()
                    lookupResult(it)
                },
                artist = {
                    artistCalls.incrementAndGet()
                    artistResult
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    findResult
                },
                nowMs = { 1_000L },
            )
            val song = Song("vid00000001", "vid00000001", listOf("Ado", "Other"), emptyList(), 0)
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(merged)
            assertEquals("Catalog title", merged.title)
            assertEquals(listOf("Ado", "Other"), merged.artists)
            assertEquals(listOf("UC_found", ""), merged.artistIds)
            assertEquals(1, findCalls.get())
            assertEquals(1, artistCalls.get())
            assertEquals(1, lookupCalls.get())

            // The primary artist now has an ID: a later repair never calls findTrackArtist again for it.
            assertNull(withTimeout(3_000) { enricher.enrich(merged) })
            assertEquals(1, findCalls.get())
            assertEquals(1, lookupCalls.get())

            // Wrong artist page name is rejected even though findTrackArtist returned an ID.
            findResult = "UC_wrong"
            artistResult = TrackArtist("https://wrong", null, name = "Wrong Name")
            lookupResult = { null }
            val song2 = Song(
                videoId = "vid00000002",
                title = "Title",
                artists = listOf("Solo"),
                artistIds = emptyList(),
                durationMs = 1000,
                thumb = "https://img",
                album = "Al",
                albumId = "MPRE2",
            )
            assertNull(withTimeout(3_000) { enricher.enrich(song2) })
            assertEquals(2, findCalls.get())
            assertEquals(2, artistCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun optionalLookupFailurePreservesFieldsAndStillAllowsFallbackIdRepair() = runBlocking {
        val scope = scope()
        try {
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { throw IllegalStateException("network unavailable") },
                artist = { id -> TrackArtist("https://portrait", null, name = "Artist") },
                findArtist = { "UC1" },
                nowMs = { 1_000L },
            )
            val song = Song(
                videoId = "vid00000003",
                title = "My title",
                artists = listOf("Artist"),
                artistIds = emptyList(),
                durationMs = 1000,
                thumb = "https://img",
                album = "Al",
                albumId = "MPRE3",
            )
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(merged)
            assertEquals("My title", merged.title)
            assertEquals("https://img", merged.thumb)
            assertEquals("Al", merged.album)
            assertEquals("MPRE3", merged.albumId)
            assertEquals(listOf("UC1"), merged.artistIds)

            val noPrimaryHole = song.copy(videoId = "vid00000004", artistIds = listOf("UC1"), album = null)
            assertNull(withTimeout(3_000) { enricher.enrich(noPrimaryHole) })
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun previewStripsLargeUnusedFieldsAndBoundsArtistData() = runBlocking {
        val scope = scope()
        try {
            val noisy = "  Text\u0000\n" + "a".repeat(5_000)
            val songs = (1..6).map { i ->
                Song("vid$i", "$noisy$i", listOf(noisy), listOf("UC$i"), 1000, "https://t$i", "Al", "MPRE$i")
            }
            val albums = (1..5).map { i ->
                Tile(
                    kind = Tile.Kind.ALBUM,
                    id = "MPREb_$i",
                    title = "Album $i",
                    subtitle = "Sub",
                    thumb = "https://a$i",
                    song = Song("s$i", "t"),
                    wide = true,
                )
            }
            val playlist = Tile(Tile.Kind.PLAYLIST, "VL1", "Mix", "", null)
            val raw = TrackArtist(
                portrait = "https://portrait",
                description = noisy,
                name = noisy,
                audience = noisy,
                songs = songs,
                shelves = listOf(
                    Shelf("Shelf 1", albums.take(2) + playlist, compact = true),
                    Shelf("Shelf 2", albums.drop(2)),
                ),
                allSongsId = "VL_large",
            )
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    calls.incrementAndGet()
                    raw
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val preview = withTimeout(3_000) { enricher.preview("UC1") }
            assertNotNull(preview)
            assertEquals("https://portrait", preview.portrait)
            assertEquals(3, preview.songs.size)
            assertTrue(preview.songs.all { it.videoId.isNotBlank() })
            assertTrue(preview.songs.all { it.title.length <= 300 })
            assertTrue(preview.songs.all { song -> song.artists.all { a -> a.length <= 200 && !a.hasControl() } })
            assertTrue(preview.songs.all { !it.title.hasControl() })
            val tiles = preview.shelves.flatMap { it.tiles }
            assertEquals(3, tiles.size)
            assertTrue(tiles.all { it.kind == Tile.Kind.ALBUM && it.id.startsWith("MPREb_") })
            assertTrue(tiles.all { it.song == null && !it.wide })
            assertTrue(tiles.none { it.id == "VL1" })
            assertTrue(preview.description!!.length <= 600)
            assertTrue(preview.name!!.length <= 200)
            assertTrue(preview.audience!!.length <= 200)
            assertNull(preview.allSongsId)
            assertFalse(preview.description!!.hasControl())
            assertFalse(preview.name!!.hasControl())
            assertFalse(preview.audience!!.hasControl())

            val cached = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals(preview, cached)
            assertEquals(1, calls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun limitsActiveRequestsToTwoAcrossConsumers() = runBlocking {
        val scope = scope()
        try {
            val gate = CompletableDeferred<Unit>()
            val active = AtomicInteger()
            val maxActive = AtomicInteger()
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = { id ->
                    val nowActive = active.incrementAndGet()
                    bumpMax(maxActive, nowActive)
                    calls.incrementAndGet()
                    try {
                        gate.await()
                        TrackArtist("https://portrait/$id", null, name = id)
                    } finally {
                        active.decrementAndGet()
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val jobs = (1..4).map { i ->
                async(Dispatchers.Default) { enricher.preview("UC$i") }
            }
            withTimeout(3_000) {
                while (active.get() < 2) delay(5)
            }
            delay(100)
            assertEquals(2, calls.get(), "only two requests may be active at once")
            assertTrue(maxActive.get() <= 2)
            gate.complete(Unit)
            val results = withTimeout(3_000) { jobs.awaitAll() }
            assertTrue(results.all { it != null })
            assertEquals(4, calls.get())
            assertEquals(2, maxActive.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }
}
