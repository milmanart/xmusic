package win.milmanart.xmusic.desktop

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.ResumePoint

/**
 * Auto-save/resume of the queue and playback position for the isolated desktop profile (`prefs.json`), mirroring
 * the Android host's `Resume` semantics: periodic saves store the queue paused, a save older than [MAX_AGE_MS] is
 * dropped, and a restored point starts paused (never auto-plays on an accidental restart).
 */
object DesktopResume {
    private const val K_QUEUE = "resume.queue"
    private const val K_INDEX = "resume.index"
    private const val K_POSITION = "resume.position"
    private const val K_PLAYING = "resume.playing"
    private const val K_AT = "resume.at"
    private const val K_KIND = "resume.kind"
    private const val KIND_AUTO = "auto"

    const val MAX_AGE_MS = 24 * 60 * 60 * 1000L
    const val AUTO_SAVE_INTERVAL_MS = 30_000L

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false; encodeDefaults = true }

    /** Stores [point] (paused) for the next start; an empty queue clears nothing and is ignored. */
    fun saveAuto(prefs: Prefs, point: ResumePoint) {
        if (point.queue.isEmpty()) return
        save(prefs, point.copy(playing = false), KIND_AUTO)
    }

    /** Cheap position-only update while the same auto-saved queue is playing. */
    fun saveAutoPosition(prefs: Prefs, positionMs: Long) {
        if (prefs.get(K_KIND) != KIND_AUTO) return
        prefs.put(K_POSITION, positionMs.coerceAtLeast(0L).toString())
        prefs.put(K_AT, Platform.nowMs().toString())
    }

    fun save(prefs: Prefs, point: ResumePoint, kind: String = KIND_AUTO) {
        if (point.queue.isEmpty()) return
        prefs.put(K_KIND, kind)
        prefs.put(K_QUEUE, json.encodeToString(ListSerializer(Song.serializer()), point.queue))
        prefs.put(K_INDEX, point.index.toString())
        prefs.put(K_POSITION, point.positionMs.coerceAtLeast(0L).toString())
        prefs.put(K_PLAYING, if (point.playing) "1" else "0")
        prefs.put(K_AT, Platform.nowMs().toString())
    }

    /** Reads and clears the saved point; null when absent/corrupt or older than [MAX_AGE_MS]. */
    fun take(prefs: Prefs, nowMs: Long = Platform.nowMs()): Pair<ResumePoint, Long>? {
        val raw = prefs.get(K_QUEUE) ?: return null
        val index = prefs.get(K_INDEX)?.toIntOrNull()
        val position = prefs.get(K_POSITION)?.toLongOrNull()
        val playing = prefs.get(K_PLAYING) == "1"
        val at = prefs.get(K_AT)?.toLongOrNull()
        for (key in listOf(K_QUEUE, K_INDEX, K_POSITION, K_PLAYING, K_AT, K_KIND)) prefs.put(key, null)
        if (index == null || position == null || at == null) return null
        if (nowMs - at > MAX_AGE_MS) return null
        val queue = runCatching { json.decodeFromString(ListSerializer(Song.serializer()), raw) }.getOrNull()
        if (queue.isNullOrEmpty()) return null
        val safeIndex = index.coerceIn(0, queue.lastIndex)
        return ResumePoint(queue, safeIndex, position.coerceAtLeast(0L), playing) to at
    }

    /** Restores a saved point into [player] only when nothing is open yet (always paused). */
    fun restoreIfIdle(prefs: Prefs, player: Player, nowMs: Long = Platform.nowMs()): Boolean {
        if (player.ui.value.current != null) return false
        val (point, _) = take(prefs, nowMs) ?: return false
        player.restore(point.copy(playing = false))
        return true
    }

    /** Saves the current local playback point (no-op when nothing is loaded or another device is active). */
    fun saveCurrent(prefs: Prefs, player: Player) {
        val ui = player.ui.value
        if (ui.current == null || ui.remoteDevice != null) return
        val point = player.resumePoint() ?: return
        saveAuto(prefs, point)
    }
}
