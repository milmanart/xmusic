package win.milmanart.xmusic.desktop.update

import win.milmanart.xmusic.desktop.DesktopPathSafety
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest

/** Shared link-safe filesystem helpers for updater staging, activation and cleanup. */
internal object UpdatePaths {
    fun isLinkOrReparse(path: Path): Boolean = DesktopPathSafety.isLinkOrReparsePoint(path)

    fun isPlainDirectory(path: Path): Boolean {
        if (isLinkOrReparse(path)) return false
        return runCatching {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            attrs.isDirectory && !attrs.isSymbolicLink && !attrs.isOther
        }.getOrDefault(false)
    }

    fun isPlainRegularFile(path: Path): Boolean {
        if (isLinkOrReparse(path)) return false
        return runCatching {
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            attrs.isRegularFile && !attrs.isSymbolicLink && !attrs.isOther
        }.getOrDefault(false)
    }

    /** Creates [dir] and missing parents only when no existing component is a link/reparse point. */
    fun ensurePlainDirectory(dir: Path): Boolean {
        val absolute = dir.toAbsolutePath().normalize()
        val missing = ArrayList<Path>()
        var current: Path? = absolute
        while (current != null && !Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            missing.add(current)
            current = current.parent
        }
        if (current != null) {
            if (!isPlainDirectory(current)) return false
        }
        for (component in missing.asReversed()) {
            try {
                Files.createDirectory(component)
            } catch (_: Throwable) {
                if (!isPlainDirectory(component)) return false
            }
        }
        return isPlainDirectory(absolute)
    }

    /** Deletes a plain directory tree post-order without following links/reparse points. Pre-scans first. */
    fun deletePlainTree(root: Path): Boolean {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true
        if (!isPlainDirectory(root)) return false
        val dirs = ArrayList<Path>()
        val files = ArrayList<Path>()
        fun collect(current: Path): Boolean {
            val children = try {
                Files.newDirectoryStream(current).use { stream -> stream.toList() }
            } catch (_: Throwable) {
                return false
            }
            for (child in children) {
                if (isLinkOrReparse(child)) return false
                val attrs = try {
                    Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: Throwable) {
                    return false
                }
                if (attrs.isSymbolicLink || attrs.isOther) return false
                if (attrs.isDirectory) {
                    dirs.add(child)
                    if (!collect(child)) return false
                } else if (attrs.isRegularFile) {
                    files.add(child)
                } else {
                    return false
                }
            }
            return true
        }
        dirs.add(root)
        if (!collect(root)) return false
        return try {
            for (file in files) Files.deleteIfExists(file)
            for (dir in dirs.asReversed()) Files.deleteIfExists(dir)
            !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Throwable) {
            false
        }
    }

    fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read > 0) digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    fun writeBytesAtomic(dir: Path, targetName: String, tmpName: String, bytes: ByteArray): Boolean {
        val target = dir.resolve(targetName)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !isPlainRegularFile(target)) return false
        val tmp = dir.resolve(tmpName)
        if (Files.exists(tmp, LinkOption.NOFOLLOW_LINKS)) {
            if (!isPlainRegularFile(tmp)) return false
            if (!runCatching { Files.deleteIfExists(tmp) }.getOrDefault(false)) return false
        }
        return try {
            FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                val buffer = java.nio.ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(
                tmp,
                target,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            false
        }
    }

    fun copyFileAtomic(source: Path, target: Path, tmp: Path): Boolean {
        if (!isPlainRegularFile(source)) return false
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !isPlainRegularFile(target)) return false
        if (Files.exists(tmp, LinkOption.NOFOLLOW_LINKS)) {
            if (!isPlainRegularFile(tmp)) return false
            if (!runCatching { Files.deleteIfExists(tmp) }.getOrDefault(false)) return false
        }
        return try {
            Files.newInputStream(source).use { input ->
                FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        val wrapped = java.nio.ByteBuffer.wrap(buffer, 0, read)
                        while (wrapped.hasRemaining()) out.write(wrapped)
                    }
                    out.force(true)
                }
            }
            Files.move(
                tmp,
                target,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
            true
        } catch (_: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            false
        }
    }

    fun readBoundedRegularFile(path: Path, maxBytes: Int): ByteArray? {
        if (!isPlainRegularFile(path)) return null
        val size = runCatching { Files.size(path) }.getOrNull() ?: return null
        if (size < 0 || size > maxBytes) return null
        return try {
            Files.newInputStream(path).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(8 * 1024)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    total += read
                    if (total > maxBytes) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (_: IOException) {
            null
        }
    }
}
