package win.milmanart.xmusic.desktop

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import win.milmanart.xmusic.player.SaveIssue
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale

/** Internal typed failure of the music-folder scanner/settings layer. Carries a [SaveIssue] only, never a path. */
internal class FolderException(val issue: SaveIssue) : Exception() {
    override fun toString(): String = "FolderException($issue)"
}

internal object MusicFolderLimits {
    const val MAX_DEPTH = 32
    const val MAX_ENTRIES = 100_000
    const val MAX_TEXT_BYTES = 16L * 1024 * 1024
    const val MAX_COPY_BYTES = 128L * 1024 * 1024
    const val COPY_CHUNK_BYTES = 256 * 1024
    const val FREE_SPACE_HEADROOM_BYTES = 32L * 1024 * 1024
}

/** Windows FILE_ATTRIBUTE_* flags used by folder validation and traversal. */
internal object WinAttributes {
    const val READONLY = 0x1
    const val HIDDEN = 0x2
    const val SYSTEM = 0x4
    const val DIRECTORY = 0x10
    const val ARCHIVE = 0x20
    const val DEVICE = 0x40
    const val NORMAL = 0x80
    const val REPARSE_POINT = 0x400
    const val OFFLINE = 0x1000
    const val RECALL_ON_OPEN = 0x40000
    const val RECALL_ON_DATA_ACCESS = 0x400000
    const val RECALL_MASK = RECALL_ON_OPEN or RECALL_ON_DATA_ACCESS

    fun isDirectory(raw: Int): Boolean = raw and DIRECTORY != 0
    fun isHidden(raw: Int): Boolean = raw and HIDDEN != 0
    fun isSystem(raw: Int): Boolean = raw and SYSTEM != 0
    fun isReparse(raw: Int): Boolean = raw and REPARSE_POINT != 0
    fun isOffline(raw: Int): Boolean = raw and OFFLINE != 0
    fun isRecall(raw: Int): Boolean = raw and RECALL_MASK != 0
    fun isDevice(raw: Int): Boolean = raw and DEVICE != 0
    fun isCloudPlaceholder(raw: Int): Boolean = isOffline(raw) || isRecall(raw)

    fun isRecognizedRegular(raw: Int): Boolean =
        !isDirectory(raw) && !isReparse(raw) && !isDevice(raw)

    fun isSafeLocalEntry(raw: Int): Boolean =
        !isReparse(raw) && !isHidden(raw) && !isSystem(raw) && !isCloudPlaceholder(raw) && !isDevice(raw)

    fun isSafeLocalDirectory(raw: Int): Boolean = isDirectory(raw) && isSafeLocalEntry(raw)
    fun isSafeLocalFile(raw: Int): Boolean = isRecognizedRegular(raw) && isSafeLocalEntry(raw)
}

internal object WinFileFlags {
    const val GENERIC_READ = -2147483648 // 0x80000000
    const val GENERIC_WRITE = 0x40000000
    const val FILE_LIST_DIRECTORY = 0x1
    const val FILE_READ_ATTRIBUTES = 0x80
    const val FILE_SHARE_READ = 0x1
    const val FILE_SHARE_WRITE = 0x2
    const val FILE_SHARE_DELETE = 0x4
    const val CREATE_NEW = 1
    const val OPEN_EXISTING = 3
    const val FILE_ATTRIBUTE_NORMAL = 0x80
    const val FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000
    const val FILE_FLAG_BACKUP_SEMANTICS = 0x02000000
    const val FILE_FLAG_SEQUENTIAL_SCAN = 0x08000000
    const val DRIVE_REMOVABLE = 2
    const val DRIVE_FIXED = 3
}

internal data class PathAttributes(
    val rawAttributes: Int,
    val size: Long,
    val lastWriteTime: Long,
)

/** Typed result of a Win32 path attribute query: confirmed presence, confirmed absence, or indeterminate error. */
internal sealed interface PathAttributesQuery {
    data class Present(val attributes: PathAttributes) : PathAttributesQuery
    data object Missing : PathAttributesQuery
    data class Indeterminate(val errorCode: Int = 0) : PathAttributesQuery
}

/** Identity and metadata obtained from an open handle (GetFileInformationByHandle). */
internal data class FileStamp(
    val volumeSerial: Long,
    val fileId: Long,
    val size: Long,
    val lastWriteTime: Long,
    val attributes: Int,
    val linkCount: Int,
)

internal data class StampedPath(val path: Path, val stamp: FileStamp)

internal data class ValidatedRoot(
    val canonical: Path,
    val chain: List<StampedPath>,
    val volumeSerial: Long,
)

internal interface MusicHandle

/** Injectable low-level Windows filesystem operations; production uses [JnaWinFileBackend]. */
internal interface WinFileBackend {
    fun driveType(rootPath: String): Int
    fun pathAttributes(path: String): PathAttributes?
    /** Error-aware attribute query; injected backends that do not override it are treated conservatively. */
    fun queryPathAttributes(path: String): PathAttributesQuery =
        pathAttributes(path)?.let { PathAttributesQuery.Present(it) } ?: PathAttributesQuery.Indeterminate()
    fun open(path: String, desiredAccess: Int, shareMode: Int, disposition: Int, flags: Int): MusicHandle?
    fun handleInfo(handle: MusicHandle): FileStamp?
    fun finalPath(handle: MusicHandle): String?
    fun read(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int
    fun write(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int
    fun flush(handle: MusicHandle): Boolean
    fun close(handle: MusicHandle)
}

private interface MusicKernel32 : StdCallLibrary {
    fun CreateFileW(
        lpFileName: WString,
        dwDesiredAccess: Int,
        dwShareMode: Int,
        lpSecurityAttributes: Pointer?,
        dwCreationDisposition: Int,
        dwFlagsAndAttributes: Int,
        hTemplateFile: Pointer?,
    ): Pointer?

    fun GetFileInformationByHandle(hFile: Pointer, lpFileInformation: Pointer): Int
    fun GetFileAttributesExW(lpFileName: WString, fInfoLevelId: Int, lpFileInformation: Pointer): Int
    fun GetFinalPathNameByHandleW(hFile: Pointer, lpszFilePath: Pointer, cchFilePath: Int, dwFlags: Int): Int
    fun GetDriveTypeW(lpRootPathName: WString): Int
    fun ReadFile(
        hFile: Pointer,
        lpBuffer: Pointer,
        nNumberOfBytesToRead: Int,
        lpNumberOfBytesRead: IntByReference,
        lpOverlapped: Pointer?,
    ): Int

    fun WriteFile(
        hFile: Pointer,
        lpBuffer: Pointer,
        nNumberOfBytesToWrite: Int,
        lpNumberOfBytesWritten: IntByReference,
        lpOverlapped: Pointer?,
    ): Int

    fun FlushFileBuffers(hFile: Pointer): Int
    fun CloseHandle(hObject: Pointer): Int
}

private class JnaMusicHandle(val pointer: Pointer) : MusicHandle

/** Real Windows backend using CreateFileW / GetFinalPathNameByHandleW and handle reads. */
internal class JnaWinFileBackend : WinFileBackend {
    private val api: MusicKernel32 by lazy { Native.load("kernel32", MusicKernel32::class.java) }

    private companion object {
        const val ERROR_FILE_NOT_FOUND = 2
        const val ERROR_PATH_NOT_FOUND = 3
    }

    private fun requireWindows() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) throw FolderException(SaveIssue.RUNTIME)
    }

    override fun driveType(rootPath: String): Int {
        requireWindows()
        return api.GetDriveTypeW(WString(rootPath))
    }

    override fun pathAttributes(path: String): PathAttributes? =
        (queryPathAttributes(path) as? PathAttributesQuery.Present)?.attributes

    override fun queryPathAttributes(path: String): PathAttributesQuery {
        requireWindows()
        val data = Memory(64)
        data.clear()
        if (api.GetFileAttributesExW(WString(path), 0, data) != 0) {
            return PathAttributesQuery.Present(
                PathAttributes(
                    rawAttributes = data.getInt(0L),
                    size = fileSize(data, 28L),
                    lastWriteTime = fileTime(data, 20L),
                ),
            )
        }
        val error = Native.getLastError()
        return when (error) {
            ERROR_FILE_NOT_FOUND, ERROR_PATH_NOT_FOUND -> PathAttributesQuery.Missing
            else -> PathAttributesQuery.Indeterminate(error)
        }
    }

    override fun open(path: String, desiredAccess: Int, shareMode: Int, disposition: Int, flags: Int): MusicHandle? {
        requireWindows()
        val pointer = api.CreateFileW(
            WString(path),
            desiredAccess,
            shareMode,
            null,
            disposition,
            flags,
            null,
        ) ?: return null
        val raw = Pointer.nativeValue(pointer)
        if (raw == 0L || raw == -1L) return null
        return JnaMusicHandle(pointer)
    }

    override fun handleInfo(handle: MusicHandle): FileStamp? {
        requireWindows()
        val pointer = (handle as? JnaMusicHandle)?.pointer ?: return null
        val data = Memory(64)
        data.clear()
        if (api.GetFileInformationByHandle(pointer, data) == 0) return null
        val attributes = data.getInt(0L)
        val lastWrite = fileTime(data, 20L)
        val volume = data.getInt(28L).toLong() and 0xFFFFFFFFL
        val size = fileSize(data, 32L)
        val links = data.getInt(40L)
        val fileIdHigh = data.getInt(44L).toLong() and 0xFFFFFFFFL
        val fileIdLow = data.getInt(48L).toLong() and 0xFFFFFFFFL
        return FileStamp(
            volumeSerial = volume,
            fileId = (fileIdHigh shl 32) or fileIdLow,
            size = size,
            lastWriteTime = lastWrite,
            attributes = attributes,
            linkCount = links,
        )
    }

    override fun finalPath(handle: MusicHandle): String? {
        requireWindows()
        val pointer = (handle as? JnaMusicHandle)?.pointer ?: return null
        val capacityChars = 32768
        val buffer = Memory((capacityChars.toLong() * 2L) + 2L)
        buffer.clear()
        val length = api.GetFinalPathNameByHandleW(pointer, buffer, capacityChars, 0)
        if (length <= 0 || length >= capacityChars) return null
        val bytes = buffer.getByteArray(0, length * 2)
        return String(bytes, Charsets.UTF_16LE)
    }

    override fun read(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int {
        requireWindows()
        if (length <= 0) return 0
        val pointer = (handle as? JnaMusicHandle)?.pointer ?: throw FolderException(SaveIssue.IO)
        val memory = Memory(length.toLong())
        val read = IntByReference(0)
        if (api.ReadFile(pointer, memory, length, read, null) == 0) throw FolderException(SaveIssue.IO)
        val count = read.value
        if (count < 0 || count > length) throw FolderException(SaveIssue.IO)
        if (count > 0) memory.read(0, buffer, offset, count)
        return count
    }

    override fun write(handle: MusicHandle, buffer: ByteArray, offset: Int, length: Int): Int {
        requireWindows()
        if (length <= 0) return 0
        val pointer = (handle as? JnaMusicHandle)?.pointer ?: throw FolderException(SaveIssue.IO)
        val memory = Memory(length.toLong())
        memory.write(0, buffer, offset, length)
        val written = IntByReference(0)
        if (api.WriteFile(pointer, memory, length, written, null) == 0) throw FolderException(SaveIssue.IO)
        val count = written.value
        if (count <= 0 || count > length) throw FolderException(SaveIssue.IO)
        return count
    }

    override fun flush(handle: MusicHandle): Boolean {
        requireWindows()
        val pointer = (handle as? JnaMusicHandle)?.pointer ?: return false
        return api.FlushFileBuffers(pointer) != 0
    }

    override fun close(handle: MusicHandle) {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val pointer = (handle as? JnaMusicHandle)?.pointer ?: return
        runCatching { api.CloseHandle(pointer) }
    }

    private fun fileSize(data: Memory, offset: Long): Long {
        val high = data.getInt(offset).toLong() and 0xFFFFFFFFL
        val low = data.getInt(offset + 4L).toLong() and 0xFFFFFFFFL
        return (high shl 32) or low
    }

    private fun fileTime(data: Memory, offset: Long): Long {
        val low = data.getInt(offset).toLong() and 0xFFFFFFFFL
        val high = data.getInt(offset + 4L).toLong() and 0xFFFFFFFFL
        return (high shl 32) or low
    }
}

/** Shared lexical path rules for folders and parts. Paths never appear in exceptions or diagnostics. */
internal object FolderPathPolicy {
    const val MAX_PATH_TEXT_CHARS = 4096
    const val MAX_PATH_BYTES = 8192
    private val UNSAFE_CHARS = charArrayOf('*', '?', '"', '<', '>', '|')

    private fun windows(): Boolean = DesktopOs.current() == DesktopOs.WINDOWS

    fun isDisallowedPathForm(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_PATH_TEXT_CHARS) return true
        for (ch in raw) {
            if (ch == '\u0000' || ch.code < 0x20) return true
        }
        // UNC, device namespace, extended-length prefix; mapped/UNC shares are never folder roots.
        if (raw.startsWith("\\\\") || raw.startsWith("//")) return true
        val colon = raw.indexOf(':')
        if (windows()) {
            if (colon != 1) return true
            if (raw.length < 3 || !raw[0].isLetter() || raw[1] != ':') return true
            if (raw[2] != '\\' && raw[2] != '/') return true
            if (raw.indexOf(':', 2) >= 0) return true // alternate data stream
        } else {
            if (colon >= 0) return true
        }
        val segments = raw.split('\\', '/')
        for (segment in segments) {
            if (segment.isEmpty()) continue
            if (segment == "." || segment == "..") return true
            if (segment.any { it in UNSAFE_CHARS }) return true
            if (segment.endsWith(" ") || segment.endsWith(".")) return true
        }
        return false
    }

    /** Parses a safe absolute canonical path or returns null. Rejects traversal, ADS, UNC and device forms. */
    fun parseSafeAbsolutePath(raw: String): Path? {
        if (isDisallowedPathForm(raw)) return null
        val parsed = try {
            Paths.get(raw)
        } catch (_: InvalidPathException) {
            return null
        }
        if (!parsed.isAbsolute || parsed.root == null) return null
        val normalized = try {
            parsed.normalize()
        } catch (_: Throwable) {
            return null
        }
        if (normalized != parsed) return null
        if (isDisallowedPathForm(normalized.toString())) return null
        return normalized
    }

    /** Components from the volume root through [path], inclusive. */
    fun parentChain(path: Path): List<Path> {
        val normalized = path.toAbsolutePath().normalize()
        val root = normalized.root ?: return listOf(normalized)
        val result = ArrayList<Path>(normalized.nameCount + 1)
        var current = root
        result.add(current)
        for (index in 0 until normalized.nameCount) {
            current = current.resolve(normalized.getName(index))
            result.add(current)
        }
        return result
    }

    fun comparisonText(path: Path): String {
        val normalized = path.toAbsolutePath().normalize()
        var text = normalized.toString()
        val rootLength = normalized.root?.toString()?.length ?: 0
        while (text.length > rootLength && (text.endsWith("\\") || text.endsWith("/"))) {
            text = text.dropLast(1)
        }
        return if (windows()) text.lowercase(Locale.ROOT) else text
    }

    fun samePath(first: Path, second: Path): Boolean = comparisonText(first) == comparisonText(second)

    fun isSameOrDescendant(candidate: Path, tree: Path): Boolean {
        val candidateText = comparisonText(candidate)
        val treeText = comparisonText(tree)
        if (candidateText == treeText) return true
        val separator = if (windows()) "\\" else "/"
        val prefix = if (treeText.endsWith(separator)) treeText else treeText + separator
        return candidateText.startsWith(prefix)
    }

    fun overlaps(first: Path, second: Path): Boolean =
        isSameOrDescendant(first, second) || isSameOrDescendant(second, first)
}

/** Filesystem seam used by [DesktopMusicFolderScanner]; real implementation is [WindowsMusicFileAccess]. */
internal interface MusicFileSystem {
    fun validateRoot(root: Path, forbiddenRoots: List<Path>): ValidatedRoot
    fun attributes(path: Path): PathAttributes?
    fun listDirectory(directory: Path): List<String>?
    fun stamp(path: Path): FileStamp?
    fun copyVerified(
        validatedRoot: ValidatedRoot,
        directoryStamps: Map<String, FileStamp>,
        sourcePath: Path,
        expectedFileStamp: FileStamp,
        part: Path,
        limit: Long,
        freeSpace: (Path) -> Long,
        stillCurrent: () -> Boolean,
        checkCancelled: () -> Unit,
    ): Long
}

/**
 * Windows folder scanner file access: component validation without following links, handle-based stamps and a
 * handle-verified copy into a caller-owned unique part. All handles are closed on every exit path.
 */
internal class WindowsMusicFileAccess(
    private val backend: WinFileBackend = JnaWinFileBackend(),
) : MusicFileSystem {

    override fun validateRoot(root: Path, forbiddenRoots: List<Path>): ValidatedRoot {
        if (DesktopOs.current() != DesktopOs.WINDOWS) throw FolderException(SaveIssue.RUNTIME)
        val normalized = FolderPathPolicy.parseSafeAbsolutePath(root.toString()) ?: throw FolderException(SaveIssue.INVALID)
        val volumeRoot = normalized.root?.toString() ?: throw FolderException(SaveIssue.INVALID)
        val driveRoot = if (volumeRoot.endsWith("\\")) volumeRoot else "$volumeRoot\\"
        val drive = backend.driveType(driveRoot)
        if (drive != WinFileFlags.DRIVE_FIXED && drive != WinFileFlags.DRIVE_REMOVABLE) {
            throw FolderException(SaveIssue.INVALID)
        }

        val lexicalChain = FolderPathPolicy.parentChain(normalized)
        for ((index, component) in lexicalChain.withIndex()) {
            val attrs = backend.pathAttributes(component.toString()) ?: throw FolderException(SaveIssue.IO)
            validateDirectoryAttributes(attrs.rawAttributes, isChosenRoot = index == lexicalChain.lastIndex)
        }

        val canonical = try {
            normalized.toRealPath()
        } catch (_: IOException) {
            throw FolderException(SaveIssue.IO)
        } catch (_: SecurityException) {
            throw FolderException(SaveIssue.IO)
        }
        if (FolderPathPolicy.isDisallowedPathForm(canonical.toString())) throw FolderException(SaveIssue.INVALID)
        // A non-reparse canonical path must equal the lexical path (case-insensitively); a different real target
        // means a component was swapped for a link or alias during validation.
        if (!FolderPathPolicy.samePath(canonical, normalized)) throw FolderException(SaveIssue.INVALID)
        val canonicalChain = FolderPathPolicy.parentChain(canonical)

        val stamped = ArrayList<StampedPath>(canonicalChain.size)
        var volume: Long? = null
        for ((index, component) in canonicalChain.withIndex()) {
            val attrs = backend.pathAttributes(component.toString()) ?: throw FolderException(SaveIssue.IO)
            validateDirectoryAttributes(attrs.rawAttributes, isChosenRoot = index == canonicalChain.lastIndex)
            val info = validateDirectoryHandle(component, isChosenRoot = index == canonicalChain.lastIndex)
            val currentVolume = volume
            if (currentVolume == null) {
                volume = info.volumeSerial
            } else if (currentVolume != info.volumeSerial) {
                throw FolderException(SaveIssue.INVALID)
            }
            stamped.add(StampedPath(component, info))
        }

        val canonicalForbidden = forbiddenRoots.mapNotNull { forbidden ->
            runCatching { DesktopPathSafety.canonicalizePath(forbidden) }.getOrNull()
                ?: runCatching { forbidden.toAbsolutePath().normalize() }.getOrNull()
        }
        for (forbidden in canonicalForbidden) {
            if (FolderPathPolicy.overlaps(canonical, forbidden) || FolderPathPolicy.overlaps(normalized, forbidden)) {
                throw FolderException(SaveIssue.INVALID)
            }
        }
        return ValidatedRoot(canonical, stamped, volume ?: throw FolderException(SaveIssue.INVALID))
    }

    private fun validateDirectoryAttributes(raw: Int, isChosenRoot: Boolean) {
        if (!WinAttributes.isDirectory(raw)) throw FolderException(SaveIssue.INVALID)
        if (WinAttributes.isReparse(raw) || WinAttributes.isCloudPlaceholder(raw) || WinAttributes.isDevice(raw)) {
            throw FolderException(SaveIssue.INVALID)
        }
        if (isChosenRoot && (WinAttributes.isHidden(raw) || WinAttributes.isSystem(raw))) {
            throw FolderException(SaveIssue.INVALID)
        }
    }

    override fun attributes(path: Path): PathAttributes? {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return null
        val normalized = try {
            path.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            return null
        }
        if (FolderPathPolicy.isDisallowedPathForm(normalized.toString())) return null
        return backend.pathAttributes(normalized.toString())
    }

    override fun listDirectory(directory: Path): List<String>? {
        if (DesktopOs.current() != DesktopOs.WINDOWS) throw FolderException(SaveIssue.RUNTIME)
        return try {
            Files.newDirectoryStream(directory).use { stream ->
                val names = ArrayList<String>()
                for (entry in stream) {
                    val name = entry.fileName?.toString() ?: continue
                    names.add(name)
                }
                names
            }
        } catch (_: AccessDeniedException) {
            throw FolderException(SaveIssue.IO)
        } catch (_: SecurityException) {
            throw FolderException(SaveIssue.IO)
        } catch (_: NoSuchFileException) {
            throw FolderException(SaveIssue.IO)
        } catch (_: IOException) {
            throw FolderException(SaveIssue.IO)
        }
    }

    override fun stamp(path: Path): FileStamp? {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return null
        val normalized = try {
            path.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            return null
        }
        if (FolderPathPolicy.isDisallowedPathForm(normalized.toString())) return null
        val handle = backend.open(
            normalized.toString(),
            WinFileFlags.FILE_READ_ATTRIBUTES,
            WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE or WinFileFlags.FILE_SHARE_DELETE,
            WinFileFlags.OPEN_EXISTING,
            WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
        ) ?: return null
        return try {
            backend.handleInfo(handle)
        } finally {
            backend.close(handle)
        }
    }

    private fun validateDirectoryHandle(component: Path, isChosenRoot: Boolean): FileStamp {
        val handle = backend.open(
            component.toString(),
            WinFileFlags.FILE_READ_ATTRIBUTES,
            WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE or WinFileFlags.FILE_SHARE_DELETE,
            WinFileFlags.OPEN_EXISTING,
            WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
        ) ?: throw FolderException(SaveIssue.IO)
        try {
            val info = backend.handleInfo(handle) ?: throw FolderException(SaveIssue.IO)
            if (!WinAttributes.isDirectory(info.attributes) || WinAttributes.isReparse(info.attributes) ||
                WinAttributes.isCloudPlaceholder(info.attributes) || WinAttributes.isDevice(info.attributes)
            ) {
                throw FolderException(SaveIssue.INVALID)
            }
            if (isChosenRoot && (WinAttributes.isHidden(info.attributes) || WinAttributes.isSystem(info.attributes))) {
                throw FolderException(SaveIssue.INVALID)
            }
            val rawPath = backend.finalPath(handle) ?: throw FolderException(SaveIssue.IO)
            val parsed = parseFinalHandlePath(rawPath) ?: throw FolderException(SaveIssue.INVALID)
            if (!FolderPathPolicy.samePath(parsed, component)) throw FolderException(SaveIssue.INVALID)
            return info
        } finally {
            backend.close(handle)
        }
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
        if (DesktopOs.current() != DesktopOs.WINDOWS) throw FolderException(SaveIssue.RUNTIME)
        val root = validatedRoot.canonical
        val volumeRootText = root.root?.toString() ?: throw FolderException(SaveIssue.INVALID)
        val driveRootText = if (volumeRootText.endsWith("\\")) volumeRootText else "$volumeRootText\\"
        val drive = backend.driveType(driveRootText)
        if (drive != WinFileFlags.DRIVE_FIXED && drive != WinFileFlags.DRIVE_REMOVABLE) {
            throw FolderException(SaveIssue.INVALID)
        }
        val normalizedSource = FolderPathPolicy.parseSafeAbsolutePath(sourcePath.toString())
            ?: throw FolderException(SaveIssue.INVALID)
        if (!FolderPathPolicy.isSameOrDescendant(normalizedSource, root)) throw FolderException(SaveIssue.INVALID)
        val normalizedPart = FolderPathPolicy.parseSafeAbsolutePath(part.toString())
            ?: throw FolderException(SaveIssue.INVALID)
        if (FolderPathPolicy.overlaps(normalizedPart, root)) throw FolderException(SaveIssue.INVALID)
        val effectiveLimit = minOf(limit, MusicFolderLimits.MAX_COPY_BYTES)
        if (effectiveLimit <= 0L) throw FolderException(SaveIssue.INVALID)
        if (Files.exists(normalizedPart, LinkOption.NOFOLLOW_LINKS)) throw FolderException(SaveIssue.INVALID)
        val parent = normalizedPart.parent ?: throw FolderException(SaveIssue.INVALID)
        val parentAttributes = attributes(parent) ?: throw FolderException(SaveIssue.INVALID)
        if (!WinAttributes.isDirectory(parentAttributes.rawAttributes) ||
            WinAttributes.isReparse(parentAttributes.rawAttributes) ||
            WinAttributes.isCloudPlaceholder(parentAttributes.rawAttributes) ||
            WinAttributes.isDevice(parentAttributes.rawAttributes)
        ) {
            throw FolderException(SaveIssue.INVALID)
        }
        if (validatedRoot.chain.isEmpty() || !FolderPathPolicy.samePath(validatedRoot.chain.last().path, root)) {
            throw FolderException(SaveIssue.INVALID)
        }

        val openHandles = ArrayList<MusicHandle>()
        var destinationCreated = false
        var keepDestination = false

        fun closeTracked(handle: MusicHandle) {
            if (openHandles.remove(handle)) runCatching { backend.close(handle) }
        }

        try {
            checkCancelled()
            if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
            val rootVolume = validatedRoot.volumeSerial

            // Reopen and hold every root ancestor with sharing that denies rename/delete while validation runs.
            for ((index, component) in validatedRoot.chain.withIndex()) {
                checkCancelled()
                if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
                val isChosenRoot = index == validatedRoot.chain.lastIndex
                val handle = backend.open(
                    component.path.toString(),
                    WinFileFlags.FILE_READ_ATTRIBUTES,
                    WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE,
                    WinFileFlags.OPEN_EXISTING,
                    WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
                ) ?: throw FolderException(SaveIssue.IO)
                openHandles.add(handle)
                val info = backend.handleInfo(handle) ?: throw FolderException(SaveIssue.IO)
                if (!WinAttributes.isDirectory(info.attributes) ||
                    WinAttributes.isReparse(info.attributes) ||
                    WinAttributes.isCloudPlaceholder(info.attributes) ||
                    WinAttributes.isDevice(info.attributes)
                ) {
                    throw FolderException(SaveIssue.INVALID)
                }
                if (isChosenRoot && (WinAttributes.isHidden(info.attributes) || WinAttributes.isSystem(info.attributes))) {
                    throw FolderException(SaveIssue.INVALID)
                }
                if (info.volumeSerial != component.stamp.volumeSerial ||
                    info.fileId != component.stamp.fileId ||
                    info.volumeSerial != rootVolume
                ) {
                    throw FolderException(SaveIssue.INVALID)
                }
                val finalPath = parseFinalHandlePath(backend.finalPath(handle) ?: throw FolderException(SaveIssue.IO))
                    ?: throw FolderException(SaveIssue.INVALID)
                if (!FolderPathPolicy.samePath(finalPath, component.path)) throw FolderException(SaveIssue.INVALID)
            }

            // Hold directories between the root and the source file and verify their scan identities.
            val relative = try {
                root.relativize(normalizedSource)
            } catch (_: Throwable) {
                throw FolderException(SaveIssue.INVALID)
            }
            val parentDepth = relative.nameCount - 1
            if (parentDepth < 0) throw FolderException(SaveIssue.INVALID)
            var current = root
            for (index in 0 until parentDepth) {
                checkCancelled()
                if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
                current = current.resolve(relative.getName(index))
                val expected = directoryStamps[FolderPathPolicy.comparisonText(current)]
                    ?: throw FolderException(SaveIssue.INVALID)
                val handle = backend.open(
                    current.toString(),
                    WinFileFlags.FILE_READ_ATTRIBUTES,
                    WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE,
                    WinFileFlags.OPEN_EXISTING,
                    WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
                ) ?: throw FolderException(SaveIssue.IO)
                openHandles.add(handle)
                val info = backend.handleInfo(handle) ?: throw FolderException(SaveIssue.IO)
                if (!WinAttributes.isSafeLocalDirectory(info.attributes)) throw FolderException(SaveIssue.INVALID)
                if (info.volumeSerial != rootVolume || info.volumeSerial != expected.volumeSerial ||
                    info.fileId != expected.fileId
                ) {
                    throw FolderException(SaveIssue.INVALID)
                }
                val finalPath = parseFinalHandlePath(backend.finalPath(handle) ?: throw FolderException(SaveIssue.IO))
                    ?: throw FolderException(SaveIssue.INVALID)
                if (!FolderPathPolicy.samePath(finalPath, current) ||
                    !FolderPathPolicy.isSameOrDescendant(finalPath, root)
                ) {
                    throw FolderException(SaveIssue.INVALID)
                }
            }

            checkCancelled()
            if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
            val sourceHandle = backend.open(
                normalizedSource.toString(),
                WinFileFlags.GENERIC_READ,
                WinFileFlags.FILE_SHARE_READ,
                WinFileFlags.OPEN_EXISTING,
                WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT or WinFileFlags.FILE_FLAG_SEQUENTIAL_SCAN,
            ) ?: throw FolderException(SaveIssue.IO)
            openHandles.add(sourceHandle)

            val sourceInfo = backend.handleInfo(sourceHandle) ?: throw FolderException(SaveIssue.IO)
            if (!WinAttributes.isSafeLocalFile(sourceInfo.attributes)) throw FolderException(SaveIssue.INVALID)
            if (sourceInfo.linkCount != 1) throw FolderException(SaveIssue.INVALID)
            if (sourceInfo.volumeSerial != rootVolume) throw FolderException(SaveIssue.INVALID)
            if (sourceInfo.volumeSerial != expectedFileStamp.volumeSerial ||
                sourceInfo.fileId != expectedFileStamp.fileId ||
                sourceInfo.size != expectedFileStamp.size ||
                sourceInfo.lastWriteTime != expectedFileStamp.lastWriteTime
            ) {
                throw FolderException(SaveIssue.INVALID)
            }
            if (sourceInfo.size <= 0L || sourceInfo.size > effectiveLimit) throw FolderException(SaveIssue.INVALID)

            val sourceFinalPath = parseFinalHandlePath(backend.finalPath(sourceHandle) ?: throw FolderException(SaveIssue.IO))
                ?: throw FolderException(SaveIssue.INVALID)
            if (!FolderPathPolicy.samePath(sourceFinalPath, normalizedSource) ||
                !FolderPathPolicy.isSameOrDescendant(sourceFinalPath, root)
            ) {
                throw FolderException(SaveIssue.INVALID)
            }

            val size = sourceInfo.size
            if (size > Long.MAX_VALUE - MusicFolderLimits.FREE_SPACE_HEADROOM_BYTES) throw FolderException(SaveIssue.SPACE)
            val required = size + MusicFolderLimits.FREE_SPACE_HEADROOM_BYTES
            val available = try {
                freeSpace(parent)
            } catch (_: Throwable) {
                0L
            }
            if (available < required) throw FolderException(SaveIssue.SPACE)

            checkCancelled()
            if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
            val destinationHandle = backend.open(
                normalizedPart.toString(),
                WinFileFlags.GENERIC_WRITE,
                0,
                WinFileFlags.CREATE_NEW,
                WinFileFlags.FILE_ATTRIBUTE_NORMAL,
            ) ?: throw FolderException(SaveIssue.IO)
            destinationCreated = true
            openHandles.add(destinationHandle)

            val buffer = ByteArray(MusicFolderLimits.COPY_CHUNK_BYTES)
            var remaining = size
            var total = 0L
            while (remaining > 0L) {
                checkCancelled()
                if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
                val want = minOf(remaining, buffer.size.toLong()).toInt()
                val read = backend.read(sourceHandle, buffer, 0, want)
                if (read <= 0 || read > want) throw FolderException(SaveIssue.IO)
                var written = 0
                while (written < read) {
                    val count = backend.write(destinationHandle, buffer, written, read - written)
                    if (count <= 0 || count > read - written) throw FolderException(SaveIssue.IO)
                    written += count
                }
                total += read
                remaining -= read
            }
            checkCancelled()
            if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
            if (!backend.flush(destinationHandle)) throw FolderException(SaveIssue.IO)
            val destinationInfo = backend.handleInfo(destinationHandle) ?: throw FolderException(SaveIssue.IO)
            if (destinationInfo.size != total || total != size) throw FolderException(SaveIssue.IO)

            // Force and close the destination before final source verification.
            closeTracked(destinationHandle)

            val endInfo = backend.handleInfo(sourceHandle) ?: throw FolderException(SaveIssue.IO)
            if (!WinAttributes.isSafeLocalFile(endInfo.attributes)) throw FolderException(SaveIssue.INVALID)
            if (endInfo.linkCount != 1) throw FolderException(SaveIssue.INVALID)
            if (endInfo.volumeSerial != sourceInfo.volumeSerial ||
                endInfo.fileId != sourceInfo.fileId ||
                endInfo.size != sourceInfo.size ||
                endInfo.lastWriteTime != sourceInfo.lastWriteTime
            ) {
                throw FolderException(SaveIssue.INVALID)
            }
            val endFinalPath = parseFinalHandlePath(backend.finalPath(sourceHandle) ?: throw FolderException(SaveIssue.IO))
                ?: throw FolderException(SaveIssue.INVALID)
            if (!FolderPathPolicy.samePath(endFinalPath, normalizedSource) ||
                !FolderPathPolicy.isSameOrDescendant(endFinalPath, root)
            ) {
                throw FolderException(SaveIssue.INVALID)
            }
            if (!stillCurrent()) throw FolderException(SaveIssue.INVALID)
            checkCancelled()
            keepDestination = true
            return total
        } finally {
            for (index in openHandles.indices.reversed()) {
                runCatching { backend.close(openHandles[index]) }
            }
            openHandles.clear()
            if (destinationCreated && !keepDestination) {
                runCatching { Files.deleteIfExists(normalizedPart) }
            }
        }
    }

    private fun parseFinalHandlePath(raw: String): Path? {
        var text = raw
        if (text.startsWith("\\\\?\\")) {
            text = text.removePrefix("\\\\?\\")
            if (text.startsWith("UNC\\", ignoreCase = true)) return null
        }
        if (text.startsWith("\\\\") || text.startsWith("//")) return null
        val parsed = FolderPathPolicy.parseSafeAbsolutePath(text) ?: return null
        // Volume-GUID and device forms are not drive paths and are rejected by parseSafeAbsolutePath.
        return parsed
    }
}
