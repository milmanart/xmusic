package win.milmanart.xmusic.desktop

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * Portable local-filesystem seam for desktop graph tests. Production uses [WindowsMusicFileAccess]; this test
 * implementation lets the folder-consent graph/UI regressions run on any host (including Linux CI).
 */
internal class LocalTestMusicFileSystem : MusicFileSystem {
    override fun validateRoot(root: Path, forbiddenRoots: List<Path>): ValidatedRoot {
        val canonical = try {
            root.toRealPath()
        } catch (_: Throwable) {
            throw FolderException(win.milmanart.xmusic.player.SaveIssue.IO)
        }
        val stamp = stamp(canonical) ?: throw FolderException(win.milmanart.xmusic.player.SaveIssue.IO)
        return ValidatedRoot(canonical, listOf(StampedPath(canonical, stamp)), stamp.volumeSerial)
    }

    override fun attributes(path: Path): PathAttributes? {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return null
        val attrs = try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Throwable) {
            return null
        }
        val raw = if (attrs.isDirectory) WinAttributes.DIRECTORY else WinAttributes.ARCHIVE
        val size = if (attrs.isDirectory) 0L else attrs.size()
        return PathAttributes(raw, size, attrs.lastModifiedTime().toMillis())
    }

    override fun listDirectory(directory: Path): List<String>? {
        if (!Files.isDirectory(directory)) return null
        return try {
            Files.newDirectoryStream(directory).use { stream -> stream.map { it.fileName.toString() } }
        } catch (_: Throwable) {
            null
        }
    }

    override fun stamp(path: Path): FileStamp? {
        val attrs = attributes(path) ?: return null
        val normalized = path.toAbsolutePath().normalize()
        return FileStamp(
            volumeSerial = 7L,
            fileId = normalized.toString().hashCode().toLong(),
            size = attrs.size,
            lastWriteTime = attrs.lastWriteTime,
            attributes = attrs.rawAttributes,
            linkCount = 1,
        )
    }

    override fun copyVerified(
        validatedRoot: ValidatedRoot,
        directoryStamps: Map<String, FileStamp>,
        sourcePath: Path,
        expectedFileStamp: FileStamp,
        part: Path,
        limit: Long,
        freeSpace: (Path) -> Long,
        stillCurrent: () -> Boolean,
        checkCancelled: () -> Unit,
    ): Long {
        checkCancelled()
        if (!stillCurrent()) throw FolderException(win.milmanart.xmusic.player.SaveIssue.INVALID)
        val size = Files.size(sourcePath)
        if (size > limit) throw FolderException(win.milmanart.xmusic.player.SaveIssue.INVALID)
        if (freeSpace(part.parent) < size) throw FolderException(win.milmanart.xmusic.player.SaveIssue.SPACE)
        var copied = 0L
        Files.newInputStream(sourcePath).use { input ->
            Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    checkCancelled()
                    if (!stillCurrent()) throw FolderException(win.milmanart.xmusic.player.SaveIssue.INVALID)
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    copied += read
                    if (copied > limit) throw FolderException(win.milmanart.xmusic.player.SaveIssue.INVALID)
                }
            }
        }
        return copied
    }
}
