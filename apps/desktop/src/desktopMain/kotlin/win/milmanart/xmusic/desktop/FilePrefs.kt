package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.xlog
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.TreeMap

/**
 * Thread-safe, file-backed [Prefs] for non-secret service preferences of the unified desktop client
 * (`prefs.json` inside the `xMusic-Unified` profile directory).
 *
 * - Values are strings in a flat JSON object; `put(key, null)` deletes the key.
 * - Every mutation is written through atomically: a temp file in the same directory is written, flushed
 *   and fsynced, then moved over the real file with `ATOMIC_MOVE` + `REPLACE_EXISTING`
 *   (falling back to a plain `REPLACE_EXISTING` move where the file system refuses atomic moves).
 * - A corrupt/unreadable file is never fatal: it is renamed to `<name>.corrupt-<timestamp>` (best effort,
 *   logged) and the store starts empty. Non-string JSON values are ignored with a log line.
 * - Keys that look like secrets (cookie/password/secret/token/credential/authorization) are rejected:
 *   this file is plaintext JSON; secrets belong in a platform secret store ([DpapiSecretStore] on Windows,
 *   session-only [InMemorySecretStore] elsewhere until Keychain/Secret Service adapters exist).
 *
 * @param file absolute or relative path of the JSON file (the parent directory is created on first write).
 */
class FilePrefs(val file: Path) : Prefs {
    private val lock = Any()
    private val values = TreeMap<String, String>()
    private var dirty = false

    init {
        loadFromDisk()
    }

    override fun get(key: String): String? = synchronized(lock) { values[key] }

    /**
     * Sets [key] to [value], or removes it when [value] is null, then writes the file through atomically.
     * A failed disk write is logged and remembered ([dirty]) so [flush] can retry; the in-memory value still
     * applies and callers never crash because of a read-only profile directory.
     */
    override fun put(key: String, value: String?) {
        putChecked(key, value)
    }

    /**
     * Same as [put], but reports whether the updated in-memory value was durably written. A failed write keeps the
     * new in-memory value and leaves [dirty] set so a later [flush] or unrelated successful write persists it.
     */
    internal fun putChecked(key: String, value: String?): Boolean {
        require(!looksLikeSecretKey(key)) {
            "FilePrefs stores plaintext service preferences only; key '$key' looks like a secret. " +
                "Use a SecretStore implementation instead."
        }
        synchronized(lock) {
            val previous = if (value == null) values.remove(key) else values.put(key, value)
            if (previous == value) return if (dirty) persistLocked() else true
            dirty = true
            return persistLocked()
        }
    }

    /**
     * Transactional batch update: applies all [changes] and persists once. If the disk write fails, the previous
     * in-memory values are restored so a session-only value can never be flushed later by an unrelated write.
     */
    internal fun putBatchTransactional(changes: Map<String, String?>): Boolean {
        for (key in changes.keys) {
            require(!looksLikeSecretKey(key)) {
                "FilePrefs stores plaintext service preferences only; key '$key' looks like a secret. " +
                    "Use a SecretStore implementation instead."
            }
        }
        synchronized(lock) {
            val previous = LinkedHashMap<String, String?>()
            for (key in changes.keys) previous[key] = values[key]
            val previousDirty = dirty
            var changed = false
            for ((key, value) in changes) {
                val old = if (value == null) values.remove(key) else values.put(key, value)
                if (old != value) changed = true
            }
            if (!changed) return if (dirty) persistLocked() else true
            dirty = true
            val persisted = persistLocked()
            if (!persisted) {
                for ((key, value) in previous) {
                    if (value == null) values.remove(key) else values.put(key, value)
                }
                dirty = previousDirty
            }
            return persisted
        }
    }

    internal fun putBatch(changes: Map<String, String?>): Boolean {
        for (key in changes.keys) {
            require(!looksLikeSecretKey(key)) {
                "FilePrefs stores plaintext service preferences only; key '$key' looks like a secret. " +
                    "Use a SecretStore implementation instead."
            }
        }
        synchronized(lock) {
            var changed = false
            for ((key, value) in changes) {
                val previous = if (value == null) values.remove(key) else values.put(key, value)
                if (previous != value) changed = true
            }
            if (!changed) return if (dirty) persistLocked() else true
            dirty = true
            return persistLocked()
        }
    }

    /**
     * Writes the current preferences to disk if there are unsaved changes or the file does not exist yet.
     * Returns true when the file on disk matches the in-memory state afterwards.
     */
    fun flush(): Boolean = synchronized(lock) {
        if (!dirty && Files.exists(file)) true else persistLocked()
    }

    /** Snapshot copy of all current key/value pairs (diagnostics and tests). */
    fun snapshot(): Map<String, String> = synchronized(lock) { LinkedHashMap(values) }

    /** Reloads the in-memory state from [file], discarding unsaved changes; same recovery rules as construction. */
    fun reload() {
        loadFromDisk()
    }

    private fun loadFromDisk() {
        synchronized(lock) {
            values.clear()
            dirty = false
            if (!Files.exists(file)) return
            if (!Files.isRegularFile(file)) {
                // Never move/delete a directory or device that happens to sit at the prefs path.
                xlog("prefs: ${file.fileName} is not a regular file; starting with empty preferences")
                return
            }
            val text = try {
                Files.readString(file, StandardCharsets.UTF_8)
            } catch (t: Throwable) {
                xlog("prefs: cannot read ${file.fileName} (${t::class.simpleName}); starting with empty preferences")
                quarantineCorruptLocked()
                return
            }
            val parsed = try {
                Json.parseToJsonElement(text)
            } catch (_: Throwable) {
                null
            }
            if (parsed !is JsonObject) {
                xlog("prefs: ${file.fileName} is corrupt; moving it aside and starting with empty preferences")
                quarantineCorruptLocked()
                return
            }
            for ((key, element) in parsed) {
                if (element is JsonPrimitive && element.isString) {
                    values[key] = element.content
                } else {
                    xlog("prefs: ignoring non-string value for key '$key' in ${file.fileName}")
                }
            }
        }
    }

    /** Moves a corrupt file to `<name>.corrupt-<timestamp>`; if that fails the corrupt file is simply ignored. */
    private fun quarantineCorruptLocked() {
        if (!Files.isRegularFile(file)) return
        val stamp = System.currentTimeMillis()
        var target = file.resolveSibling("${file.fileName}.corrupt-$stamp")
        var suffix = 1
        while (Files.exists(target)) {
            target = file.resolveSibling("${file.fileName}.corrupt-$stamp-${suffix++}")
        }
        try {
            Files.move(file, target, StandardCopyOption.REPLACE_EXISTING)
            xlog("prefs: corrupt file moved to ${target.fileName}")
            // The next flush() writes a fresh, valid file even before any put().
            dirty = true
        } catch (t: Throwable) {
            xlog("prefs: could not move corrupt ${file.fileName} aside (${t::class.simpleName}); ignoring it")
        }
    }

    private fun serializeLocked(): String {
        val obj = LinkedHashMap<String, JsonPrimitive>(values.size * 2)
        // TreeMap keeps keys sorted, so the file is stable/diff-friendly.
        for ((key, value) in values) obj[key] = JsonPrimitive(value)
        return JsonObject(obj).toString()
    }

    /** Must be called while holding [lock]. Returns true when the file was replaced successfully. */
    private fun persistLocked(): Boolean {
        val bytes = serializeLocked().toByteArray(StandardCharsets.UTF_8)
        var tmp: Path? = null
        return try {
            val absolute = file.toAbsolutePath()
            val dir = absolute.parent ?: throw IOException("prefs file has no parent directory: $file")
            Files.createDirectories(dir)
            val created = Files.createTempFile(dir, "${file.fileName}.", ".tmp")
            tmp = created
            FileChannel.open(created, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                Files.move(created, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: IOException) {
                // Some file systems / antivirus filters refuse ATOMIC_MOVE (or atomic replace of an existing file):
                // fall back to a regular replacing move while the source temp file still exists.
                if (!Files.exists(created)) throw e
                Files.move(created, absolute, StandardCopyOption.REPLACE_EXISTING)
            }
            tmp = null
            dirty = false
            true
        } catch (t: Throwable) {
            xlog("prefs: failed to save ${file.fileName} (${t::class.simpleName})")
            if (tmp != null) runCatching { Files.deleteIfExists(tmp) }
            false
        }
    }

    private fun looksLikeSecretKey(key: String): Boolean {
        val normalized = key.lowercase()
        return SECRET_KEY_MARKERS.any { normalized.contains(it) }
    }

    private companion object {
        val SECRET_KEY_MARKERS = listOf(
            "cookie", "password", "passwd", "secret", "token", "authorization", "credential",
        )
    }
}
