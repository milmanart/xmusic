package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.utils.io.readAvailable
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song

@Serializable
data class Download(val song: Song, val bytes: Long, val manual: Boolean)

@Serializable
data class OfflineList(val title: String, val ids: List<String>)

const val BYTES_PER_GB = 1024L * 1024 * 1024
const val DOWNLOAD_MIN_MAX_BYTES = BYTES_PER_GB
const val DOWNLOAD_DEFAULT_MAX_BYTES = BYTES_PER_GB
const val DOWNLOAD_HEADROOM_BYTES = 256L * 1024 * 1024

/** Maximum integer GB selectable on the storage slider (100% = currently free space + saved downloads). */
fun downloadMaxGb(availableBytes: Long): Int =
    ((availableBytes - DOWNLOAD_HEADROOM_BYTES).coerceAtLeast(BYTES_PER_GB) / BYTES_PER_GB)
        .toInt()
        .coerceAtLeast(1)

/** Snaps and clamps a requested download budget to 1 GB steps within available storage. */
fun clampDownloadBudgetBytes(bytes: Long, availableBytes: Long): Long {
    val maxGb = downloadMaxGb(availableBytes)
    val gb = ((bytes.coerceAtLeast(0L) + BYTES_PER_GB / 2) / BYTES_PER_GB).toInt().coerceIn(1, maxGb)
    return gb.toLong() * BYTES_PER_GB
}

fun downloadBudgetPercent(selectedGb: Int, maxGb: Int): Int =
    if (maxGb <= 0) 100 else (selectedGb * 100.0 / maxGb).roundToInt().coerceIn(1, 100)

data class DownloadState(
    val smart: Boolean = false,
    val saved: List<Download> = emptyList(),
    val groups: Map<String, OfflineList> = emptyMap(),
    val progress: String? = null,
    val maxBytes: Long = DOWNLOAD_DEFAULT_MAX_BYTES,
    val availableBytes: Long = 0L,
)

interface Downloads {
    val state: StateFlow<DownloadState>
    fun refreshStorage()
    fun smart(enabled: Boolean)
    /** Storage budget for downloads in bytes (manual downloads are never evicted). */
    fun setMaxBytes(bytes: Long)
    fun save(songs: List<Song>, group: String = "", title: String = "")
    fun remove(id: String)
    fun heard(song: Song)
    fun open(id: String): OfflineFile?
}

interface OfflineFile {
    val length: Long
    fun read(offset: Long, buffer: ByteArray, count: Int)
    fun close()
}

private class DownloadRefused(val code: Int) : Exception("googlevideo HTTP $code")

private val DOWNLOAD_CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")
private const val DOWNLOAD_CHUNK_BYTES = 1024L * 1024

/** Downloads a single audio stream directly via HTTP Range requests into [writeChunk]. */
suspend fun downloadTrackAudio(
    yt: InnerTube,
    http: HttpClient,
    videoId: String,
    quality: Quality,
    maxBytes: Long,
    writeChunk: (ByteArray, Int) -> Unit,
): Long {
    if (maxBytes <= 0L) return 0L
    val tier = if (quality == Quality.LOW) AudioTier.LOW else AudioTier.HIGH
    val refused = mutableSetOf<String>()
    var stream = yt.stream(videoId, quality, tier)
    var adWait = stream.availableAtMs - Platform.nowMs()
    if (adWait > 0) delay(adWait)
    val totalLength = stream.contentLength
    if (totalLength <= 0L || totalLength > maxBytes) return 0L

    var offset = 0L
    var refreshes = 0
    val buf = ByteArray(64 * 1024)
    while (offset < totalLength) {
        val end = minOf(offset + DOWNLOAD_CHUNK_BYTES - 1L, totalLength - 1L)
        try {
            http.prepareGet(stream.url) {
                header(HttpHeaders.Range, "bytes=$offset-$end")
                header(HttpHeaders.UserAgent, stream.userAgent)
            }.execute { resp ->
                val code = resp.status.value
                if (code == 401 || code == 403 || code == 410) throw DownloadRefused(code)
                if (code != 206 && code != 200) throw IllegalStateException("googlevideo HTTP $code")
                val expectedEnd: Long
                if (code == 206) {
                    val range = resp.headers[HttpHeaders.ContentRange]?.let(DOWNLOAD_CONTENT_RANGE::matchEntire)
                    val start = range?.groupValues?.get(1)?.toLongOrNull()
                    val rEnd = range?.groupValues?.get(2)?.toLongOrNull()
                    val total = range?.groupValues?.get(3)?.toLongOrNull()
                    if (start != offset || rEnd == null || rEnd < offset || rEnd > end || total != totalLength) {
                        throw IllegalStateException("googlevideo returned a different byte range")
                    }
                    expectedEnd = rEnd + 1L
                } else {
                    if (offset != 0L) throw IllegalStateException("googlevideo ignored the byte range")
                    expectedEnd = totalLength
                }
                val ch = resp.bodyAsChannel()
                while (true) {
                    val n = ch.readAvailable(buf, 0, buf.size)
                    if (n < 0) break
                    if (n == 0) continue
                    if (offset + n > expectedEnd || offset + n > maxBytes) {
                        throw IllegalStateException("googlevideo sent more bytes than expected")
                    }
                    writeChunk(buf, n)
                    offset += n
                }
                if (code == 206 && offset < expectedEnd) {
                    throw IllegalStateException("googlevideo truncated response")
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: DownloadRefused) {
            if (refreshes >= 1) return 0L
            refreshes++
            refused += stream.client
            stream = yt.stream(videoId, quality, tier, refused, sameFileAs = stream)
            adWait = stream.availableAtMs - Platform.nowMs()
            if (adWait > 0) delay(adWait)
            if (stream.contentLength != totalLength) return 0L
        }
    }
    return if (offset == totalLength) offset else 0L
}

internal class ListenMeter {
    private var track = -1L
    private var last = -1L
    private var pos = 0L
    private var elapsed = 0L
    private var counted = false

    fun sample(id: Long, time: Long, position: Long, duration: Long, audible: Boolean): Boolean {
        if (id != track) {
            track = id
            elapsed = 0
            counted = false
        } else if (audible && last >= 0 && !counted) {
            val delta = position - pos
            val wall = time - last
            if (wall in 1..1999 && delta in 1..(wall + 250)) elapsed += minOf(wall, delta)
            if (elapsed >= (if (duration > 0) minOf(30_000L, duration / 2) else 30_000L)) {
                counted = true
                return true
            }
        }
        pos = position
        last = if (audible) time else -1
        return false
    }
}

@Serializable
data class Plays(val song: Song, val times: List<Long>)

const val MONTH_MS = 30L * 86400 * 1000
const val SMART_ADD_PLAYS = 4
const val SMART_KEEP_PLAYS = 1

fun rankedDownloads(
    plays: Map<String, Plays>,
    pinned: Set<String>,
    now: Long,
    existingSmart: Set<String> = emptySet(),
): List<Song> =
    plays.values.filter { it.song.videoId !in pinned }
        .map { p -> p.copy(times = p.times.filter { it > now - MONTH_MS }) }
        .filter { p ->
            val needed = if (p.song.videoId in existingSmart) SMART_KEEP_PLAYS else SMART_ADD_PLAYS
            p.times.size >= needed
        }
        .sortedWith(compareByDescending<Plays> { it.times.size }.thenByDescending { it.times.max() })
        .map { it.song }
