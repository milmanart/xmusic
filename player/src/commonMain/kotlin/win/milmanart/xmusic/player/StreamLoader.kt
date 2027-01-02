package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.innertube.AudioNetworkSpeed
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.InnerTubeException
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.StreamInfo
import win.milmanart.xmusic.platformLocked

/**
 * Downloads one stream with HTTP Range requests straight into the native ByteStore (RAM only).
 * xcore decides which bytes are needed next (header + Cues, the cluster at the playhead, then the rest).
 *
 * The loader is armed once by the player after the slot is registered as current or next; its local
 * reader lease closes exactly once when the loader job completes or an unstarted loader is cancelled.
 */
class StreamLoader(
    private val http: HttpClient,
    private val yt: InnerTube,
    initial: StreamInfo,
    private val track: AudioTrack,
    private val scope: CoroutineScope,
    private val quality: Quality,
    private val audioNetwork: AudioNetworkSpeed,
    private val onFatal: (Throwable) -> Unit,
    private val onReplacement: (StreamInfo) -> Unit,
    private val local: OfflineFile? = null,
    /** Optional refresh seam (tests/resolvers); when null [InnerTube.stream] with sameFileAs is used. */
    private val refresh: (suspend (Set<String>, StreamInfo) -> StreamInfo)? = null,
    /** Session/support stamp captured before the initial resolution; any change rejects delayed work. */
    private val expectedGeneration: Long = -1L,
    private val expectedSupportRevision: Long = -1L,
) {
    private class Refused(val code: Int) : Exception("googlevideo HTTP $code")

    private val stateLock = Any()
    private var started = false
    private var localReleased = false
    private var fatalSent = false
    private var job: Job? = null

    var stream: StreamInfo = initial
        private set
    private val kick = Channel<Unit>(Channel.CONFLATED)

    // diagnostics
    var bytes = 0L
        private set
    var requests = 0
        private set
    var firstAudioMs = -1L
        private set
    /** Seconds left of YouTube's ad slot before the stream opens (0 when there is none). */
    val adSecondsLeft: Int get() = ((stream.availableAtMs - Platform.nowMs() + 999) / 1000).toInt().coerceAtLeast(0)

    private fun releaseLocal() {
        val file = local ?: return
        val close = platformLocked(stateLock) {
            if (localReleased) false else {
                localReleased = true
                true
            }
        }
        if (close) runCatching { file.close() }
    }

    private fun reportFatal(e: Throwable) {
        val send = platformLocked(stateLock) {
            if (fatalSent) false else {
                fatalSent = true
                true
            }
        }
        if (send) onFatal(e)
    }

    /** Arms the loader exactly once. Calling again while armed/preloaded is a no-op. */
    fun start() {
        val arm = platformLocked(stateLock) {
            if (started) false else {
                started = true
                true
            }
        }
        if (!arm) return
        val task = scope.launch(Dispatchers.IO) {
            try {
                if (local == null) run() else readLocal(local)
            } finally {
                releaseLocal()
            }
        }
        platformLocked(stateLock) { job = task }
        task.invokeOnCompletion { releaseLocal() }
    }

    /** Wake up now (seek, fetch limit lifted). */
    fun kick() {
        kick.trySend(Unit)
    }

    fun cancel() {
        val state = platformLocked(stateLock) {
            val j = job
            val wasStarted = started
            job = null
            j to wasStarted
        }
        state.first?.cancel()
        if (!state.second) releaseLocal()
    }

    private fun checkSessionStamps(gen: Long, rev: Long): Boolean {
        if (expectedGeneration >= 0L && yt.catalogGeneration != gen) return false
        if (expectedSupportRevision >= 0L && yt.streamSupportRevision != rev) return false
        return true
    }

    private suspend fun readLocal(file: OfflineFile) {
        val buffer = ByteArray(128 * 1024)
        try {
            while (currentCoroutineContext().isActive) {
                if (track.info().error) throw StreamFailure.InvalidRepresentation("track_error")
                val range = track.nextFetch(buffer.size)
                if (range == null) {
                    if (track.info().error) throw StreamFailure.InvalidRepresentation("track_error")
                    withTimeoutOrNull(IDLE_POLL_MS) { kick.receive() }
                    if (track.info().error) throw StreamFailure.InvalidRepresentation("track_error")
                    continue
                }
                if (range.first < 0L || range.last < range.first) {
                    throw StreamFailure.InvalidRepresentation("bad_range")
                }
                val requested = range.last - range.first + 1L
                val count = minOf(requested, buffer.size.toLong()).toInt()
                if (count <= 0) throw StreamFailure.InvalidRepresentation("bad_range")
                if (range.first > file.length - count.toLong()) {
                    throw StreamFailure.InvalidRepresentation("local_range")
                }
                file.read(range.first, buffer, count)
                if (!currentCoroutineContext().isActive) return
                val rc = track.feed(range.first, buffer, 0, count)
                if (rc != 0) throw StreamFailure.InvalidRepresentation("xcore_feed")
                if (track.info().error) throw StreamFailure.InvalidRepresentation("track_error")
                bytes += count
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StreamFailure.InvalidRepresentation) {
            if (currentCoroutineContext().isActive) reportFatal(e)
        } catch (e: Exception) {
            if (currentCoroutineContext().isActive) reportFatal(StreamFailure.LocalRead(e))
        }
    }

    private suspend fun run() {
        val t0 = Platform.monoMs()
        val gen = yt.catalogGeneration
        val rev = yt.streamSupportRevision
        val requireGen = if (expectedGeneration >= 0L) expectedGeneration else gen
        val requireRev = if (expectedSupportRevision >= 0L) expectedSupportRevision else rev
        if (!checkSessionStamps(requireGen, requireRev)) {
            reportFatal(StreamFailure.StaleResult())
            return
        }
        val adWait = stream.availableAtMs - Platform.nowMs()
        if (adWait > 0) delay(adWait)
        if (!checkSessionStamps(requireGen, requireRev)) {
            reportFatal(StreamFailure.StaleResult())
            return
        }
        var chunk = FIRST_CHUNK
        var maxChunk = CHUNK
        var failures = 0
        var lastProgressAt = Platform.monoMs()
        var refreshRounds = 0
        val refusedClients = mutableSetOf<String>()

        while (currentCoroutineContext().isActive) {
            if (!checkSessionStamps(requireGen, requireRev)) {
                reportFatal(StreamFailure.StaleResult())
                return
            }
            if (track.info().error) {
                reportFatal(StreamFailure.InvalidRepresentation("track_error"))
                return
            }
            val r = track.nextFetch(chunk)
            if (r == null) {
                // Genuine idle (decoded PCM ready or a deliberate fetch limit): wait for a kick, poll errors.
                if (track.info().error) {
                    reportFatal(StreamFailure.InvalidRepresentation("track_error"))
                    return
                }
                withTimeoutOrNull(IDLE_POLL_MS) { kick.receive() }
                if (track.info().error) {
                    reportFatal(StreamFailure.InvalidRepresentation("track_error"))
                    return
                }
                continue
            }
            val networkGeneration = audioNetwork.generation
            val startedAt = Platform.monoMs()
            val offsetBefore = bytes
            try {
                fetch(r)
                if (bytes > offsetBefore) lastProgressAt = Platform.monoMs()
                audioNetwork.record(networkGeneration, bytes - offsetBefore, Platform.monoMs() - startedAt)
                failures = 0
                chunk = maxChunk
                if (firstAudioMs < 0 && track.info().decodedUntil > 0) firstAudioMs = Platform.monoMs() - t0
                if (track.info().error) throw StreamFailure.InvalidRepresentation("track_error")
            } catch (e: CancellationException) {
                throw e
            } catch (e: StreamFailure.InvalidRepresentation) {
                reportFatal(e)
                return
            } catch (e: Refused) {
                // Some googlevideo edges reject large Range requests with 403 before the URL is actually
                // exhausted (e.g. >= ~768 KiB). Shrink the range and retry the same offset before treating
                // the URL as refused; the smaller cap stays active for subsequent requests.
                var recovered = false
                var candidate: LongRange = r ?: return
                if (e.code == 403) {
                    while (candidate.last - candidate.first + 1L > MIN_CHUNK.toLong()) {
                        val currentLen = candidate.last - candidate.first + 1L
                        val smaller = maxOf(MIN_CHUNK.toLong(), minOf(maxChunk.toLong(), currentLen / 2L))
                        if (smaller >= currentLen) break
                        val next = candidate.first until
                            minOf(candidate.last + 1L, candidate.first + smaller)
                        try {
                            fetch(next)
                            if (bytes > offsetBefore) lastProgressAt = Platform.monoMs()
                            audioNetwork.record(networkGeneration, bytes - offsetBefore, Platform.monoMs() - startedAt)
                            failures = 0
                            maxChunk = minOf(maxChunk.toLong(), smaller).toInt()
                            chunk = maxChunk
                            if (firstAudioMs < 0 && track.info().decodedUntil > 0) {
                                firstAudioMs = Platform.monoMs() - t0
                            }
                            if (track.info().error) throw StreamFailure.InvalidRepresentation("track_error")
                            recovered = true
                            break
                        } catch (re: Refused) {
                            if (re.code != 403) break
                            candidate = next
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            reportFatal(
                                if (t is StreamFailure) t else StreamFailure.TransportExhausted("transport_exhausted", t),
                            )
                            return
                        }
                    }
                }
                if (recovered) continue
                refusedClients += stream.client
                if (refreshRounds >= MAX_REFRESH_ROUNDS) {
                    reportFatal(StreamFailure.RefreshExhausted(stream.identity))
                    return
                }
                refreshRounds++
                var refreshed: StreamInfo? = null
                var attempt = 0
                var terminalLogin: InnerTubeException? = null
                while (refreshed == null && attempt < MAX_SAME_FILE_ATTEMPTS) {
                    // Prefer the same/preferred client with a fresh URL first; only then exclude the refused
                    // client to try the remaining clients.
                    val skip = if (attempt == 0) emptySet() else refusedClients.toSet()
                    attempt++
                    val attemptGen = yt.catalogGeneration
                    val attemptRev = yt.streamSupportRevision
                    if (!checkSessionStamps(attemptGen, attemptRev)) {
                        reportFatal(StreamFailure.StaleResult())
                        return
                    }
                    val fresh = try {
                        refresh?.invoke(skip, stream) ?: yt.stream(
                            stream.videoId, quality, audioNetwork.tier(quality), skip, sameFileAs = stream,
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: InnerTubeException) {
                        if (yt.catalogGeneration != attemptGen || yt.streamSupportRevision != attemptRev ||
                            !checkSessionStamps(requireGen, requireRev)
                        ) {
                            reportFatal(StreamFailure.StaleResult())
                            return
                        }
                        if (e.loginRequired) {
                            terminalLogin = e
                            if (attempt < MAX_SAME_FILE_ATTEMPTS) continue
                            reportFatal(e)
                            return
                        }
                        if (attempt < MAX_SAME_FILE_ATTEMPTS) continue
                        reportFatal(StreamFailure.RefreshExhausted(stream.identity))
                        return
                    } catch (_: Exception) {
                        if (yt.catalogGeneration != attemptGen || yt.streamSupportRevision != attemptRev ||
                            !checkSessionStamps(requireGen, requireRev)
                        ) {
                            reportFatal(StreamFailure.StaleResult())
                            return
                        }
                        if (attempt < MAX_SAME_FILE_ATTEMPTS) continue
                        reportFatal(StreamFailure.RefreshExhausted(stream.identity))
                        return
                    }
                    if (yt.catalogGeneration != attemptGen || yt.streamSupportRevision != attemptRev ||
                        !checkSessionStamps(requireGen, requireRev)
                    ) {
                        reportFatal(StreamFailure.StaleResult())
                        return
                    }
                    if (fresh.identity != stream.identity) {
                        // A changed representation always gets a new native track and byte offset zero.
                        onReplacement(fresh)
                        return
                    }
                    val newAdWait = fresh.availableAtMs - Platform.nowMs()
                    if (newAdWait > 0) {
                        delay(newAdWait)
                        if (yt.catalogGeneration != attemptGen || yt.streamSupportRevision != attemptRev ||
                            !checkSessionStamps(requireGen, requireRev)
                        ) {
                            reportFatal(StreamFailure.StaleResult())
                            return
                        }
                    }
                    refreshed = fresh
                }
                if (refreshed == null) {
                    terminalLogin?.let { reportFatal(it) }
                        ?: reportFatal(StreamFailure.RefreshExhausted(stream.identity))
                    return
                }
                stream = refreshed
                // A fresh URL may be served by another edge; keep the safe/adapted chunk cap.
                chunk = maxChunk
            } catch (e: Exception) {
                if (failures == 0) audioNetwork.stall(networkGeneration)
                failures++
                if (failures >= MAX_FAILURES || Platform.monoMs() - lastProgressAt >= NO_PROGRESS_DEADLINE_MS) {
                    reportFatal(StreamFailure.TransportExhausted("transport_exhausted", e))
                    return
                }
                delay(minOf(10_000L, 300L shl minOf(failures, 5)))
            }
        }
    }

    private suspend fun fetch(r: LongRange) {
        if (r.first < 0L || r.last < r.first) throw StreamFailure.InvalidRepresentation("bad_range")
        requests++
        http.prepareGet(stream.url) {
            header(HttpHeaders.Range, "bytes=${r.first}-${r.last}")
            header(HttpHeaders.UserAgent, stream.userAgent)
        }.execute { resp ->
            val code = resp.status.value
            if (code == 403 || code == 410 || code == 401) throw Refused(code)
            val expectedLength: Long
            if (code == 206) {
                val range = resp.headers[HttpHeaders.ContentRange]?.let(CONTENT_RANGE::matchEntire)
                val start = range?.groupValues?.get(1)?.toLongOrNull()
                val end = range?.groupValues?.get(2)?.toLongOrNull()
                val total = range?.groupValues?.get(3)?.toLongOrNull()
                if (start != r.first || end == null || end < r.first || end > r.last || end >= stream.contentLength ||
                    total != stream.contentLength
                ) {
                    throw StreamFailure.InvalidRepresentation("range_mismatch")
                }
                expectedLength = end - r.first + 1L
            } else if (code == 200) {
                if (r.first != 0L) throw StreamFailure.InvalidRepresentation("range_ignored")
                expectedLength = stream.contentLength
            } else if (code == 416) {
                throw StreamFailure.InvalidRepresentation("range_unsatisfiable")
            } else {
                throw IllegalStateException("googlevideo HTTP $code")
            }
            if (expectedLength <= 0L) throw StreamFailure.InvalidRepresentation("empty_expected")
            val ch = resp.bodyAsChannel()
            val buf = ByteArray(64 * 1024)
            var received = 0L
            while (true) {
                val n = ch.readAvailable(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                if (received + n > expectedLength) throw StreamFailure.InvalidRepresentation("overrun")
                val rc = track.feed(r.first + received, buf, 0, n)
                if (rc != 0) throw StreamFailure.InvalidRepresentation("xcore_feed")
                received += n
                bytes += n
                if (track.info().error) throw StreamFailure.InvalidRepresentation("track_error")
            }
            if (received == 0L) throw IllegalStateException("googlevideo empty response")
            if (received < expectedLength) throw IllegalStateException("googlevideo truncated response")
            if (received > expectedLength) throw StreamFailure.InvalidRepresentation("overrun")
        }
    }

    private companion object {
        val CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")
        const val FIRST_CHUNK = 256 * 1024   // header + Cues + the first seconds in one request
        // 512 KiB stays below googlevideo's Range-size throttling (~768 KiB on some edges) while keeping
        // throughput reasonable; a 403 on any range shrinks further down to MIN_CHUNK before refreshing.
        const val CHUNK = 512 * 1024
        const val MIN_CHUNK = 64 * 1024
        const val IDLE_POLL_MS = 250L
        const val MAX_FAILURES = 6
        const val MAX_REFRESH_ROUNDS = 2
        const val MAX_SAME_FILE_ATTEMPTS = 2
        const val NO_PROGRESS_DEADLINE_MS = 60_000L
    }
}
