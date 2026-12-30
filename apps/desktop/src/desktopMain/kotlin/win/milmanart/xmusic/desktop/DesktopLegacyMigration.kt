package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

internal data class LegacyLocation(
    val kind: String,
    val path: Path,
    val fileCount: Int,
    val totalBytes: Long,
)

internal class LegacyMigrationHooks(
    val backupId: String? = null,
    val afterCopyFile: (relative: String, staged: Path) -> Unit = { _, _ -> },
    val failCopyFor: String? = null,
    val nowMillis: () -> Long = { System.currentTimeMillis() },
)

internal class LegacyWipeHooks(
    val afterValidation: () -> Unit = {},
)

internal data class LegacyMigrationResult(
    val ok: Boolean,
    val backupDir: Path? = null,
    val fileCount: Int = 0,
    val totalBytes: Long = 0L,
    val rolledBack: Boolean = false,
    val error: String? = null,
)

internal data class LegacyWipeResult(
    val ok: Boolean,
    val removed: Boolean = false,
    val removedFiles: Int = 0,
    val error: String? = null,
)

/**
 * Legacy 0.3.53 data handling for the unified desktop.
 *
 * Detection is read-only. Migration/backup requires explicit consent and never mutates or deletes the legacy
 * tree: it copies only plain regular files (no links/reparse points) into a staging directory under the unified
 * profile's `legacy-backup/`, validates every staged file against a SHA-256 snapshot of the source, verifies the
 * source stayed unchanged, and commits by atomically renaming the staging directory. Any failure rolls back only
 * the staging directory. Optional wiping of the legacy tree is a separate explicit operation that requires both
 * consent flags and re-validates the committed backup manifest before deleting anything.
 *
 * The exact import mapping (which legacy 0.3.53 prefs/history files feed the unified profile) is still pending
 * owner approval; this code therefore preserves a validated backup and never guesses a destructive import.
 */
internal object DesktopLegacyMigration {
    const val LEGACY_VERSION = "0.3.53"
    const val LEGACY_PROFILE_DIR_NAME = "xMusic"
    const val BACKUP_DIR_NAME = "legacy-backup"
    const val MANIFEST_FILE_NAME = "legacy-backup-manifest.json"
    const val MANIFEST_SCHEMA_VERSION = 1

    const val MAX_FILES = 20_000
    const val MAX_TOTAL_BYTES = 2L * 1024L * 1024L * 1024L
    const val MAX_FILE_BYTES = 512L * 1024L * 1024L
    const val MAX_DEPTH = 64
    private const val MAX_MANIFEST_BYTES = 16L * 1024L * 1024L

    private data class FileSnapshot(
        val relative: String,
        val size: Long,
        val sha256: String,
    )

    private data class TreeSnapshot(
        val directories: List<String>,
        val files: List<FileSnapshot>,
        val totalBytes: Long,
    )

    /**
     * Candidate legacy 0.3.53 locations. Windows: `%LOCALAPPDATA%\xMusic`, `%APPDATA%\xMusic` (legacy profile
     * trees) and `%LOCALAPPDATA%\Programs\xMusic` (legacy app install). Only existing plain directories (not
     * links/reparse points) are returned; detection never creates, reads file contents or writes anything.
     */
    fun detectLegacyLocations(
        os: DesktopOs = DesktopOs.current(),
        env: Map<String, String> = System.getenv(),
        home: String = System.getProperty("user.home").orEmpty(),
        includeMissing: Boolean = false,
    ): List<LegacyLocation> {
        if (os != DesktopOs.WINDOWS) return emptyList()
        val candidates = ArrayList<Pair<String, Path>>()
        val local = env["LOCALAPPDATA"]?.trim().orEmpty()
        val roaming = env["APPDATA"]?.trim().orEmpty()
        if (local.isNotEmpty()) {
            runCatching { Paths.get(local, LEGACY_PROFILE_DIR_NAME) }.getOrNull()
                ?.let { candidates.add("legacy-local-profile" to it) }
            runCatching { Paths.get(local, "Programs", LEGACY_PROFILE_DIR_NAME) }.getOrNull()
                ?.let { candidates.add("legacy-install" to it) }
        }
        if (roaming.isNotEmpty()) {
            runCatching { Paths.get(roaming, LEGACY_PROFILE_DIR_NAME) }.getOrNull()
                ?.let { candidates.add("legacy-roaming-profile" to it) }
        }
        if (candidates.isEmpty() && home.isNotBlank()) {
            runCatching { Paths.get(home, ".xmusic") }.getOrNull()
                ?.let { candidates.add("legacy-home-profile" to it) }
        }
        val result = ArrayList<LegacyLocation>()
        val seen = LinkedHashSet<String>()
        for ((kind, raw) in candidates) {
            val path = runCatching { raw.toAbsolutePath().normalize() }.getOrNull() ?: continue
            if (!seen.add(path.toString().lowercase())) continue
            val exists = Files.exists(path, LinkOption.NOFOLLOW_LINKS)
            if (!exists && !includeMissing) continue
            if (exists && !isPlainDirectory(path)) continue
            val stats = if (exists) runCatching { scanPlainTree(path) }.getOrNull() else null
            if (exists && stats == null) continue
            result.add(
                LegacyLocation(
                    kind = kind,
                    path = path,
                    fileCount = stats?.files?.size ?: 0,
                    totalBytes = stats?.totalBytes ?: 0L,
                ),
            )
        }
        return result
    }

    /** Read-only summary of an existing legacy directory; null if it is not a plain directory. */
    internal fun inspectLegacyTree(path: Path): LegacyLocation? {
        val normalized = runCatching { path.toAbsolutePath().normalize() }.getOrNull() ?: return null
        if (!isPlainDirectory(normalized)) return null
        val snapshot = runCatching { scanPlainTree(normalized) }.getOrNull() ?: return null
        return LegacyLocation(
            kind = "legacy-tree",
            path = normalized,
            fileCount = snapshot.files.size,
            totalBytes = snapshot.totalBytes,
        )
    }

    /**
     * Explicit-consent backup/migration. Copies the legacy tree into
     * `<destinationProfile>/legacy-backup/<backupId>` via staging + SHA-256 validation + atomic rename.
     * Existing files in `destinationProfile` are never overwritten outside the new backup directory.
     */
    fun backupLegacyData(
        source: Path,
        destinationProfile: Path,
        consent: Boolean,
        hooks: LegacyMigrationHooks = LegacyMigrationHooks(),
    ): LegacyMigrationResult {
        if (!consent) {
            return LegacyMigrationResult(ok = false, error = "explicit consent is required for legacy migration")
        }
        val sourceAbs = runCatching { source.toAbsolutePath().normalize() }.getOrNull()
            ?: return LegacyMigrationResult(ok = false, error = "invalid legacy source")
        val destAbs = runCatching { destinationProfile.toAbsolutePath().normalize() }.getOrNull()
            ?: return LegacyMigrationResult(ok = false, error = "invalid destination profile")
        if (sourceAbs == destAbs || isSameOrDescendant(sourceAbs, destAbs) || isSameOrDescendant(destAbs, sourceAbs)) {
            return LegacyMigrationResult(ok = false, error = "legacy source and unified profile must not overlap")
        }
        if (!isPlainDirectory(sourceAbs)) {
            return LegacyMigrationResult(ok = false, error = "legacy source is missing or not a plain directory")
        }
        val sourceSnapshot = runCatching { scanPlainTree(sourceAbs) }.getOrNull()
            ?: return LegacyMigrationResult(ok = false, error = "legacy source contains links or exceeds bounds")

        val backupId = hooks.backupId ?: ("legacy-${hooks.nowMillis()}")
        if (!isSafeBackupId(backupId)) {
            return LegacyMigrationResult(ok = false, error = "invalid backup id")
        }

        // Destination profile and backup root must be plain directories (no links/reparse points).
        if (Files.exists(destAbs, LinkOption.NOFOLLOW_LINKS) && !isPlainDirectory(destAbs)) {
            return LegacyMigrationResult(ok = false, error = "destination profile is not a plain directory")
        }
        if (!Files.exists(destAbs, LinkOption.NOFOLLOW_LINKS)) {
            val created = runCatching { Files.createDirectories(destAbs) }.isSuccess
            if (!created || !isPlainDirectory(destAbs)) {
                return LegacyMigrationResult(ok = false, error = "cannot create destination profile")
            }
        }
        val backupRoot = destAbs.resolve(BACKUP_DIR_NAME)
        if (Files.exists(backupRoot, LinkOption.NOFOLLOW_LINKS) && !isPlainDirectory(backupRoot)) {
            return LegacyMigrationResult(ok = false, error = "legacy-backup is not a plain directory")
        }
        if (!Files.exists(backupRoot, LinkOption.NOFOLLOW_LINKS)) {
            runCatching { Files.createDirectory(backupRoot) }.onFailure {
                return LegacyMigrationResult(ok = false, error = "cannot create legacy-backup directory")
            }
        }
        val finalDir = backupRoot.resolve(backupId)
        if (Files.exists(finalDir, LinkOption.NOFOLLOW_LINKS)) {
            return LegacyMigrationResult(ok = false, error = "backup destination already exists")
        }
        val staging = backupRoot.resolve(".$backupId.tmp")
        if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS)) {
            return LegacyMigrationResult(ok = false, error = "backup staging already exists")
        }
        runCatching { Files.createDirectory(staging) }.onFailure {
            return LegacyMigrationResult(ok = false, error = "cannot create backup staging directory")
        }

        fun rollback(): LegacyMigrationResult {
            val cleaned = deletePlainTree(staging)
            return LegacyMigrationResult(
                ok = false,
                rolledBack = cleaned,
                error = "legacy backup failed and staging was ${if (cleaned) "removed" else "left in place"}",
            )
        }

        try {
            for (rel in sourceSnapshot.directories) {
                val target = staging.resolve(rel)
                if (!isSameOrDescendant(target, staging)) return rollback()
                Files.createDirectories(target)
            }
            for (file in sourceSnapshot.files) {
                if (hooks.failCopyFor != null && file.relative == hooks.failCopyFor) {
                    throw IOException("injected copy failure")
                }
                val src = sourceAbs.resolve(file.relative)
                val dst = staging.resolve(file.relative)
                if (!isSameOrDescendant(src, sourceAbs) || !isSameOrDescendant(dst, staging)) return rollback()
                if (!isPlainRegularFile(src)) return rollback()
                dst.parent?.let { Files.createDirectories(it) }
                Files.copy(src, dst, StandardCopyOption.COPY_ATTRIBUTES)
                hooks.afterCopyFile(file.relative, dst)
            }
            // Manifest lists every copied file; written inside staging before validation/commit.
            writeManifest(staging, sourceAbs, sourceSnapshot, hooks.nowMillis())
            // Validate staged tree against source snapshot (manifest is an allowed extra managed file).
            val stagedSnapshot = scanPlainTree(staging, allowedExtraFile = MANIFEST_FILE_NAME) ?: return rollback()
            if (!matchesSnapshot(stagedSnapshot, sourceSnapshot) ||
                stagedSnapshot.directories != sourceSnapshot.directories
            ) return rollback()
            // Verify source was not mutated while copying.
            val sourceAfter = scanPlainTree(sourceAbs)
            if (sourceAfter == null || !matchesSnapshot(sourceAfter, sourceSnapshot) ||
                sourceAfter.directories != sourceSnapshot.directories
            ) return rollback()
            if (stagedSnapshot.files.size != sourceSnapshot.files.size) return rollback()
            runCatching { Files.move(staging, finalDir, StandardCopyOption.ATOMIC_MOVE) }.onFailure {
                return rollback()
            }
            return LegacyMigrationResult(
                ok = true,
                backupDir = finalDir,
                fileCount = sourceSnapshot.files.size,
                totalBytes = sourceSnapshot.totalBytes,
            )
        } catch (t: Throwable) {
            return rollback().copy(error = "legacy backup failed: ${t::class.simpleName ?: "error"}")
        }
    }

    /**
     * Optional wipe of the legacy tree. Requires both explicit flags, a committed backup whose manifest,
     * independent backup scan and current source snapshot are exactly equal (paths, sizes, hashes, including
     * added/removed/changed/omitted files), and a source tree with no links/reparse points. Files are locked
     * exclusively and re-scanned before deletion; any concurrent change or locked file aborts before deletion.
     * Never called implicitly by the app or installer.
     */
    fun wipeLegacyData(
        source: Path,
        backupDir: Path,
        explicitConsent: Boolean,
        confirmWipe: Boolean,
        hooks: LegacyWipeHooks = LegacyWipeHooks(),
    ): LegacyWipeResult {
        if (!explicitConsent || !confirmWipe) {
            return LegacyWipeResult(ok = false, error = "legacy wipe requires explicit consent and confirmation")
        }
        val sourceAbs = runCatching { source.toAbsolutePath().normalize() }.getOrNull()
            ?: return LegacyWipeResult(ok = false, error = "invalid legacy source")
        val backupAbs = runCatching { backupDir.toAbsolutePath().normalize() }.getOrNull()
            ?: return LegacyWipeResult(ok = false, error = "invalid backup directory")
        if (sourceAbs == sourceAbs.root || sourceAbs.parent == null) {
            return LegacyWipeResult(ok = false, error = "refusing to wipe a filesystem root")
        }
        if (isSameOrDescendant(sourceAbs, backupAbs) || isSameOrDescendant(backupAbs, sourceAbs)) {
            return LegacyWipeResult(ok = false, error = "legacy source and backup must not overlap")
        }
        if (!isPlainDirectory(sourceAbs)) {
            return LegacyWipeResult(ok = false, error = "legacy source is missing or not a plain directory")
        }
        if (!isPlainDirectory(backupAbs)) {
            return LegacyWipeResult(ok = false, error = "backup directory is missing or not plain")
        }
        val manifest = readManifest(backupAbs)
            ?: return LegacyWipeResult(ok = false, error = "backup manifest is missing or invalid")
        val manifestSource = runCatching { Paths.get(manifest.source).toAbsolutePath().normalize() }.getOrNull()
            ?: return LegacyWipeResult(ok = false, error = "backup manifest does not match this legacy source")
        if (!DesktopPathSafety.isSameOrDescendantPath(manifestSource, sourceAbs) ||
            !DesktopPathSafety.isSameOrDescendantPath(sourceAbs, manifestSource)
        ) {
            return LegacyWipeResult(ok = false, error = "backup manifest does not match this legacy source")
        }
        val sourceTree = runCatching { scanPlainTree(sourceAbs) }.getOrNull()
            ?: return LegacyWipeResult(ok = false, error = "legacy source is unavailable or locked, contains links, or exceeds bounds")
        val backupTree = runCatching { scanPlainTree(backupAbs, allowedExtraFile = MANIFEST_FILE_NAME) }.getOrNull()
            ?: return LegacyWipeResult(ok = false, error = "backup contains links or exceeds bounds")
        val manifestSnapshot = snapshotFromManifest(manifest)
        if (!matchesSnapshot(sourceTree, manifestSnapshot) || !matchesSnapshot(backupTree, manifestSnapshot)) {
            return LegacyWipeResult(ok = false, error = "legacy source or backup differs from committed manifest; data preserved")
        }
        if (sourceTree.directories != backupTree.directories) {
            return LegacyWipeResult(ok = false, error = "legacy source directory layout differs from backup; data preserved")
        }
        hooks.afterValidation()
        val backupAfterHook = runCatching { scanPlainTree(backupAbs, allowedExtraFile = MANIFEST_FILE_NAME) }.getOrNull()
        if (backupAfterHook == null || !matchesSnapshot(backupAfterHook, manifestSnapshot) ||
            backupAfterHook.directories != sourceTree.directories
        ) {
            return LegacyWipeResult(ok = false, error = "backup changed during validation; data preserved")
        }

        val channels = ArrayList<FileChannel>()
        val lockedFiles = ArrayList<Pair<FileSnapshot, FileChannel>>()
        val locks = ArrayList<FileLock>()
        fun releaseAll() {
            for (lock in locks.asReversed()) runCatching { lock.release() }
            locks.clear()
            for (channel in channels.asReversed()) runCatching { channel.close() }
            channels.clear()
        }
        try {
            for (file in sourceTree.files) {
                val path = sourceAbs.resolve(file.relative)
                if (!isSameOrDescendant(path, sourceAbs) || !isPlainRegularFile(path)) {
                    releaseAll()
                    return LegacyWipeResult(ok = false, error = "legacy source changed before wipe")
                }
                val channel = try {
                    FileChannel.open(path, StandardOpenOption.READ, StandardOpenOption.WRITE)
                } catch (_: Throwable) {
                    releaseAll()
                    return LegacyWipeResult(ok = false, error = "legacy file is unavailable or locked; data preserved")
                }
                channels.add(channel)
                val lock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    releaseAll()
                    return LegacyWipeResult(ok = false, error = "legacy file is locked; data preserved")
                } catch (_: Throwable) {
                    releaseAll()
                    return LegacyWipeResult(ok = false, error = "legacy file is locked; data preserved")
                }
                if (lock == null) {
                    releaseAll()
                    return LegacyWipeResult(ok = false, error = "legacy file is locked; data preserved")
                }
                locks.add(lock)
                lockedFiles.add(file to channel)
            }
            // Verify the locked source tree layout and exact file fingerprints without reopening paths.
            val dirs = ArrayList<Path>()
            val files = ArrayList<Path>()
            if (!collectPlainTreePaths(sourceAbs, dirs, files)) {
                releaseAll()
                return LegacyWipeResult(ok = false, error = "legacy source contains links; refusing to wipe")
            }
            val relativeDirs = dirs.mapNotNull { dir ->
                runCatching { sourceAbs.relativize(dir).toString().replace('\\', '/') }.getOrNull()
            }.filter { it.isNotEmpty() }.sorted()
            val relativeFiles = files.mapNotNull { file ->
                runCatching { sourceAbs.relativize(file).toString().replace('\\', '/') }.getOrNull()
            }.sorted()
            if (relativeDirs != sourceTree.directories ||
                relativeFiles != sourceTree.files.map { it.relative }.sorted()
            ) {
                releaseAll()
                return LegacyWipeResult(ok = false, error = "legacy source changed during validation; data preserved")
            }
            for ((snapshot, channel) in lockedFiles) {
                val size = runCatching { channel.size() }.getOrNull()
                if (size != snapshot.size || sha256Channel(channel, snapshot.size) != snapshot.sha256) {
                    releaseAll()
                    return LegacyWipeResult(ok = false, error = "legacy source changed during validation; data preserved")
                }
            }
            // Verified under exclusive locks; close our handles before deletion (Windows cannot delete open files).
            releaseAll()
            try {
                for (file in files) Files.deleteIfExists(file)
                for (dir in dirs.asReversed()) Files.deleteIfExists(dir)
            } catch (_: Throwable) {
                return LegacyWipeResult(ok = false, error = "legacy wipe failed")
            }
            if (Files.exists(sourceAbs, LinkOption.NOFOLLOW_LINKS)) {
                return LegacyWipeResult(ok = false, error = "legacy source was not fully removed")
            }
            return LegacyWipeResult(ok = true, removed = true, removedFiles = sourceTree.files.size)
        } finally {
            releaseAll()
        }
    }

    // ---- helpers ----

    private fun isSafeBackupId(id: String): Boolean {
        if (id.isEmpty() || id.length > 64) return false
        if (!Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$").matches(id)) return false
        if (id.endsWith(".") || id.endsWith(".tmp", ignoreCase = true)) return false
        if (id == "." || id == "..") return false
        return true
    }

    private fun isPlainDirectory(path: Path): Boolean = runCatching {
        !DesktopPathSafety.isLinkOrReparsePoint(path) &&
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).let {
                it.isDirectory && !it.isSymbolicLink && !it.isOther
            }
    }.getOrDefault(false)

    private fun isPlainRegularFile(path: Path): Boolean = runCatching {
        !DesktopPathSafety.isLinkOrReparsePoint(path) &&
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).let {
                it.isRegularFile && !it.isSymbolicLink && !it.isOther
            }
    }.getOrDefault(false)

    private fun isSameOrDescendant(candidate: Path, tree: Path): Boolean =
        DesktopPathSafety.isSameOrDescendantPath(candidate, tree)

    private fun sha256Channel(channel: FileChannel, expectedSize: Long): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            channel.position(0)
            val buffer = java.nio.ByteBuffer.allocate(64 * 1024)
            var total = 0L
            while (true) {
                buffer.clear()
                val read = channel.read(buffer)
                if (read <= 0) break
                total += read
                if (total > expectedSize) return null
                buffer.flip()
                digest.update(buffer)
            }
            if (total != expectedSize) null
            else digest.digest().joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            null
        }
    }

    private fun sha256File(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun scanPlainTree(root: Path, allowedExtraFile: String? = null): TreeSnapshot? {
        val directories = ArrayList<String>()
        val files = ArrayList<FileSnapshot>()
        var totalBytes = 0L
        var failed = false

        fun visit(current: Path, relative: String, depth: Int) {
            if (failed) return
            if (depth > MAX_DEPTH) {
                failed = true
                return
            }
            val children = try {
                Files.newDirectoryStream(current).use { stream -> stream.toList() }
            } catch (_: Throwable) {
                failed = true
                return
            }
            for (child in children) {
                if (failed) return
                val name = child.fileName?.toString() ?: run { failed = true; return }
                if (relative.isEmpty() && allowedExtraFile != null && name == allowedExtraFile) continue
                if (DesktopPathSafety.isLinkOrReparsePoint(child)) {
                    failed = true
                    return
                }
                val attrs = try {
                    Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Throwable) {
                    failed = true
                    return
                }
                if (attrs.isSymbolicLink || attrs.isOther) {
                    failed = true
                    return
                }
                val childRel = if (relative.isEmpty()) name else "$relative/$name"
                if (attrs.isDirectory) {
                    directories.add(childRel)
                    visit(child, childRel, depth + 1)
                } else if (attrs.isRegularFile) {
                    if (files.size >= MAX_FILES || attrs.size() > MAX_FILE_BYTES ||
                        totalBytes + attrs.size() > MAX_TOTAL_BYTES
                    ) {
                        failed = true
                        return
                    }
                    val hash = try {
                        sha256File(child)
                    } catch (_: Throwable) {
                        failed = true
                        return
                    }
                    totalBytes += attrs.size()
                    files.add(FileSnapshot(childRel, attrs.size(), hash))
                } else {
                    failed = true
                    return
                }
            }
        }

        visit(root, "", 0)
        if (failed) return null
        files.sortBy { it.relative }
        directories.sort()
        return TreeSnapshot(directories, files, totalBytes)
    }

    private fun matchesSnapshot(candidate: TreeSnapshot, reference: TreeSnapshot): Boolean {
        if (candidate.files.size != reference.files.size) return false
        for (index in reference.files.indices) {
            val a = candidate.files[index]
            val b = reference.files[index]
            if (a.relative != b.relative || a.size != b.size || a.sha256 != b.sha256) return false
        }
        return true
    }

    private fun writeManifest(staging: Path, source: Path, snapshot: TreeSnapshot, createdAt: Long) {
        val filesArray = JsonArray(
            snapshot.files.map { file ->
                JsonObject(
                    linkedMapOf(
                        "path" to JsonPrimitive(file.relative),
                        "sha256" to JsonPrimitive(file.sha256),
                        "size" to JsonPrimitive(file.size),
                    ),
                )
            },
        )
        val manifest = JsonObject(
            linkedMapOf(
                "schemaVersion" to JsonPrimitive(MANIFEST_SCHEMA_VERSION),
                "legacyVersion" to JsonPrimitive(LEGACY_VERSION),
                "source" to JsonPrimitive(source.toString()),
                "createdAt" to JsonPrimitive(createdAt),
                "files" to filesArray,
            ),
        )
        val bytes = (manifest.toString() + "\n").toByteArray(Charsets.UTF_8)
        Files.write(
            staging.resolve(MANIFEST_FILE_NAME),
            bytes,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        )
    }

    private data class ManifestData(
        val source: String,
        val files: List<FileSnapshot>,
    )

    private fun readManifest(backupDir: Path): ManifestData? {
        val manifestPath = backupDir.resolve(MANIFEST_FILE_NAME)
        if (!isPlainRegularFile(manifestPath)) return null
        val size = runCatching { Files.size(manifestPath) }.getOrNull() ?: return null
        if (size <= 0 || size > MAX_MANIFEST_BYTES) return null
        val raw = runCatching { String(Files.readAllBytes(manifestPath), Charsets.UTF_8) }.getOrNull() ?: return null
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        val schema = (obj["schemaVersion"] as? JsonPrimitive)?.content?.toIntOrNull()
        if (schema != MANIFEST_SCHEMA_VERSION) return null
        val legacyVersion = (obj["legacyVersion"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (legacyVersion != LEGACY_VERSION) return null
        val source = (obj["source"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        val array = obj["files"] as? JsonArray ?: return null
        val seenPaths = HashSet<String>()
        val files = ArrayList<FileSnapshot>()
        for (element in array) {
            val fileObj = element as? JsonObject ?: return null
            val rel = (fileObj["path"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val hash = (fileObj["sha256"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            val size = (fileObj["size"] as? JsonPrimitive)?.takeIf { !it.isString }?.longOrNull ?: return null
            if (rel.isEmpty() || rel.startsWith("/") || rel.contains("\\") || rel.split('/').any { it == ".." || it.isEmpty() }) {
                return null
            }
            if (!Regex("^[0-9a-f]{64}$").matches(hash) || size < 0) return null
            if (!seenPaths.add(rel)) return null
            files.add(FileSnapshot(rel, size, hash))
        }
        files.sortBy { it.relative }
        return ManifestData(source, files)
    }

    private fun snapshotFromManifest(manifest: ManifestData): TreeSnapshot {
        var total = 0L
        for (file in manifest.files) total += file.size
        return TreeSnapshot(emptyList(), manifest.files.sortedBy { it.relative }, total)
    }

    private fun collectPlainTreePaths(root: Path, dirs: MutableList<Path>, files: MutableList<Path>): Boolean {
        if (!isPlainDirectory(root)) return false
        dirs.add(root)
        val children = try {
            Files.newDirectoryStream(root).use { stream -> stream.toList() }
        } catch (_: Throwable) {
            return false
        }
        for (child in children) {
            if (DesktopPathSafety.isLinkOrReparsePoint(child)) return false
            val attrs = try {
                Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Throwable) {
                return false
            }
            if (attrs.isSymbolicLink || attrs.isOther) return false
            if (attrs.isDirectory) {
                if (!collectPlainTreePaths(child, dirs, files)) return false
            } else if (attrs.isRegularFile) {
                files.add(child)
            } else {
                return false
            }
        }
        return true
    }

    private fun deletePlainTree(root: Path): Boolean {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true
        val dirs = ArrayList<Path>()
        val files = ArrayList<Path>()
        if (!collectPlainTreePaths(root, dirs, files)) return false
        return try {
            for (file in files) Files.deleteIfExists(file)
            for (dir in dirs.asReversed()) Files.deleteIfExists(dir)
            !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Throwable) {
            false
        }
    }
}
