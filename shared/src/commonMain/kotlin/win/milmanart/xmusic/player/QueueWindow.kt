package win.milmanart.xmusic.player

/**
 * Where the Connect copy of a queue starts: at most [max] items go out, so a long radio or playlist never makes the
 * broker message huge. The receiver resolves the current track by `track_id`, the index is only a hint, so a relative
 * index inside the window is enough (§6.4). [prevStart] is reused while the playhead stays inside it, which keeps the
 * window from sliding on every publish.
 */
internal fun connectWindow(size: Int, index: Int, prevStart: Int?, max: Int = 200): Int {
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
 * Keeps the last [keep] played tracks before the current one: a radio appends forever, and the queue must not grow
 * without a limit. The current track keeps its identity, only its index shifts. Nothing is dropped at or below [keep].
 */
internal fun <T> trimPlayed(queue: List<T>, index: Int, keep: Int = 100): Pair<List<T>, Int> {
    if (index <= keep || index >= queue.size) return queue to index
    val start = index - keep
    return queue.subList(start, queue.size).toList() to (index - start)
}
