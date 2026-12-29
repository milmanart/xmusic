package win.milmanart.xmusic.desktop

import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Verified identity of one private cache file obtained from an opened handle (Windows) or a NOFOLLOW open
 * (portable fallback). [key] binds volume+file-id on Windows or the platform file key elsewhere; [size] and
 * [lastWriteTime] detect in-place rewrites of the same file object.
 */
internal data class CacheFileIdentity(
    val volumeSerial: Long,
    val fileId: Long,
    val key: String,
    val size: Long,
    val lastWriteTime: Long,
    val attributes: Int,
    val linkCount: Int,
) {
    fun matches(other: CacheFileIdentity?): Boolean =
        other != null && key == other.key && size == other.size && lastWriteTime == other.lastWriteTime &&
            linkCount == 1 && other.linkCount == 1
}

/**
 * Open pin/lease over one verified private cache file. On Windows the verified ancestor chain is opened while
 * the leaf handle and reader channel are acquired, then the leaf handle (read-only sharing, deny write/delete)
 * stays open while the pin is retained; this prevents replacement/rename while probing, opening the reader, or
 * handing the path to the asynchronous native local-track open without blocking sibling cache writes.
 *
 * Sparse WebM/MP4 readers release the OS handle pin right after the reader channel is acquired (the open channel
 * itself keeps the verified file object); local cached formats keep the pin through their native handoff.
 *
 * Native extension still recommended for full identity binding: pass the expected volume serial + file ID to
 * `xc_probe_cached_audio` / `xc_track_create_cached` and compare `BY_HANDLE_FILE_INFORMATION` after the native
 * open, so continuity does not rely solely on the path being locked for the lease lifetime.
 */
internal class CacheFileLease internal constructor(
    val path: Path,
    val identity: CacheFileIdentity,
    private val channel: FileChannel,
    private val validator: () -> Boolean,
    private val closeExtra: () -> Unit,
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val pinReleased = AtomicBoolean(false)
    private val pinClosed = AtomicBoolean(false)
    private val pinLock = Any()

    private fun closePinOnceLocked() {
        if (pinClosed.compareAndSet(false, true)) runCatching { closeExtra() }
    }

    /**
     * Drops the OS path/handle pin while keeping the already-open reader channel alive. Used only after probe
     * and reader acquisition completed for formats that never hand the path to an asynchronous native open.
     */
    fun releasePinHandles() {
        synchronized(pinLock) {
            if (closed.get()) return
            if (pinReleased.compareAndSet(false, true)) closePinOnceLocked()
        }
    }

    val length: Long get() = identity.size

    fun read(offset: Long, buffer: ByteArray, off: Int, count: Int) {
        if (closed.get()) throw IOException("cache lease is closed")
        require(offset >= 0L && count >= 0 && off >= 0 && off <= buffer.size && count <= buffer.size - off) {
            "invalid cache read range"
        }
        if (count == 0) return
        val bb = ByteBuffer.wrap(buffer, off, count)
        var pos = offset
        while (bb.hasRemaining()) {
            val n = channel.read(bb, pos)
            if (n < 0) throw EOFException("unexpected end of cached file")
            if (n == 0) throw IOException("cached read made no progress")
            pos += n
        }
    }

    fun readBytes(offset: Long, count: Int): ByteArray? {
        if (offset < 0L || count < 0 || offset > identity.size || count.toLong() > identity.size - offset) return null
        val out = ByteArray(count)
        return try {
            read(offset, out, 0, count)
            out
        } catch (_: Throwable) {
            null
        }
    }

    /** Re-verifies that the pinned path/identity is still the exact object the lease was opened on. */
    fun stillCurrent(): Boolean = synchronized(pinLock) {
        if (closed.get() || pinReleased.get()) return@synchronized false
        try {
            channel.isOpen && validator()
        } catch (_: Throwable) {
            false
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(pinLock) {
            runCatching { channel.close() }
            closePinOnceLocked()
        }
    }
}

/**
 * H8 private-cache containment and identity access. All candidate paths must resolve under the bound private
 * root directory with no symlink/junction/reparse/cloud/hardlink alias; Windows uses the existing handle/stamp
 * backend with an evidence-bound ancestor chain, other hosts use a NOFOLLOW file-key fallback for tests/dev.
 */
internal class DesktopCacheAccess(
    rootDir: Path,
    backend: WinFileBackend? = null,
    private val useWinHandles: Boolean = backend != null || DesktopOs.current() == DesktopOs.WINDOWS,
) : AutoCloseable {
    private val rootLexical: Path = rootDir.toAbsolutePath().normalize()
    private val winBackend: WinFileBackend? = if (useWinHandles) backend ?: JnaWinFileBackend() else null
    private val lock = Any()

    private data class WinRootEntry(val lexical: Path, val canonical: Path, val stamp: FileStamp)
    private data class BoundWinRoot(val canonical: Path, val chain: List<WinRootEntry>, val volume: Long, val rootDepth: Int)
    private data class NioRootEntry(val lexical: Path, val key: String)
    private data class BoundNioRoot(val canonical: Path, val chain: List<NioRootEntry>, val rootDepth: Int)

    @Volatile private var winEvidence: BoundWinRoot? = null
    @Volatile private var nioEvidence: BoundNioRoot? = null

    /** Validates and binds the trusted private root directory; called after the directory was created. */
    fun bindRoot(): Boolean = synchronized(lock) {
        if (useWinHandles) {
            val bound = bindWindowsRoot() ?: return false
            winEvidence = bound
            true
        } else {
            val bound = bindNioRoot() ?: return false
            nioEvidence = bound
            true
        }
    }

    fun canonicalRootPath(): Path = synchronized(lock) {
        winEvidence?.canonical ?: nioEvidence?.canonical ?: rootLexical
    }

    /** Maps a lexical path under the bound root to its canonical-root spelling (fixes 8.3 root aliases). */
    fun canonicalManagedPath(path: Path): Path? {
        val normalized = try {
            if (!path.isAbsolute) return null
            path.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            return null
        }
        if (normalized == rootLexical || !normalized.startsWith(rootLexical)) return null
        val relative = try {
            rootLexical.relativize(normalized)
        } catch (_: Throwable) {
            return null
        }
        return try {
            canonicalRootPath().resolve(relative).normalize()
        } catch (_: Throwable) {
            null
        }
    }

    /** Pins [path] under the trusted root and opens its reader channel while the pin is held. */
    fun pinVerified(path: Path, expectedBytes: Long? = null): CacheFileLease? {
        if (expectedBytes != null && expectedBytes <= 0L) return null
        val normalized = try {
            if (!path.isAbsolute) return null
            path.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            return null
        }
        if (normalized != path) return null
        if (normalized == rootLexical || !normalized.startsWith(rootLexical)) return null
        val relative = try {
            rootLexical.relativize(normalized)
        } catch (_: Throwable) {
            return null
        }
        if (relative.nameCount <= 0) return null
        for (name in relative) {
            val s = name.toString()
            if (s.isEmpty() || s == "." || s == "..") return null
        }
        if (FolderPathPolicy.isDisallowedPathForm(normalized.toString())) return null
        if (useWinHandles) return pinWindows(normalized, relative, expectedBytes)
        return pinNio(normalized, relative, expectedBytes)
    }

    /** Returns the verified identity without retaining any handle. */
    fun safeFileIdentity(path: Path, expectedBytes: Long? = null): CacheFileIdentity? {
        val lease = pinVerified(path, expectedBytes) ?: return null
        return try {
            lease.identity
        } finally {
            lease.close()
        }
    }

    /** Reads a small owned regular file through its verified lease. Returns null when missing or unsafe. */
    fun readOwnedFile(path: Path, maxBytes: Long): ByteArray? {
        val lease = pinVerified(path, null) ?: return null
        return try {
            val size = lease.identity.size
            if (size < 0L || size > maxBytes || size > Int.MAX_VALUE) return null
            lease.readBytes(0, size.toInt())
        } finally {
            lease.close()
        }
    }

    /**
     * Deletes a child entry only after proving it is a safe single-link regular file under the bound root.
     * Unsafe links/directories are left untouched (fail closed). Missing entries report success.
     */
    fun safeDeleteFile(path: Path): Boolean {
        val exists = try {
            Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Throwable) {
            false
        }
        if (!exists) return true
        val identity = safeFileIdentity(path, null) ?: return false
        if (identity.linkCount != 1) return false
        return try {
            Files.deleteIfExists(path)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** Lists child entries without following them. Returns an empty list if the bound root is not current. */
    fun listChildPaths(): List<Path> {
        if (!rootStillBound()) return emptyList()
        return try {
            Files.list(rootLexical).use { stream -> stream.toList() }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /** Verifies both endpoints are safe private regular/absent entries, then atomically replaces [to]. */
    fun safeMoveReplacing(from: Path, to: Path): Boolean {
        if (!isOwnedLexicalPath(from) || !isOwnedLexicalPath(to)) return false
        val source = safeFileIdentity(from, null) ?: return false
        if (source.linkCount != 1) return false
        val targetExists = try {
            Files.exists(to, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Throwable) {
            false
        }
        if (targetExists && safeFileIdentity(to, null) == null) return false
        if (!rootStillBound()) return false
        var lastError: IOException? = null
        for (attempt in 0 until 6) {
            try {
                Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                return true
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                return false
            } catch (e: java.nio.file.FileSystemException) {
                lastError = e
                if (attempt == 5) break
                runCatching { Thread.sleep(20L) }
            } catch (_: Throwable) {
                return false
            }
        }
        return lastError == null && runCatching { Files.exists(to) }.getOrDefault(false)
    }

    /** True when [path] is a safe regular single-link file under the current bound root. */
    fun isSafeRegularFile(path: Path, expectedBytes: Long? = null): Boolean =
        safeFileIdentity(path, expectedBytes) != null

    fun isWithinRoot(path: Path): Boolean = isOwnedLexicalPath(path)

    private fun isOwnedLexicalPath(path: Path): Boolean {
        val normalized = try {
            if (!path.isAbsolute) return false
            path.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            return false
        }
        if (normalized != path) return false
        if (normalized == rootLexical || !normalized.startsWith(rootLexical)) return false
        if (FolderPathPolicy.isDisallowedPathForm(normalized.toString())) return false
        return true
    }

    override fun close() {
        synchronized(lock) {
            winEvidence = null
            nioEvidence = null
        }
    }

    // ---- Windows handle-bound implementation -------------------------------------------------------------

    private fun parseFinalHandlePath(raw: String): Path? {
        var text = raw
        if (text.startsWith("\\\\?\\")) {
            text = text.removePrefix("\\\\?\\")
            if (text.startsWith("UNC\\", ignoreCase = true)) return null
        }
        if (text.startsWith("\\\\") || text.startsWith("//")) return null
        return FolderPathPolicy.parseSafeAbsolutePath(text)
    }

    private fun safeDirAttributes(raw: Int): Boolean =
        WinAttributes.isDirectory(raw) && !WinAttributes.isReparse(raw) &&
            !WinAttributes.isCloudPlaceholder(raw) && !WinAttributes.isDevice(raw)

    private fun safeFileAttributes(raw: Int): Boolean =
        !WinAttributes.isDirectory(raw) && !WinAttributes.isReparse(raw) &&
            !WinAttributes.isCloudPlaceholder(raw) && !WinAttributes.isDevice(raw)

    private fun closeHandles(handles: List<MusicHandle>) {
        for (i in handles.indices.reversed()) runCatching { winBackend?.close(handles[i]) }
    }

    private fun driveRootTextFor(path: Path): String? {
        val root = path.root?.toString() ?: return null
        return if (root.endsWith("\\") || root.endsWith("/")) root else "$root\\"
    }

    private fun childContinuity(parent: Path, child: Path): Boolean {
        if (child == parent) return false
        val parentChain = FolderPathPolicy.parentChain(parent)
        val childChain = FolderPathPolicy.parentChain(child)
        if (childChain.size != parentChain.size + 1) return false
        return FolderPathPolicy.samePath(childChain[childChain.lastIndex - 1], parent)
    }

    private fun bindWindowsRoot(): BoundWinRoot? {
        val backend = winBackend ?: return null
        val parsed = FolderPathPolicy.parseSafeAbsolutePath(rootLexical.toString()) ?: return null
        if (parsed != rootLexical) return null
        val lexicalChain = FolderPathPolicy.parentChain(rootLexical)
        if (lexicalChain.isEmpty()) return null
        val driveRootText = driveRootTextFor(rootLexical) ?: return null
        val drive = backend.driveType(driveRootText)
        if (drive != WinFileFlags.DRIVE_FIXED && drive != WinFileFlags.DRIVE_REMOVABLE) return null
        val entries = ArrayList<WinRootEntry>(lexicalChain.size)
        val handles = ArrayList<MusicHandle>(lexicalChain.size)
        try {
            var volume: Long? = null
            var canonicalParent: Path? = null
            for ((index, component) in lexicalChain.withIndex()) {
                val openPath: String
                if (index == 0) {
                    openPath = component.toString()
                } else {
                    val name = component.fileName?.toString() ?: return null
                    openPath = canonicalParent!!.resolve(name).toString()
                }
                val handle = backend.open(
                    openPath,
                    WinFileFlags.FILE_LIST_DIRECTORY or WinFileFlags.FILE_READ_ATTRIBUTES,
                    WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE,
                    WinFileFlags.OPEN_EXISTING,
                    WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
                ) ?: return null
                handles.add(handle)
                val info = backend.handleInfo(handle) ?: return null
                if (!safeDirAttributes(info.attributes)) return null
                if (index == lexicalChain.lastIndex &&
                    (WinAttributes.isHidden(info.attributes) || WinAttributes.isSystem(info.attributes))
                ) {
                    return null
                }
                val currentVolume = volume
                if (currentVolume == null) volume = info.volumeSerial
                else if (currentVolume != info.volumeSerial) return null
                val finalPath = parseFinalHandlePath(backend.finalPath(handle) ?: return null) ?: return null
                val canonical = if (index == 0) {
                    if (!FolderPathPolicy.samePath(finalPath, component)) return null
                    finalPath
                } else {
                    val parent = canonicalParent ?: return null
                    if (!childContinuity(parent, finalPath)) return null
                    finalPath
                }
                entries.add(WinRootEntry(component, canonical, info))
                canonicalParent = canonical
            }
            val canonical = entries.lastOrNull()?.canonical ?: return null
            val canonicalChain = FolderPathPolicy.parentChain(canonical)
            if (canonicalChain.size != lexicalChain.size) return null
            for (i in entries.indices) {
                if (!FolderPathPolicy.samePath(entries[i].canonical, canonicalChain[i])) return null
            }
            return BoundWinRoot(canonical, entries, volume ?: return null, lexicalChain.lastIndex)
        } finally {
            closeHandles(handles)
        }
    }

    private fun pinWindows(path: Path, relative: Path, expectedBytes: Long?): CacheFileLease? {
        val backend = winBackend ?: return null
        val bound = winEvidence ?: run {
            if (!bindRoot()) return null
            winEvidence
        } ?: return null
        val canonicalTarget = try {
            bound.canonical.resolve(relative).normalize()
        } catch (_: Throwable) {
            return null
        }
        val lexicalChain = FolderPathPolicy.parentChain(path)
        val canonicalChain = FolderPathPolicy.parentChain(canonicalTarget)
        if (lexicalChain.size != canonicalChain.size || lexicalChain.isEmpty()) return null
        val dirHandles = ArrayList<MusicHandle>(lexicalChain.size)
        var leafHandle: MusicHandle? = null
        var openedChannel: FileChannel? = null

        fun closeDirs() {
            closeHandles(dirHandles)
            dirHandles.clear()
        }

        fun closeAll() {
            leafHandle?.let { h ->
                runCatching { backend.close(h) }
                leafHandle = null
            }
            closeDirs()
        }

        fun verifyChainLocked(): Boolean {
            for (i in dirHandles.indices) {
                val h = dirHandles[i]
                val info = backend.handleInfo(h) ?: return false
                if (!safeDirAttributes(info.attributes)) return false
                if (info.volumeSerial != bound.volume) return false
                val expectedEntry = bound.chain.getOrNull(i)
                if (expectedEntry != null &&
                    (info.volumeSerial != expectedEntry.stamp.volumeSerial ||
                        info.fileId != expectedEntry.stamp.fileId)
                ) {
                    return false
                }
                val fp = parseFinalHandlePath(backend.finalPath(h) ?: return false) ?: return false
                if (!FolderPathPolicy.samePath(fp, canonicalChain[i])) return false
            }
            return true
        }

        try {
            // Directory chain: drive root through the immediate parent of the leaf. Share write so our own store
            // can create/replace sibling files while pinning, still deny delete so the chain itself cannot be swapped.
            for (i in 0 until lexicalChain.lastIndex) {
                val handle = backend.open(
                    lexicalChain[i].toString(),
                    WinFileFlags.FILE_LIST_DIRECTORY or WinFileFlags.FILE_READ_ATTRIBUTES,
                    WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE,
                    WinFileFlags.OPEN_EXISTING,
                    WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
                ) ?: run {
                    closeAll()
                    return null
                }
                dirHandles.add(handle)
                val info = backend.handleInfo(handle) ?: run {
                    closeAll()
                    return null
                }
                if (!safeDirAttributes(info.attributes)) {
                    closeAll()
                    return null
                }
                if (i == bound.rootDepth &&
                    (WinAttributes.isHidden(info.attributes) || WinAttributes.isSystem(info.attributes))
                ) {
                    closeAll()
                    return null
                }
                if (info.volumeSerial != bound.volume) {
                    closeAll()
                    return null
                }
                val expected = bound.chain.getOrNull(i)
                if (expected != null &&
                    (info.volumeSerial != expected.stamp.volumeSerial || info.fileId != expected.stamp.fileId)
                ) {
                    closeAll()
                    return null
                }
                val finalPath = parseFinalHandlePath(backend.finalPath(handle) ?: "") ?: run {
                    closeAll()
                    return null
                }
                if (!FolderPathPolicy.samePath(finalPath, canonicalChain[i])) {
                    closeAll()
                    return null
                }
            }
            val leaf = backend.open(
                path.toString(),
                WinFileFlags.GENERIC_READ,
                WinFileFlags.FILE_SHARE_READ,
                WinFileFlags.OPEN_EXISTING,
                WinFileFlags.FILE_ATTRIBUTE_NORMAL or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT or
                    WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS,
            ) ?: run {
                closeAll()
                return null
            }
            leafHandle = leaf
            val leafInfo = backend.handleInfo(leaf) ?: run {
                closeAll()
                return null
            }
            if (!safeFileAttributes(leafInfo.attributes) || leafInfo.linkCount != 1 ||
                leafInfo.volumeSerial != bound.volume
            ) {
                closeAll()
                return null
            }
            if (leafInfo.size < 0L || (expectedBytes != null && (leafInfo.size <= 0L || leafInfo.size != expectedBytes))) {
                closeAll()
                return null
            }
            val leafFinal = parseFinalHandlePath(backend.finalPath(leaf) ?: "") ?: run {
                closeAll()
                return null
            }
            if (!FolderPathPolicy.samePath(leafFinal, canonicalTarget)) {
                closeAll()
                return null
            }
            if (!verifyChainLocked()) {
                closeAll()
                return null
            }
            val identity = CacheFileIdentity(
                volumeSerial = leafInfo.volumeSerial,
                fileId = leafInfo.fileId,
                key = "${leafInfo.volumeSerial}:${leafInfo.fileId}",
                size = leafInfo.size,
                lastWriteTime = leafInfo.lastWriteTime,
                attributes = leafInfo.attributes,
                linkCount = leafInfo.linkCount,
            )
            val channel = try {
                FileChannel.open(path, StandardOpenOption.READ)
            } catch (_: Throwable) {
                closeAll()
                return null
            }
            openedChannel = channel
            // The verified chain was stable while the leaf and reader channel were acquired. Keep only the leaf
            // handle open: it denies write/delete/replacement of the pinned file and blocks ancestor swaps, while
            // not holding directory handles that would block sibling cache/index updates.
            closeDirs()
            val validator = {
                val current = backend.handleInfo(leaf)
                val finalNow = parseFinalHandlePath(backend.finalPath(leaf) ?: "")
                current != null && finalNow != null &&
                    current.volumeSerial == identity.volumeSerial && current.fileId == identity.fileId &&
                    current.size == identity.size && current.lastWriteTime == identity.lastWriteTime &&
                    current.linkCount == 1 && safeFileAttributes(current.attributes) &&
                    FolderPathPolicy.samePath(finalNow, canonicalTarget) &&
                    rootStillBound()
            }
            return CacheFileLease(path, identity, channel, validator) {
                runCatching { backend.close(leaf) }
            }
        } catch (_: Throwable) {
            runCatching { openedChannel?.close() }
            closeAll()
            return null
        }
    }

    fun rootStillBound(): Boolean {
        if (useWinHandles) {
            val backend = winBackend ?: return false
            val bound = winEvidence ?: return false
            val lexicalChain = FolderPathPolicy.parentChain(rootLexical)
            val canonicalChain = FolderPathPolicy.parentChain(bound.canonical)
            if (lexicalChain.size != canonicalChain.size || lexicalChain.size != bound.chain.size) return false
            val handles = ArrayList<MusicHandle>(lexicalChain.size)
            try {
                for ((i, component) in lexicalChain.withIndex()) {
                    val handle = backend.open(
                        component.toString(),
                        WinFileFlags.FILE_LIST_DIRECTORY or WinFileFlags.FILE_READ_ATTRIBUTES,
                        WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE,
                        WinFileFlags.OPEN_EXISTING,
                        WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
                    ) ?: return false
                    handles.add(handle)
                    val info = backend.handleInfo(handle) ?: return false
                    if (!safeDirAttributes(info.attributes)) return false
                    if (i == bound.rootDepth &&
                        (WinAttributes.isHidden(info.attributes) || WinAttributes.isSystem(info.attributes))
                    ) {
                        return false
                    }
                    if (info.volumeSerial != bound.volume) return false
                    val expected = bound.chain[i]
                    if (info.volumeSerial != expected.stamp.volumeSerial || info.fileId != expected.stamp.fileId) return false
                    val fp = parseFinalHandlePath(backend.finalPath(handle) ?: "") ?: return false
                    if (!FolderPathPolicy.samePath(fp, canonicalChain[i])) return false
                }
                return true
            } finally {
                closeHandles(handles)
            }
        }
        val bound = nioEvidence ?: return false
        return verifyNioRootChain(bound)
    }

    /**
     * Verifies the existing prefix of the cache root's ancestor chain without creating anything. Used before
     * Files.createDirectories so a junctioned/symlinked profile path can never create directories outside the
     * private tree before bindRoot rejects it. Missing trailing components are allowed (they will be created).
     */
    fun verifyRootAncestorsForCreate(): Boolean = synchronized(lock) {
        if (useWinHandles) verifyWindowsAncestorsForCreate() else verifyNioAncestorsForCreate()
    }

    private fun verifyWindowsAncestorsForCreate(): Boolean {
        val backend = winBackend ?: return false
        val parsed = FolderPathPolicy.parseSafeAbsolutePath(rootLexical.toString()) ?: return false
        if (parsed != rootLexical) return false
        val lexicalChain = FolderPathPolicy.parentChain(rootLexical)
        if (lexicalChain.isEmpty()) return false
        val driveRootText = driveRootTextFor(rootLexical) ?: return false
        val drive = backend.driveType(driveRootText)
        if (drive != WinFileFlags.DRIVE_FIXED && drive != WinFileFlags.DRIVE_REMOVABLE) return false
        val handles = ArrayList<MusicHandle>(lexicalChain.size)
        try {
            var volume: Long? = null
            var canonicalParent: Path? = null
            for ((index, component) in lexicalChain.withIndex()) {
                val openPath = if (index == 0) {
                    component.toString()
                } else {
                    val name = component.fileName?.toString() ?: return false
                    canonicalParent!!.resolve(name).toString()
                }
                val handle = backend.open(
                    openPath,
                    WinFileFlags.FILE_LIST_DIRECTORY or WinFileFlags.FILE_READ_ATTRIBUTES,
                    WinFileFlags.FILE_SHARE_READ or WinFileFlags.FILE_SHARE_WRITE,
                    WinFileFlags.OPEN_EXISTING,
                    WinFileFlags.FILE_FLAG_BACKUP_SEMANTICS or WinFileFlags.FILE_FLAG_OPEN_REPARSE_POINT,
                )
                if (handle == null) {
                    // Only an actually missing component ends the verified existing prefix.
                    return try {
                        backend.pathAttributes(openPath) == null
                    } catch (_: Throwable) {
                        false
                    }
                }
                handles.add(handle)
                val info = backend.handleInfo(handle) ?: return false
                if (!safeDirAttributes(info.attributes)) return false
                if (index == lexicalChain.lastIndex &&
                    (WinAttributes.isHidden(info.attributes) || WinAttributes.isSystem(info.attributes))
                ) {
                    return false
                }
                val currentVolume = volume
                if (currentVolume == null) volume = info.volumeSerial
                else if (currentVolume != info.volumeSerial) return false
                val finalPath = parseFinalHandlePath(backend.finalPath(handle) ?: return false) ?: return false
                if (index == 0) {
                    if (!FolderPathPolicy.samePath(finalPath, component)) return false
                } else {
                    val parent = canonicalParent ?: return false
                    if (!childContinuity(parent, finalPath)) return false
                }
                canonicalParent = finalPath
            }
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            closeHandles(handles)
        }
    }

    private fun verifyNioAncestorsForCreate(): Boolean {
        val chain = FolderPathPolicy.parentChain(rootLexical)
        if (chain.isEmpty()) return false
        return try {
            for (component in chain) {
                val attrs = try {
                    Files.readAttributes(component, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: java.nio.file.NoSuchFileException) {
                    return true
                }
                if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) return false
                if (Files.isSymbolicLink(component)) return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    // ---- Portable NOFOLLOW fallback (tests/dev hosts) ----------------------------------------------------

    private fun nioKey(path: Path, attrs: BasicFileAttributes): String {
        val key = attrs.fileKey()
        return key?.toString() ?: "${path.toAbsolutePath().normalize()}|${attrs.size()}|${attrs.lastModifiedTime()}"
    }

    private fun nioLinkCount(path: Path): Long? = try {
        val n = Files.getAttribute(path, "unix:nlink", LinkOption.NOFOLLOW_LINKS)
        (n as? Number)?.toLong()
    } catch (_: Throwable) {
        null
    }

    private fun bindNioRoot(): BoundNioRoot? {
        val chain = FolderPathPolicy.parentChain(rootLexical)
        if (chain.isEmpty()) return null
        val entries = ArrayList<NioRootEntry>(chain.size)
        try {
            for (component in chain) {
                val attrs = Files.readAttributes(component, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) return null
                if (Files.isSymbolicLink(component)) return null
                entries.add(NioRootEntry(component, nioKey(component, attrs)))
            }
        } catch (_: Throwable) {
            return null
        }
        // Ancestor verification is complete before any real-path resolution.
        val canonical = try {
            rootLexical.toRealPath()
        } catch (_: Throwable) {
            return null
        }
        return BoundNioRoot(canonical, entries, chain.lastIndex)
    }

    private fun verifyNioRootChain(bound: BoundNioRoot): Boolean {
        val chain = FolderPathPolicy.parentChain(rootLexical)
        if (chain.size != bound.chain.size) return false
        return try {
            for ((i, component) in chain.withIndex()) {
                val attrs = Files.readAttributes(component, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) return false
                if (Files.isSymbolicLink(component)) return false
                if (nioKey(component, attrs) != bound.chain[i].key) return false
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun pinNio(path: Path, relative: Path, expectedBytes: Long?): CacheFileLease? {
        val bound = nioEvidence ?: run {
            if (!bindRoot()) return null
            nioEvidence
        } ?: return null
        if (!verifyNioRootChain(bound)) return null
        val chain = FolderPathPolicy.parentChain(path)
        val handlesKeys = ArrayList<Pair<Path, String>>(chain.size)
        try {
            for (i in 0 until chain.size - 1) {
                val component = chain[i]
                val attrs = Files.readAttributes(component, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) return null
                if (Files.isSymbolicLink(component)) return null
                handlesKeys.add(component to nioKey(component, attrs))
            }
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || attrs.isSymbolicLink || attrs.isOther) return null
            if (Files.isSymbolicLink(path)) return null
            if (attrs.size() < 0L) return null
            if (expectedBytes != null && (attrs.size() <= 0L || attrs.size() != expectedBytes)) return null
            if (nioLinkCount(path) != 1L) return null
            val key = nioKey(path, attrs)
            val channel = try {
                FileChannel.open(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
            } catch (_: UnsupportedOperationException) {
                try {
                    FileChannel.open(path, StandardOpenOption.READ)
                } catch (_: Throwable) {
                    return null
                }
            } catch (_: Throwable) {
                return null
            }
            try {
                val after = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!after.isRegularFile || after.isSymbolicLink || after.isOther ||
                    nioKey(path, after) != key || after.size() != attrs.size() ||
                    after.lastModifiedTime() != attrs.lastModifiedTime() || nioLinkCount(path) != 1L
                ) {
                    channel.close()
                    return null
                }
                for ((component, expectedKey) in handlesKeys) {
                    val now = Files.readAttributes(component, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (!now.isDirectory || now.isSymbolicLink || now.isOther ||
                        nioKey(component, now) != expectedKey
                    ) {
                        channel.close()
                        return null
                    }
                }
                if (!verifyNioRootChain(bound)) {
                    channel.close()
                    return null
                }
            } catch (_: Throwable) {
                runCatching { channel.close() }
                return null
            }
            val identity = CacheFileIdentity(
                volumeSerial = 0L,
                fileId = 0L,
                key = key,
                size = attrs.size(),
                lastWriteTime = attrs.lastModifiedTime().toInstant().toEpochMilli(),
                attributes = 0,
                linkCount = 1,
            )
            val validator = {
                verifyNioRootChain(bound) &&
                    runCatching {
                        val now = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                        val nowKey = nioKey(path, now)
                        val parentsOk = handlesKeys.all { (component, expectedKey) ->
                            val attrsNow = Files.readAttributes(
                                component, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS,
                            )
                            attrsNow.isDirectory && !attrsNow.isSymbolicLink && !attrsNow.isOther &&
                                nioKey(component, attrsNow) == expectedKey
                        }
                        now.isRegularFile && !now.isSymbolicLink && !now.isOther &&
                            nowKey == identity.key && now.size() == identity.size &&
                            now.lastModifiedTime().toInstant().toEpochMilli() == identity.lastWriteTime &&
                            nioLinkCount(path) == 1L && parentsOk
                    }.getOrDefault(false)
            }
            return CacheFileLease(path, identity, channel, validator) {}
        } catch (_: Throwable) {
            return null
        }
    }
}
