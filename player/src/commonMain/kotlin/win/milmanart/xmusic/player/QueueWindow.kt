package win.milmanart.xmusic.player

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.platformLocked

/**
 * Where the Connect copy of a queue starts: at most [max] items go out, so a long radio or playlist never makes the
 * broker message huge. The receiver resolves the current track by `track_id`, the index is only a hint, so a relative
 * index inside the window is enough (§6.4). [prevStart] is reused while the playhead stays inside it, which keeps the
 * window from sliding on every publish.
 */
fun connectWindow(size: Int, index: Int, prevStart: Int?, max: Int = 200): Int {
    if (size <= max) return 0
    val last = size - max
    if (prevStart != null && prevStart >= 0 && prevStart + max <= size &&
        index - prevStart >= 0 && index - prevStart < max - 20
    ) {
        return prevStart
    }
    return (index - 50).coerceIn(0, last)
}

/**
 * Fits the queue slice sent to Connect into [maxItems] and [maxBytes]. The window is halved from [maxItems] down to a
 * single item (the current track) while [measureBytes] stays over the byte cap; unlike the old 20-item floor this never
 * stops while the serialized JSON still exceeds the broker limit. The current track is always inside the returned slice.
 */
fun <T> fitConnectWindow(
    queue: List<T>,
    index: Int,
    prevStart: Int?,
    maxItems: Int = 200,
    maxBytes: Int = 200_000,
    measureBytes: (List<T>) -> Int,
): Pair<Int, List<T>> {
    if (queue.isEmpty()) return 0 to emptyList()
    val idx = index.coerceIn(0, queue.lastIndex)
    val cap = maxItems.coerceAtLeast(1)
    var max = cap
    // connectWindow keeps the playhead at offset 50; below that size centre the window on the current track instead.
    var start = if (max > 50) connectWindow(queue.size, idx, prevStart, max) else centeredStart(queue.size, idx, max)
    while (true) {
        val items = queue.subList(start, minOf(queue.size, start + max)).toList()
        if (max <= 1 || measureBytes(items) <= maxBytes) return start to items
        max = (max / 2).coerceAtLeast(1)
        start = centeredStart(queue.size, idx, max)
    }
}

private fun centeredStart(size: Int, index: Int, max: Int): Int =
    (index - max / 2).coerceIn(0, (size - max).coerceAtLeast(0))

/**
 * Keeps the last [keep] played tracks before the current one: a radio appends forever, and the queue must not grow
 * without a limit. The current track keeps its identity, only its index shifts. Nothing is dropped at or below [keep].
 */
fun <T> trimPlayed(queue: List<T>, index: Int, keep: Int = 100): Pair<List<T>, Int> {
    if (index <= keep || index >= queue.size) return queue to index
    val start = index - keep
    return queue.subList(start, queue.size).toList() to (index - start)
}

// ---- Connect queue window for [Song] with the context envelope and oversized-singleton repair ----

internal const val CONNECT_QUEUE_MAX_ITEMS = 200
internal const val CONNECT_QUEUE_MAX_BYTES = 200_000
/** Allowance for the outer `state.put`/queue envelope when timing the final UTF-8 byte count. */
internal const val CONNECT_QUEUE_ENVELOPE_BYTES = 128

internal val connectQueueJson = Json { encodeDefaults = true; explicitNulls = false }

/** A normalized window ready for publish, set_queue and yield. */
internal data class ConnectSongWindow(val start: Int, val items: List<Song>, val trimmed: Boolean = false)

internal fun connectQueuePayloadBytes(context: String?, items: List<Song>): Int {
    val obj = buildJsonObject {
        if (context != null) put("context", context)
        put("items", connectQueueJson.encodeToJsonElement(ListSerializer(Song.serializer()), items))
    }
    return obj.toString().encodeToByteArray().size
}

/** Final UTF-8 queue bytes including the context field and a bounded envelope allowance. */
internal fun connectQueueMeasuredBytes(context: String?, items: List<Song>): Int =
    connectQueuePayloadBytes(context, items) + CONNECT_QUEUE_ENVELOPE_BYTES

private fun codePointBoundaries(text: String): List<Int> {
    val out = ArrayList<Int>(text.length + 1)
    out.add(0)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c.isHighSurrogate()) {
            if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) break
            i += 2
        } else if (c.isLowSurrogate()) {
            break
        } else {
            i += 1
        }
        out.add(i)
    }
    return out
}

/** Removes optional artwork/album/artist data; id and duration always stay. Never mutates the input instance. */
internal fun stripConnectSong(song: Song): Song = song.copy(
    title = "",
    artists = emptyList(),
    artistIds = emptyList(),
    thumb = null,
    album = null,
    albumId = null,
    counterpartId = null,
)

/**
 * Fits a queue of songs for Connect. Measures the final UTF-8 queue including context and envelope
 * allowance, shrinks/centres as before, and for a still oversized singleton strips optional fields and
 * truncates the title at a Unicode code point boundary, retaining id and duration. A pathological id
 * that cannot fit even then is rejected (null). The local rows are never mutated.
 */
internal fun fitConnectSongWindow(
    queue: List<Song>,
    index: Int,
    prevStart: Int? = null,
    context: String? = null,
    maxItems: Int = CONNECT_QUEUE_MAX_ITEMS,
    maxBytes: Int = CONNECT_QUEUE_MAX_BYTES,
): ConnectSongWindow? {
    if (queue.isEmpty()) return ConnectSongWindow(0, emptyList())
    val idx = index.coerceIn(0, queue.lastIndex)
    val (start, items) = fitConnectWindow(
        queue = queue,
        index = idx,
        prevStart = prevStart,
        maxItems = maxItems,
        maxBytes = maxBytes,
        measureBytes = { list -> connectQueueMeasuredBytes(context, list) },
    )
    if (connectQueueMeasuredBytes(context, items) <= maxBytes) return ConnectSongWindow(start, items)
    // fitConnectWindow stops at a singleton even when it is oversized; sanitize only that current row.
    val stripStart = if (items.size == 1) start else idx
    val current = queue.getOrNull(idx) ?: return null
    val stripped = stripConnectSong(current)
    if (connectQueueMeasuredBytes(context, listOf(stripped)) > maxBytes) return null
    // Keep the longest whole-code-point title prefix that still fits the final byte cap.
    val boundaries = codePointBoundaries(current.title)
    var lo = 0
    var hi = boundaries.lastIndex
    var best = ""
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val candidate = stripped.copy(title = current.title.substring(0, boundaries[mid]))
        if (connectQueueMeasuredBytes(context, listOf(candidate)) <= maxBytes) {
            best = candidate.title
            lo = mid + 1
        } else {
            hi = mid - 1
        }
    }
    return ConnectSongWindow(stripStart, listOf(stripped.copy(title = best)), trimmed = true)
}

/**
 * Tracks the published Connect queue window by its actual serialized items, start, context and a
 * bounded revision token, so metadata-only (same-id) changes are republished once and a failed
 * publish invalidates only its own still-current revision.
 */
internal class QueuePublishLedger {
    private val lock = Any()
    private var ids: List<String> = emptyList()
    private var context: String? = null
    private var windowKey: String? = null
    private var start: Int = 0
    private var revision: Long = 0L
    private var publishedCount: Int = 0

    val currentRevision: Long get() = platformLocked(lock) { revision }
    val publishCount: Int get() = platformLocked(lock) { publishedCount }

    fun reset() = platformLocked(lock) {
        ids = emptyList()
        context = null
        windowKey = null
        start = 0
        revision += 1
    }

    /** Returns a fresh revision token when the window changed, or null when it matches the published one. */
    fun nextRevision(ids: List<String>, context: String?, windowKey: String, start: Int): Long? =
        platformLocked(lock) {
            if (ids == this.ids && context == this.context && windowKey == this.windowKey && start == this.start) {
                null
            } else {
                this.ids = ids
                this.context = context
                this.windowKey = windowKey
                this.start = start
                revision += 1
                publishedCount += 1
                revision
            }
        }

    /** Invalidates the resend marker only when [token] is still the current revision. */
    fun failed(token: Long): Boolean = platformLocked(lock) {
        if (token != revision) {
            false
        } else {
            ids = emptyList()
            context = null
            windowKey = null
            start = 0
            revision += 1
            true
        }
    }
}
