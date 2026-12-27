package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.tr
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Bounded backup input and safe profile-aware export file publication.
 *
 * [write] validates the destination and profile relationship before prompting, creating a temporary file or
 * invoking [emit]. Existing files require explicit confirmation through [confirm], are fingerprinted, written to a
 * sibling temporary file that is flushed, forced and closed, and only then atomically replaced. New destinations use
 * an atomic no-clobber hard-link publication. Unsupported atomic primitives fail with a localized error; there is no
 * delete-first, copy or truncate fallback.
 */
internal object DesktopExportFiles {
    /** Reads an encrypted backup while enforcing the maximum blob size before unbounded allocation. */
    fun readBackup(path: Path): ByteArray {
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java)
        } catch (e: IOException) {
            throw e
        }
        if (!attrs.isRegularFile) throw IOException("backup is not a regular file")
        if (attrs.size() > DesktopBackupCrypto.MAX_BLOB_BYTES.toLong()) {
            throw BackupTooLargeException("backup exceeds size limit")
        }
        return Files.newInputStream(path).use { input -> readBoundedBackup(input) }
    }

    /** Reads at most `MAX_BLOB_BYTES + 1` bytes and rejects only overflow; used by [readBackup] and size tests. */
    internal fun readBoundedBackup(input: InputStream): ByteArray {
        val bytes = input.readNBytes(DesktopBackupCrypto.MAX_BLOB_BYTES + 1)
        if (bytes.size > DesktopBackupCrypto.MAX_BLOB_BYTES) {
            throw BackupTooLargeException("backup exceeds size limit")
        }
        return bytes
    }

    fun <T : Any> write(
        profile: Path,
        destination: Path,
        confirm: (Path) -> Boolean,
        emit: (OutputStream) -> T,
    ): T? = writeWith(profile, destination, confirm, emit)

    internal fun <T : Any> writeWith(
        profile: Path,
        destination: Path,
        confirm: (Path) -> Boolean,
        emit: (OutputStream) -> T,
        moveExisting: (Path, Path) -> Unit = { source, target ->
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        },
        linkNew: (Path, Path) -> Unit = { target, source ->
            Files.createLink(target, source)
        },
    ): T? {
        // ---- destination and parent validation ------------------------------------------------------------
        if (!destination.isAbsolute) throw IOException("destination must be absolute")
        val targetPath = destination.normalize()
        if (targetPath != destination) throw IOException("destination must be normalized")
        val fileNamePath = targetPath.fileName ?: throw IOException("destination has no file name")
        val fileName = fileNamePath.toString()
        validateFileName(fileName)
        val originalParent = targetPath.parent ?: throw IOException("destination has no parent directory")
        if (!Files.exists(originalParent) || !Files.isDirectory(originalParent)) {
            throw IOException("destination parent does not exist or is not a directory")
        }
        val realParent = try {
            originalParent.toRealPath()
        } catch (e: IOException) {
            throw IOException("destination parent is unavailable", e)
        }
        if (!Files.isDirectory(realParent)) throw IOException("destination parent is not a directory")
        if (DesktopPathSafety.isLinkOrReparsePoint(realParent)) throw IOException("destination parent is a reparse alias")
        val parentAttrs = Files.readAttributes(realParent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!parentAttrs.isDirectory || parentAttrs.isOther || parentAttrs.isSymbolicLink) {
            throw IOException("destination parent is not a real directory")
        }
        val parentIdentity = FileIdentity.from(parentAttrs)

        // ---- profile validation (lexical and canonical) --------------------------------------------------
        val profileAbs = profile.toAbsolutePath().normalize()
        val profileAttrs = try {
            Files.readAttributes(profileAbs, BasicFileAttributes::class.java)
        } catch (e: IOException) {
            throw IOException("profile directory is unavailable", e)
        }
        if (!profileAttrs.isDirectory) throw IOException("profile path is not a directory")
        val profileReal = try {
            profileAbs.toRealPath()
        } catch (e: IOException) {
            throw IOException("profile directory is unavailable", e)
        }
        val profileIdentity = FileIdentity.from(profileAttrs)

        if (DesktopPathSafety.isSameOrDescendantPath(targetPath, profileAbs)) {
            throw IOException("destination is inside the profile")
        }
        val target = realParent.resolve(fileName)
        if (DesktopPathSafety.isSameOrDescendantPath(realParent, profileReal)) {
            throw IOException("destination parent aliases the profile")
        }
        if (Files.isSymbolicLink(target) || DesktopPathSafety.isLinkOrReparsePoint(target)) {
            throw IOException("destination is a symbolic link or reparse point")
        }
        val canonicalTarget = try {
            DesktopPathSafety.canonicalizePath(target)
        } catch (e: IOException) {
            throw IOException("destination cannot be resolved safely", e)
        }
        if (DesktopPathSafety.isSameOrDescendantPath(canonicalTarget, profileReal)) {
            throw IOException("destination is inside the profile")
        }

        // ---- existing destination validation & fingerprint ------------------------------------------------
        var existingFingerprint: FileFingerprint? = null
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            val attrs = try {
                Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: IOException) {
                throw IOException("destination file is unavailable", e)
            }
            if (attrs.isSymbolicLink || attrs.isOther || !attrs.isRegularFile) {
                throw IOException("destination is not a regular file")
            }
            ensureNotProfileFile(target, profileReal)
            existingFingerprint = FileFingerprint.from(attrs)
        }

        // ---- confirmation happens only after all safety checks --------------------------------------------
        if (existingFingerprint != null) {
            if (!confirm(targetPath)) return null
        }

        // ---- temporary output, flush/force/close, revalidate, atomic publish ------------------------------
        var temp: Path? = null
        var primary: Throwable? = null
        try {
            val created = Files.createTempFile(realParent, ".xmusic-export-", ".tmp")
            temp = created
            val result: T
            FileChannel.open(created, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING).use { channel ->
                val output = BufferedOutputStream(Channels.newOutputStream(channel))
                result = emit(output)
                output.flush()
                channel.force(true)
                output.close()
            }

            revalidateBeforePublish(
                profileAbs = profileAbs,
                profileReal = profileReal,
                profileIdentity = profileIdentity,
                originalParent = originalParent,
                realParent = realParent,
                parentIdentity = parentIdentity,
                target = target,
                existingFingerprint = existingFingerprint,
            )

            if (existingFingerprint != null) {
                publishExistingAtomically(created, target, moveExisting)
                temp = null
            } else {
                publishNewAtomically(target, created, linkNew)
                Files.delete(created)
                temp = null
            }
            return result
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            val leftover = temp
            if (leftover != null) {
                try {
                    Files.deleteIfExists(leftover)
                } catch (cleanup: Throwable) {
                    if (primary != null) primary.addSuppressed(cleanup) else throw cleanup
                }
            }
        }
    }

    private fun revalidateBeforePublish(
        profileAbs: Path,
        profileReal: Path,
        profileIdentity: FileIdentity,
        originalParent: Path,
        realParent: Path,
        parentIdentity: FileIdentity,
        target: Path,
        existingFingerprint: FileFingerprint?,
    ) {
        // Profile identity/path must be unchanged.
        val currentProfileReal: Path
        val currentProfileAttrs: BasicFileAttributes
        try {
            if (!Files.isDirectory(profileAbs)) throw IOException("profile changed")
            currentProfileAttrs = Files.readAttributes(profileAbs, BasicFileAttributes::class.java)
            currentProfileReal = profileAbs.toRealPath()
        } catch (e: IOException) {
            throw IOException("profile changed", e)
        }
        if (currentProfileReal != profileReal || !profileIdentity.matches(currentProfileAttrs)) {
            throw IOException("profile changed")
        }

        // Original parent alias must still resolve to the same real parent with the same identity.
        val currentParentReal = try {
            if (!Files.isDirectory(originalParent)) throw IOException("destination parent changed")
            originalParent.toRealPath()
        } catch (e: IOException) {
            throw IOException("destination parent changed", e)
        }
        if (currentParentReal != realParent) throw IOException("destination parent changed")
        if (DesktopPathSafety.isLinkOrReparsePoint(realParent)) throw IOException("destination parent changed")
        val currentParentAttrs = try {
            Files.readAttributes(realParent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: IOException) {
            throw IOException("destination parent changed", e)
        }
        if (!currentParentAttrs.isDirectory || currentParentAttrs.isOther || currentParentAttrs.isSymbolicLink) {
            throw IOException("destination parent changed")
        }
        if (!parentIdentity.matches(currentParentAttrs)) throw IOException("destination parent changed")

        if (Files.isSymbolicLink(target) || DesktopPathSafety.isLinkOrReparsePoint(target)) {
            throw IOException("destination is a symbolic link or reparse point")
        }
        if (DesktopPathSafety.isSameOrDescendantPath(target, profileReal) || DesktopPathSafety.isSameOrDescendantPath(realParent, profileReal)) {
            throw IOException("destination is inside the profile")
        }
        if (DesktopPathSafety.isSameOrDescendantPath(DesktopPathSafety.canonicalizePath(target), profileReal)) {
            throw IOException("destination is inside the profile")
        }

        if (existingFingerprint != null) {
            val attrs = try {
                Files.readAttributes(target, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (e: IOException) {
                throw IOException("destination file changed", e)
            }
            if (attrs.isSymbolicLink || attrs.isOther || !attrs.isRegularFile) {
                throw IOException("destination file changed")
            }
            if (FileFingerprint.from(attrs) != existingFingerprint) {
                throw IOException("destination file changed")
            }
            ensureNotProfileFile(target, profileReal)
        } else {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) {
                throw IOException("destination appeared while writing")
            }
        }
    }

    /** Walks the real profile tree without following links and rejects any identity match with [target]. */
    private fun ensureNotProfileFile(target: Path, profileReal: Path) {
        var matched = false
        fun visit(directory: Path) {
            if (matched) return
            val entries = try {
                Files.newDirectoryStream(directory).use { stream -> stream.toList() }
            } catch (e: IOException) {
                throw IOException("profile tree is unavailable", e)
            }
            for (entry in entries) {
                if (matched) return
                val attrs = try {
                    Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (e: IOException) {
                    throw IOException("profile entry is unavailable", e)
                }
                if (attrs.isSymbolicLink || attrs.isOther || DesktopPathSafety.isLinkOrReparsePoint(entry)) continue
                if (attrs.isDirectory) {
                    visit(entry)
                } else if (attrs.isRegularFile) {
                    val same = try {
                        Files.isSameFile(target, entry)
                    } catch (e: IOException) {
                        throw IOException("destination identity is ambiguous", e)
                    }
                    if (same) {
                        matched = true
                        return
                    }
                }
            }
        }
        try {
            visit(profileReal)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            throw IOException("profile tree check failed", e)
        }
        if (matched) throw IOException("destination refers to a profile file")
    }

    private fun validateFileName(name: String) {
        if (name.isEmpty() || name == "." || name == "..") throw IOException("invalid destination file name")
        if (name.any { it.code < 32 || it == '/' || it == '\\' }) throw IOException("invalid destination file name")
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        if (name.contains(':')) throw IOException("invalid destination file name")
        if (name.any { it in "<>\"|?*" }) throw IOException("invalid destination file name")
        if (name.endsWith(".") || name.endsWith(" ")) throw IOException("invalid destination file name")
        val normalized = name.trimEnd('.', ' ').substringBefore('.').uppercase()
        if (normalized in RESERVED_WINDOWS_NAMES) throw IOException("invalid destination file name")
        if (normalized.length == 4 &&
            (normalized.startsWith("COM") || normalized.startsWith("LPT")) &&
            normalized[3] in '1'..'9'
        ) {
            throw IOException("invalid destination file name")
        }
    }

    private fun publishExistingAtomically(source: Path, target: Path, moveExisting: (Path, Path) -> Unit) {
        try {
            moveExisting(source, target)
        } catch (e: AtomicMoveNotSupportedException) {
            throw localizedAtomicError(e)
        } catch (e: UnsupportedOperationException) {
            throw localizedAtomicError(e)
        } catch (e: java.nio.file.FileSystemException) {
            val reason = e.reason.orEmpty()
            if (reason.contains("not supported", ignoreCase = true) ||
                reason.contains("not implemented", ignoreCase = true)
            ) {
                throw localizedAtomicError(e)
            }
            throw e
        }
    }

    private fun publishNewAtomically(target: Path, source: Path, linkNew: (Path, Path) -> Unit) {
        try {
            linkNew(target, source)
        } catch (e: FileAlreadyExistsException) {
            throw IOException("destination appeared while writing", e)
        } catch (e: UnsupportedOperationException) {
            throw localizedAtomicError(e)
        } catch (e: java.nio.file.FileSystemException) {
            val reason = e.reason.orEmpty()
            if (reason.contains("not supported", ignoreCase = true) ||
                reason.contains("not implemented", ignoreCase = true)
            ) {
                throw localizedAtomicError(e)
            }
            throw e
        }
    }

    private fun localizedAtomicError(cause: Throwable): IOException = IOException(
        tr("Не удалось атомарно сохранить файл", "Could not save the file atomically"),
        cause,
    )

    private val RESERVED_WINDOWS_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL", "CLOCK$", "CONIN$", "CONOUT$",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    private data class FileIdentity(val fileKey: Any?, val creationTime: FileTime) {
        fun matches(attrs: BasicFileAttributes): Boolean {
            val currentKey = attrs.fileKey()
            if (fileKey != null || currentKey != null) {
                return fileKey != null && currentKey != null && fileKey == currentKey
            }
            return creationTime == attrs.creationTime()
        }

        companion object {
            fun from(attrs: BasicFileAttributes): FileIdentity =
                FileIdentity(fileKey = attrs.fileKey(), creationTime = attrs.creationTime())
        }
    }

    private data class FileFingerprint(
        val fileKey: Any?,
        val size: Long,
        val lastModified: FileTime,
        val creationTime: FileTime,
    ) {
        companion object {
            fun from(attrs: BasicFileAttributes): FileFingerprint = FileFingerprint(
                fileKey = attrs.fileKey(),
                size = attrs.size(),
                lastModified = attrs.lastModifiedTime(),
                creationTime = attrs.creationTime(),
            )
        }
    }
}
