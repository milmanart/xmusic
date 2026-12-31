package win.milmanart.xmusic.desktop

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.get
import okhttp3.OkHttpClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.audio.CachedAudioProbe
import win.milmanart.xmusic.audio.WEBM_OPUS
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.JsChallengeSolver
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.noRedirectHttpClient
import win.milmanart.xmusic.player.DownloadRepresentationLost
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.downloadTrackAudioDetailed
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Exercises the desktop -> player range transfer layer entirely against a loopback-only HTTP server. Every
 * outgoing request is rewritten to 127.0.0.1 by an OkHttp interceptor, so the test can never reach the network.
 */
/**
 * The production single-exchange interceptor is internal to :base and the production factory has no loopback
 * rewrite seam yet, so rewritten loopback clients reuse the actual production interceptor class instead of a
 * test-local copy. Tests below also exercise the public production factory directly on loopback URLs.
 */
private fun productionSingleExchangeInterceptor(): okhttp3.Interceptor {
    val type = Class.forName("win.milmanart.xmusic.SingleExchangeNetworkInterceptor")
    return type.getDeclaredConstructor().newInstance() as okhttp3.Interceptor
}

class DesktopRangeTransferTest {
    private class FakeSolver : JsChallengeSolver {
        override suspend fun solve(
            playerKey: String,
            getPlayerJs: suspend () -> String,
            nChallenges: List<String>,
            sigChallenges: List<String>,
        ): Pair<Map<String, String>, Map<String, String>> =
            emptyMap<String, String>() to emptyMap()
    }

    private class RangeHarness(
        playerResponse: (Int) -> String,
        cdn: (HttpExchange, Int, String?) -> Unit,
        other: ((HttpExchange, String) -> Unit)? = null,
    ) : AutoCloseable {
        val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val playerCalls = AtomicInteger()
        val cdnCalls = AtomicInteger()
        val ranges = Collections.synchronizedList(ArrayList<String?>())
        val requests = Collections.synchronizedList(ArrayList<String>())
        val http: HttpClient
        val httpNoFollow: HttpClient
        val yt: InnerTube
        val ytNoFollow: InnerTube

        init {
            server.createContext("/") { exchange ->
                try {
                    val path = exchange.requestURI.path
                    requests.add("${exchange.requestMethod} $path")
                    if (path.startsWith("/cdn/")) {
                        val call = cdnCalls.incrementAndGet()
                        val range = exchange.requestHeaders.getFirst("Range")
                        ranges.add(range)
                        cdn(exchange, call, range)
                    } else if (path.endsWith("/player")) {
                        exchange.requestBody.use { it.readBytes() }
                        val index = playerCalls.incrementAndGet()
                        val body = playerResponse(index).toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    } else if (other != null) {
                        other.invoke(exchange, path)
                    } else {
                        exchange.requestBody.use { it.readBytes() }
                        val body = "{}".toByteArray(Charsets.UTF_8)
                        exchange.responseHeaders.add("Content-Type", "application/json")
                        exchange.sendResponseHeaders(200, body.size.toLong())
                        exchange.responseBody.use { it.write(body) }
                    }
                } catch (t: Throwable) {
                    runCatching { exchange.close() }
                }
            }
            server.executor = Executors.newCachedThreadPool { r ->
                Thread(r, "w3f-range-loopback").apply { isDaemon = true }
            }
            server.start()
            val port = server.address.port
            fun rewriteChain(chain: okhttp3.Interceptor.Chain): okhttp3.Response {
                val original = chain.request()
                val rewritten = original.url.newBuilder()
                    .scheme("http")
                    .host("127.0.0.1")
                    .port(port)
                    .build()
                return chain.proceed(original.newBuilder().url(rewritten).build())
            }
            http = HttpClient(OkHttp) {
                engine {
                    addInterceptor { chain -> rewriteChain(chain) }
                }
            }
            val okNoFollow = OkHttpClient.Builder()
                .addInterceptor { chain -> rewriteChain(chain) }
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .addNetworkInterceptor(productionSingleExchangeInterceptor())
                .build()
            httpNoFollow = HttpClient(OkHttp) {
                engine { preconfigured = okNoFollow }
                followRedirects = false
                expectSuccess = false
            }
            yt = InnerTube(http, null, FakeSolver())
            ytNoFollow = InnerTube(http, null, FakeSolver(), httpNoRedirect = httpNoFollow)
        }

        override fun close() {
            runCatching { http.close() }
            runCatching { httpNoFollow.close() }
            runCatching { server.stop(0) }
        }
    }

    private fun data(total: Int): ByteArray = ByteArray(total) { i -> ((i * 37 + 11) and 0xFF).toByte() }

    private fun playerResponse(
        videoId: String,
        total: Long,
        itag: Int = 251,
        lastModified: String? = "v1",
    ): String {
        val lm = if (lastModified != null) ""","lastModified":"$lastModified"""" else ""
        return """{"playabilityStatus":{"status":"OK"},"streamingData":{"expiresInSeconds":"21600","adaptiveFormats":[""" +
            """{"itag":$itag,"mimeType":"audio/webm; codecs=opus","url":"https://rr1.googlevideo.com/cdn/videoplayback?itag=$itag&dur=1","contentLength":"$total","averageBitrate":160000,"audioSampleRate":"48000","audioChannels":2,"approxDurationMs":"60000"$lm}""" +
            """]},"videoDetails":{"lengthSeconds":"60","videoId":"$videoId"}}"""
    }

    private fun parseRange(range: String?): Pair<Long, Long> {
        val match = Regex("""bytes=(\d+)-(\d+)""").matchEntire(range ?: "") ?: error("bad range header: $range")
        return match.groupValues[1].toLong() to match.groupValues[2].toLong()
    }

    /** Serves an exact 206 slice for the requested Range from [bytes]. */
    private fun serve206(exchange: HttpExchange, bytes: ByteArray, range: String?, totalOverride: Long? = null) {
        val (start, end) = parseRange(range)
        val total = totalOverride ?: bytes.size.toLong()
        val from = start.toInt().coerceAtMost(bytes.size)
        val to = (end.toInt() + 1).coerceAtMost(bytes.size)
        val slice = if (from <= to) bytes.copyOfRange(from, to) else ByteArray(0)
        exchange.responseHeaders.add("Content-Range", "bytes $start-$end/$total")
        exchange.sendResponseHeaders(206, slice.size.toLong())
        exchange.responseBody.use { it.write(slice) }
    }

    private fun serve200(exchange: HttpExchange, body: ByteArray) {
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private class Sink {
        val out = ByteArrayOutputStream()
        val write: (ByteArray, Int) -> Unit = { buf, count -> out.write(buf, 0, count) }
        fun bytes(): ByteArray = out.toByteArray()
    }

    @Test
    fun accepts206InMultipleChunksExactBytesAndRanges() = runBlocking<Unit> {
        val total = 1_048_576 + 777
        val bytes = data(total)
        RangeHarness({ _ -> playerResponse("vid206Test1", total.toLong()) }, { exchange, _, range ->
            serve206(exchange, bytes, range)
        }).use { h ->
            val sink = Sink()
            val result = downloadTrackAudioDetailed(h.yt, h.http, "vid206Test1", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            assertNotNull(result, "complete 206 transfer must succeed")
            assertEquals(total.toLong(), result.bytes)
            assertEquals("opus", result.format.codec)
            assertEquals("webm", result.format.container)
            assertEquals(251, result.format.itag)
            assertNotNull(result.identity)
            assertTrue(sink.bytes().contentEquals(bytes), "written bytes must match the served representation exactly")
            assertEquals(
                listOf("bytes=0-1048575", "bytes=1048576-${total - 1}"),
                h.ranges.toList(),
                "transfer requests exact ascending ranges",
            )
            assertEquals(2, h.cdnCalls.get())
            assertTrue(h.playerCalls.get() >= 1)
            assertTrue(h.requests.all { it.isNotBlank() })
        }
    }

    @Test
    fun ignoredLateRangeThrowsRepresentationLostWithoutMixingBytes() = runBlocking<Unit> {
        val chunk = 1_048_576
        val total = chunk + 512
        val bytes = data(total)
        RangeHarness({ _ -> playerResponse("vidLateRng1", total.toLong()) }, { exchange, call, range ->
            if (call == 1) {
                serve206(exchange, bytes, range)
            } else {
                // Server ignores the late Range header and sends a full 200 body.
                serve200(exchange, bytes)
            }
        }).use { h ->
            val sink = Sink()
            val failure = runCatching {
                downloadTrackAudioDetailed(h.yt, h.http, "vidLateRng1", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            }.exceptionOrNull()
            assertIs<DownloadRepresentationLost>(failure, "ignored late Range must be a representation loss")
            assertEquals(251, failure.identity.itag)
            assertEquals("vidLateRng1", failure.identity.videoId)
            assertTrue(sink.bytes().contentEquals(bytes.copyOfRange(0, chunk)), "only the verified first range may reach the sink")
            assertEquals(2, h.cdnCalls.get())
            assertEquals(listOf("bytes=0-1048575", "bytes=1048576-${total - 1}"), h.ranges.toList())
        }
    }

    @Test
    fun truncated200ReturnsNullAndOversized200IsRepresentationLost() = runBlocking<Unit> {
        val total = 1_000
        val bytes = data(total)
        // Truncated 200: EOF before the declared total never completes.
        RangeHarness({ _ -> playerResponse("vidTrunc001", total.toLong()) }, { exchange, _, _ ->
            serve200(exchange, bytes.copyOfRange(0, 400))
        }).use { h ->
            val sink = Sink()
            val result = downloadTrackAudioDetailed(h.yt, h.http, "vidTrunc001", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            assertNull(result, "truncated 200 must not return a complete stream")
            assertEquals(400, sink.bytes().size, "only received bytes were written to the temporary sink")
        }
        // Oversized 200: more bytes than the declared representation length is a representation loss.
        RangeHarness({ _ -> playerResponse("vidOver0001", total.toLong()) }, { exchange, _, _ ->
            serve200(exchange, data(total + 1))
        }).use { h ->
            val sink = Sink()
            val failure = runCatching {
                downloadTrackAudioDetailed(h.yt, h.http, "vidOver0001", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            }.exceptionOrNull()
            assertIs<DownloadRepresentationLost>(failure, "oversized 200 must be rejected as representation loss")
            assertEquals(251, failure.identity.itag)
        }
    }

    @Test
    fun refusalRefreshesSameFileOnceAndExhaustedRefusalIsRepresentationLost() = runBlocking<Unit> {
        val total = 800
        val bytes = data(total)
        // First CDN request is refused; the same-file refresh succeeds on the retry.
        RangeHarness({ _ -> playerResponse("vidRefuse01", total.toLong(), lastModified = "v1") }, { exchange, call, range ->
            if (call == 1) {
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
            } else {
                serve206(exchange, bytes, range)
            }
        }).use { h ->
            val sink = Sink()
            val result = downloadTrackAudioDetailed(h.yt, h.http, "vidRefuse01", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            assertNotNull(result)
            assertTrue(sink.bytes().contentEquals(bytes))
            assertEquals(3, h.playerCalls.get(), "two guest resolutions plus one same-file refresh resolution")
            assertEquals(2, h.cdnCalls.get(), "one retry after refusal")
            assertEquals(total.toLong(), result.identity?.contentLength)
        }
        // Refusal twice exhausts the one allowed refresh and reports representation loss.
        RangeHarness({ _ -> playerResponse("vidRefuse02", total.toLong(), lastModified = "v1") }, { exchange, _, _ ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }).use { h ->
            val sink = Sink()
            val failure = runCatching {
                downloadTrackAudioDetailed(h.yt, h.http, "vidRefuse02", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            }.exceptionOrNull()
            assertIs<DownloadRepresentationLost>(failure)
            assertEquals("v1", failure.identity.lastModified)
            assertEquals(0, sink.bytes().size, "refused body must not write bytes")
            assertEquals(3, h.playerCalls.get(), "at most one same-file refresh resolution")
            assertEquals(2, h.cdnCalls.get())
        }
    }

    @Test
    fun changedRepresentationOnRefreshAndRangeTotalMismatchAreRejected() = runBlocking<Unit> {
        val total = 900
        // Same itag/length but the refreshed version marker differs: never mix two identities in one sink.
        RangeHarness(
            { call -> playerResponse("vidChanged1", total.toLong(), lastModified = if (call <= 2) "v1" else "v2") },
            { exchange, _, _ ->
                exchange.sendResponseHeaders(403, -1)
                exchange.close()
            },
        ).use { h ->
            val sink = Sink()
            val failure = runCatching {
                downloadTrackAudioDetailed(h.yt, h.http, "vidChanged1", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            }.exceptionOrNull()
            assertIs<DownloadRepresentationLost>(failure)
            assertEquals("v1", failure.identity.lastModified)
            assertEquals(0, sink.bytes().size)
            assertEquals(3, h.playerCalls.get(), "two initial guest resolutions plus one refresh")
            assertEquals(1, h.cdnCalls.get(), "identity mismatch is rejected before retrying CDN")
        }
        // A 206 whose Content-Range total disagrees with the declared representation is also a changed representation.
        RangeHarness({ _ -> playerResponse("vidRangeTot", total.toLong()) }, { exchange, _, range ->
            serve206(exchange, data(total), range, totalOverride = total.toLong() + 1)
        }).use { h ->
            val sink = Sink()
            val failure = runCatching {
                downloadTrackAudioDetailed(h.yt, h.http, "vidRangeTot", Quality.HIGH, total.toLong(), writeChunk = sink.write)
            }.exceptionOrNull()
            assertIs<DownloadRepresentationLost>(failure)
            assertEquals(0, sink.bytes().size, "mismatched range total must not be written")
        }
    }

    @Test
    fun withdrawalBeforeNextRangeStopsActualProductionAdapterHttpRequests() = runBlocking<Unit> {
        val chunk = 1_048_576
        val total = chunk + 777
        val bytes = data(total)
        val firstRequest = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val authorized = AtomicBoolean(true)
        RangeHarness({ _ -> playerResponse("vidWithdraw1", total.toLong()) }, { exchange, call, range ->
            if (call == 1) {
                firstRequest.countDown()
                releaseFirst.await(10, TimeUnit.SECONDS)
            }
            serve206(exchange, bytes, range)
        }).use { h ->
            // Authorization false prevents even the initial resolution request.
            val blockedResult = downloadTrackAudioDetailed(
                h.yt, h.http, "vidWithdraw0", Quality.HIGH, total.toLong(),
                writeChunk = { _, _ -> }, authorize = { false },
            )
            assertNull(blockedResult)
            assertEquals(0, h.playerCalls.get())
            assertEquals(0, h.cdnCalls.get())

            val sink = Sink()
            val result = CompletableDeferred<win.milmanart.xmusic.player.DownloadedStream?>()
            val job = launch(Dispatchers.IO) {
                result.complete(
                    downloadTrackAudioDetailed(
                        h.yt, h.http, "vidWithdraw1", Quality.HIGH, total.toLong(),
                        writeChunk = sink.write, authorize = { authorized.get() },
                    ),
                )
            }
            try {
                assertTrue(firstRequest.await(10, TimeUnit.SECONDS), "first range request should start")
                // Withdraw consent while the first HTTP range request is in flight; second range must not be sent.
                authorized.set(false)
                releaseFirst.countDown()
                withTimeout(5_000) { job.join() }
                assertNull(withTimeout(2_000) { result.await() })
                assertEquals(1, h.cdnCalls.get(), "withdrawal must prevent the second range HTTP request")
                assertEquals(1, h.ranges.size)
                assertTrue(sink.bytes().contentEquals(bytes.copyOfRange(0, chunk)), "only first verified range reached sink")
            } finally {
                releaseFirst.countDown()
                withTimeout(3_000) { job.join() }
            }
        }
    }

    private fun serveJson(exchange: HttpExchange, json: String) {
        exchange.requestBody.use { it.readBytes() }
        val body = json.toByteArray(Charsets.UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json")
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    @Test
    fun withdrawalDuringVisitorBootstrapPreventsPlayerAndCdnRequests() = runBlocking<Unit> {
        val bootstrapStarted = CountDownLatch(1)
        val releaseBootstrap = CountDownLatch(1)
        val bootstrapReleased = AtomicBoolean(false)
        val authorized = AtomicBoolean(true)
        RangeHarness(
            playerResponse = { error("player must not be requested after bootstrap withdrawal") },
            cdn = { _, _, _ -> error("CDN must not be requested after bootstrap withdrawal") },
            other = { exchange, path ->
                if (path.endsWith("/music/get_search_suggestions")) {
                    bootstrapStarted.countDown()
                    if (releaseBootstrap.await(10, TimeUnit.SECONDS)) bootstrapReleased.set(true)
                }
                serveJson(exchange, """{"responseContext":{"visitorData":"VDtest"}}""")
            },
        ).use { h ->
            val result = CompletableDeferred<win.milmanart.xmusic.player.DownloadedStream?>()
            val job = launch(Dispatchers.IO) {
                result.complete(
                    downloadTrackAudioDetailed(
                        h.yt, h.http, "vidVisit001", Quality.HIGH, 16_000L,
                        writeChunk = { _, _ -> }, authorize = { authorized.get() },
                    ),
                )
            }
            try {
                assertTrue(bootstrapStarted.await(10, TimeUnit.SECONDS), "visitor bootstrap should start")
                authorized.set(false)
                releaseBootstrap.countDown()
                withTimeout(5_000) { job.join() }
                assertTrue(bootstrapReleased.get(), "bootstrap gate must be released by countDown, not timeout")
                assertNull(withTimeout(2_000) { result.await() })
                assertEquals(0, h.playerCalls.get(), "withdrawal during bootstrap must prevent player requests")
                assertEquals(0, h.cdnCalls.get(), "withdrawal during bootstrap must prevent CDN requests")
                assertTrue(h.requests.none { it.contains("/player") || it.contains("/cdn/") })
            } finally {
                releaseBootstrap.countDown()
                withTimeout(3_000) { job.join() }
            }
        }
    }

    @Test
    fun withdrawalDuringFirstFailedPlayerResponsePreventsClientRetryAndCdnRequests() = runBlocking<Unit> {
        val playerStarted = CountDownLatch(1)
        val releasePlayer = CountDownLatch(1)
        val playerReleased = AtomicBoolean(false)
        val authorized = AtomicBoolean(true)
        RangeHarness(
            playerResponse = { call ->
                if (call == 1) {
                    playerStarted.countDown()
                    if (releasePlayer.await(10, TimeUnit.SECONDS)) playerReleased.set(true)
                    """{"playabilityStatus":{"status":"ERROR"}}"""
                } else {
                    error("second player client must not be requested after withdrawal")
                }
            },
            cdn = { _, _, _ -> error("CDN must not be requested after resolver withdrawal") },
            other = { exchange, _ ->
                serveJson(exchange, """{"responseContext":{"visitorData":"VDtest"}}""")
            },
        ).use { h ->
            val result = CompletableDeferred<win.milmanart.xmusic.player.DownloadedStream?>()
            val job = launch(Dispatchers.IO) {
                result.complete(
                    downloadTrackAudioDetailed(
                        h.yt, h.http, "vidFail001", Quality.HIGH, 16_000L,
                        writeChunk = { _, _ -> }, authorize = { authorized.get() },
                    ),
                )
            }
            try {
                assertTrue(playerStarted.await(10, TimeUnit.SECONDS), "first player client should start")
                authorized.set(false)
                releasePlayer.countDown()
                withTimeout(5_000) { job.join() }
                assertTrue(playerReleased.get(), "player gate must be released by countDown, not timeout")
                assertNull(withTimeout(2_000) { result.await() })
                assertEquals(1, h.playerCalls.get(), "withdrawal must prevent retry to the next player client")
                assertEquals(0, h.cdnCalls.get(), "withdrawal must prevent any CDN request")
                assertTrue(h.requests.count { it.contains("/player") } == 1)
            } finally {
                releasePlayer.countDown()
                withTimeout(3_000) { job.join() }
            }
        }
    }

    @Test
    fun productionAdapterWithdrawalDuringVisitorBootstrapStopsResolverNetwork() = runBlocking<Unit> {
        val bootstrapStarted = CountDownLatch(1)
        val releaseBootstrap = CountDownLatch(1)
        val bootstrapReleased = AtomicBoolean(false)
        RangeHarness(
            playerResponse = { error("player must not be requested after production withdrawal") },
            cdn = { _, _, _ -> error("CDN must not be requested after production withdrawal") },
            other = { exchange, path ->
                if (path.endsWith("/music/get_search_suggestions")) {
                    bootstrapStarted.countDown()
                    if (releaseBootstrap.await(10, TimeUnit.SECONDS)) bootstrapReleased.set(true)
                }
                serveJson(exchange, """{"responseContext":{"visitorData":"VDtest"}}""")
            },
        ).use { h ->
            val profile = Files.createTempDirectory("xmusic-ap-withdraw-")
            val root = Files.createTempDirectory("xmusic-ap-withdraw-root-")
            val scanner = DesktopMusicFolderScanner(
                fs = EmptyFolderFs(root),
                forbiddenRoots = { emptyList() },
                freeSpace = { Long.MAX_VALUE },
            )
            val store = DesktopDownloads.create(
                profileDir = profile,
                yt = h.yt,
                http = h.http,
                qualityProvider = { Quality.HIGH },
                toast = {},
                maskProvider = { 0 },
                scanner = scanner,
                ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            )
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                store.save(listOf(Song("vidVisit001", "Visit")))
                assertTrue(bootstrapStarted.await(10, TimeUnit.SECONDS), "production adapter should start visitor bootstrap")
                store.setFolderNetworkFallback(false)
                releaseBootstrap.countDown()
                store.awaitIdle()
                assertTrue(bootstrapReleased.get(), "production bootstrap gate must be released by countDown, not timeout")
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(0, h.playerCalls.get(), "withdrawal during bootstrap must stop resolver player requests")
                assertEquals(0, h.cdnCalls.get(), "withdrawal during bootstrap must stop CDN requests")
            } finally {
                releaseBootstrap.countDown()
                store.closeAndJoin()
                runCatching { Files.walk(profile).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
                runCatching { Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
            }
        }
    }

    @Test
    fun productionAdapterWithdrawalDuringFirstFailedPlayerResponseStopsRetryAndCdnRequests() = runBlocking<Unit> {
        val playerStarted = CountDownLatch(1)
        val releasePlayer = CountDownLatch(1)
        val playerReleased = AtomicBoolean(false)
        RangeHarness(
            playerResponse = { call ->
                if (call == 1) {
                    playerStarted.countDown()
                    if (releasePlayer.await(10, TimeUnit.SECONDS)) playerReleased.set(true)
                    """{"playabilityStatus":{"status":"ERROR"}}"""
                } else {
                    error("retry player request must not be sent after production withdrawal")
                }
            },
            cdn = { _, _, _ -> error("CDN must not be requested after production withdrawal") },
            other = { exchange, _ ->
                serveJson(exchange, """{"responseContext":{"visitorData":"VDtest"}}""")
            },
        ).use { h ->
            val profile = Files.createTempDirectory("xmusic-ap-fail-withdraw-")
            val root = Files.createTempDirectory("xmusic-ap-fail-withdraw-root-")
            val scanner = DesktopMusicFolderScanner(
                fs = EmptyFolderFs(root),
                forbiddenRoots = { emptyList() },
                freeSpace = { Long.MAX_VALUE },
            )
            val store = DesktopDownloads.create(
                profileDir = profile,
                yt = h.yt,
                http = h.http,
                qualityProvider = { Quality.HIGH },
                toast = {},
                maskProvider = { 0 },
                scanner = scanner,
                ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            )
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                store.save(listOf(Song("vidFail002", "Fail")))
                assertTrue(playerStarted.await(10, TimeUnit.SECONDS), "production adapter should start the first player request")
                store.setFolderNetworkFallback(false)
                releasePlayer.countDown()
                store.awaitIdle()
                assertTrue(playerReleased.get(), "production player gate must be released by countDown, not timeout")
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(1, h.playerCalls.get(), "withdrawal must prevent retry to another player client")
                assertEquals(0, h.cdnCalls.get(), "withdrawal must prevent CDN requests")
            } finally {
                releasePlayer.countDown()
                store.closeAndJoin()
                runCatching { Files.walk(profile).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
                runCatching { Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
            }
        }
    }

    private class EmptyFolderFs(private val root: Path) : MusicFileSystem {
        override fun validateRoot(root: Path, forbiddenRoots: List<Path>): ValidatedRoot {
            val normalized = root.toAbsolutePath().normalize()
            if (!FolderPathPolicy.samePath(normalized, this.root.toAbsolutePath().normalize())) {
                throw FolderException(win.milmanart.xmusic.player.SaveIssue.IO)
            }
            val stamp = FileStamp(7L, 1L, 0L, 1000L, WinAttributes.DIRECTORY, 1)
            return ValidatedRoot(normalized, listOf(StampedPath(normalized, stamp)), 7L)
        }

        override fun attributes(path: Path): PathAttributes? =
            if (FolderPathPolicy.samePath(path, root)) PathAttributes(WinAttributes.DIRECTORY, 0L, 1000L) else null

        override fun listDirectory(directory: Path): List<String>? = emptyList()

        override fun stamp(path: Path): FileStamp? =
            if (FolderPathPolicy.samePath(path, root)) {
                FileStamp(7L, 1L, 0L, 1000L, WinAttributes.DIRECTORY, 1)
            } else {
                null
            }
        override fun copyVerified(
            validatedRoot: ValidatedRoot,
            directoryStamps: Map<String, FileStamp>,
            sourcePath: Path,
            expectedFileStamp: FileStamp,
            part: Path,
            limit: Long,
            freeSpace: (Path) -> Long,
            stillCurrent: () -> Boolean,
            checkCancelled: () -> Unit,
        ): Long = 0L
    }

    @Test
    fun desktopDownloadsProductionWiringPassesWithdrawalToActualAdapter() = runBlocking<Unit> {
        val chunk = 1_048_576
        val total = chunk + 555
        val bytes = data(total)
        val firstRequest = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        RangeHarness({ _ -> playerResponse("missing", total.toLong()) }, { exchange, _, range ->
            firstRequest.countDown()
            releaseFirst.await(10, TimeUnit.SECONDS)
            serve206(exchange, bytes, range)
        }).use { h ->
            val profile = Files.createTempDirectory("xmusic-w3j-http-")
            val root = Files.createTempDirectory("xmusic-w3j-http-root-")
            val scanner = DesktopMusicFolderScanner(
                fs = EmptyFolderFs(root),
                forbiddenRoots = { emptyList() },
                freeSpace = { Long.MAX_VALUE },
            )
            val store = DesktopDownloads.create(
                profileDir = profile,
                yt = h.yt,
                http = h.http,
                qualityProvider = { Quality.HIGH },
                toast = {},
                maskProvider = { 0 },
                scanner = scanner,
                ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            )
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                assertEquals(FolderStatus.READY, store.state.value.folder.status)
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                store.save(listOf(Song("missing", "Missing")))
                assertTrue(firstRequest.await(10, TimeUnit.SECONDS), "production adapter should start range 1")
                store.setFolderNetworkFallback(false)
                releaseFirst.countDown()
                store.awaitIdle()
                assertTrue(store.state.value.saved.isEmpty())
                assertEquals(1, h.cdnCalls.get(), "withdrawal propagated into production transfer loop")
            } finally {
                releaseFirst.countDown()
                store.closeAndJoin()
                runCatching { Files.walk(profile).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
                runCatching { Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
            }
        }
    }

    @Test
    fun consentBoundCdnRedirectIsNotFollowedAfterWithdrawalOnProductionAdapter() = runBlocking<Unit> {
        val redirectEntered = CountDownLatch(1)
        val releaseRedirect = CountDownLatch(1)
        val redirectReleased = AtomicBoolean(false)
        val destinationCalls = AtomicInteger()
        RangeHarness(
            playerResponse = { _ -> playerResponse("vidRedirect1", 1_000L) },
            cdn = { exchange, _, _ ->
                val path = exchange.requestURI.path
                if (path == "/cdn/destination") {
                    destinationCalls.incrementAndGet()
                    exchange.responseHeaders.add("Content-Range", "bytes 0-999/1000")
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                } else {
                    redirectEntered.countDown()
                    if (releaseRedirect.await(10, TimeUnit.SECONDS)) redirectReleased.set(true)
                    exchange.responseHeaders.add("Location", "https://rr1.googlevideo.com/cdn/destination")
                    exchange.sendResponseHeaders(302, -1)
                    exchange.close()
                }
            },
        ).use { h ->
            val profile = Files.createTempDirectory("xmusic-ap-redirect-")
            val root = Files.createTempDirectory("xmusic-ap-redirect-root-")
            val scanner = DesktopMusicFolderScanner(
                fs = EmptyFolderFs(root),
                forbiddenRoots = { emptyList() },
                freeSpace = { Long.MAX_VALUE },
            )
            val store = DesktopDownloads.create(
                profileDir = profile,
                yt = h.ytNoFollow,
                http = h.http,
                consentHttp = h.httpNoFollow,
                qualityProvider = { Quality.HIGH },
                toast = {},
                maskProvider = { 0 },
                scanner = scanner,
                ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            )
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                store.save(listOf(Song("vidRedirect1", "Redirect")))
                assertTrue(redirectEntered.await(10, TimeUnit.SECONDS), "CDN redirect response should be gated")
                store.setFolderNetworkFallback(false)
                releaseRedirect.countDown()
                withTimeout(5_000L) { store.awaitIdle() }
                assertTrue(redirectReleased.get(), "redirect gate must be released by countDown, not timeout")
                assertEquals(0, destinationCalls.get(), "withdrawn consent must not follow redirect destination")
                assertTrue(h.requests.none { it.contains("/cdn/destination") })
                assertTrue(store.state.value.saved.isEmpty())
            } finally {
                releaseRedirect.countDown()
                store.closeAndJoin()
                runCatching { Files.walk(profile).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
                runCatching { Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
            }
        }
    }

    @Test
    fun consentBoundResolverGetRedirectIsNotFollowedAfterWithdrawal() = runBlocking<Unit> {
        val redirectEntered = CountDownLatch(1)
        val releaseRedirect = CountDownLatch(1)
        val redirectReleased = AtomicBoolean(false)
        val destinationCalls = AtomicInteger()
        RangeHarness(
            playerResponse = { error("player must not be requested after resolver GET withdrawal") },
            cdn = { _, _, _ -> error("CDN must not be requested after resolver GET withdrawal") },
            other = { exchange, path ->
                when {
                    path == "/iframe_api" -> {
                        redirectEntered.countDown()
                        if (releaseRedirect.await(10, TimeUnit.SECONDS)) redirectReleased.set(true)
                        exchange.responseHeaders.add("Location", "https://www.youtube.com/redirected-iframe")
                        exchange.sendResponseHeaders(302, -1)
                        exchange.close()
                    }
                    path == "/redirected-iframe" -> {
                        destinationCalls.incrementAndGet()
                        serveJson(exchange, "{}")
                    }
                    else -> serveJson(exchange, """{"responseContext":{"visitorData":"VDtest"}}""")
                }
            },
        ).use { h ->
            val result = CompletableDeferred<win.milmanart.xmusic.player.DownloadedStream?>()
            val authorized = AtomicBoolean(true)
            h.ytNoFollow.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val job = launch(Dispatchers.IO) {
                result.complete(
                    downloadTrackAudioDetailed(
                        h.ytNoFollow, h.httpNoFollow, "vidRedirect2", Quality.HIGH, 16_000L,
                        transferHttp = h.httpNoFollow,
                        writeChunk = { _, _ -> }, authorize = { authorized.get() },
                    ),
                )
            }
            try {
                assertTrue(redirectEntered.await(10, TimeUnit.SECONDS), "resolver GET redirect should be gated")
                authorized.set(false)
                releaseRedirect.countDown()
                withTimeout(5_000L) { job.join() }
                assertTrue(redirectReleased.get(), "redirect gate must be released by countDown, not timeout")
                assertNull(withTimeout(2_000L) { result.await() })
                assertEquals(0, destinationCalls.get(), "withdrawn consent must not follow resolver GET redirect")
                assertEquals(0, h.playerCalls.get())
                assertEquals(0, h.cdnCalls.get())
            } finally {
                releaseRedirect.countDown()
                withTimeout(3_000L) { job.join() }
            }
        }
    }

    @Test
    fun repeatedOnClickDuringGatedRangeDoesNotInterruptAuthorizedDownload() = runBlocking<Unit> {
        val chunk = 1_048_576
        val total = chunk + 777
        val bytes = data(total)
        val firstRangeEntered = CountDownLatch(1)
        val releaseRange = CountDownLatch(1)
        val rangeReleased = AtomicBoolean(false)
        RangeHarness({ _ -> playerResponse("vidRepeatOn1", total.toLong()) }, { exchange, call, range ->
            if (call == 1) {
                firstRangeEntered.countDown()
                if (releaseRange.await(10, TimeUnit.SECONDS)) rangeReleased.set(true)
            }
            serve206(exchange, bytes, range)
        }).use { h ->
            val profile = Files.createTempDirectory("xmusic-repeat-on-")
            val root = Files.createTempDirectory("xmusic-repeat-on-root-")
            val scanner = DesktopMusicFolderScanner(
                fs = EmptyFolderFs(root),
                forbiddenRoots = { emptyList() },
                freeSpace = { Long.MAX_VALUE },
            )
            val store = DesktopDownloads.create(
                profileDir = profile,
                yt = h.ytNoFollow,
                http = h.http,
                consentHttp = h.httpNoFollow,
                probe = { _, _ -> CachedAudioProbe(WEBM_OPUS, 48_000, 2, 48_000, 0) },
                qualityProvider = { Quality.HIGH },
                toast = {},
                maskProvider = { WEBM_OPUS },
                scanner = scanner,
                ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            )
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                assertTrue(store.state.value.folder.networkFallback)
                store.save(listOf(Song("vidRepeatOn1", "Repeat")))
                assertTrue(firstRangeEntered.await(10, TimeUnit.SECONDS), "first range should be in flight")
                // A duplicate On click must be coalesced at the ordered owner and keep the active consent revision.
                store.setFolderNetworkFallback(true)
                releaseRange.countDown()
                withTimeout(10_000L) { store.awaitIdle() }
                assertTrue(rangeReleased.get(), "range gate must be released by countDown, not timeout")
                assertEquals(1, store.state.value.saved.size, "active authorized download must complete")
                assertTrue(h.cdnCalls.get() >= 2, "second range must still be requested")
            } finally {
                releaseRange.countDown()
                store.closeAndJoin()
                runCatching { Files.walk(profile).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
                runCatching { Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
            }
        }
    }

    @Test
    fun productionNoRedirectClientBlocksAutomaticFollowUpOnGated503() = runBlocking<Unit> {
        val gateEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val released = AtomicBoolean(false)
        val physicalRequests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                physicalRequests.incrementAndGet()
                exchange.requestBody.use { it.readBytes() }
                gateEntered.countDown()
                if (release.await(10, TimeUnit.SECONDS)) released.set(true)
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            } catch (_: Throwable) {
                runCatching { exchange.close() }
            }
        }
        server.executor = Executors.newCachedThreadPool { r ->
            Thread(r, "w3f-production-503-loopback").apply { isDaemon = true }
        }
        server.start()
        val caller = noRedirectHttpClient()
        val outcome = CompletableDeferred<Result<Int>>()
        val job = launch(Dispatchers.IO) {
            outcome.complete(
                runCatching {
                    caller.get("http://127.0.0.1:${server.address.port}/gated503").status.value
                },
            )
        }
        try {
            assertTrue(gateEntered.await(10, TimeUnit.SECONDS), "production transport should reach the loopback server")
            release.countDown()
            withTimeout(5_000L) { job.join() }
            assertTrue(released.get(), "503 gate must be released by countDown, not timeout")
            val result = withTimeout(2_000L) { outcome.await() }
            assertTrue(result.isFailure, "production transport must abort the automatic 503 follow-up: $result")
            assertEquals(1, physicalRequests.get(), "503 Retry-After:0 must produce exactly one physical exchange")
        } finally {
            release.countDown()
            runCatching { withTimeout(3_000L) { job.join() } }
            server.stop(0)
        }
    }

    /**
     * Ordinary single-exchange handling of a plaintext 421 response, not automatic follow-up coverage: a loopback
     * HTTP/1.1 exchange is never coalesced, and OkHttp's RetryAndFollowUpInterceptor only follows 421 on a coalesced
     * HTTP/2 connection shared with another host (`Exchange.isCoalescedConnection`). This test therefore proves only
     * that the production client exposes the original 421 with one physical exchange. Genuine automatic 421 follow-up
     * blocking would need a coalesced HTTPS/HTTP/2 loopback server trusted by the production factory, which has no
     * trust or connection seam for that; automatic follow-up rejection is instead covered by
     * `productionNoRedirectClientBlocksAutomaticFollowUpOnGated503`, where `Retry-After: 0` really makes OkHttp issue
     * a follow-up on a non-coalesced exchange and the registered production network interceptor aborts it.
     */
    @Test
    fun productionNoRedirectClientReturnsNonCoalescedPlaintext421AfterSingleExchange() = runBlocking<Unit> {
        val physicalRequests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            try {
                val call = physicalRequests.incrementAndGet()
                exchange.requestBody.use { it.readBytes() }
                if (call == 1) {
                    exchange.responseHeaders.add("Location", "http://127.0.0.1:${server.address.port}/retry")
                    exchange.sendResponseHeaders(421, -1)
                    exchange.close()
                } else {
                    val body = "{}".toByteArray(Charsets.UTF_8)
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
            } catch (_: Throwable) {
                runCatching { exchange.close() }
            }
        }
        server.executor = Executors.newCachedThreadPool { r ->
            Thread(r, "w3f-production-421-loopback").apply { isDaemon = true }
        }
        server.start()
        try {
            val response = withTimeout(5_000L) {
                noRedirectHttpClient().get("http://127.0.0.1:${server.address.port}/original")
            }
            assertEquals(421, response.status.value, "production transport must expose the original 421 response")
            assertEquals(1, physicalRequests.get(), "421 must not produce a second physical exchange")
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun consentBoundCdn503RetryAfterZeroIsNotRepeatedAfterWithdrawal() = runBlocking<Unit> {
        val gateEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val released = AtomicBoolean(false)
        val cdnRequests = AtomicInteger()
        RangeHarness(
            playerResponse = { _ -> playerResponse("vid503Cdn01", 1_000L) },
            cdn = { exchange, _, _ ->
                cdnRequests.incrementAndGet()
                gateEntered.countDown()
                if (release.await(10, TimeUnit.SECONDS)) released.set(true)
                exchange.responseHeaders.add("Retry-After", "0")
                exchange.sendResponseHeaders(503, -1)
                exchange.close()
            },
        ).use { h ->
            val profile = Files.createTempDirectory("xmusic-503-cdn-")
            val root = Files.createTempDirectory("xmusic-503-cdn-root-")
            val scanner = DesktopMusicFolderScanner(
                fs = EmptyFolderFs(root),
                forbiddenRoots = { emptyList() },
                freeSpace = { Long.MAX_VALUE },
            )
            val store = DesktopDownloads.create(
                profileDir = profile,
                yt = h.ytNoFollow,
                http = h.http,
                consentHttp = h.httpNoFollow,
                qualityProvider = { Quality.HIGH },
                toast = {},
                maskProvider = { 0 },
                scanner = scanner,
                ioDispatcher = Dispatchers.IO.limitedParallelism(1),
            )
            try {
                assertEquals(DownloadsInitState.READY, store.awaitInitialized())
                store.selectMusicFolder(root)
                store.awaitIdle()
                store.setFolderNetworkFallback(true)
                store.awaitIdle()
                store.save(listOf(Song("vid503Cdn01", "Cdn503")))
                assertTrue(gateEntered.await(10, TimeUnit.SECONDS), "CDN 503 response should be gated")
                store.setFolderNetworkFallback(false)
                release.countDown()
                withTimeout(5_000L) { store.awaitIdle() }
                assertTrue(released.get(), "CDN 503 gate must be released by countDown, not timeout")
                assertEquals(1, cdnRequests.get(), "503 Retry-After:0 must not issue a second physical CDN request")
            } finally {
                release.countDown()
                store.closeAndJoin()
                runCatching { Files.walk(profile).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
                runCatching { Files.walk(root).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } } }
            }
        }
    }

    @Test
    fun consentBoundResolver503RetryAfterZeroIsNotRepeatedAfterWithdrawal() = runBlocking<Unit> {
        val gateEntered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val released = AtomicBoolean(false)
        val iframeRequests = AtomicInteger()
        RangeHarness(
            playerResponse = { error("player must not be requested after resolver 503 withdrawal") },
            cdn = { _, _, _ -> error("CDN must not be requested after resolver 503 withdrawal") },
            other = { exchange, path ->
                if (path == "/iframe_api") {
                    iframeRequests.incrementAndGet()
                    gateEntered.countDown()
                    if (release.await(10, TimeUnit.SECONDS)) released.set(true)
                    exchange.responseHeaders.add("Retry-After", "0")
                    exchange.sendResponseHeaders(503, -1)
                    exchange.close()
                } else {
                    serveJson(exchange, """{"responseContext":{"visitorData":"VDtest"}}""")
                }
            },
        ).use { h ->
            h.ytNoFollow.setCookie("SAPISID=sid; __Secure-3PAPISID=psid")
            val authorized = AtomicBoolean(true)
            val result = CompletableDeferred<win.milmanart.xmusic.player.DownloadedStream?>()
            val job = launch(Dispatchers.IO) {
                result.complete(
                    downloadTrackAudioDetailed(
                        h.ytNoFollow, h.httpNoFollow, "vid503Res01", Quality.HIGH, 16_000L,
                        transferHttp = h.httpNoFollow,
                        writeChunk = { _, _ -> }, authorize = { authorized.get() },
                    ),
                )
            }
            try {
                assertTrue(gateEntered.await(10, TimeUnit.SECONDS), "resolver 503 response should be gated")
                authorized.set(false)
                release.countDown()
                withTimeout(5_000L) { job.join() }
                assertTrue(released.get(), "resolver 503 gate must be released by countDown, not timeout")
                assertNull(withTimeout(2_000L) { result.await() })
                assertEquals(1, iframeRequests.get(), "503 Retry-After:0 must not issue a second physical resolver request")
                assertEquals(0, h.playerCalls.get())
                assertEquals(0, h.cdnCalls.get())
            } finally {
                release.countDown()
                withTimeout(3_000L) { job.join() }
            }
        }
    }

    @Test
    fun cancellationPropagatesAndDoesNotHangOnStalledBody() = runBlocking<Unit> {
        val total = 10_000
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val bytes = data(total)
        RangeHarness({ _ -> playerResponse("vidCancel01", total.toLong()) }, { exchange, _, range ->
            val (start, end) = parseRange(range)
            exchange.responseHeaders.add("Content-Range", "bytes $start-$end/${bytes.size}")
            exchange.sendResponseHeaders(206, (end - start + 1))
            val out = exchange.responseBody
            out.write(bytes, 0, 128)
            out.flush()
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            runCatching { out.close() }
        }).use { h ->
            val failure = CompletableDeferred<Throwable?>()
            val job = launch(Dispatchers.Default) {
                try {
                    downloadTrackAudioDetailed(h.yt, h.http, "vidCancel01", Quality.HIGH, total.toLong()) { _, _ -> Unit }
                    failure.complete(null)
                } catch (t: Throwable) {
                    failure.complete(t)
                    if (t is CancellationException) throw t
                }
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS), "loopback server should start the stalled range body")
                job.cancel()
                withTimeout(3_000) { job.join() }
                assertTrue(job.isCancelled, "download coroutine must cancel")
                val thrown = withTimeout(2_000) { failure.await() }
                assertIs<CancellationException>(thrown, "cancellation must propagate instead of returning a partial stream")
            } finally {
                release.countDown()
                withTimeout(3_000) { job.join() }
            }
        }
    }
}
