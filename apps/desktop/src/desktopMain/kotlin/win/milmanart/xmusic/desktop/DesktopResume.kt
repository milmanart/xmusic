package win.milmanart.xmusic.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.ResumePoint
import java.util.IdentityHashMap

@Serializable
private data class ResumeRecord(
    val v: Int,
    val kind: String,
    val at: Long,
    val point: ResumePoint,
)

/**
 * Auto-save/resume of the queue and playback position for the isolated desktop profile (`prefs.json`), mirroring
 * the Android host's `Resume` semantics: periodic saves store the queue paused, a save older than [MAX_AGE_MS] is
 * dropped, and a restored point starts paused (never auto-plays on an accidental restart).
 *
 * Explicit relaunch records (`kind = "restart" | "update"`) are written right before an update/restart, keep the
 * actual playing flag and queue, have a shorter [EXPLICIT_MAX_AGE_MS] TTL and rewind the saved position by
 * [REWIND_MS] when restored. On the next launch they restore the queue/position and start playback only when the
 * record is fresh, `playing == true`, and the local player is still idle and eligible; `kind = "auto"` always stays
 * paused. While an explicit record is pending in the current process, auto-saves are held back so graph shutdown
 * cannot overwrite the saved relaunch intent with a paused periodic save.
 *
 * The whole save lives in one UTF-8 JSON value under [K_RECORD] (`resume.record.v1`), written and consumed under a
 * private monitor so concurrent position/queue saves can never mix fields. Legacy six-key `resume.*` values are only
 * read when the v1 record is absent and are migrated/removed in one batch.
 */
object DesktopResume {
    private const val K_RECORD = "resume.record.v1"
    private const val RECORD_VERSION = 1

    private const val K_QUEUE = "resume.queue"
    private const val K_INDEX = "resume.index"
    private const val K_POSITION = "resume.position"
    private const val K_PLAYING = "resume.playing"
    private const val K_AT = "resume.at"
    private const val K_KIND = "resume.kind"
    const val KIND_AUTO = "auto"
    const val KIND_RESTART = "restart"
    const val KIND_UPDATE = "update"
    private val EXPLICIT_KINDS = setOf(KIND_RESTART, KIND_UPDATE)

    private val LEGACY_KEYS = listOf(K_QUEUE, K_INDEX, K_POSITION, K_PLAYING, K_AT, K_KIND)

    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    const val EXPLICIT_MAX_AGE_MS = 600_000L
    const val REWIND_MS = 1_000L
    const val AUTO_SAVE_INTERVAL_MS = 30_000L

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }
    private val monitor = Any()
    /** Prefs instances holding an explicit relaunch record that auto-saves must not overwrite (guarded by monitor). */
    private val explicitHolds = IdentityHashMap<Prefs, Boolean>()

    /** Stores [point] (paused) for the next start; an empty queue clears nothing and is ignored. */
    fun saveAuto(prefs: Prefs, point: ResumePoint) {
        if (point.queue.isEmpty()) return
        save(prefs, point.copy(playing = false), KIND_AUTO)
    }

    /**
     * Cheap position-only update while the same auto-saved queue is playing. Replaces the full auto record with a
     * fresh timestamp, never touches another kind and never rewrites legacy fields.
     */
    fun saveAutoPosition(prefs: Prefs, positionMs: Long) {
        val now = Platform.nowMs()
        val position = positionMs.coerceAtLeast(0L)
        synchronized(monitor) {
            if (explicitHolds.containsKey(prefs)) return
            val raw = prefs.get(K_RECORD)
            if (raw != null) {
                val record = decodeRecord(raw, now)
                if (record == null) {
                    writeChanges(prefs, removalChanges(includeRecord = true))
                    return
                }
                if (record.kind != KIND_AUTO) return
                val updated = record.copy(
                    at = now,
                    point = record.point.copy(positionMs = position, playing = false),
                )
                writeChanges(prefs, recordWriteChanges(encodeRecord(updated)))
                return
            }
            if (!hasLegacyKeys(prefs)) return
            val legacy = decodeLegacy(prefs, now)
            if (legacy == null) {
                writeChanges(prefs, removalChanges(includeRecord = false))
                return
            }
            if (legacy.kind != KIND_AUTO) return
            val updated = legacy.copy(
                at = now,
                point = legacy.point.copy(positionMs = position, playing = false),
            )
            writeChanges(prefs, recordWriteChanges(encodeRecord(updated)))
        }
    }

    fun save(prefs: Prefs, point: ResumePoint, kind: String = KIND_AUTO) {
        if (point.queue.isEmpty()) return
        val normalizedKind = kind.ifBlank { KIND_AUTO }
        val playing = if (normalizedKind == KIND_AUTO) false else point.playing
        val normalized = point.copy(
            index = point.index.coerceIn(0, point.queue.lastIndex),
            positionMs = point.positionMs.coerceAtLeast(0L),
            playing = playing,
        )
        val record = ResumeRecord(
            v = RECORD_VERSION,
            kind = normalizedKind,
            at = Platform.nowMs(),
            point = normalized,
        )
        synchronized(monitor) {
            if (normalizedKind == KIND_AUTO && explicitHolds.containsKey(prefs)) return
            writeChanges(prefs, recordWriteChanges(encodeRecord(record)))
        }
    }

    /**
     * Serial-safe snapshot of local playback saved as an explicit relaunch record (`restart` or `update`). Holds
     * auto-saves for [prefs] until the record is consumed/cleared so graph shutdown's final periodic save cannot
     * overwrite the playing intent. Returns the saved point, or null when there is nothing local to save.
     */
    suspend fun captureForRelaunch(prefs: Prefs, player: Player, kind: String): ResumePoint? {
        val normalizedKind = when (kind) {
            KIND_RESTART, KIND_UPDATE -> kind
            else -> return null
        }
        val point = player.localResumePoint() ?: return null
        if (point.queue.isEmpty()) return null
        val normalized = point.copy(
            index = point.index.coerceIn(0, point.queue.lastIndex),
            positionMs = point.positionMs.coerceAtLeast(0L),
            playing = point.playing,
        )
        val record = ResumeRecord(
            v = RECORD_VERSION,
            kind = normalizedKind,
            at = Platform.nowMs(),
            point = normalized,
        )
        synchronized(monitor) {
            writeChanges(prefs, recordWriteChanges(encodeRecord(record)))
            explicitHolds[prefs] = true
        }
        return normalized
    }

    /** Releases the auto-save hold and removes an explicit relaunch record after a failed launch (best effort). */
    fun clearExplicit(prefs: Prefs) {
        synchronized(monitor) {
            explicitHolds.remove(prefs)
            val raw = prefs.get(K_RECORD) ?: return
            val kind = runCatching { json.decodeFromString(ResumeRecord.serializer(), raw).kind }.getOrNull()
            if (kind == null || kind in EXPLICIT_KINDS) {
                writeChanges(prefs, removalChanges(includeRecord = true))
            }
        }
    }

    /** Reads and clears the saved point; null when absent/corrupt, in the future or older than its TTL. */
    fun take(prefs: Prefs, nowMs: Long = Platform.nowMs()): Pair<ResumePoint, Long>? {
        synchronized(monitor) {
            explicitHolds.remove(prefs)
            val raw = prefs.get(K_RECORD)
            if (raw != null) {
                // v1 always wins, even when corrupt: a broken record never falls back to stale legacy keys.
                val record = decodeRecord(raw, nowMs)
                writeChanges(prefs, removalChanges(includeRecord = true))
                return record?.let { it.point to it.at }
            }
            if (!hasLegacyKeys(prefs)) return null
            val legacy = decodeLegacy(prefs, nowMs)
            writeChanges(prefs, removalChanges(includeRecord = false))
            return legacy?.let { it.point to it.at }
        }
    }

    /**
     * Off-player-thread compatibility wrapper for an immediate guarded local attempt (no linked client). Prefer
     * [restorePending] from suspend callers; this must not be called from the player's serial dispatcher.
     */
    fun restoreIfIdle(prefs: Prefs, player: Player, nowMs: Long = Platform.nowMs()): Boolean = runBlocking {
        restorePending(prefs, player, client = null, linkedAtStart = false, nowMs = nowMs)
    }

    /**
     * Reads the pending record on IO without holding the monitor across dispatcher switches, then parks it paused
     * on the player's serial dispatcher only if every idle/local guard and the current Connect eligibility still
     * permit it. The record is consumed only after a successful park and only when its raw value is unchanged.
     * Explicit `restart`/`update` records younger than [EXPLICIT_MAX_AGE_MS] with `playing == true` start playback
     * right after a successful park; automatic records always remain paused.
     */
    internal suspend fun restorePending(
        prefs: Prefs,
        player: Player,
        client: ConnectClient?,
        linkedAtStart: Boolean,
        nowMs: Long = Platform.nowMs(),
    ): Boolean {
        val pending = withContext(Dispatchers.IO) {
            synchronized(monitor) { readPendingLocked(prefs, nowMs) }
        } ?: return false
        val allowed: () -> Boolean = {
            val ui = client?.ui?.value
            if (linkedAtStart) {
                // Linked fallback: only while still linked, not ready (no welcome processed).
                ui != null && ui.linked && !ui.ready
            } else {
                // Unlinked start: only while still unlinked and not ready.
                ui == null || (!ui.linked && !ui.ready)
            }
        }
        val explicitPlay = pending.kind in EXPLICIT_KINDS &&
            pending.point.playing &&
            pending.at <= nowMs &&
            nowMs - pending.at < EXPLICIT_MAX_AGE_MS
        val parked = player.parkIfIdle(pending.point.copy(playing = false), allowed)
        if (!parked) return false
        val consumed = withContext(Dispatchers.IO) {
            synchronized(monitor) {
                if (prefs.get(K_RECORD) == pending.raw) {
                    writeChanges(prefs, removalChanges(includeRecord = true))
                    explicitHolds.remove(prefs)
                    true
                } else {
                    false
                }
            }
        }
        if (consumed && explicitPlay) {
            runCatching { player.play() }
        }
        return true
    }

    /** Saves the current local playback point (no-op when nothing is loaded or another device is active). */
    fun saveCurrent(prefs: Prefs, player: Player) {
        val ui = player.ui.value
        if (ui.current == null || ui.remoteDevice != null) return
        val point = player.resumePoint() ?: return
        saveAuto(prefs, point)
    }

    /** Serial-safe capture: snapshots the local point on the player dispatcher, then saves it paused on IO. */
    internal suspend fun saveCurrentSerial(prefs: Prefs, player: Player) {
        val point = player.localResumePoint() ?: return
        withContext(Dispatchers.IO) { saveAuto(prefs, point) }
    }

    private class PendingRecord(
        val raw: String,
        val point: ResumePoint,
        val kind: String,
        val at: Long,
    )

    /** Must be called under [monitor]. Reads v1 first (even corrupt); migrates legacy only when v1 is absent. */
    private fun readPendingLocked(prefs: Prefs, nowMs: Long): PendingRecord? {
        val raw = prefs.get(K_RECORD)
        if (raw != null) {
            val record = decodeRecord(raw, nowMs)
            if (record == null) {
                writeChanges(prefs, removalChanges(includeRecord = true))
                explicitHolds.remove(prefs)
                return null
            }
            return PendingRecord(raw, record.point, record.kind, record.at)
        }
        if (!hasLegacyKeys(prefs)) return null
        val legacy = decodeLegacy(prefs, nowMs)
        if (legacy == null) {
            writeChanges(prefs, removalChanges(includeRecord = false))
            return null
        }
        val encoded = encodeRecord(legacy)
        writeChanges(prefs, recordWriteChanges(encoded))
        return PendingRecord(encoded, legacy.point, legacy.kind, legacy.at)
    }

    private fun decodeRecord(raw: String, nowMs: Long): ResumeRecord? {
        val record = runCatching { json.decodeFromString(ResumeRecord.serializer(), raw) }.getOrNull() ?: return null
        if (record.v != RECORD_VERSION) return null
        if (record.kind.isBlank()) return null
        val explicit = record.kind in EXPLICIT_KINDS
        val maxAgeMs = if (explicit) EXPLICIT_MAX_AGE_MS else MAX_AGE_MS
        if (!validTimestamp(record.at, nowMs, maxAgeMs, exclusive = explicit)) return null
        if (record.point.queue.isEmpty()) return null
        val index = record.point.index.coerceIn(0, record.point.queue.lastIndex)
        val position = record.point.positionMs.coerceAtLeast(0L)
        val restoredPosition = if (explicit) (position - REWIND_MS).coerceAtLeast(0L) else position
        val playing = if (record.kind == KIND_AUTO) false else record.point.playing
        return ResumeRecord(
            v = RECORD_VERSION,
            kind = record.kind,
            at = record.at,
            point = record.point.copy(index = index, positionMs = restoredPosition, playing = playing),
        )
    }

    private fun decodeLegacy(prefs: Prefs, nowMs: Long): ResumeRecord? {
        val rawQueue = prefs.get(K_QUEUE) ?: return null
        val index = prefs.get(K_INDEX)?.toIntOrNull() ?: return null
        val position = prefs.get(K_POSITION)?.toLongOrNull() ?: return null
        val at = prefs.get(K_AT)?.toLongOrNull() ?: return null
        val kind = prefs.get(K_KIND)?.takeIf { it.isNotBlank() } ?: KIND_AUTO
        val explicit = kind in EXPLICIT_KINDS
        if (!validTimestamp(at, nowMs, if (explicit) EXPLICIT_MAX_AGE_MS else MAX_AGE_MS, exclusive = explicit)) {
            return null
        }
        val playingRaw = prefs.get(K_PLAYING) == "1"
        val queue = runCatching { json.decodeFromString(ListSerializer(Song.serializer()), rawQueue) }.getOrNull()
        if (queue.isNullOrEmpty()) return null
        val playing = if (kind == KIND_AUTO) false else playingRaw
        val clampedPosition = position.coerceAtLeast(0L)
        val restoredPosition = if (explicit) (clampedPosition - REWIND_MS).coerceAtLeast(0L) else clampedPosition
        val point = ResumePoint(
            queue = queue,
            index = index.coerceIn(0, queue.lastIndex),
            positionMs = restoredPosition,
            playing = playing,
            context = null,
        )
        return ResumeRecord(RECORD_VERSION, kind, at, point)
    }

    private fun validTimestamp(at: Long, nowMs: Long, maxAgeMs: Long, exclusive: Boolean = false): Boolean {
        if (at > nowMs) return false
        val age = nowMs - at
        return if (exclusive) age < maxAgeMs else age <= maxAgeMs
    }

    private fun encodeRecord(record: ResumeRecord): String = json.encodeToString(ResumeRecord.serializer(), record)

    private fun hasLegacyKeys(prefs: Prefs): Boolean = LEGACY_KEYS.any { prefs.get(it) != null }

    private fun legacyRemovalEntries(): Map<String, String?> =
        linkedMapOf<String, String?>().apply { for (key in LEGACY_KEYS) put(key, null) }

    private fun removalChanges(includeRecord: Boolean): Map<String, String?> =
        linkedMapOf<String, String?>().apply {
            if (includeRecord) put(K_RECORD, null)
            putAll(legacyRemovalEntries())
        }

    private fun recordWriteChanges(encoded: String): Map<String, String?> =
        linkedMapOf<String, String?>().apply {
            put(K_RECORD, encoded)
            putAll(legacyRemovalEntries())
        }

    private fun writeChanges(prefs: Prefs, changes: Map<String, String?>): Boolean {
        if (changes.isEmpty()) return true
        if (prefs is FilePrefs) return prefs.putBatch(changes)
        for ((key, value) in changes) prefs.put(key, value)
        return true
    }
}
