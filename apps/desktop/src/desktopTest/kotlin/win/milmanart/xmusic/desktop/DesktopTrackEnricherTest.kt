package win.milmanart.xmusic.desktop

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.innertube.CatalogStaleException
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.mergeMissing
import win.milmanart.xmusic.innertube.needsRepair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class QueueDispatcher : CoroutineDispatcher() {
    private val queue = LinkedBlockingQueue<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        queue.offer(block)
    }

    fun runNext(timeoutMs: Long = 3_000L): Boolean {
        val task = queue.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: return false
        task.run()
        return true
    }

    fun takeTask(timeoutMs: Long = 3_000L): Runnable? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
}

class DesktopTrackEnricherTest {
    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun allowed(path: String) = "https://lh3.googleusercontent.com/$path"

    private fun catalogCandidate(
        videoId: String = "vid00000001",
        title: String = "Catalog title",
        artists: List<String> = listOf("Ado", "Other"),
        artistIds: List<String> = listOf("", ""),
        durationMs: Long = 200_000,
        thumb: String? = allowed("catalog-thumb"),
        album: String? = "Catalog album",
        albumId: String? = "MPREb_catalog",
        counterpartId: String? = null,
    ) = Song(videoId, title, artists, artistIds, durationMs, thumb, album, albumId, counterpartId)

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

    private fun pendingRequests(enricher: DesktopTrackEnricher): Int {
        fun size(name: String): Int {
            val field = DesktopTrackEnricher::class.java.getDeclaredField(name)
            field.isAccessible = true
            return (field.get(enricher) as Map<*, *>).size
        }
        return size("songInflight") + size("artistInflight") + size("searchInflight")
    }

    private fun pendingWaiters(enricher: DesktopTrackEnricher): Int {
        val field = DesktopTrackEnricher::class.java.getDeclaredField("slotWaiters")
        field.isAccessible = true
        return (field.get(enricher) as Collection<*>).size
    }

    /** Registers a completion barrier on the actual request-owner job, not the withTimeout child job. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun onActualOwnerCompletion(scope: CoroutineScope, start: Job?, onDone: () -> Unit) {
        val scopeJob = scope.coroutineContext[Job]
        val chain = generateSequence(start) { it.parent }.toList()
        val parentJob = chain.firstOrNull { it.parent === scopeJob }
        val owner = if (parentJob != null) chain.firstOrNull { it.parent === parentJob } else null
        (owner ?: start)?.invokeOnCompletion { onDone() }
    }

    private fun cachedArtistNameKey(enricher: DesktopTrackEnricher): String? {
        val cacheField = DesktopTrackEnricher::class.java.getDeclaredField("artistCache")
        cacheField.isAccessible = true
        val map = cacheField.get(enricher) as Map<*, *>
        val entry = map.values.first()
        val valueField = entry!!::class.java.getDeclaredField("value")
        valueField.isAccessible = true
        val catalogArtist = valueField.get(entry)!!
        val keyField = catalogArtist::class.java.getDeclaredField("nameKey")
        keyField.isAccessible = true
        return keyField.get(catalogArtist) as String?
    }

    private fun cachedSongEvidence(enricher: DesktopTrackEnricher): Triple<Set<*>, Set<*>, Boolean> {
        val cacheField = DesktopTrackEnricher::class.java.getDeclaredField("songCache")
        cacheField.isAccessible = true
        val map = cacheField.get(enricher) as Map<*, *>
        val entry = map.values.first()
        val valueField = entry!!::class.java.getDeclaredField("value")
        valueField.isAccessible = true
        val catalogSong = valueField.get(entry)!!
        fun field(name: String): Any? = catalogSong::class.java.getDeclaredField(name).apply { isAccessible = true }.get(catalogSong)
        @Suppress("UNCHECKED_CAST")
        val ambiguous = field("ambiguousArtistKeys") as Set<*>
        @Suppress("UNCHECKED_CAST")
        val ineligible = field("ineligibleDisplayKeys") as Set<*>
        val suppress = field("suppressFallback") as Boolean
        return Triple(ambiguous, ineligible, suppress)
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

            val first = async(start = CoroutineStart.UNDISPATCHED) { enricher.enrich(songA) }
            withTimeout(3_000) { entered.await() }
            // UNDISPATCHED runs the second consumer synchronously up to its await, proving it joined first.
            val second = async(start = CoroutineStart.UNDISPATCHED) { enricher.enrich(songB) }
            assertEquals(1, calls.get(), "the second consumer must join the in-flight lookup")

            gate.complete(
                catalogCandidate(
                    title = "Clean title",
                    artists = listOf("Artist"),
                    artistIds = listOf("UC1"),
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
            assertEquals("Catalog album", mergedA.album)
            assertEquals("MPREb_catalog", mergedA.albumId)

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
            val second = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC1") }
            first.cancelAndJoin()
            assertEquals(1, calls.get())
            gate.complete(TrackArtist(allowed("portrait"), "desc", name = "Artist"))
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

            candidate = catalogCandidate(
                title = "Clean title",
                artists = listOf("Artist"),
                artistIds = listOf("UC1"),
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
    fun songAndArtistCachesAreLruBoundedWithAccessOrderEviction() = runBlocking {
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
                    TrackArtist(allowed("portrait/$id"), null, name = id)
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            for (i in 0 until 128) {
                val id = "vid" + i.toString().padStart(8, '0')
                assertNotNull(enricher.enrich(Song(id, id)))
            }
            assertEquals(128, songLookups.get())
            // Touch entry 0, then overflow: entry 1 must be the least-recently-used entry evicted.
            assertNotNull(enricher.enrich(Song("vid00000000", "vid00000000")))
            assertEquals(128, songLookups.get(), "touching entry 0 is a cache hit")
            assertNotNull(enricher.enrich(Song("vid00000128", "vid00000128")))
            assertEquals(129, songLookups.get())
            assertNotNull(enricher.enrich(Song("vid00000000", "vid00000000")))
            assertEquals(129, songLookups.get(), "touched entry 0 survived overflow")
            assertNotNull(enricher.enrich(Song("vid00000001", "vid00000001")))
            assertEquals(130, songLookups.get(), "entry 1 was evicted instead of the touched entry 0")

            for (i in 0 until 48) {
                val id = "UC" + i.toString().padStart(6, '0')
                assertNotNull(enricher.preview(id))
            }
            assertEquals(48, artistLookups.get())
            assertNotNull(enricher.preview("UC000000"))
            assertEquals(48, artistLookups.get(), "touching artist entry 0 is a cache hit")
            assertNotNull(enricher.preview("UC000048"))
            assertEquals(49, artistLookups.get())
            assertNotNull(enricher.preview("UC000000"))
            assertEquals(49, artistLookups.get(), "touched artist entry 0 survived overflow")
            assertNotNull(enricher.preview("UC000001"))
            assertEquals(50, artistLookups.get(), "artist entry 1 was evicted at the 48 bound")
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
                    TrackArtist(allowed("portrait"), "desc-$generation-$language", name = "N-$generation-$language")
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
    fun staleCompletionAfterInvalidateIsHeldUntilNewOwnerExistsAndCannotPopulateCache() = runBlocking {
        val scope = scope()
        try {
            val calls = AtomicInteger()
            val gates = ConcurrentHashMap<Int, CompletableDeferred<TrackArtist?>>()
            val entered = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
            val oldJobDone = CompletableDeferred<Unit>()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    val call = calls.incrementAndGet()
                    if (call == 1) {
                        onActualOwnerCompletion(scope, currentCoroutineContext()[Job]) { oldJobDone.complete(Unit) }
                    }
                    entered.getValue(call).complete(Unit)
                    // Non-cooperative producer: ignores cancellation and returns only when the test releases its gate.
                    withContext(NonCancellable) { gates.getValue(call).await() }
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
            assertNull(withTimeout(3_000) { oldResult.await() })

            // Start the fresh owner and another waiter, then let the old producer complete through finish.
            val newResult = async(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.getValue(2).await() }
            val probeWaiter = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC1") }
            gates.getValue(1).complete(TrackArtist(allowed("stale"), null, name = "STALE"))
            withTimeout(3_000) { oldJobDone.await() }
            assertFalse(newResult.isCompleted, "late old cleanup must not resolve the held replacement")
            assertFalse(probeWaiter.isCompleted, "probe waiter must stay on the held replacement")

            gates.getValue(2).complete(TrackArtist(allowed("new"), null, name = "NEW"))
            val fresh = withTimeout(3_000) { newResult.await() }
            val probe = withTimeout(3_000) { probeWaiter.await() }
            assertEquals("NEW", fresh?.name)
            assertEquals("NEW", probe?.name)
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
    fun finalWaiterCancellationDetachesWithoutEpochChangeAndLateProducerCannotResolveNewOwner() = runBlocking {
        val scope = scope()
        try {
            val calls = AtomicInteger()
            val gates = ConcurrentHashMap<Int, CompletableDeferred<TrackArtist?>>()
            val entered = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
            val oldJobDone = CompletableDeferred<Unit>()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    val call = calls.incrementAndGet()
                    if (call == 1) {
                        onActualOwnerCompletion(scope, currentCoroutineContext()[Job]) { oldJobDone.complete(Unit) }
                    }
                    entered.getValue(call).complete(Unit)
                    withContext(NonCancellable) { gates.getValue(call).await() }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            for (call in 1..2) {
                gates[call] = CompletableDeferred()
                entered[call] = CompletableDeferred()
            }

            val first = async(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.getValue(1).await() }
            val second = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC1") }
            first.cancelAndJoin()
            second.cancelAndJoin()
            assertEquals(1, calls.get())

            // No invalidate/epoch change: a fresh owner and a probe waiter must appear after final departure.
            val third = async(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.getValue(2).await() }
            val probeWaiter = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC1") }
            assertEquals(2, calls.get())

            gates.getValue(1).complete(TrackArtist(allowed("old"), null, name = "OLD"))
            withTimeout(3_000) { oldJobDone.await() }
            assertFalse(third.isCompleted, "old detached producer must never settle the new owner")
            assertFalse(probeWaiter.isCompleted, "old detached producer must not settle the probe waiter")

            gates.getValue(2).complete(TrackArtist(allowed("new"), null, name = "NEW"))
            val result = withTimeout(3_000) { third.await() }
            val probe = withTimeout(3_000) { probeWaiter.await() }
            assertEquals("NEW", result?.name)
            assertEquals("NEW", probe?.name)
            assertEquals(2, calls.get())
            val cached = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("NEW", cached?.name)
            assertEquals(2, calls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun settledPreviewIsNotDeliveredAfterInvalidationInCompletionToResumptionGap() = runBlocking {
        val scope = scope()
        val dispatcher = QueueDispatcher()
        try {
            val calls = AtomicInteger()
            val gates = ConcurrentHashMap<Int, CompletableDeferred<TrackArtist?>>()
            val entered = ConcurrentHashMap<Int, CompletableDeferred<Unit>>()
            for (call in 1..2) {
                gates[call] = CompletableDeferred()
                entered[call] = CompletableDeferred()
            }
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    val call = calls.incrementAndGet()
                    entered.getValue(call).complete(Unit)
                    gates.getValue(call).await()
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            var oldResult: TrackArtist? = null
            var oldFinished = false
            val oldJob = launch(dispatcher) {
                oldResult = enricher.preview("UC1")
                oldFinished = true
            }
            assertTrue(dispatcher.runNext(), "controlled dispatcher starts the old request")
            withTimeout(3_000) { entered.getValue(1).await() }

            gates.getValue(1).complete(TrackArtist(allowed("old"), null, name = "OLD"))
            // Take the continuation after the deferred settled, but before the waiter resumes.
            val continuation = dispatcher.takeTask(3_000)
            assertNotNull(continuation)
            assertFalse(oldFinished, "waiter is suspended between completion and resumption")

            enricher.invalidate()
            gates.getValue(2).complete(TrackArtist(allowed("new"), null, name = "NEW"))
            val fresh = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("NEW", fresh?.name)

            continuation.run()
            withTimeout(1_000) { oldJob.join() }
            assertNull(oldResult, "settled old profile must not be delivered after invalidation")
            assertEquals(2, calls.get(), "fresh same-id request used its own fetch")

            val cached = withTimeout(3_000) { enricher.preview("UC1") }
            assertEquals("NEW", cached?.name)
            assertEquals(2, calls.get())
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
                thumb = allowed("img"),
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
                        // Non-cooperative return: completes normally despite cancellation.
                        TrackArtist(allowed("late"), null, name = "LATE")
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val pending = async(Dispatchers.Default) { enricher.preview("UC1") }
            withTimeout(3_000) { entered.await() }
            withTimeout(3_000) { enricher.closeAndJoin() }
            assertNull(withTimeout(1_000) { pending.await() })
            gate.complete(TrackArtist(allowed("late"), null, name = "LATE"))
            assertNull(withTimeout(1_000) { enricher.preview("UC2") })
            assertEquals(1, calls.get(), "closed enricher never starts new requests")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun closeAndJoinIsBoundedEvenWithBlockedSynchronousCancellationHandler() = runBlocking {
        val scope = scope()
        val releaseLatch = CountDownLatch(1)
        try {
            val entered = AtomicInteger()
            val bothEntered = CompletableDeferred<Unit>()
            val handlerRegistered = CompletableDeferred<Unit>()
            val handlerEntered = CompletableDeferred<Unit>()
            val secondCancelled = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    val call = calls.incrementAndGet()
                    if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
                    if (call == 1) {
                        suspendCancellableCoroutine<Nothing> { continuation ->
                            // Synchronous cancellation callback: blocks the thread that cancels this job.
                            continuation.invokeOnCancellation {
                                handlerEntered.complete(Unit)
                                try {
                                    releaseLatch.await()
                                } catch (_: InterruptedException) {
                                }
                            }
                            handlerRegistered.complete(Unit)
                        }
                    } else {
                        try {
                            awaitCancellation()
                        } finally {
                            secondCancelled.complete(Unit)
                        }
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val pending1 = async(Dispatchers.Default) { enricher.preview("UC1") }
            val pending2 = async(Dispatchers.Default) { enricher.preview("UC2") }
            withTimeout(3_000) { bothEntered.await() }
            withTimeout(3_000) { handlerRegistered.await() }
            val startedNs = System.nanoTime()
            withTimeout(4_000) { enricher.closeAndJoin() }
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
            assertTrue(elapsedMs < 3_500, "closeAndJoin must be deadline-bounded, elapsed=$elapsedMs")
            withTimeout(1_000) { handlerEntered.await() }
            withTimeout(1_000) { secondCancelled.await() }
            assertNull(withTimeout(1_000) { pending1.await() })
            assertNull(withTimeout(1_000) { pending2.await() })
            assertEquals(2, calls.get())
            releaseLatch.countDown()
        } finally {
            releaseLatch.countDown()
            scope.cancel()
        }
        Unit
    }

    @Test
    fun synchronousCancellationHandlerDoesNotBlockOtherWaitersOrInvalidation() = runBlocking {
        val scope = scope()
        val releaseLatch = CountDownLatch(1)
        try {
            val entered = AtomicInteger()
            val bothEntered = CompletableDeferred<Unit>()
            val handlerRegistered = CompletableDeferred<Unit>()
            val handlerEntered = CompletableDeferred<Unit>()
            val secondCancelled = CompletableDeferred<Unit>()
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    val call = calls.incrementAndGet()
                    if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
                    if (call == 1) {
                        suspendCancellableCoroutine<Nothing> { continuation ->
                            continuation.invokeOnCancellation {
                                handlerEntered.complete(Unit)
                                try {
                                    releaseLatch.await()
                                } catch (_: InterruptedException) {
                                }
                            }
                            handlerRegistered.complete(Unit)
                        }
                    } else {
                        try {
                            awaitCancellation()
                        } finally {
                            secondCancelled.complete(Unit)
                        }
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val pending1 = async(Dispatchers.Default) { enricher.preview("UC1") }
            val pending2 = async(Dispatchers.Default) { enricher.preview("UC2") }
            withTimeout(3_000) { bothEntered.await() }
            withTimeout(3_000) { handlerRegistered.await() }
            // Independent watchdog: a blocked invalidation fails the test instead of hanging the suite.
            val startedNs = System.nanoTime()
            val watchdog = async(Dispatchers.Default) { enricher.invalidate() }
            withTimeout(1_000) { watchdog.await() }
            val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
            assertTrue(elapsedMs < 1_000, "invalidation must not block on a callback, elapsed=$elapsedMs")
            withTimeout(1_000) { handlerEntered.await() }
            withTimeout(1_000) { secondCancelled.await() }
            assertNull(withTimeout(1_000) { pending1.await() })
            assertNull(withTimeout(1_000) { pending2.await() })
            assertEquals(2, calls.get())
            releaseLatch.countDown()
            withTimeout(3_000) { enricher.closeAndJoin() }
        } finally {
            releaseLatch.countDown()
            scope.cancel()
        }
        Unit
    }

    @Test
    fun cancelledOwnerScopeBeforePreviewAndBetweenRegistrationAndStartSettlesWaiter() = runBlocking {
        // Ordering 1: supplied scope is already cancelled before preview.
        val deadScope = scope()
        val deadCalls = AtomicInteger()
        val deadEnricher = DesktopTrackEnricher(
            scope = deadScope,
            generation = { 1L },
            language = { "en" },
            lookup = { deadCalls.incrementAndGet(); null },
            artist = { deadCalls.incrementAndGet(); TrackArtist(allowed("p"), null, name = "A") },
            findArtist = { null },
            nowMs = { 1_000L },
        )
        deadScope.cancel()
        assertNull(withTimeout(1_000) { deadEnricher.preview("UC1") })
        assertNull(withTimeout(1_000) { deadEnricher.enrich(Song("vid00000001", "vid00000001")) })
        assertEquals(0, deadCalls.get())

        // Ordering 2: owner scope is cancelled after inflight insertion but before the lazy child starts.
        val liveScope = scope()
        val calls = AtomicInteger()
        val registered = CompletableDeferred<Unit>()
        val enricher = DesktopTrackEnricher(
            scope = liveScope,
            generation = { 1L },
            language = { "en" },
            lookup = { null },
            artist = { calls.incrementAndGet(); TrackArtist(allowed("p"), null, name = "A") },
            findArtist = { null },
            nowMs = { 1_000L },
        )
        enricher.onLazyChildRegistered = {
            enricher.onLazyChildRegistered = null
            registered.complete(Unit)
            liveScope.cancel()
        }
        assertNull(withTimeout(1_500) { enricher.preview("UC1") })
        withTimeout(1_000) { registered.await() }
        assertEquals(0, calls.get(), "cancelled owner must not start fetch or fill cache")
    }

    @Test
    fun fallbackArtistLookupRunsOnceForMissingPrimaryIdAndNeedsExactName() = runBlocking {
        val scope = scope()
        try {
            val lookupCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            var findResult: String? = "UC_found"
            var artistResult: TrackArtist? = TrackArtist(allowed("portrait"), "desc", name = "  ado  ")
            var lookupResult: (String) -> Song? = { id -> catalogCandidate(videoId = id) }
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
            artistResult = TrackArtist(allowed("wrong"), null, name = "Wrong Name")
            lookupResult = { null }
            val song2 = Song(
                videoId = "vid00000002",
                title = "Title",
                artists = listOf("Solo"),
                artistIds = emptyList(),
                durationMs = 1000,
                thumb = allowed("img"),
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
    fun duplicateNameConflictSurvivesCatalogFallbackAndHolesRemain() = runBlocking {
        val scope = scope()
        try {
            val lookupCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            var lookupResult: (String) -> Song? = { id ->
                catalogCandidate(
                    videoId = id,
                    title = "Catalog title",
                    artists = listOf("Alex", "Alex"),
                    artistIds = listOf("UC_x", "UC_y"),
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
                    TrackArtist(allowed("portrait"), null, name = "Alex")
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    "UC_search_pick"
                },
                nowMs = { 1_000L },
            )
            val song = Song("vid00000001", "vid00000001", listOf("Alex"), emptyList(), 0)
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(merged)
            assertEquals("Catalog title", merged.title)
            assertEquals(listOf("Alex"), merged.artists)
            assertTrue(merged.artistIds.isEmpty(), "conflicting namesakes must keep the ID hole")
            assertEquals(0, findCalls.get(), "ambiguous catalog name must skip fallback search")
            assertEquals(0, artistCalls.get())

            // Duplicate blank namesakes on the receiving side also skip single-name fallback.
            lookupResult = { id ->
                catalogCandidate(
                    videoId = id,
                    title = "Title",
                    artists = listOf("Alex", "Other", "Alex"),
                    artistIds = emptyList(),
                    album = "Album",
                    albumId = "MPRE2",
                )
            }
            val namesakes = Song("vid00000002", "vid00000002", listOf("Alex", "Other", "Alex"), emptyList(), 0)
            val partial = withTimeout(3_000) { enricher.enrich(namesakes) }
            assertNotNull(partial)
            assertTrue(partial.artistIds.isEmpty())
            assertEquals(0, findCalls.get())
            assertEquals(2, lookupCalls.get())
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
                artist = { id -> TrackArtist(allowed("portrait"), null, name = "Artist") },
                findArtist = { "UC1" },
                nowMs = { 1_000L },
            )
            val song = Song(
                videoId = "vid00000003",
                title = "My title",
                artists = listOf("Artist"),
                artistIds = emptyList(),
                durationMs = 1000,
                thumb = allowed("img"),
                album = "Al",
                albumId = "MPRE3",
            )
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(merged)
            assertEquals("My title", merged.title)
            assertEquals(allowed("img"), merged.thumb)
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
    fun successfulLookupWithFailedVerificationKeepsCatalogFieldsAndIdHole() = runBlocking {
        val scope = scope()
        try {
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            var profileName: String? = "Different Name"
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    catalogCandidate(
                        videoId = id,
                        title = "Catalog title",
                        artists = listOf("Artist"),
                        artistIds = emptyList(),
                        album = "Catalog album",
                        albumId = "MPREb_cat",
                    )
                },
                artist = {
                    artistCalls.incrementAndGet()
                    profileName?.let { TrackArtist(allowed("portrait"), null, name = it) }
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    "UC_found_${findCalls.get()}"
                },
                nowMs = { 1_000L },
            )
            val song = Song("vid00000001", "vid00000001", listOf("Artist"), emptyList(), 0)
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(merged)
            assertEquals("Catalog title", merged.title)
            assertEquals("Catalog album", merged.album)
            assertEquals("MPREb_cat", merged.albumId)
            assertEquals(200_000, merged.durationMs)
            assertEquals(allowed("catalog-thumb"), merged.thumb)
            assertEquals(listOf("Artist"), merged.artists)
            assertTrue(merged.artistIds.isEmpty(), "wrong profile name must not fill the ID")
            assertEquals(1, findCalls.get())
            assertEquals(1, artistCalls.get())

            profileName = null
            val mergedNull = withTimeout(3_000) {
                enricher.enrich(Song("vid00000002", "vid00000002", listOf("Artist"), emptyList(), 0))
            }
            assertNotNull(mergedNull)
            assertEquals("Catalog title", mergedNull.title)
            assertTrue(mergedNull.artistIds.isEmpty())
            assertEquals(2, findCalls.get())
            assertEquals(2, artistCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun fallbackRejectsProfilesMatchingOnlyAClippedPrefix() = runBlocking {
        val scope = scope()
        try {
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            var profileName: String = "A".repeat(200)
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = {
                    artistCalls.incrementAndGet()
                    TrackArtist(allowed("portrait"), null, name = profileName)
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    "UC_prefix_${findCalls.get()}"
                },
                nowMs = { 1_000L },
            )
            // 200-char local name is itself clipped at the display limit, so fallback is ineligible.
            val local200 = "A".repeat(200)
            val song200 = Song(
                "vid00000001", "Title", listOf(local200), emptyList(), 1000,
                allowed("img"), "Al", "MPRE1",
            )
            val result200 = withTimeout(3_000) { enricher.enrich(song200) }
            assertNull(result200)
            assertEquals(0, findCalls.get())
            assertEquals(0, artistCalls.get())

            // 199-char local name: a 200-char profile sharing that prefix must still be rejected.
            val local199 = "A".repeat(199)
            profileName = local199 + "X"
            val findBefore = findCalls.get()
            val artistBefore = artistCalls.get()
            val song199 = Song(
                "vid00000002", "Title", listOf(local199), emptyList(), 1000,
                allowed("img"), "Al", "MPRE2",
            )
            assertNull(withTimeout(3_000) { enricher.enrich(song199) })
            assertEquals(findBefore + 1, findCalls.get())
            assertEquals(artistBefore + 1, artistCalls.get())

            // An unclipped exact name still verifies.
            profileName = local199
            val exact = withTimeout(3_000) {
                enricher.enrich(Song("vid00000003", "Title", listOf(local199), emptyList(), 1000, allowed("img"), "Al", "MPRE3"))
            }
            assertEquals(listOf("UC_prefix_2"), exact?.artistIds)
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
                Song("vid$i", "$noisy$i", listOf(noisy), listOf("UC$i"), 1000, allowed("t$i"), "Al", "MPRE$i")
            }
            val albums = (1..5).map { i ->
                Tile(
                    kind = Tile.Kind.ALBUM,
                    id = "MPREb_$i",
                    title = "Album $i",
                    subtitle = "Sub",
                    thumb = allowed("a$i"),
                    song = Song("s$i", "t"),
                    wide = true,
                )
            }
            val playlist = Tile(Tile.Kind.PLAYLIST, "VL1", "Mix", "", null)
            val raw = TrackArtist(
                portrait = allowed("portrait"),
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
                nowMs = { 1000L },
            )
            val preview = withTimeout(3_000) { enricher.preview("UC1") }
            assertNotNull(preview)
            assertEquals(allowed("portrait"), preview.portrait)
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
    fun previewRejectsLocalAndMalformedArtworkAndSharesArtistPredicate() = runBlocking {
        val scope = scope()
        try {
            val calls = AtomicInteger()
            val song = Song(
                videoId = "vid00000001",
                title = "Song title",
                artists = listOf("!!!", "12 likes", "10K.Caash", "Unknown Artist"),
                artistIds = listOf("UC_bang", "UC_likes", "UC_10k", "UC_unknown"),
                durationMs = 1000,
                thumb = "C:\\Users\\me\\song.jpg",
                album = "Album",
                albumId = "MPREb_al",
            )
            val tiles = listOf(
                Tile(Tile.Kind.ALBUM, "MPREb_1", "Path tile", "", "/local/tile.png"),
                Tile(Tile.Kind.ALBUM, "MPREb_2", "Truncated tile", "", "https://lh3.googleusercontent.com/" + "a".repeat(1200)),
                Tile(Tile.Kind.ALBUM, "MPREb_3", "Good tile", "", allowed("tile")),
            )
            val raw = TrackArtist(
                portrait = "https://",
                description = "Desc",
                name = "Artist",
                audience = "1M listeners",
                songs = listOf(song),
                shelves = listOf(Shelf("Albums", tiles)),
            )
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
                nowMs = { 1000L },
            )
            val preview = withTimeout(3_000) { enricher.preview("UC_artist") }
            assertNotNull(preview)
            assertNull(preview.portrait, "malformed portrait must be rejected")
            assertEquals("Desc", preview.description)
            assertEquals("Artist", preview.name)
            assertEquals("1M listeners", preview.audience)
            val cleanSong = preview.songs.single()
            assertEquals("Song title", cleanSong.title)
            assertEquals("Album", cleanSong.album)
            assertEquals("MPREb_al", cleanSong.albumId)
            assertNull(cleanSong.thumb, "local song path must be rejected")
            assertEquals(listOf("!!!", "10K.Caash"), cleanSong.artists)
            assertEquals(listOf("UC_bang", "UC_10k"), cleanSong.artistIds)
            val cleanTiles = preview.shelves.flatMap { it.tiles }
            assertEquals(3, cleanTiles.size)
            assertNull(cleanTiles[0].thumb)
            assertNull(cleanTiles[1].thumb)
            assertEquals(allowed("tile"), cleanTiles[2].thumb)
            assertEquals("Good tile", cleanTiles[2].title)
            // Invalid artwork is not fetched again on a cache hit.
            val cached = withTimeout(3_000) { enricher.preview("UC_artist") }
            assertEquals(preview, cached)
            assertEquals(1, calls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun limitsActiveRequestsToTwoAcrossConsumersWithBarrier() = runBlocking {
        val scope = scope()
        try {
            val gate = CompletableDeferred<Unit>()
            val twoActive = CompletableDeferred<Unit>()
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
                    if (nowActive == 2) twoActive.complete(Unit)
                    try {
                        gate.await()
                        TrackArtist(allowed("portrait/$id"), null, name = id)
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
            withTimeout(3_000) { twoActive.await() }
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

    @Test
    fun searchIsCoalescedAcrossIndependentCallerScopesAndSurvivesOneCancellation() = runBlocking {
        val scope = scope()
        val scopeA = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val scopeB = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val findGate = CompletableDeferred<String?>()
            val findEntered = CompletableDeferred<Unit>()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    catalogCandidate(
                        videoId = id,
                        title = "Title",
                        artists = listOf("Artist"),
                        artistIds = emptyList(),
                        album = "Album",
                        albumId = "MPREb_al",
                    )
                },
                artist = {
                    artistCalls.incrementAndGet()
                    TrackArtist(allowed("portrait"), null, name = "Artist")
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    findEntered.complete(Unit)
                    findGate.await()
                },
                nowMs = { 1_000L },
            )
            val song = Song("vid00000001", "vid00000001", listOf("Artist"), emptyList(), 0)
            val first = scopeA.async { enricher.enrich(song) }
            withTimeout(3_000) { findEntered.await() }
            // Second caller in a separate scope joins the same search synchronously until suspension.
            val second = scopeB.async(start = CoroutineStart.UNDISPATCHED) { enricher.enrich(song) }
            assertEquals(1, findCalls.get(), "identical active searches must coalesce")
            scopeA.cancel()
            findGate.complete("UC_found")
            val result = withTimeout(3_000) { second.await() }
            assertNotNull(result)
            assertEquals(listOf("UC_found"), result.artistIds)
            assertEquals(1, findCalls.get())
            assertEquals(1, artistCalls.get())
            val canceled = withTimeout(3_000) { runCatching { first.await() }.getOrNull() }
            assertNull(canceled)
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scopeA.cancel()
            scopeB.cancel()
            scope.cancel()
        }
    }

    @Test
    fun activeSearchDoesNotVerifyAfterAccountRotation() = runBlocking {
        val scope = scope()
        try {
            var generation = 1L
            val findGate = CompletableDeferred<String?>()
            val findEntered = CompletableDeferred<Unit>()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { generation },
                language = { "en" },
                lookup = { id ->
                    catalogCandidate(
                        videoId = id,
                        title = "Title",
                        artists = listOf("Artist"),
                        artistIds = emptyList(),
                        album = "Album",
                        albumId = "MPREb_al",
                    )
                },
                artist = {
                    artistCalls.incrementAndGet()
                    TrackArtist(allowed("portrait"), null, name = "Artist")
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    findEntered.complete(Unit)
                    findGate.await()
                },
                nowMs = { 1_000L },
            )
            val caller = async(Dispatchers.Default) {
                enricher.enrich(Song("vid00000001", "vid00000001", listOf("Artist"), emptyList(), 0))
            }
            withTimeout(3_000) { findEntered.await() }
            generation = 2L
            findGate.complete("UC_found")
            assertNull(withTimeout(3_000) { caller.await() })
            assertEquals(1, findCalls.get())
            assertEquals(0, artistCalls.get(), "no late verification under the next account")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun queuedSearchNeverDispatchesUnderNextAccount() = runBlocking {
        val scope = scope()
        try {
            var generation = 1L
            val holdGate = CompletableDeferred<Unit>()
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val lookupCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            val profileCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { generation },
                language = { "en" },
                lookup = { id ->
                    lookupCalls.incrementAndGet()
                    catalogCandidate(
                        videoId = id,
                        title = "Title",
                        artists = listOf("Artist"),
                        artistIds = emptyList(),
                        album = "Album",
                        albumId = "MPREb_al",
                    )
                },
                artist = { id ->
                    if (id.startsWith("UC_hold")) {
                        val active = holdsActive.incrementAndGet()
                        if (active == 2) holdsEntered.complete(Unit)
                        try {
                            holdGate.await()
                            TrackArtist(allowed("portrait"), null, name = "Hold")
                        } finally {
                            holdsActive.decrementAndGet()
                        }
                    } else {
                        profileCalls.incrementAndGet()
                        TrackArtist(allowed("portrait"), null, name = "Artist")
                    }
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    "UC_found"
                },
                nowMs = { 1_000L },
            )
            val primed = withTimeout(3_000) {
                enricher.enrich(
                    Song(
                        "vid00000001", "vid00000001", listOf("Artist"), listOf("UC_existing"), 0,
                        thumb = null, album = null, albumId = null,
                    ),
                )
            }
            assertNotNull(primed)
            assertEquals(1, lookupCalls.get())

            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }

            // Raw metadata is cached, so this call reaches the fallback search and queues it behind both permits.
            val queued = async(start = CoroutineStart.UNDISPATCHED) {
                enricher.enrich(Song("vid00000001", "vid00000001", listOf("Artist"), emptyList(), 0))
            }
            generation = 2L
            holdGate.complete(Unit)
            assertNull(withTimeout(3_000) { queued.await() })
            assertNull(withTimeout(3_000) { hold1.await() })
            assertNull(withTimeout(3_000) { hold2.await() })
            assertEquals(0, findCalls.get(), "queued old-account search must not dispatch")
            assertEquals(0, profileCalls.get(), "stale search must not verify")

            val fresh = withTimeout(3_000) {
                enricher.enrich(Song("vid00000001", "vid00000001", listOf("Artist"), emptyList(), 0))
            }
            assertNotNull(fresh)
            assertEquals(listOf("UC_found"), fresh.artistIds)
            assertEquals(2, lookupCalls.get())
            assertEquals(1, findCalls.get())
            assertEquals(1, profileCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun twoConcurrentSearchToVerificationChainsDoNotDeadlockOnPermits() = runBlocking {
        val scope = scope()
        try {
            val searchEntered = CompletableDeferred<Unit>()
            val searchGate = CompletableDeferred<Unit>()
            val artistEntered = CompletableDeferred<Unit>()
            val artistGate = CompletableDeferred<Unit>()
            val searchActive = AtomicInteger()
            val artistActive = AtomicInteger()
            val searchCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    val name = if (id.endsWith("1")) "Solo1" else "Solo2"
                    catalogCandidate(
                        videoId = id,
                        title = "Title $id",
                        artists = listOf(name),
                        artistIds = emptyList(),
                        album = "Album",
                        albumId = "MPREb_al",
                    )
                },
                artist = { id ->
                    artistCalls.incrementAndGet()
                    if (artistActive.incrementAndGet() == 2) artistEntered.complete(Unit)
                    try {
                        artistGate.await()
                        TrackArtist(allowed("portrait"), null, name = id.removePrefix("UC_"))
                    } finally {
                        artistActive.decrementAndGet()
                    }
                },
                findArtist = { name ->
                    searchCalls.incrementAndGet()
                    if (searchActive.incrementAndGet() == 2) searchEntered.complete(Unit)
                    try {
                        searchGate.await()
                        "UC_$name"
                    } finally {
                        searchActive.decrementAndGet()
                    }
                },
                nowMs = { 1_000L },
            )
            val job1 = async(Dispatchers.Default) {
                enricher.enrich(Song("vid00000001", "vid00000001", listOf("Solo1"), emptyList(), 0))
            }
            val job2 = async(Dispatchers.Default) {
                enricher.enrich(Song("vid00000002", "vid00000002", listOf("Solo2"), emptyList(), 0))
            }
            withTimeout(3_000) { searchEntered.await() }
            assertEquals(2, searchActive.get())
            searchGate.complete(Unit)
            withTimeout(3_000) { artistEntered.await() }
            assertEquals(2, artistActive.get())
            artistGate.complete(Unit)
            val r1 = withTimeout(3_000) { job1.await() }
            val r2 = withTimeout(3_000) { job2.await() }
            assertEquals(listOf("UC_Solo1"), r1?.artistIds)
            assertEquals(listOf("UC_Solo2"), r2?.artistIds)
            assertEquals(2, searchCalls.get())
            assertEquals(2, artistCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun languageChangeAwayAndBackWhileQueuedRejectsStaleRequestAndPreservesPerLanguageEntries() = runBlocking {
        val scope = scope()
        try {
            var language = "en"
            val holdGate = CompletableDeferred<Unit>()
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val targetCalls = AtomicInteger()
            val targetLanguages = ArrayList<String>()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { language },
                lookup = { null },
                artist = { id ->
                    if (id.startsWith("UC_hold")) {
                        val active = holdsActive.incrementAndGet()
                        if (active == 2) holdsEntered.complete(Unit)
                        try {
                            holdGate.await()
                            TrackArtist(allowed("portrait"), null, name = "Hold-$language")
                        } finally {
                            holdsActive.decrementAndGet()
                        }
                    } else {
                        targetCalls.incrementAndGet()
                        targetLanguages += language
                        TrackArtist(allowed("portrait"), null, name = "Artist-$id-$language")
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }

            val delivery = QueueDispatcher()
            var queuedResult: TrackArtist? = null
            var queuedDone = false
            val queuedJob = launch(delivery) {
                queuedResult = enricher.preview("UC_target")
                queuedDone = true
            }
            assertTrue(delivery.runNext(3_000), "queued EN request starts and suspends on its deferred")
            language = "ru"
            holdGate.complete(Unit)
            // The held requests finish under RU and retire the queued EN request before its caller resumes.
            assertNull(withTimeout(3_000) { hold1.await() })
            assertNull(withTimeout(3_000) { hold2.await() })
            val heldDelivery = delivery.takeTask(3_000)
            assertNotNull(heldDelivery)
            assertFalse(queuedDone, "queued caller delivery is held explicitly")
            // Restore EN while the retired EN caller has not yet been resumed/delivered.
            language = "en"
            assertEquals(0, targetCalls.get(), "EN request must not dispatch while language is RU")
            heldDelivery.run()
            withTimeout(3_000) { queuedJob.join() }
            assertTrue(queuedDone)
            assertNull(queuedResult)

            val fresh = withTimeout(3_000) { enricher.preview("UC_target") }
            assertEquals("Artist-UC_target-en", fresh?.name)
            assertEquals(listOf("en"), targetLanguages)
            assertEquals(1, targetCalls.get())
            val cached = withTimeout(3_000) { enricher.preview("UC_target") }
            assertEquals("Artist-UC_target-en", cached?.name)
            assertEquals(1, targetCalls.get(), "completed per-language entry stays cached")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun neutralCatalogPatchRepairsCompleteAndIncompleteRowsAndCustomDuplicates() = runBlocking {
        val scope = scope()
        try {
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    Song(
                        videoId = id,
                        title = "Catalog Title",
                        artists = listOf("Catalog Artist"),
                        artistIds = listOf("UC_cat"),
                        durationMs = 200_000,
                        thumb = allowed("catalog"),
                        album = "Catalog Album",
                        albumId = "MPREb_cat",
                        counterpartId = "cp_cat",
                    )
                },
                artist = { null },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val neutralPatch = withTimeout(3_000) { enricher.enrich(Song("vid00000001", "vid00000001")) }
            assertNotNull(neutralPatch)
            assertEquals("Catalog Title", neutralPatch.title)
            assertEquals("Catalog Album", neutralPatch.album)
            assertEquals("MPREb_cat", neutralPatch.albumId)
            assertEquals(allowed("catalog"), neutralPatch.thumb)
            assertEquals(listOf("UC_cat"), neutralPatch.artistIds)

            // Complete custom A with only artwork missing; incomplete B with only blanks.
            val rowA = Song(
                videoId = "vid00000001",
                title = "My Custom Title A",
                artists = listOf("Catalog Artist"),
                artistIds = listOf("UC_cat"),
                durationMs = 210_000,
                thumb = null,
                album = "My Custom Album A",
                albumId = "MPREb_A",
                counterpartId = "cp_A",
            )
            val rowB = Song("vid00000001", " ", emptyList(), emptyList(), 0)
            val repairedA = rowA.mergeMissing(neutralPatch)
            assertEquals("My Custom Title A", repairedA.title)
            assertEquals("My Custom Album A", repairedA.album)
            assertEquals("MPREb_A", repairedA.albumId)
            assertEquals(210_000, repairedA.durationMs)
            assertEquals("cp_A", repairedA.counterpartId)
            assertEquals(allowed("catalog"), repairedA.thumb)
            val repairedB = rowB.mergeMissing(neutralPatch)
            assertEquals("Catalog Title", repairedB.title)
            assertEquals(listOf("Catalog Artist"), repairedB.artists)
            assertEquals(listOf("UC_cat"), repairedB.artistIds)
            assertEquals("Catalog Album", repairedB.album)
            assertEquals("MPREb_cat", repairedB.albumId)
            assertEquals(200_000, repairedB.durationMs)
            assertEquals(allowed("catalog"), repairedB.thumb)

            // Two different custom rows sharing the same patch never copy each other's fields.
            val customOne = Song(
                videoId = "vid00000001",
                title = "Row One",
                artists = listOf("Custom One"),
                artistIds = listOf("UC_one"),
                durationMs = 123_000,
                thumb = null,
                album = null,
                albumId = null,
            )
            val customTwo = Song(
                videoId = "vid00000001",
                title = "Row Two",
                artists = emptyList(),
                artistIds = emptyList(),
                durationMs = 0,
                thumb = allowed("own-two"),
                album = "Row Two Album",
                albumId = "MPREb_two",
            )
            val one = customOne.mergeMissing(neutralPatch)
            val two = customTwo.mergeMissing(neutralPatch)
            assertEquals("Row One", one.title)
            assertEquals(listOf("Custom One"), one.artists)
            assertEquals(listOf("UC_one"), one.artistIds)
            assertEquals(allowed("catalog"), one.thumb)
            assertEquals("Catalog Album", one.album)
            assertEquals("MPREb_cat", one.albumId)
            assertEquals("Row Two", two.title)
            assertEquals(allowed("own-two"), two.thumb)
            assertEquals("Row Two Album", two.album)
            assertEquals("MPREb_two", two.albumId)
            assertEquals(listOf("Catalog Artist"), two.artists)
            assertEquals(listOf("UC_cat"), two.artistIds)
            assertEquals(200_000, two.durationMs)
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun invalidIdentifiersAreRejectedBeforeAdmissionAndCaching() = runBlocking {
        val scope = scope()
        try {
            val lookupCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { lookupCalls.incrementAndGet(); null },
                artist = { artistCalls.incrementAndGet(); null },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val hugeVideoId = "v".repeat(5_000)
            assertNull(withTimeout(1_000) { enricher.enrich(Song(hugeVideoId, hugeVideoId)) })
            assertNull(withTimeout(1_000) { enricher.enrich(Song(hugeVideoId, hugeVideoId)) })
            assertEquals(0, lookupCalls.get(), "oversized video IDs never reach a lookup or cache")
            val hugeArtistId = "UC" + "x".repeat(100)
            assertNull(withTimeout(1_000) { enricher.preview(hugeArtistId) })
            assertNull(withTimeout(1_000) { enricher.preview("bad id") })
            assertEquals(0, artistCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun enrichTreatsClippedCatalogNamesAsIneligibleForIdLinks() = runBlocking {
        val scope = scope()
        try {
            val localArtist = "A".repeat(200)
            val localAlbum = "B".repeat(300)
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    Song(
                        videoId = id,
                        title = "Title",
                        artists = listOf(localArtist + "X"),
                        artistIds = listOf("UC_wrong"),
                        durationMs = 200_000,
                        thumb = allowed("thumb"),
                        album = localAlbum + "Y",
                        albumId = "MPREb_wrong",
                    )
                },
                artist = { null },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val song = Song(
                videoId = "vid00000001",
                title = "Title",
                artists = listOf(localArtist),
                artistIds = emptyList(),
                durationMs = 1000,
                thumb = allowed("thumb"),
                album = localAlbum,
                albumId = null,
            )
            assertTrue(song.needsRepair())
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            merged?.let {
                assertEquals(listOf(localArtist), it.artists)
                assertTrue(it.artistIds.isEmpty(), "clipped catalog artist must not supply an ID")
                assertEquals(localAlbum, it.album)
                assertNull(it.albumId, "clipped catalog album must not supply an ID")
            }

            val blank = Song("vid00000002", "vid00000002")
            val adopted = withTimeout(3_000) { enricher.enrich(blank) }
            assertNotNull(adopted)
            assertEquals(listOf(localArtist), adopted.artists)
            assertTrue(adopted.artistIds.isEmpty())
            assertEquals(localAlbum, adopted.album)
            assertNull(adopted.albumId)
            assertTrue(adopted.title == "Title")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun burstBehindTwoHeldPermitsIsBackpressuredAndCompletesWithoutExceedingTwoActive() = runBlocking {
        val scope = scope()
        try {
            val holdGate = CompletableDeferred<Unit>()
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val active = AtomicInteger()
            val maxActive = AtomicInteger()
            val calls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = { id ->
                    calls.incrementAndGet()
                    val nowActive = active.incrementAndGet()
                    bumpMax(maxActive, nowActive)
                    try {
                        if (id.startsWith("UC_hold")) {
                            val held = holdsActive.incrementAndGet()
                            if (held == 2) holdsEntered.complete(Unit)
                            holdGate.await()
                        }
                        TrackArtist(allowed("portrait/$id"), null, name = id)
                    } finally {
                        active.decrementAndGet()
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }

            // UNDISPATCHED admits each burst waiter synchronously: 14 fill inflight, 16 wait, 10 are rejected.
            val burst = (1..40).map { i ->
                async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_burst_$i") }
            }
            assertEquals(16, pendingRequests(enricher), "distinct queued owners must be bounded")
            assertEquals(16, pendingWaiters(enricher), "admission wait queue must be bounded")
            assertEquals(2, calls.get(), "held permits prevent burst fetches from starting")
            assertEquals(10, burst.count { it.isCompleted }, "overflow beyond the bounded wait queue is rejected")

            // Same-key callers still join the existing owner even while admission slots are full.
            val duplicateHold = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_hold1") }
            assertEquals(16, pendingRequests(enricher))
            assertEquals(2, calls.get())

            holdGate.complete(Unit)
            val all = withTimeout(15_000) {
                (listOf(hold1, hold2, duplicateHold) + burst).awaitAll()
            }
            assertEquals(33, all.count { it != null })
            assertEquals(10, all.count { it == null })
            assertEquals(32, calls.get())
            assertTrue(maxActive.get() <= 2)
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun constructorsPreserveSevenArgPositionalNamedAndTrailingLambdaForms() = runBlocking {
        val scope = scope()
        try {
            val lookup: suspend (String) -> Song? = { null }
            val artist: suspend (String) -> TrackArtist? = { null }
            val find: suspend (String) -> String? = { null }
            val named = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = lookup,
                artist = artist,
                findArtist = find,
                nowMs = { 1_000L },
            )
            val positional = DesktopTrackEnricher(scope, { 1L }, { "en" }, lookup, artist, find, { 1_000L })
            val trailing = DesktopTrackEnricher(scope, { 1L }, { "en" }, lookup, artist, find) { 1_000L }
            val partialBound = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = lookup,
                artist = artist,
                findArtist = find,
                nowMs = { 1_000L },
                boundArtist = { _, _, _ -> null },
            )
            val sevenArgJvm = DesktopTrackEnricher::class.java.declaredConstructors
                .firstOrNull { it.parameterCount == 7 }
            assertNotNull(sevenArgJvm, "exact seven-argument JVM constructor must be preserved")
            assertNull(withTimeout(1_000) { named.preview("bad id") })
            assertNull(withTimeout(1_000) { positional.preview("bad id") })
            assertNull(withTimeout(1_000) { trailing.preview("bad id") })
            assertNull(withTimeout(1_000) { partialBound.preview("bad id") })
            withTimeout(1_000) { named.closeAndJoin() }
            withTimeout(1_000) { positional.closeAndJoin() }
            withTimeout(1_000) { trailing.closeAndJoin() }
            withTimeout(1_000) { partialBound.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun blockedUnconfinedConsumerDoesNotStallOtherWaitersInvalidationOrClose() = runBlocking {
        for (closeMode in listOf(false, true)) {
            val enricherScope = scope()
            val consumerScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val releaseLatch = CountDownLatch(1)
            try {
                val entered = AtomicInteger()
                val bothEntered = CompletableDeferred<Unit>()
                val secondCancelled = CompletableDeferred<Unit>()
                val enricher = DesktopTrackEnricher(
                    scope = enricherScope,
                    generation = { 1L },
                    language = { "en" },
                    lookup = { null },
                    artist = { id ->
                        if (entered.incrementAndGet() == 2) bothEntered.complete(Unit)
                        if (id == "UC_second") {
                            try {
                                awaitCancellation()
                            } finally {
                                secondCancelled.complete(Unit)
                            }
                        } else {
                            awaitCancellation()
                        }
                    },
                    findArtist = { null },
                    nowMs = { 1_000L },
                )
                val firstReceived = CompletableDeferred<Unit>()
                val secondReceived = CompletableDeferred<Unit>()
                val firstResult = AtomicReference<TrackArtist?>()
                val secondResult = AtomicReference<TrackArtist?>()
                val first = consumerScope.launch {
                    firstResult.set(enricher.preview("UC_first"))
                    firstReceived.complete(Unit)
                    try {
                        releaseLatch.await()
                    } catch (_: InterruptedException) {
                    }
                }
                val second = consumerScope.launch {
                    secondResult.set(enricher.preview("UC_second"))
                    secondReceived.complete(Unit)
                }
                withTimeout(3_000) { bothEntered.await() }
                val startedNs = System.nanoTime()
                val watchdog = async(Dispatchers.Default) {
                    if (closeMode) enricher.closeAndJoin() else enricher.invalidate()
                }
                withTimeout(4_000) { watchdog.await() }
                val elapsedMs = (System.nanoTime() - startedNs) / 1_000_000
                assertTrue(
                    if (closeMode) elapsedMs < 3_500 else elapsedMs < 1_000,
                    "closeMode=$closeMode must not hang on a blocked consumer, elapsed=$elapsedMs",
                )
                withTimeout(3_000) { firstReceived.await() }
                withTimeout(3_000) { secondReceived.await() }
                withTimeout(3_000) { secondCancelled.await() }
                assertNull(firstResult.get())
                assertNull(secondResult.get())
                assertFalse(first.isCompleted, "first unconfined consumer is blocked until latch release")
                releaseLatch.countDown()
                withTimeout(3_000) { first.join() }
                withTimeout(3_000) { second.join() }
                if (!closeMode) withTimeout(3_000) { enricher.closeAndJoin() }
            } finally {
                releaseLatch.countDown()
                consumerScope.cancel()
                enricherScope.cancel()
            }
        }
    }

    @Test
    fun shortMalformedCatalogNamesSuppressIdsAndFallbackSearch() = runBlocking {
        val scope = scope()
        try {
            val lookupCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    lookupCalls.incrementAndGet()
                    Song(
                        videoId = id,
                        title = "Title",
                        artists = listOf("Alex\uD83D"),
                        artistIds = if (id == "vid00000002") listOf("") else listOf("UC_x"),
                        durationMs = 200_000,
                        thumb = allowed("catalog"),
                        album = "Album\uD83D",
                        albumId = "MPREb_bad",
                    )
                },
                artist = {
                    artistCalls.incrementAndGet()
                    TrackArtist(allowed("portrait"), null, name = "Alex")
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    "UC_search"
                },
                nowMs = { 1_000L },
            )
            val local = Song("vid00000001", "Title", listOf("Alex"), emptyList(), 1000, null, "Album", null)
            assertTrue(local.needsRepair())
            val merged = withTimeout(3_000) { enricher.enrich(local) }
            assertNotNull(merged)
            assertEquals(listOf("Alex"), merged.artists)
            assertTrue(merged.artistIds.isEmpty(), "lossy malformed artist ID must be dropped")
            assertEquals("Album", merged.album)
            assertNull(merged.albumId, "lossy malformed album ID must be dropped")
            assertEquals(allowed("catalog"), merged.thumb)
            assertEquals(0, findCalls.get(), "malformed display key must suppress fallback search")
            assertEquals(0, artistCalls.get())

            val neutral = withTimeout(3_000) { enricher.enrich(Song("vid00000001", "vid00000001")) }
            assertNotNull(neutral)
            assertEquals("Title", neutral.title)
            assertEquals(listOf("Alex"), neutral.artists)
            assertTrue(neutral.artistIds.isEmpty())
            assertEquals("Album", neutral.album)
            assertNull(neutral.albumId)
            assertEquals(0, findCalls.get())

            // Blank first ID with the same malformed name must also avoid triggering search.
            val blankId = withTimeout(3_000) {
                enricher.enrich(Song("vid00000002", "Title", listOf("Alex"), emptyList(), 1000, null, "Album", null))
            }
            assertNotNull(blankId)
            assertTrue(blankId.artistIds.isEmpty())
            assertNull(blankId.albumId)
            assertEquals(0, findCalls.get())
            assertEquals(2, lookupCalls.get())
            assertTrue(withTimeout(3_000) { enricher.enrich(local) } != null)
            assertEquals(2, lookupCalls.get(), "repeat call uses cached raw evidence")
            assertEquals(0, findCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cachedEvidenceDropsInvalidProfileKeysAndBoundsSongConflictEvidence() = runBlocking {
        val scope = scope()
        try {
            val artistEnricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = { TrackArtist(allowed("portrait"), "desc", name = "X".repeat(5_000)) },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val preview = withTimeout(3_000) { artistEnricher.preview("UC_big") }
            assertNotNull(preview)
            assertTrue(preview.name!!.length <= 200)
            assertNull(cachedArtistNameKey(artistEnricher), "oversized invalid profile key must not be cached")
            withTimeout(1_000) { artistEnricher.closeAndJoin() }

            val names = listOf("Alex") + (1..199).map { "Other Artist $it" }
            val ids = listOf("") + (1..199).map { "UC_$it" }
            val lookupCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            val songEnricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    lookupCalls.incrementAndGet()
                    Song(id, "Catalog Title", names, ids, 200_000, allowed("thumb"), "Album", "MPREb_al")
                },
                artist = {
                    artistCalls.incrementAndGet()
                    TrackArtist(allowed("portrait"), null, name = "Alex")
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    "UC_search"
                },
                nowMs = { 1_000L },
            )
            val local = Song("vid00000001", "vid00000001", listOf("Alex"), emptyList(), 0)
            val merged = withTimeout(3_000) { songEnricher.enrich(local) }
            assertNotNull(merged)
            assertTrue(merged.artistIds.isEmpty())
            assertEquals(0, findCalls.get(), "overflow conflict evidence must suppress fallback search")
            assertEquals(0, artistCalls.get())
            val (ambiguous, ineligible, suppress) = cachedSongEvidence(songEnricher)
            assertTrue(ambiguous.size <= 64)
            assertTrue(ambiguous.all { (it as String).length < 200 })
            assertTrue(ineligible.size <= 32)
            assertTrue(ineligible.all { (it as String).length < 200 })
            assertTrue(suppress, "overflow must set conservative no-search flag")
            assertNotNull(withTimeout(3_000) { songEnricher.enrich(local) })
            assertEquals(1, lookupCalls.get())
            assertEquals(0, findCalls.get())
            withTimeout(1_000) { songEnricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun reservedAdmissionGrantIsNotStolenByLateArrival() = runBlocking {
        val scope = scope()
        try {
            val gate1 = CompletableDeferred<Unit>()
            val gate2 = CompletableDeferred<Unit>()
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = { id ->
                    when (id) {
                        "UC_hold1" -> {
                            val n = holdsActive.incrementAndGet()
                            if (n == 2) holdsEntered.complete(Unit)
                            gate1.await()
                            TrackArtist(allowed("portrait/h1"), null, name = "H1")
                        }
                        "UC_hold2" -> {
                            val n = holdsActive.incrementAndGet()
                            if (n == 2) holdsEntered.complete(Unit)
                            gate2.await()
                            TrackArtist(allowed("portrait/h2"), null, name = "H2")
                        }
                        else -> {
                            if (id.startsWith("UC_fill")) gate2.await()
                            TrackArtist(allowed("portrait/$id"), null, name = "Name-$id")
                        }
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }
            val fill = (1..14).map { i ->
                async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_fill_$i") }
            }
            assertEquals(16, pendingRequests(enricher))
            val dispatcher = QueueDispatcher()
            val waiterScope = CoroutineScope(SupervisorJob() + dispatcher)
            var wResult: TrackArtist? = null
            var wDone = false
            val wJob = waiterScope.launch {
                wResult = enricher.preview("UC_w")
                wDone = true
            }
            try {
                assertTrue(dispatcher.runNext(3_000))
                assertEquals(1, pendingWaiters(enricher))
                gate1.complete(Unit)
                assertNotNull(withTimeout(3_000) { hold1.await() })
                assertEquals(15, pendingRequests(enricher))

                // A late distinct miss must queue behind the reserved slot instead of consuming owner 16.
                val late = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_late") }
                assertEquals(15, pendingRequests(enricher), "late arrival must not steal the reserved grant")
                assertEquals(1, pendingWaiters(enricher))
                assertFalse(late.isCompleted)

                assertTrue(dispatcher.runNext(3_000), "granted caller resumes and consumes its reservation")
                assertEquals(16, pendingRequests(enricher))
                gate2.complete(Unit)
                val owners = withTimeout(5_000) { (listOf(hold2) + fill).awaitAll() }
                assertTrue(owners.all { it != null })
                while (!wDone) assertTrue(dispatcher.runNext(3_000))
                withTimeout(3_000) { wJob.join() }
                assertEquals("Name-UC_w", wResult?.name)
                val lateResult = withTimeout(5_000) { late.await() }
                assertEquals("Name-UC_late", lateResult?.name)
            } finally {
                waiterScope.cancel()
            }
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun cancelledGrantTransfersReservationToNextWaiter() = runBlocking {
        val scope = scope()
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        try {
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = { id ->
                    when (id) {
                        "UC_hold1" -> {
                            val n = holdsActive.incrementAndGet()
                            if (n == 2) holdsEntered.complete(Unit)
                            gate1.await()
                            TrackArtist(allowed("portrait/h1"), null, name = "H1")
                        }
                        "UC_hold2" -> {
                            val n = holdsActive.incrementAndGet()
                            if (n == 2) holdsEntered.complete(Unit)
                            gate2.await()
                            TrackArtist(allowed("portrait/h2"), null, name = "H2")
                        }
                        else -> {
                            if (id.startsWith("UC_fill")) gate2.await()
                            TrackArtist(allowed("portrait/$id"), null, name = "Name-$id")
                        }
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }
            val fill = (1..14).map { i ->
                async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_fill_$i") }
            }
            val d1 = QueueDispatcher()
            val d2 = QueueDispatcher()
            val waiterScope1 = CoroutineScope(SupervisorJob() + d1)
            val waiterScope2 = CoroutineScope(SupervisorJob() + d2)
            var w1Done = false
            var w2Result: TrackArtist? = null
            var w2Done = false
            val w1Job = waiterScope1.launch {
                enricher.preview("UC_w1")
                w1Done = true
            }
            try {
                assertTrue(d1.runNext(3_000))
                val w2Job = waiterScope2.launch {
                    w2Result = enricher.preview("UC_w2")
                    w2Done = true
                }
                try {
                    assertTrue(d2.runNext(3_000))
                    assertEquals(2, pendingWaiters(enricher))
                    gate1.complete(Unit)
                    assertNotNull(withTimeout(3_000) { hold1.await() })
                    assertEquals(15, pendingRequests(enricher))
                    // w1 has the reserved wakeup but is paused on its dispatcher; cancel it before resumption.
                    w1Job.cancel()
                    var guard = 0
                    while (!w1Job.isCompleted && guard < 20) {
                        d1.runNext(200)
                        guard += 1
                    }
                    assertTrue(w1Job.isCompleted)
                    assertFalse(w1Done)
                    assertTrue(d2.runNext(3_000), "cancelled grant must transfer to the next waiter")
                    assertEquals(16, pendingRequests(enricher))
                    gate2.complete(Unit)
                    assertTrue(withTimeout(5_000) { (listOf(hold2) + fill).awaitAll().all { it != null } })
                    while (!w2Done) assertTrue(d2.runNext(3_000))
                    withTimeout(3_000) { w2Job.join() }
                    assertEquals("Name-UC_w2", w2Result?.name)
                } finally {
                    waiterScope2.cancel()
                }
            } finally {
                waiterScope1.cancel()
            }
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            gate1.complete(Unit)
            gate2.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun rotationDiscardsObsoleteHeldGrantsBeforeFreshAdmission() = runBlocking {
        val scope = scope()
        val gate1 = CompletableDeferred<Unit>()
        val gate2 = CompletableDeferred<Unit>()
        try {
            var generation = 1L
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val seenArtistIds = java.util.Collections.synchronizedList(ArrayList<String>())
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { generation },
                language = { "en" },
                lookup = { null },
                artist = { id ->
                    seenArtistIds += id
                    when (id) {
                        "UC_hold1" -> {
                            val n = holdsActive.incrementAndGet()
                            if (n == 2) holdsEntered.complete(Unit)
                            gate1.await()
                            TrackArtist(allowed("portrait/h1"), null, name = "H1")
                        }
                        "UC_hold2" -> {
                            val n = holdsActive.incrementAndGet()
                            if (n == 2) holdsEntered.complete(Unit)
                            gate2.await()
                            TrackArtist(allowed("portrait/h2"), null, name = "H2")
                        }
                        else -> {
                            if (id.startsWith("UC_fill")) gate2.await()
                            TrackArtist(allowed("portrait/$id"), null, name = "Name-$id")
                        }
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }
            val fill = (1..14).map { i ->
                async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_fill_$i") }
            }
            val dispatcher = QueueDispatcher()
            val waiterScope = CoroutineScope(SupervisorJob() + dispatcher)
            var wResult: TrackArtist? = null
            var wDone = false
            val wJob = waiterScope.launch {
                wResult = enricher.preview("UC_w")
                wDone = true
            }
            try {
                assertTrue(dispatcher.runNext(3_000))
                gate1.complete(Unit)
                assertNotNull(withTimeout(3_000) { hold1.await() })
                assertEquals(15, pendingRequests(enricher))

                generation = 2L
                enricher.invalidate()
                // Fresh session is not charged for the obsolete paused grant.
                val fresh = withTimeout(3_000) { enricher.preview("UC_fresh") }
                assertEquals("Name-UC_fresh", fresh?.name)
                assertTrue(dispatcher.runNext(3_000))
                while (!wDone) assertTrue(dispatcher.runNext(3_000))
                withTimeout(3_000) { wJob.join() }
                assertNull(wResult, "obsolete granted waiter must retire under the new session")
                assertFalse(seenArtistIds.contains("UC_w"))
            } finally {
                waiterScope.cancel()
            }
            gate2.complete(Unit)
            val oldOwners = withTimeout(3_000) { (listOf(hold2) + fill).awaitAll() }
            assertTrue(oldOwners.all { it == null })
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            gate1.complete(Unit)
            gate2.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun queuedSeventeenthPreviewDoesNotRetryUnderNewSessionBeforeFreshCall() = runBlocking {
        for (rotate in listOf(false, true)) {
            val scope = scope()
            try {
                var generation = 1L
                val holdGate = CompletableDeferred<Unit>()
                val holdsEntered = CompletableDeferred<Unit>()
                val holdsActive = AtomicInteger()
                val targetCalls = AtomicInteger()
                val enricher = DesktopTrackEnricher(
                    scope = scope,
                    generation = { generation },
                    language = { "en" },
                    lookup = { null },
                    artist = { id ->
                        if (id.startsWith("UC_hold")) {
                            val active = holdsActive.incrementAndGet()
                            if (active == 2) holdsEntered.complete(Unit)
                            try {
                                holdGate.await()
                                TrackArtist(allowed("portrait/$id"), null, name = "Hold-$id")
                            } finally {
                                holdsActive.decrementAndGet()
                            }
                        } else {
                            targetCalls.incrementAndGet()
                            TrackArtist(allowed("portrait/$id"), null, name = "Target")
                        }
                    },
                    findArtist = { null },
                    nowMs = { 1_000L },
                )
                val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
                val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
                withTimeout(3_000) { holdsEntered.await() }
                val fill = (1..14).map { i ->
                    async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_fill_$i") }
                }
                assertEquals(16, pendingRequests(enricher))
                val queued = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_target") }
                assertEquals(1, pendingWaiters(enricher))

                if (rotate) generation = 2L else enricher.invalidate()
                holdGate.complete(Unit)
                assertNull(withTimeout(3_000) { queued.await() })
                assertEquals(0, targetCalls.get(), "queued 17th preview must not retry under the new session")

                val fresh = withTimeout(3_000) { enricher.preview("UC_target") }
                assertEquals("Target", fresh?.name)
                assertEquals(1, targetCalls.get(), "rotate=$rotate")
                val settlement = withTimeout(3_000) { (listOf(hold1, hold2) + fill).awaitAll() }
                assertTrue(settlement.all { it == null }, "old-session owners must settle without values")
                withTimeout(1_000) { enricher.closeAndJoin() }
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun cancellationAfterRegistrationDetachesQueuedRequestBeforeDispatchOrCache() = runBlocking {
        val scope = scope()
        try {
            val holdGate = CompletableDeferred<Unit>()
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val targetCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = { id ->
                    if (id.startsWith("UC_hold")) {
                        val active = holdsActive.incrementAndGet()
                        if (active == 2) holdsEntered.complete(Unit)
                        try {
                            holdGate.await()
                            TrackArtist(allowed("portrait/$id"), null, name = "Hold")
                        } finally {
                            holdsActive.decrementAndGet()
                        }
                    } else {
                        targetCalls.incrementAndGet()
                        TrackArtist(allowed("portrait/$id"), null, name = "Target")
                    }
                },
                findArtist = { null },
                nowMs = { 1_000L },
            )
            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }

            // Request is registered in the inflight map and queued behind both permits, then its caller cancels.
            val third = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_target") }
            assertEquals(3, pendingRequests(enricher))
            third.cancelAndJoin()
            assertEquals(2, pendingRequests(enricher))

            holdGate.complete(Unit)
            assertNotNull(withTimeout(3_000) { hold1.await() })
            assertNotNull(withTimeout(3_000) { hold2.await() })
            assertEquals(0, targetCalls.get(), "cancelled queued request must not dispatch")
            val fresh = withTimeout(3_000) { enricher.preview("UC_target") }
            assertEquals("Target", fresh?.name)
            assertEquals(1, targetCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun duplicateSeventeenthArtistIsAmbiguousThroughCacheAndNeutralPatch() = runBlocking {
        val scope = scope()
        try {
            val names = listOf("Alex") + (1..15).map { "Artist $it" } + listOf("Alex")
            val idsFirst = listOf("UC_x") + (1..15).map { "UC_$it" } + listOf("UC_y")
            val idsBlankFirst = listOf("") + (1..15).map { "UC_$it" } + listOf("UC_y")
            val lookupCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { id ->
                    lookupCalls.incrementAndGet()
                    Song(
                        videoId = id,
                        title = "Catalog title",
                        artists = names,
                        artistIds = if (id == "vid00000002") idsBlankFirst else idsFirst,
                        durationMs = 200_000,
                        thumb = allowed("catalog"),
                        album = "Catalog album",
                        albumId = "MPREb_catalog",
                    )
                },
                artist = {
                    artistCalls.incrementAndGet()
                    TrackArtist(allowed("portrait"), null, name = "Alex")
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    "UC_search_pick"
                },
                nowMs = { 1_000L },
            )
            val song = Song("vid00000001", "vid00000001", listOf("Alex"), emptyList(), 0)
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(merged)
            assertEquals("Catalog title", merged.title)
            assertEquals(listOf("Alex"), merged.artists)
            assertTrue(merged.artistIds.isEmpty())
            assertEquals(0, findCalls.get(), "ambiguous retained name must suppress fallback search")
            assertEquals(0, artistCalls.get())

            // Cached raw entry still carries ambiguity on a repeat call.
            val repeated = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(repeated)
            assertTrue(repeated.artistIds.isEmpty())
            assertEquals(1, lookupCalls.get())
            assertEquals(0, findCalls.get())

            // Neutral patch also withholds both ambiguous IDs and never searches.
            val patch = withTimeout(3_000) { enricher.enrich(Song("vid00000001", "vid00000001")) }
            assertNotNull(patch)
            assertEquals("Alex", patch.artists.first())
            assertFalse(patch.artistIds.contains("UC_x"))
            assertFalse(patch.artistIds.contains("UC_y"))
            assertEquals(0, findCalls.get())

            // Blank first ID with the 13th duplicate also suppresses the later ID and search.
            val blankFirstMerged = withTimeout(3_000) {
                enricher.enrich(Song("vid00000002", "vid00000002", listOf("Alex"), emptyList(), 0))
            }
            assertNotNull(blankFirstMerged)
            assertTrue(blankFirstMerged.artistIds.isEmpty())
            assertEquals(0, findCalls.get())
            assertEquals(0, artistCalls.get())
            assertEquals(2, lookupCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun warmClippedProfileNameAndSplitSurrogateNeverVerify() = runBlocking {
        val scope = scope()
        try {
            val p = "A".repeat(199)
            val profiles = ConcurrentHashMap<String, TrackArtist>()
            profiles["UC_clipped"] = TrackArtist(allowed("clipped"), null, name = p + " X")
            profiles["UC_plain"] = TrackArtist(allowed("plain"), null, name = p)
            profiles["UC_surrogate"] = TrackArtist(allowed("surrogate"), null, name = p + "\uD83D")
            val artistCalls = AtomicInteger()
            val findCalls = AtomicInteger()
            var foundId = "UC_clipped"
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { null },
                artist = { id ->
                    artistCalls.incrementAndGet()
                    profiles[id]
                },
                findArtist = {
                    findCalls.incrementAndGet()
                    foundId
                },
                nowMs = { 1_000L },
            )
            // Warm preview caches the clipped profile under its ID with raw-name comparison evidence.
            val clippedPreview = withTimeout(3_000) { enricher.preview("UC_clipped") }
            assertEquals(p, clippedPreview?.name)
            val clippedSong = Song(
                "vid00000001", "Title", listOf(p), emptyList(), 1000,
                allowed("img"), "Al", "MPRE1",
            )
            assertNull(withTimeout(3_000) { enricher.enrich(clippedSong) })
            assertEquals(1, findCalls.get())
            assertEquals(1, artistCalls.get(), "warm preview cache is reused without refetching")

            // Opposite direction: local clipped name (P + " X") must not verify a warm plain P profile.
            val plainPreview = withTimeout(3_000) { enricher.preview("UC_plain") }
            assertEquals(p, plainPreview?.name)
            foundId = "UC_plain"
            val localClippedSong = Song(
                "vid00000002", "Title", listOf(p + " X"), emptyList(), 1000,
                allowed("img"), "Al", "MPRE2",
            )
            assertNull(withTimeout(3_000) { enricher.enrich(localClippedSong) })
            assertEquals(1, findCalls.get(), "clipped local name is ineligible before fallback search")
            assertEquals(2, artistCalls.get())

            // Trailing split surrogate clips the profile raw name to P; warm cache must still reject it.
            val surrogatePreview = withTimeout(3_000) { enricher.preview("UC_surrogate") }
            assertEquals(p, surrogatePreview?.name)
            foundId = "UC_surrogate"
            val surrogateSong = Song(
                "vid00000003", "Title", listOf(p), emptyList(), 1000,
                allowed("img"), "Al", "MPRE3",
            )
            assertNull(withTimeout(3_000) { enricher.enrich(surrogateSong) })
            assertEquals(2, findCalls.get())
            assertEquals(3, artistCalls.get(), "all profile resolutions came from warm preview cache")
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedLookupArtistVerificationCleansChangedRowAndNoOpKeepsIdentity() = runBlocking {
        val scope = scope()
        try {
            val findCalls = AtomicInteger()
            val artistCalls = AtomicInteger()
            var profileName = "Artist"
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { throw IllegalStateException("network unavailable") },
                artist = {
                    artistCalls.incrementAndGet()
                    TrackArtist(allowed("portrait"), null, name = profileName)
                },
                findArtist = {
                    val call = findCalls.incrementAndGet()
                    "UC_found_$call"
                },
                nowMs = { 1_000L },
            )
            val dirty = Song(
                videoId = "vid00000001",
                title = "\u0007\u0000",
                artists = listOf("Artist", "12 likes"),
                artistIds = listOf("", "UC_bad"),
                durationMs = 1000,
                thumb = allowed("img"),
                album = "Al",
                albumId = "MPREb_al",
            )
            assertTrue(dirty.needsRepair())
            val repaired = withTimeout(3_000) { enricher.enrich(dirty) }
            assertNotNull(repaired)
            assertEquals("", repaired.title, "control-only title must be sanitized on fallback repair")
            assertEquals(listOf("Artist"), repaired.artists, "placeholder credit is dropped with its ID")
            assertEquals(listOf("UC_found_1"), repaired.artistIds)
            assertEquals("Al", repaired.album)
            assertEquals("MPREb_al", repaired.albumId)
            assertEquals(1, findCalls.get())
            assertEquals(1, artistCalls.get())

            // Verification failure returns null and leaves the original row untouched (no copy).
            profileName = "Wrong Name"
            val dirty2 = dirty.copy(videoId = "vid00000002")
            assertNull(withTimeout(3_000) { enricher.enrich(dirty2) })
            assertEquals(2, findCalls.get())
            assertEquals(2, artistCalls.get())
            assertTrue(dirty2.title.any { it.code < 0x20 })
            assertEquals(listOf("Artist", "12 likes"), dirty2.artists)
            assertEquals(listOf("", "UC_bad"), dirty2.artistIds)
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun previewRejectsPlaceholderProfileNameAndSpacedSeparatorCredits() = runBlocking {
        val scope = scope()
        try {
            val calls = AtomicInteger()
            val song = Song(
                videoId = "vid00000001",
                title = "Song title",
                artists = listOf("Alpha", ", &", "12 просмотров", "Beta"),
                artistIds = listOf("UC_a", "UC_bad_sep", "UC_views", "UC_b"),
                durationMs = 1000,
                thumb = allowed("thumb"),
                album = "Album",
                albumId = "MPREb_al",
            )
            val raw = TrackArtist(
                portrait = allowed("portrait"),
                description = "Desc",
                name = "12 likes",
                audience = "1M listeners",
                songs = listOf(song),
            )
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
            val preview = withTimeout(3_000) { enricher.preview("UC_artist") }
            assertNotNull(preview)
            assertNull(preview.name, "placeholder/count profile name must be rejected")
            assertEquals("Desc", preview.description)
            assertEquals("1M listeners", preview.audience)
            val cleanSong = preview.songs.single()
            assertEquals(listOf("Alpha", "Beta"), cleanSong.artists)
            assertEquals(listOf("UC_a", "UC_b"), cleanSong.artistIds)
            assertEquals(1, calls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun boundCallbacksReceiveCapturedSessionAcrossUnseenLanguageAwayAndBack() = runBlocking {
        val scope = scope()
        try {
            var language = "en"
            var generation = 1L
            val gate = CompletableDeferred<String?>()
            val entered = CompletableDeferred<Unit>()
            val legacyCalls = AtomicInteger()
            val boundCalls = ArrayList<Triple<String, Long, String>>()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { generation },
                language = { language },
                lookup = { legacyCalls.incrementAndGet(); null },
                artist = { legacyCalls.incrementAndGet(); null },
                findArtist = { legacyCalls.incrementAndGet(); null },
                nowMs = { 1_000L },
                boundArtist = { id, gen, lang ->
                    boundCalls += Triple(id, gen, lang)
                    entered.complete(Unit)
                    TrackArtist(allowed("portrait"), null, name = gate.await())
                },
            )
            val pending = async(Dispatchers.Default) { enricher.preview("UC_bound") }
            withTimeout(3_000) { entered.await() }
            // Language changes away and back without any C call observing RU while the bound fetch is held.
            language = "ru"
            language = "en"
            gate.complete("Profile-en")
            val result = withTimeout(3_000) { pending.await() }
            assertEquals("Profile-en", result?.name)
            assertEquals(listOf(Triple("UC_bound", 1L, "en")), boundCalls)
            assertEquals(0, legacyCalls.get())
            val cached = withTimeout(3_000) { enricher.preview("UC_bound") }
            assertEquals("Profile-en", cached?.name)
            assertEquals(1, boundCalls.size)
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun boundCallbacksForQueuedRequestDoNotDispatchAfterLanguageChange() = runBlocking {
        val scope = scope()
        try {
            var language = "en"
            val holdGate = CompletableDeferred<Unit>()
            val holdsEntered = CompletableDeferred<Unit>()
            val holdsActive = AtomicInteger()
            val targetCalls = AtomicInteger()
            val boundCalls = java.util.Collections.synchronizedList(ArrayList<Triple<String, Long, String>>())
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { language },
                lookup = { null },
                artist = { null },
                findArtist = { null },
                nowMs = { 1_000L },
                boundArtist = { id, gen, lang ->
                    boundCalls += Triple(id, gen, lang)
                    if (id.startsWith("UC_hold")) {
                        val active = holdsActive.incrementAndGet()
                        if (active == 2) holdsEntered.complete(Unit)
                        try {
                            holdGate.await()
                            TrackArtist(allowed("portrait/$id"), null, name = "Hold-$lang")
                        } finally {
                            holdsActive.decrementAndGet()
                        }
                    } else {
                        targetCalls.incrementAndGet()
                        TrackArtist(allowed("portrait/$id"), null, name = "Target-$lang")
                    }
                },
            )
            val hold1 = async(Dispatchers.Default) { enricher.preview("UC_hold1") }
            val hold2 = async(Dispatchers.Default) { enricher.preview("UC_hold2") }
            withTimeout(3_000) { holdsEntered.await() }
            val queued = async(start = CoroutineStart.UNDISPATCHED) { enricher.preview("UC_target") }
            language = "ru"
            holdGate.complete(Unit)
            assertNull(withTimeout(3_000) { hold1.await() })
            assertNull(withTimeout(3_000) { hold2.await() })
            assertNull(withTimeout(3_000) { queued.await() })
            assertEquals(0, targetCalls.get(), "queued request must not dispatch through bound callback under RU")
            assertTrue(boundCalls.none { it.first == "UC_target" })
            language = "en"
            val fresh = withTimeout(3_000) { enricher.preview("UC_target") }
            assertEquals("Target-en", fresh?.name)
            assertEquals(listOf(Triple("UC_target", 1L, "en")), boundCalls.filter { it.first == "UC_target" })
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun boundCallbackStaleRotationAndCatalogStaleFailureAreNotDeliveredOrCached() = runBlocking {
        val scope = scope()
        try {
            var generation = 1L
            val gate = CompletableDeferred<String?>()
            val entered = CompletableDeferred<Unit>()
            val calls = ArrayList<Triple<String, Long, String>>()
            val legacyCalls = AtomicInteger()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { generation },
                language = { "en" },
                lookup = { legacyCalls.incrementAndGet(); null },
                artist = { legacyCalls.incrementAndGet(); null },
                findArtist = { legacyCalls.incrementAndGet(); null },
                nowMs = { 1_000L },
                boundArtist = { id, gen, lang ->
                    calls += Triple(id, gen, lang)
                    if (calls.size == 1) {
                        entered.complete(Unit)
                        TrackArtist(allowed("portrait"), null, name = gate.await())
                    } else {
                        TrackArtist(allowed("portrait"), null, name = "Fresh-$gen-$lang")
                    }
                },
            )
            val stale = async(Dispatchers.Default) { enricher.preview("UC_rot") }
            withTimeout(3_000) { entered.await() }
            generation = 2L
            gate.complete("STALE")
            assertNull(withTimeout(3_000) { stale.await() })
            val fresh = withTimeout(3_000) { enricher.preview("UC_rot") }
            assertEquals("Fresh-2-en", fresh?.name)
            assertEquals(listOf(Triple("UC_rot", 1L, "en"), Triple("UC_rot", 2L, "en")), calls)
            assertEquals(0, legacyCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }

            val scope2 = scope()
            try {
                val attempts = AtomicInteger()
                val enricher2 = DesktopTrackEnricher(
                    scope = scope2,
                    generation = { 1L },
                    language = { "en" },
                    lookup = { null },
                    artist = { null },
                    findArtist = { null },
                    nowMs = { 1_000L },
                    boundArtist = { _, _, _ ->
                        if (attempts.incrementAndGet() == 1) {
                            throw CatalogStaleException(1L, 2L)
                        }
                        TrackArtist(allowed("portrait"), null, name = "Recovered")
                    },
                )
                assertNull(withTimeout(3_000) { enricher2.preview("UC_stale") })
                val recovered = withTimeout(3_000) { enricher2.preview("UC_stale") }
                assertEquals("Recovered", recovered?.name)
                assertEquals(2, attempts.get(), "stale failure must not be negative-cached")
                withTimeout(1_000) { enricher2.closeAndJoin() }
            } finally {
                scope2.cancel()
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun boundLookupAndSearchCallbacksReceiveCapturedSession() = runBlocking {
        val scope = scope()
        try {
            val legacyCalls = AtomicInteger()
            val lookupArgs = ArrayList<Triple<String, Long, String>>()
            val searchArgs = ArrayList<Triple<String, Long, String>>()
            val artistArgs = ArrayList<Triple<String, Long, String>>()
            val enricher = DesktopTrackEnricher(
                scope = scope,
                generation = { 1L },
                language = { "en" },
                lookup = { legacyCalls.incrementAndGet(); null },
                artist = { legacyCalls.incrementAndGet(); null },
                findArtist = { legacyCalls.incrementAndGet(); null },
                nowMs = { 1_000L },
                boundLookup = { id, gen, lang ->
                    lookupArgs += Triple(id, gen, lang)
                    catalogCandidate(
                        videoId = id,
                        title = "Catalog title",
                        artists = listOf("Artist"),
                        artistIds = emptyList(),
                        album = "Catalog album",
                        albumId = "MPREb_catalog",
                    )
                },
                boundFindArtist = { name, gen, lang ->
                    searchArgs += Triple(name, gen, lang)
                    "UC_found"
                },
                boundArtist = { id, gen, lang ->
                    artistArgs += Triple(id, gen, lang)
                    TrackArtist(allowed("portrait"), null, name = "Artist")
                },
            )
            val song = Song("vid00000001", "vid00000001", listOf("Artist"), emptyList(), 0)
            val merged = withTimeout(3_000) { enricher.enrich(song) }
            assertNotNull(merged)
            assertEquals("Catalog title", merged.title)
            assertEquals(listOf("UC_found"), merged.artistIds)
            assertEquals(listOf(Triple("vid00000001", 1L, "en")), lookupArgs)
            assertEquals(listOf(Triple("Artist", 1L, "en")), searchArgs)
            assertEquals(listOf(Triple("UC_found", 1L, "en")), artistArgs)
            assertEquals(0, legacyCalls.get())
            withTimeout(1_000) { enricher.closeAndJoin() }
        } finally {
            scope.cancel()
        }
    }
}
