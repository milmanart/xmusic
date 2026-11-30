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
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.StreamInfo

/**
 * Downloads one stream with HTTP Range requests straight into the native ByteStore (RAM only).
 * xcore decides which bytes are needed next (header + Cues, the cluster at the playhead, then the rest).
 */
class StreamLoader(
    private val http: HttpClient,
    private val yt: InnerTube,
    initial: StreamInfo,
    private val track: AudioTrack,
    private val scope: CoroutineScope,
    private val onFatal: (Throwable) -> Unit,
) {
    private class Refused(val code: Int) : Exception("googlevideo HTTP $code")

    var stream: StreamInfo = initial
        private set
    private val kick = Channel<Unit>(Channel.CONFLATED)
    private var job: Job? = null

    // diagnostics
    var bytes = 0L
        private set
    var requests = 0
        private set
    var firstAudioMs = -1L
        private set
    /** Seconds left of YouTube's ad slot before the stream opens (0 when there is none). */
    val adSecondsLeft: Int get() = ((stream.availableAtMs - Platform.nowMs() + 999) / 1000).toInt().coerceAtLeast(0)

    fun start() {
        job = scope.launch(Dispatchers.IO) { run() }
    }

    /** Wake up now (seek, fetch limit lifted). */
    fun kick() {
        kick.trySend(Unit)
    }

    fun cancel() {
        job?.cancel()
        job = null
    }

    private suspend fun run() {
        val t0 = Platform.monoMs()
        val adWait = stream.availableAtMs - Platform.nowMs()
        if (adWait > 0) {
            // YouTube's own ad slot: googlevideo serves the stream only after it. We wait, we do not cut it.
            delay(adWait)
        }
        var chunk = FIRST_CHUNK
        var failures = 0
        val refused = mutableSetOf<String>()
        while (currentCoroutineContext().isActive) {
            val r = track.nextFetch(chunk)
            if (r == null) {
                withTimeoutOrNull(IDLE_POLL_MS) { kick.receive() }
                continue
            }
            try {
                fetch(r)
                failures = 0
                chunk = CHUNK
                if (firstAudioMs < 0 && track.info().decodedUntil > 0) firstAudioMs = Platform.monoMs() - t0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Refused) {
                // URL expired or this client got refused: resolve again, preferring another client.
                refused += stream.client
                stream = try {
                    yt.stream(stream.videoId, refused)
                } catch (e2: Exception) {
                    refused.clear()
                    delay(1500)
                    runCatching { yt.stream(stream.videoId) }.getOrElse {
                        onFatal(it)
                        delay(5000)
                        continue
                    }
                }
            } catch (e: Exception) {
                failures++
                if (failures == 6) onFatal(e)
                delay(minOf(10_000L, 300L shl minOf(failures, 5)))
            }
        }
    }

    private suspend fun fetch(r: LongRange) {
        requests++
        http.prepareGet(stream.url) {
            header(HttpHeaders.Range, "bytes=${r.first}-${r.last}")
            header(HttpHeaders.UserAgent, stream.userAgent)
        }.execute { resp ->
            val code = resp.status.value
            if (code == 403 || code == 410 || code == 401) throw Refused(code)
            if (code != 206 && code != 200) throw IllegalStateException("googlevideo HTTP $code")
            var off = if (code == 206) r.first else 0L
            val ch = resp.bodyAsChannel()
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = ch.readAvailable(buf, 0, buf.size)
                if (n < 0) break
                if (n == 0) continue
                track.feed(off, buf, 0, n)
                off += n
                bytes += n
            }
        }
    }

    private companion object {
        const val FIRST_CHUNK = 256 * 1024   // header + Cues + the first seconds in one request
        const val CHUNK = 1024 * 1024
        const val IDLE_POLL_MS = 250L
    }
}
