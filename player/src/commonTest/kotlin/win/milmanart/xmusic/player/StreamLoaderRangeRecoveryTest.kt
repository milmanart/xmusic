package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Headers
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.innertube.AudioNetworkSpeed
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.StreamInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Regression: googlevideo edges may reject large Range requests with 403; the loader must shrink first. */
class StreamLoaderRangeRecoveryTest {
    private val rangeRe = Regex("""bytes=(\d+)-(\d+)""")
    private val contentRangeRe = Regex("""bytes (\d+)-(\d+)/(\d+)""")

    private class GapTrack(private val length: Long) : AudioTrack {
        private val received = BooleanArray(length.toInt())
        @Volatile var fedBytes: Long = 0L
        @Volatile var nextFetchMax: Int = 0
        @Volatile var released: Boolean = false

        override val id: Long = 1L

        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int {
            if (offset < 0 || len <= 0 || offset + len > length) return -1
            for (i in 0 until len) {
                val p = (offset + i).toInt()
                if (!received[p]) {
                    received[p] = true
                    fedBytes++
                }
            }
            return 0
        }

        override fun nextFetch(maxLen: Int): LongRange? {
            nextFetchMax = maxLen
            var i = 0
            while (i < received.size && received[i]) i++
            if (i >= received.size) return null
            var j = i
            while (j < received.size && !received[j] && j - i < maxLen) j++
            return i.toLong()..(j - 1).toLong()
        }

        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 1, durationSamples = 48_000, contentLength = length,
            bytesResident = fedBytes, pcmBytes = 0, decodedUntil = 0,
        )
        override fun release() { released = true }
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 0
        override fun instReadyUntil(from: Long, host: Boolean): Long = 0
        override fun hostInstSelected(): Boolean = false
    }

    private fun stream(url: String, length: Long) = StreamInfo(
        videoId = "vidRange4031",
        itag = 251,
        url = url,
        contentLength = length,
        kbps = 160,
        durationMs = 180_000,
        indexEnd = 0,
        client = "VISIONOS",
        userAgent = "xMusic/test",
        availableAtMs = 0,
        expiresAtMs = Long.MAX_VALUE,
        loudnessDb = null,
    )

    private fun rangeHeaders(start: Long, end: Long, total: Long): Headers = Headers.build {
        append(HttpHeaders.ContentRange, "bytes $start-$end/$total")
        append(HttpHeaders.ContentType, "application/octet-stream")
    }

    private suspend fun awaitDone(track: GapTrack, fatal: () -> Throwable?, timeoutMs: Long = 10_000) {
        withTimeout(timeoutMs) {
            while (track.fedBytes < track.info().contentLength && fatal() == null) delay(5)
        }
    }

    @Test
    fun largeRange403ShrinksAndFinishesDownload() = runBlocking {
        val total = 3L * 1024 * 1024
        val maxAllowed = 300 * 1024
        val seenSizes = mutableListOf<Long>()
        val engine = MockEngine { request ->
            val m = rangeRe.find(request.headers[HttpHeaders.Range].orEmpty())
                ?: error("missing Range header")
            val start = m.groupValues[1].toLong()
            val end = m.groupValues[2].toLong()
            val len = end - start + 1
            synchronized(seenSizes) { seenSizes += len }
            if (len > maxAllowed) {
                respond("", HttpStatusCode.Forbidden)
            } else {
                val body = ByteArray(len.toInt()) { ((start + it) % 251).toByte() }
                respond(body, HttpStatusCode.PartialContent, rangeHeaders(start, end, total))
            }
        }
        val http = HttpClient(engine)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val yt = InnerTube(http)
            val track = GapTrack(total)
            var fatal: Throwable? = null
            val loader = StreamLoader(
                http = http,
                yt = yt,
                initial = stream("https://example.invalid/audio", total),
                track = track,
                scope = scope,
                quality = Quality.HIGH,
                audioNetwork = AudioNetworkSpeed(),
                onFatal = { fatal = it },
                onReplacement = {},
            )
            loader.start()
            awaitDone(track, { fatal })
            assertNull(fatal, "range-size 403 must be recovered by shrinking, not fatal")
            assertEquals(total, track.fedBytes)
            assertTrue(seenSizes.any { it == 512L * 1024 }, "the first 512 KiB attempt must be observed")
            assertTrue(seenSizes.any { it > maxAllowed }, "the 403 for the large range must be observed")
            assertTrue(seenSizes.count { it <= maxAllowed } >= 2, "multiple smaller range requests must succeed")
            assertTrue(seenSizes.filter { it <= maxAllowed }.all { it <= 256L * 1024 }, "shrunk cap must persist")
            assertTrue(loader.bytes == total)
            assertTrue(track.nextFetchMax <= 256 * 1024)
        } finally {
            scope.cancel()
            http.close()
        }
    }

    @Test
    fun persistentRange403RefreshesPreferredClientFirst() = runBlocking {
        val total = 512L * 1024
        val refreshSkips = mutableListOf<Set<String>>()
        val engine = MockEngine { request ->
            if (request.url.encodedPath != "/new") {
                respond("", HttpStatusCode.Forbidden)
            } else {
                val m = rangeRe.find(request.headers[HttpHeaders.Range].orEmpty())
                    ?: error("missing Range header")
                val start = m.groupValues[1].toLong()
                val end = m.groupValues[2].toLong()
                val body = ByteArray((end - start + 1).toInt()) { 7 }
                respond(body, HttpStatusCode.PartialContent, rangeHeaders(start, end, total))
            }
        }
        val http = HttpClient(engine)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val yt = InnerTube(http)
            val track = GapTrack(total)
            var fatal: Throwable? = null
            val old = stream("https://example.invalid/old", total)
            val loader = StreamLoader(
                http = http,
                yt = yt,
                initial = old,
                track = track,
                scope = scope,
                quality = Quality.HIGH,
                audioNetwork = AudioNetworkSpeed(),
                onFatal = { fatal = it },
                onReplacement = {},
                refresh = { skip, sameFileAs ->
                    refreshSkips += skip
                    sameFileAs.copy(url = "https://example.invalid/new")
                },
            )
            loader.start()
            awaitDone(track, { fatal })
            assertNull(fatal)
            assertEquals(total, track.fedBytes)
            assertEquals(listOf(emptySet<String>()), refreshSkips, "same/preferred client must be retried before excluding it")
            assertEquals("https://example.invalid/new", loader.stream.url)
        } finally {
            scope.cancel()
            http.close()
        }
    }
}
