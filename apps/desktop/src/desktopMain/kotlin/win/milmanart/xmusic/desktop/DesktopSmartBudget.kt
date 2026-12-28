package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.MONTH_MS
import win.milmanart.xmusic.player.Plays
import win.milmanart.xmusic.player.SMART_ADD_PLAYS
import win.milmanart.xmusic.player.SMART_KEEP_PLAYS

/** Desktop-only binary storage units (MiB/GiB); streaming MB/h stays decimal in :net. */
const val MiB: Long = 1_048_576L
const val GiB: Long = 1_073_741_824L

/** Desktop smart-download target defaults and bounds (100 MiB .. 10 GiB, default 500 MiB). */
const val DEFAULT_SMART_BYTES: Long = 500L * MiB
const val MIN_SMART_BYTES: Long = 100L * MiB
const val MAX_SMART_BYTES: Long = 10L * GiB

/** Clamps a requested desktop smart target to 100 MiB..10 GiB without snapping to whole GB. */
fun clampSmartBytes(request: Long): Long = request.coerceIn(100L * MiB, 10L * GiB)

/**
 * Maximum number of smart tracks for [budget]: one track per 20 MiB, bounded to 25..1000 (10 GiB yields 512).
 * The budget is clamped first, so the cap is deterministic for any requested value.
 */
fun smartTrackCap(budget: Long): Int = (clampSmartBytes(budget) / (20L * MiB)).toInt().coerceIn(25, 1000)

internal fun effectiveSmartTarget(storedMaxBytes: Long, budgetConfigured: Boolean): Long =
    if (budgetConfigured) clampSmartBytes(storedMaxBytes) else DEFAULT_SMART_BYTES

/** Rolling 30-day prune with the strict `timestamp > now - MONTH_MS` boundary. */
internal fun pruneExpiredPlays(plays: Map<String, Plays>, now: Long): LinkedHashMap<String, Plays> {
    val cutoff = now - MONTH_MS
    val out = LinkedHashMap<String, Plays>()
    for ((id, entry) in plays) {
        val fresh = entry.times.filter { it > cutoff }
        if (fresh.isNotEmpty()) out[id] = entry.copy(times = fresh)
    }
    return out
}

internal data class SmartRankedSong(
    val song: Song,
    val count: Int,
    val mostRecent: Long,
)

/**
 * Desktop smart ranking: 4 qualifying listens to add, 1 to keep (rolling 30 days, strict `> now - MONTH_MS`),
 * manual/pinned rows excluded, ordered by count desc, most recent desc, then deterministic videoId asc.
 */
internal fun rankSmartSongs(
    plays: Map<String, Plays>,
    pinned: Set<String>,
    now: Long,
    existingSmart: Set<String>,
): List<SmartRankedSong> {
    val cutoff = now - MONTH_MS
    val ranked = ArrayList<SmartRankedSong>()
    for ((_, entry) in plays) {
        val id = entry.song.videoId
        if (id in pinned) continue
        val fresh = entry.times.filter { it > cutoff }
        val needed = if (id in existingSmart) SMART_KEEP_PLAYS else SMART_ADD_PLAYS
        if (fresh.size < needed) continue
        ranked.add(SmartRankedSong(entry.song, fresh.size, fresh.max()))
    }
    ranked.sortWith(
        compareByDescending<SmartRankedSong> { it.count }
            .thenByDescending { it.mostRecent }
            .thenBy { it.song.videoId },
    )
    return ranked
}

/**
 * Deterministic order for trimming existing smart rows when smart mode is off and the explicit target shrinks:
 * qualifying rows in rank order first, then the rest by most recent play desc / id asc.
 */
internal fun orderExistingSmartForTrim(
    plays: Map<String, Plays>,
    smartIds: Set<String>,
    now: Long,
): List<String> {
    val cutoff = now - MONTH_MS
    val scored = smartIds.map { id ->
        val entry = plays[id]
        val fresh = entry?.times?.filter { it > cutoff }.orEmpty()
        val count = fresh.size
        val recent = fresh.maxOrNull() ?: Long.MIN_VALUE
        Triple(id, count, recent)
    }
    return scored.sortedWith(
        compareByDescending<Triple<String, Int, Long>> { it.second }
            .thenByDescending { it.third }
            .thenBy { it.first },
    ).map { it.first }
}
