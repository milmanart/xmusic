package win.milmanart.xmusic.player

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
