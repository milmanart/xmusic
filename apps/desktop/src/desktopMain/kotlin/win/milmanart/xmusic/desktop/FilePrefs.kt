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
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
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
    /**
     * Fail-closed values waiting for the next durable write (for example a withdrawal of network consent whose
     * persistence attempt failed). They are never exposed by [get] until the write succeeds, so durable and
     * pending/effective state stay distinct; every subsequent persist writes them together with [values].
     */
    private val pendingFailClosed = TreeMap<String, String>()
    private var dirty = false
    /** Test seam: return true to simulate an actual snapshot write failure before touching the filesystem. */
    @Volatile internal var writeFailureForTest: (() -> Boolean)? = null
    /** Test seam: runs immediately before each snapshot write to deterministically hold or reorder concurrent writes. */
    @Volatile internal var beforeWriteSnapshotForTest: (() -> Unit)? = null
    /** Test seam: runs after the temp snapshot is written and force(true)'d, immediately before commit validation/move. */
    @Volatile internal var afterTempFileSyncForTest: (() -> Unit)? = null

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
     * Durable write used for security markers: the in-memory map changes only when the atomic snapshot write
     * succeeded, so a failed disk write can never masquerade as a persisted marker via [get] caching.
     */
    override fun putDurable(key: String, value: String?): Boolean = putBatchTransactional(mapOf(key to value))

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
            pendingFailClosed.remove(key)
            val previous = if (value == null) values.remove(key) else values.put(key, value)
            if (previous == value) return if (dirty) persistLocked() else true
            dirty = true
            return persistLocked()
        }
    }

    /**
     * Transactional batch update: every key goes through the same secret-key validation as [put], then a complete
     * candidate snapshot is written and atomically moved into place. The in-memory [values] map is updated only
     * after the durable write succeeds, so a failed grant can never be resurrected by a later unrelated flush.
     * Returns true when the file on disk reflects [changes] (or nothing needed writing). When
     * [applyInMemoryOnFailure] is true (non-consent settings that are intentionally volatile on a read-only
     * profile), the in-memory values are updated even if persistence fails and [dirty] remains set for retry.
     */
    internal fun putBatch(
        changes: Map<String, String?>,
        applyInMemoryOnFailure: Boolean = false,
        /**
         * Optional last-moment gate checked under the prefs lock immediately before the snapshot write.
         * Returning false aborts the write without changing disk or in-memory values (stale/superseded writes).
         */
        writeGuard: (() -> Boolean)? = null,
    ): Boolean {
        for (key in changes.keys) {
            require(!looksLikeSecretKey(key)) {
                "FilePrefs stores plaintext service preferences only; key '$key' looks like a secret. " +
                    "Use a SecretStore implementation instead."
            }
        }
        synchronized(lock) {
            val candidate = TreeMap(values)
            candidate.putAll(pendingFailClosed)
            var changed = false
            for ((key, value) in changes) {
                val previous = if (value == null) candidate.remove(key) else candidate.put(key, value)
                if (previous != value) changed = true
            }
            val needsWrite = changed || pendingFailClosed.isNotEmpty() || dirty
            if (!needsWrite) return true
            if (!changed && pendingFailClosed.isEmpty()) return persistLocked(writeGuard)
            val persisted = writeSnapshotLocked(candidate, writeGuard)
            if (persisted) {
                values.clear()
                values.putAll(candidate)
                pendingFailClosed.clear()
                dirty = false
            } else if (applyInMemoryOnFailure) {
                for ((key, value) in changes) {
                    if (value == null) values.remove(key) else values.put(key, value)
                }
                dirty = true
            }
            return persisted
        }
    }

    /**
     * Transactional batch update that leaves in-memory preferences untouched on a failed write. Used for
     * consent/folder state where a failed grant must never become effective or be flushed later.
     */
    internal fun putBatchTransactional(changes: Map<String, String?>): Boolean = putBatch(changes)

    /**
     * Records a value that must be written by the next durable persist without mutating [values] now. Used for a
     * failed withdrawal of consent: the durable value stays visible to [get] until a later [flush] or write
     * succeeds, while the effective runtime consent fails closed immediately and the next persist revokes it.
     */
    internal fun stageFailClosed(key: String, value: String) {
        require(!looksLikeSecretKey(key)) {
            "FilePrefs stores plaintext service preferences only; key '$key' looks like a secret. " +
                "Use a SecretStore implementation instead."
        }
        synchronized(lock) {
            if (pendingFailClosed[key] == value) return
            pendingFailClosed[key] = value
            dirty = true
        }
    }

    /** True when a failed-withdrawal value is queued for the next durable persist. */
    internal fun hasPendingFailClosed(key: String): Boolean = synchronized(lock) {
        pendingFailClosed.containsKey(key)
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
            pendingFailClosed.clear()
            dirty = false
            if (DesktopPathSafety.pathTraversesLinkOrReparsePoint(file)) {
                xlog("prefs: ${file.fileName} is a symbolic link/reparse point; starting with empty preferences")
                return
            }
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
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
        if (DesktopPathSafety.pathTraversesLinkOrReparsePoint(file)) return
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return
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

    private fun serializeSnapshot(snapshot: Map<String, String>): String {
        val obj = LinkedHashMap<String, JsonPrimitive>(snapshot.size * 2)
        // TreeMap keeps keys sorted, so the file is stable/diff-friendly.
        for ((key, value) in snapshot) obj[key] = JsonPrimitive(value)
        return JsonObject(obj).toString()
    }

    private fun invokeHook(hook: (() -> Unit)?, label: String) {
        if (hook == null) return
        try {
            hook()
        } catch (e: Error) {
            // Never swallow assertion failures (or fatal errors) thrown by test hooks.
            throw e
        } catch (t: Throwable) {
            xlog("prefs: failed to save ${file.fileName} ($label hook: ${t::class.simpleName})")
            throw HookFailure()
        }
    }

    private class HookFailure : Exception()

    private fun writeGuardAllows(writeGuard: (() -> Boolean)?): Boolean {
        if (writeGuard == null) return true
        return try {
            writeGuard()
        } catch (e: Error) {
            throw e
        } catch (t: Throwable) {
            xlog("prefs: failed to save ${file.fileName} (write guard: ${t::class.simpleName})")
            false
        }
    }

    /** Writes [snapshot] atomically without touching the in-memory maps. Must be called under [lock]. */
    private fun writeSnapshotLocked(snapshot: Map<String, String>, writeGuard: (() -> Boolean)? = null): Boolean {
        val failureHook = writeFailureForTest
        if (failureHook != null) {
            val failed = try {
                failureHook()
            } catch (e: Error) {
                throw e
            } catch (t: Throwable) {
                xlog("prefs: failed to save ${file.fileName} (write failure hook: ${t::class.simpleName})")
                true
            }
            if (failed) {
                xlog("prefs: failed to save ${file.fileName} (simulated write failure)")
                return false
            }
        }
        try {
            invokeHook(beforeWriteSnapshotForTest, "before-write")
        } catch (_: HookFailure) {
            return false
        }
        if (!writeGuardAllows(writeGuard)) {
            xlog("prefs: skipped stale superseded write of ${file.fileName}")
            return false
        }
        val bytes = serializeSnapshot(snapshot).toByteArray(StandardCharsets.UTF_8)
        var tmp: Path? = null
        return try {
            val absolute = file.toAbsolutePath()
            val dir = absolute.parent ?: throw IOException("prefs file has no parent directory: $file")
            if (!DesktopPathSafety.prepareSafeParentDirectoryForFile(absolute)) {
                throw IOException("refusing to write preferences through a link/reparse point or non-directory parent")
            }
            if (!DesktopPathSafety.isRegularFileOrAbsent(absolute)) {
                throw IOException("prefs path is not a regular file")
            }
            val posix = dir.fileSystem.supportedFileAttributeViews().contains("posix")
            val created = if (posix) {
                Files.createTempFile(
                    dir,
                    "${file.fileName}.",
                    ".tmp",
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
                )
            } else {
                Files.createTempFile(dir, "${file.fileName}.", ".tmp")
            }
            tmp = created
            FileChannel.open(created, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            try {
                invokeHook(afterTempFileSyncForTest, "after-temp-sync")
            } catch (_: HookFailure) {
                Files.deleteIfExists(created)
                tmp = null
                return false
            }
            // Commit-time revalidation: a grant superseded while the temp file was being written/synced must never
            // be moved over the durable preference file.
            if (!writeGuardAllows(writeGuard)) {
                xlog("prefs: skipped stale superseded write of ${file.fileName} at commit")
                Files.deleteIfExists(created)
                tmp = null
                return false
            }
            if (DesktopPathSafety.pathTraversesLinkOrReparsePoint(absolute) ||
                !DesktopPathSafety.isRegularFileOrAbsent(absolute)
            ) {
                throw IOException("prefs path became a non-regular entry before commit")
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
            true
        } catch (e: Error) {
            if (tmp != null) runCatching { Files.deleteIfExists(tmp) }
            throw e
        } catch (t: Throwable) {
            xlog("prefs: failed to save ${file.fileName} (${t::class.simpleName})")
            if (tmp != null) runCatching { Files.deleteIfExists(tmp) }
            false
        }
    }

    /** Must be called while holding [lock]. Returns true when the file was replaced successfully. */
    private fun persistLocked(writeGuard: (() -> Boolean)? = null): Boolean {
        val snapshot = TreeMap(values)
        snapshot.putAll(pendingFailClosed)
        val ok = writeSnapshotLocked(snapshot, writeGuard)
        if (ok) {
            values.clear()
            values.putAll(snapshot)
            pendingFailClosed.clear()
            dirty = false
        }
        return ok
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
