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
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.AudioTier
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.InnerTubeException
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.StreamAuthorizationRevoked
import win.milmanart.xmusic.innertube.StreamInfo

@Serializable
data class Download(
    val song: Song,
    val bytes: Long,
    val manual: Boolean,
    val format: AudioFormat? = null,
    val source: String = "network",
)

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
    val smartBytes: Long = 0,
    val manualBytes: Long = 0,
    val manualCount: Int = 0,
    val folder: FolderState = FolderState(),
    val unavailableIds: Set<String> = emptySet(),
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
    /**
     * Qualifying listen hook with an explicit network permission. When [allowNetwork] is false
     * (PC downloads-context playback) implementations must only record play bookkeeping and never
     * start a transfer; the default keeps legacy implementations network-free by doing nothing.
     */
    fun heard(song: Song, allowNetwork: Boolean) {
        if (allowNetwork) heard(song)
    }
    fun open(id: String): OfflineFile?
}

interface OfflineFile {
    val length: Long
    fun read(offset: Long, buffer: ByteArray, count: Int)
    fun close()

    /** Stored representation of this copy; null keeps the legacy WebM/Opus v1 default. */
    val format: AudioFormat? get() = null
    /** Where this copy came from (`network` or `folder`); folder copies never go to transport/Focus. */
    val source: String get() = "network"

    /**
     * Optional local decoder track. Returning null keeps the existing range-fed track; a mandatory
     * local decoder that fails must throw a typed error instead of streaming bytes into WebM.
     */
    fun createLocalTrack(engine: AudioEngine): AudioTrack? = null
}

/**
 * Typed download refusal/mismatch: the current representation cannot be continued into the same
 * write-only sink. Desktop restarts once with a fresh part excluding [identity].
 */
class DownloadRepresentationLost(val identity: FileIdentity) : Exception("download_representation_lost")

private class DownloadRefused(val code: Int) : Exception("googlevideo HTTP $code")

private class DownloadTransport(val code: Int) : Exception("googlevideo transport $code")

private val DOWNLOAD_CONTENT_RANGE = Regex("""bytes (\d+)-(\d+)/(\d+)""")
private const val DOWNLOAD_CHUNK_BYTES = 1024L * 1024

internal sealed interface DownloadRangeDecision {
    data class Ok(val expectedEndExclusive: Long) : DownloadRangeDecision
    data class Refused(val code: Int) : DownloadRangeDecision
    data class Lost(val reason: String) : DownloadRangeDecision
    data class Retryable(val code: Int) : DownloadRangeDecision
}

/**
 * Pure Content-Range/status decision for one download chunk. Mismatched start/end/total is a
 * representation loss (never feed a second identity into the sink); 401/403/410 are refusals;
 * other statuses are transport failures.
 */
internal fun evaluateDownloadRange(
    statusCode: Int,
    contentRange: String?,
    requestStart: Long,
    requestEnd: Long,
    expectedTotal: Long,
): DownloadRangeDecision {
    if (statusCode == 401 || statusCode == 403 || statusCode == 410) return DownloadRangeDecision.Refused(statusCode)
    if (statusCode == 206) {
        val match = contentRange?.let(DOWNLOAD_CONTENT_RANGE::matchEntire)
            ?: return DownloadRangeDecision.Lost("missing_content_range")
        val start = match.groupValues[1].toLongOrNull() ?: return DownloadRangeDecision.Lost("bad_range_start")
        val end = match.groupValues[2].toLongOrNull() ?: return DownloadRangeDecision.Lost("bad_range_end")
        val total = match.groupValues[3].toLongOrNull() ?: return DownloadRangeDecision.Lost("bad_range_total")
        if (start != requestStart) return DownloadRangeDecision.Lost("range_start_mismatch")
        if (end < start || end > requestEnd) return DownloadRangeDecision.Lost("range_end_mismatch")
        if (total != expectedTotal) return DownloadRangeDecision.Lost("range_total_mismatch")
        return DownloadRangeDecision.Ok(end + 1L)
    }
    if (statusCode == 200) {
        if (requestStart != 0L) return DownloadRangeDecision.Lost("range_ignored")
        return DownloadRangeDecision.Ok(expectedTotal)
    }
    if (statusCode == 416) return DownloadRangeDecision.Lost("range_unsatisfiable")
    return DownloadRangeDecision.Retryable(statusCode)
}

internal enum class DownloadBodyState { EMPTY, TRUNCATED, COMPLETE, OVERRUN }

/** Pure body-length check: empty/truncated 200 or 206 responses are never accepted as complete. */
internal fun downloadBodyState(received: Long, expected: Long): DownloadBodyState = when {
    received <= 0L -> DownloadBodyState.EMPTY
    received < expected -> DownloadBodyState.TRUNCATED
    received > expected -> DownloadBodyState.OVERRUN
    else -> DownloadBodyState.COMPLETE
}

/** Exact same-file identity equality for refresh (all eight fields, including nullable version marker). */
internal fun sameDownloadIdentity(a: FileIdentity, b: FileIdentity): Boolean = a == b

/**
 * Milliseconds to wait for the stream's ad slot, or null when it has already expired at [nowMs].
 */
internal fun downloadAdWaitMs(stream: StreamInfo, nowMs: Long): Long? {
    val expires = stream.expiresAtMs
    if (expires != Long.MAX_VALUE && expires > 0L) {
        if (expires <= nowMs) return null
        if (stream.availableAtMs >= expires) return null
    }
    return (stream.availableAtMs - nowMs).coerceAtLeast(0L)
}

private suspend fun awaitDownloadAvailable(stream: StreamInfo): Boolean {
    val wait = downloadAdWaitMs(stream, Platform.nowMs()) ?: return false
    if (wait > 0L) delay(wait)
    return true
}

/**
 * Downloads a single audio stream into [writeChunk] and returns the complete file description
 * (including the selected identity and stored format) or null. Throws [DownloadRepresentationLost]
 * on a representation mismatch or exhausted same-file refusal so the caller can restart once with
 * a fresh part excluding [identity]. Cancellation and typed LOGIN_REQUIRED are preserved.
 */
suspend fun downloadTrackAudioDetailed(
    yt: InnerTube,
    http: HttpClient,
    videoId: String,
    quality: Quality,
    maxBytes: Long,
    exclude: Set<FileIdentity> = emptySet(),
    /** Transport for CDN range GETs; production wires a non-redirecting/no-retry client for consent-bound transfers. */
    transferHttp: HttpClient = http,
    authorize: () -> Boolean = { true },
    writeChunk: (ByteArray, Int) -> Unit,
): DownloadedStream? {
    if (maxBytes <= 0L) return null
    if (!authorize()) return null
    val tier = if (quality == Quality.LOW) AudioTier.LOW else AudioTier.HIGH
    val sessionGeneration = yt.catalogGeneration
    val supportRevision = yt.streamSupportRevision
    if (!authorize()) return null
    var stream = try {
        yt.stream(videoId, quality, tier, exclude = exclude, authorize = authorize)
    } catch (_: StreamAuthorizationRevoked) {
        return null
    } catch (e: CancellationException) {
        throw e
    } catch (e: InnerTubeException) {
        if (yt.catalogGeneration != sessionGeneration || yt.streamSupportRevision != supportRevision) return null
        if (e.loginRequired) throw e
        return null
    } catch (_: Exception) {
        if (yt.catalogGeneration != sessionGeneration || yt.streamSupportRevision != supportRevision) return null
        return null
    }
    if (yt.catalogGeneration != sessionGeneration || yt.streamSupportRevision != supportRevision) return null
    if (!authorize()) return null
    if (!awaitDownloadAvailable(stream)) return null
    if (!authorize()) return null
    if (yt.catalogGeneration != sessionGeneration || yt.streamSupportRevision != supportRevision) return null
    val totalLength = stream.contentLength
    if (totalLength <= 0L || totalLength > maxBytes) return null

    var offset = 0L
    var refreshes = 0
    val refusedClients = mutableSetOf<String>()
    val buf = ByteArray(64 * 1024)
    while (offset < totalLength) {
        // Withdrawal/access loss must stop every subsequent range request.
        if (!authorize()) return null
        val end = minOf(offset + DOWNLOAD_CHUNK_BYTES - 1L, totalLength - 1L)
        try {
            transferHttp.prepareGet(stream.url) {
                header(HttpHeaders.Range, "bytes=$offset-$end")
                header(HttpHeaders.UserAgent, stream.userAgent)
            }.execute { resp ->
                val decision = evaluateDownloadRange(
                    statusCode = resp.status.value,
                    contentRange = resp.headers[HttpHeaders.ContentRange],
                    requestStart = offset,
                    requestEnd = end,
                    expectedTotal = totalLength,
                )
                when (decision) {
                    is DownloadRangeDecision.Refused -> throw DownloadRefused(decision.code)
                    is DownloadRangeDecision.Lost -> throw DownloadRepresentationLost(stream.identity)
                    is DownloadRangeDecision.Retryable -> throw DownloadTransport(decision.code)
                    is DownloadRangeDecision.Ok -> {
                        val expectedEnd = decision.expectedEndExclusive
                        val expectedLength = expectedEnd - offset
                        if (expectedLength <= 0L || offset + expectedLength > maxBytes) {
                            throw DownloadRepresentationLost(stream.identity)
                        }
                        val ch = resp.bodyAsChannel()
                        var received = 0L
                        while (true) {
                            val n = ch.readAvailable(buf, 0, buf.size)
                            if (n < 0) break
                            if (n == 0) continue
                            if (received + n > expectedLength) {
                                throw DownloadRepresentationLost(stream.identity)
                            }
                            writeChunk(buf, n)
                            received += n
                            offset += n
                        }
                        if (downloadBodyState(received, expectedLength) != DownloadBodyState.COMPLETE) {
                            // Empty/truncated 200 or 206: never accept a partial file.
                            throw DownloadTransport(0)
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: DownloadRepresentationLost) {
            throw e
        } catch (e: DownloadRefused) {
            if (!authorize()) return null
            if (refreshes >= 1) throw DownloadRepresentationLost(stream.identity)
            refreshes++
            refusedClients += stream.client
            val old = stream
            val genBefore = yt.catalogGeneration
            val revBefore = yt.streamSupportRevision
            if (!authorize()) return null
            val fresh = try {
                yt.stream(
                    videoId, quality, tier,
                    skip = refusedClients, sameFileAs = old, exclude = exclude,
                    authorize = authorize,
                )
            } catch (_: StreamAuthorizationRevoked) {
                return null
            } catch (e2: CancellationException) {
                throw e2
            } catch (e2: InnerTubeException) {
                if (yt.catalogGeneration != genBefore || yt.streamSupportRevision != revBefore) return null
                if (e2.loginRequired) throw e2
                throw DownloadRepresentationLost(old.identity)
            } catch (_: Exception) {
                if (yt.catalogGeneration != genBefore || yt.streamSupportRevision != revBefore) return null
                throw DownloadRepresentationLost(old.identity)
            }
            if (yt.catalogGeneration != genBefore || yt.streamSupportRevision != revBefore) return null
            if (!authorize()) return null
            if (!sameDownloadIdentity(fresh.identity, old.identity)) {
                // Never mix two representations in one write-only sink.
                throw DownloadRepresentationLost(old.identity)
            }
            if (!awaitDownloadAvailable(fresh)) throw DownloadRepresentationLost(old.identity)
            if (!authorize()) return null
            if (yt.catalogGeneration != genBefore || yt.streamSupportRevision != revBefore) return null
            stream = fresh
        } catch (_: DownloadTransport) {
            return null
        } catch (_: Exception) {
            return null
        }
    }
    if (!authorize()) return null
    if (offset != totalLength) return null
    if (yt.catalogGeneration != sessionGeneration || yt.streamSupportRevision != supportRevision) return null
    return DownloadedStream(bytes = totalLength, format = stream.format, identity = stream.identity)
}

/**
 * Downloads a single audio stream directly via HTTP Range requests into [writeChunk].
 * Keeps the original Android-facing signature; a representation loss maps to 0 as before.
 */
suspend fun downloadTrackAudio(
    yt: InnerTube,
    http: HttpClient,
    videoId: String,
    quality: Quality,
    maxBytes: Long,
    writeChunk: (ByteArray, Int) -> Unit,
    authorize: () -> Boolean = { true },
    transferHttp: HttpClient = http,
): Long {
    return try {
        downloadTrackAudioDetailed(
            yt, http, videoId, quality, maxBytes,
            transferHttp = transferHttp, authorize = authorize, writeChunk = writeChunk,
        )?.bytes ?: 0L
    } catch (_: DownloadRepresentationLost) {
        0L
    }
}

class ListenMeter {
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
