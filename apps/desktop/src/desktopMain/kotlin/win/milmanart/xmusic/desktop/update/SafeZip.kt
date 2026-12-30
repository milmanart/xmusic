package win.milmanart.xmusic.desktop.update

import java.io.ByteArrayOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Optional root launchers/icon/uninstaller promoted from an update archive (never required). */
internal val UPDATE_OPTIONAL_ROOT_FILES = listOf("xMusic.exe", "xmusic.ico", "Uninstall xMusic.exe")

internal data class ZipMember(
    val path: String,
    val isDirectory: Boolean,
    val compressedSize: Long,
    val uncompressedSize: Long,
    val externalAttributes: Long,
    val method: Int,
    val flags: Int,
    val localHeaderOffset: Long,
)

/**
 * Bounded, strict ZIP extractor for update payloads:
 * - verifies central-directory metadata (no encryption, no symlinks/junctions/reparse points, only stored/deflate);
 * - rejects zip-slip/rooted paths, backslashes, drive/alternate-stream colons, reserved Windows names, invalid
 *   characters, duplicate/case-equivalent entries and file/directory ancestor collisions;
 * - enforces entry count, per-entry and total expanded-byte caps and a compression-ratio cap;
 * - allows only `app/...` plus the optional root files `xMusic.exe`, `xmusic.ico`, `Uninstall xMusic.exe`;
 * - extracts into a fresh same-volume staging directory and validates the app layout (`jvmArgs.txt`, jars, natives).
 */
internal object SafeZipExtractor {
    private const val EOCD_SIGNATURE = 0x06054b50L
    private const val CENTRAL_SIGNATURE = 0x02014b50L
    private const val FLAG_ENCRYPTED = 0x0001
    private const val FLAG_STRONG_ENCRYPTION = 0x0040
    private const val METHOD_STORED = 0
    private const val METHOD_DEFLATED = 8
    private const val MAX_CENTRAL_DIRECTORY_BYTES = 64L * 1024 * 1024
    private const val MAX_SEGMENT_CHARS = 255
    private const val DOS_REPARSE_POINT = 0x400
    private val ReservedDeviceNames = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).flatMap { listOf("COM$it", "LPT$it") }
    private val SafeRootFiles = UPDATE_OPTIONAL_ROOT_FILES.toSet()

    private data class CentralDirectory(val members: List<ZipMember>)

    fun extract(archive: Path, stageDir: Path) {
        if (!UpdatePaths.isPlainRegularFile(archive)) {
            throw UpdateFailureException(UpdateFailureKind.DAMAGED)
        }
        val archiveSize = runCatching { Files.size(archive) }.getOrNull()
            ?: throw UpdateFailureException(UpdateFailureKind.DAMAGED)
        if (archiveSize <= 0L || archiveSize > UpdateLimits.MAX_ARCHIVE_BYTES) {
            throw UpdateFailureException(UpdateFailureKind.ARCHIVE_TOO_LARGE)
        }
        val stage = stageDir.toAbsolutePath().normalize()
        if (!UpdatePaths.isPlainDirectory(stage)) {
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        val members = readAndValidateCentralDirectory(archive).members
        extractMembers(archive, stage, members)
        validateExtractedLayout(stage)
    }

    fun validateExtractedLayout(stageDir: Path) {
        val stage = stageDir.toAbsolutePath().normalize()
        if (!UpdatePaths.isPlainDirectory(stage)) {
            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        }
        for (rootFile in UPDATE_OPTIONAL_ROOT_FILES) {
            val candidate = stage.resolve(rootFile)
            if (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS) && !UpdatePaths.isPlainRegularFile(candidate)) {
                throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
            }
        }
        val app = stage.resolve("app")
        if (!UpdatePaths.isPlainDirectory(app)) {
            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        }
        val argFile = app.resolve("jvmArgs.txt")
        if (!UpdatePaths.isPlainRegularFile(argFile)) {
            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        }
        val argBytes = runCatching { Files.readAllBytes(argFile) }.getOrNull()
            ?: throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        if (argBytes.isEmpty() || argBytes.size > UpdateLimits.MAX_JVMTXT_BYTES) {
            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        }
        val text = try {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(argBytes)).toString()
        } catch (_: Throwable) {
            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        }
        if (text.isBlank()) throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        if (text.contains('\u0000') ||
            Regex("(?i)(^|[\\s\"=;])[A-Za-z]:[\\\\/]").containsMatchIn(text)
        ) {
            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        }

        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        for (rawLine in lines) {
            val line = rawLine.removeSurrounding("\"")
            if (line.startsWith("/") || line.startsWith("\\")) {
                throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
            }
            if (line.startsWith("-D") && line.contains('=')) {
                val value = line.substringAfter('=')
                if (value.startsWith("/") || value.startsWith("\\") ||
                    Regex("^[A-Za-z]:").containsMatchIn(value) ||
                    value.split('/', '\\').any { it == ".." }
                ) {
                    throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
                }
            }
        }
        var classpath: List<String>? = null
        val pathProperties = listOf(
            "-Dxmusic.xcore.dir=",
            "-Dxmusic.smtc.dir=",
            "-Djava.library.path=",
            "-Dcompose.application.resources.dir=",
        )
        var index = 0
        while (index < lines.size) {
            val raw = lines[index]
            val line = raw.removeSurrounding("\"")
            if (line == "-cp" || line == "-classpath") {
                if (index + 1 >= lines.size) throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
                val value = lines[index + 1].trim().removeSurrounding("\"")
                classpath = value.split(';')
                index += 2
                continue
            }
            val inlineCp = when {
                line.startsWith("-cp=") -> line.substringAfter("-cp=")
                line.startsWith("-classpath=") -> line.substringAfter("-classpath=")
                else -> null
            }
            if (inlineCp != null) {
                classpath = inlineCp.removeSurrounding("\"").split(';')
                index++
                continue
            }
            val matchedProperty = pathProperties.firstOrNull { line.startsWith(it) }
            if (matchedProperty != null) {
                val value = line.substring(matchedProperty.length)
                if (!isSafeRelativePath(value, allowDot = true)) {
                    throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
                }
                when (matchedProperty) {
                    "-Dxmusic.xcore.dir=" -> {
                        if (!hasPlainFile(app, value, "xcore.dll")) {
                            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
                        }
                    }
                    "-Dxmusic.smtc.dir=" -> {
                        if (!hasPlainFile(app, value, "win_smtc.dll")) {
                            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
                        }
                    }
                }
            }
            index++
        }
        val entries = classpath ?: throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        if (entries.isEmpty()) throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        for (entry in entries) {
            if (!isSafeRelativePath(entry, allowDot = false)) {
                throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
            }
            if (!entry.startsWith("lib/") || !entry.lowercase(Locale.ROOT).endsWith(".jar")) {
                throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
            }
            val jar = app.resolve(entry).normalize()
            if (!jar.startsWith(app) || !UpdatePaths.isPlainRegularFile(jar)) {
                throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
            }
        }
    }

    private fun hasPlainFile(app: Path, relativeDir: String, name: String): Boolean {
        val dir = app.resolve(relativeDir).normalize()
        if (!dir.startsWith(app)) return false
        if (!UpdatePaths.isPlainDirectory(dir)) return false
        return UpdatePaths.isPlainRegularFile(dir.resolve(name))
    }

    private fun isSafeRelativePath(value: String, allowDot: Boolean): Boolean {
        if (value.isEmpty() || value.length > 512) return false
        if (allowDot && value == ".") return true
        if (value.startsWith("/") || value.startsWith("\\")) return false
        if (Regex("^[A-Za-z]:").containsMatchIn(value)) return false
        if (value.any { it == ':' || it == '"' || it.code < 0x20 || it.code == 0x7F }) return false
        val segments = value.split('/', '\\')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        return true
    }

    private fun readAndValidateCentralDirectory(archive: Path): CentralDirectory {
        val bytes = try {
            RandomAccessFile(archive.toFile(), "r").use { raf ->
                val size = raf.length()
                if (size < 22L) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                val tailLength = minOf(size, 22L + 0xFFFFL).toInt()
                val tail = ByteArray(tailLength)
                raf.seek(size - tailLength)
                raf.readFully(tail)
                var eocdRel = -1
                for (i in tail.size - 22 downTo 0) {
                    if (u32(tail, i) == EOCD_SIGNATURE) {
                        val commentLength = u16(tail, i + 20)
                        if (i + 22 + commentLength == tail.size) {
                            eocdRel = i
                            break
                        }
                    }
                }
                if (eocdRel < 0) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                val diskNumber = u16(tail, eocdRel + 4)
                val cdStartDisk = u16(tail, eocdRel + 6)
                val entriesOnDisk = u16(tail, eocdRel + 8)
                val totalEntries = u16(tail, eocdRel + 10)
                val cdSize = u32(tail, eocdRel + 12)
                val cdOffset = u32(tail, eocdRel + 16)
                if (diskNumber != 0 || cdStartDisk != 0 || entriesOnDisk != totalEntries) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
                if (totalEntries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
                if (totalEntries > UpdateLimits.MAX_ENTRIES) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_TOO_LARGE)
                }
                val eocdAbsolute = size - tailLength + eocdRel
                if (cdSize < 0 || cdOffset < 0 || cdOffset + cdSize > eocdAbsolute || cdSize > MAX_CENTRAL_DIRECTORY_BYTES) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
                val central = ByteArray(cdSize.toInt())
                raf.seek(cdOffset)
                raf.readFully(central)
                parseCentralDirectory(central, totalEntries)
            }
        } catch (e: UpdateFailureException) {
            throw e
        } catch (_: Throwable) {
            throw UpdateFailureException(UpdateFailureKind.DAMAGED)
        }
        return bytes
    }

    private fun parseCentralDirectory(central: ByteArray, totalEntries: Int): CentralDirectory {
        val members = ArrayList<ZipMember>(totalEntries)
        var offset = 0
        var totalUnpacked = 0L
        repeat(totalEntries) {
            if (offset + 46 > central.size || u32(central, offset) != CENTRAL_SIGNATURE) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            val flags = u16(central, offset + 8)
            val method = u16(central, offset + 10)
            val compressedSize = u32(central, offset + 20)
            val uncompressedSize = u32(central, offset + 24)
            val nameLength = u16(central, offset + 28)
            val extraLength = u16(central, offset + 30)
            val commentLength = u16(central, offset + 32)
            val diskStart = u16(central, offset + 34)
            val externalAttributes = u32(central, offset + 38)
            val localHeaderOffset = u32(central, offset + 42)
            val nameStart = offset + 46
            val nameEnd = nameStart + nameLength
            if (nameEnd > central.size) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            if (diskStart != 0) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            if ((flags and FLAG_ENCRYPTED) != 0 || (flags and FLAG_STRONG_ENCRYPTION) != 0) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            if (method != METHOD_STORED && method != METHOD_DEFLATED) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            if (compressedSize == 0xFFFFFFFFL || uncompressedSize == 0xFFFFFFFFL ||
                localHeaderOffset == 0xFFFFFFFFL
            ) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            val rawName = decodeUtf8Strict(central, nameStart, nameLength)
                ?: throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            val unixMode = ((externalAttributes ushr 16) and 0xFFFFL)
            val fileType = (unixMode and 0xF000L).toInt()
            if (fileType != 0 && fileType != 0x8000 && fileType != 0x4000) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            if (fileType == 0xA000) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            if ((externalAttributes and DOS_REPARSE_POINT.toLong()) != 0L) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            val rawEndsWithSlash = rawName.endsWith("/")
            val attrDirectory = fileType == 0x4000 || (externalAttributes and 0x10L) != 0L
            if (fileType == 0x8000 && rawEndsWithSlash) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            val isDirectory = rawEndsWithSlash || attrDirectory
            val path = validateMemberPath(rawName, isDirectory)
            if (isDirectory) {
                if (compressedSize != 0L || uncompressedSize != 0L) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
            } else {
                if (uncompressedSize > UpdateLimits.MAX_UNPACKED_BYTES) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_TOO_LARGE)
                }
                totalUnpacked += uncompressedSize
                if (totalUnpacked > UpdateLimits.MAX_UNPACKED_BYTES) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_TOO_LARGE)
                }
                if (uncompressedSize > 0L) {
                    if (compressedSize <= 0L) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                    val ratio = uncompressedSize.toDouble() / compressedSize.toDouble()
                    if (!ratio.isFinite() || ratio > UpdateLimits.MAX_COMPRESSION_RATIO) {
                        throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                    }
                }
            }
            members.add(
                ZipMember(
                    path = path,
                    isDirectory = isDirectory,
                    compressedSize = compressedSize,
                    uncompressedSize = uncompressedSize,
                    externalAttributes = externalAttributes,
                    method = method,
                    flags = flags,
                    localHeaderOffset = localHeaderOffset,
                ),
            )
            offset = nameEnd + extraLength + commentLength
            if (offset > central.size) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
        }
        if (offset != central.size) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)

        val seen = HashMap<String, ZipMember>(members.size * 2)
        for (member in members) {
            val key = member.path.lowercase(Locale.ROOT)
            if (seen.put(key, member) != null) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
        }
        // Directory/file ancestors must never collide and must agree case-insensitively (Windows aliasing).
        val canonicalCase = HashMap<String, String>(members.size * 2)
        for (member in members) {
            val segments = member.path.split('/')
            val prefix = StringBuilder()
            for (index in segments.indices) {
                if (index > 0) prefix.append('/')
                prefix.append(segments[index])
                val path = prefix.toString()
                val key = path.lowercase(Locale.ROOT)
                val previous = canonicalCase[key]
                if (previous == null) {
                    canonicalCase[key] = path
                } else if (previous != path) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
            }
        }
        for (member in members) {
            val segments = member.path.split('/')
            if (segments.size > 1) {
                val prefix = StringBuilder()
                for (i in 0 until segments.size - 1) {
                    if (i > 0) prefix.append('/')
                    prefix.append(segments[i])
                    val ancestor = seen[prefix.toString().lowercase(Locale.ROOT)]
                    if (ancestor != null && !ancestor.isDirectory) {
                        throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                    }
                }
            }
        }
        return CentralDirectory(members)
    }

    private fun validateMemberPath(rawName: String, isDirectory: Boolean): String {
        if (rawName.isEmpty() || rawName.length > UpdateLimits.MAX_ENTRY_NAME_CHARS) {
            throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
        }
        if (rawName.any { it == '\u0000' || it.code < 0x20 || it.code == 0x7F }) {
            throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
        }
        if (rawName.startsWith("/") || rawName.contains('\\') || rawName.contains(':')) {
            throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
        }
        val trimmed = if (isDirectory && rawName.endsWith("/")) rawName.dropLast(1) else rawName
        if (trimmed.isEmpty()) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
        val segments = trimmed.split('/')
        for (segment in segments) {
            if (segment.isEmpty() || segment == "." || segment == "..") {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            if (segment.length > MAX_SEGMENT_CHARS) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            if (segment.endsWith(".") || segment.endsWith(" ") || segment.startsWith(" ")) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            if (segment.any { it in "<>\"|?*" }) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
            val base = segment.substringBefore('.').uppercase(Locale.ROOT)
            if (base in ReservedDeviceNames) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
        }
        val first = segments[0]
        if (first == "app") {
            if (trimmed == "app" && !isDirectory) {
                throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
            }
        } else if (segments.size == 1 && trimmed in SafeRootFiles && !isDirectory) {
            // allowed optional root launchers/icon/uninstaller
        } else {
            throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
        }
        return trimmed
    }

    private fun extractMembers(archive: Path, stage: Path, members: List<ZipMember>) {
        val zip = try {
            ZipFile(archive.toFile())
        } catch (_: Throwable) {
            throw UpdateFailureException(UpdateFailureKind.DAMAGED)
        }
        zip.use { zf ->
            val byPath = members.associateBy { it.path }
            val zipEntries = ArrayList<Pair<ZipEntry, ZipMember>>(members.size)
            val seenZipPaths = HashSet<String>()
            val enumeration = zf.entries()
            while (enumeration.hasMoreElements()) {
                val entry = enumeration.nextElement()
                val key = if (entry.isDirectory) entry.name.dropLast(1) else entry.name
                val member = byPath[key] ?: throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                if (!seenZipPaths.add(key)) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                zipEntries.add(entry to member)
            }
            if (zipEntries.size != members.size) throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)

            val sorted = zipEntries.sortedWith(
                compareBy<Pair<ZipEntry, ZipMember>> { it.second.path.count { ch -> ch == '/' } }
                    .thenBy { it.second.path },
            )
            var totalExtracted = 0L
            for ((entry, member) in sorted) {
                val target = stage.resolve(member.path).normalize()
                if (!target.startsWith(stage) || target == stage) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
                if (member.isDirectory) {
                    if (!ensurePlainParent(stage, target) || !ensureDirectory(target)) {
                        throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                    }
                    continue
                }
                val parent = target.parent ?: throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                if (!ensurePlainParent(stage, parent)) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
                if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
                try {
                    val inputStream = zf.getInputStream(entry)
                        ?: throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                    inputStream.use { input ->
                        Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var written = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                if (read == 0) continue
                                written += read
                                totalExtracted += read
                                if (written > member.uncompressedSize || totalExtracted > UpdateLimits.MAX_UNPACKED_BYTES) {
                                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_TOO_LARGE)
                                }
                                output.write(buffer, 0, read)
                            }
                            if (written != member.uncompressedSize) {
                                throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                            }
                        }
                    }
                } catch (e: UpdateFailureException) {
                    throw e
                } catch (_: Throwable) {
                    throw UpdateFailureException(UpdateFailureKind.DAMAGED)
                }
                if (!UpdatePaths.isPlainRegularFile(target)) {
                    throw UpdateFailureException(UpdateFailureKind.ARCHIVE_UNSAFE)
                }
            }
        }
    }

    private fun ensurePlainParent(stage: Path, target: Path): Boolean {
        val relative = stage.relativize(target)
        var current = stage
        for (segment in relative) {
            current = current.resolve(segment)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (!UpdatePaths.isPlainDirectory(current)) return false
            } else {
                if (!ensureDirectory(current)) return false
            }
        }
        return true
    }

    private fun ensureDirectory(dir: Path): Boolean {
        if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) return UpdatePaths.isPlainDirectory(dir)
        return try {
            Files.createDirectory(dir)
            UpdatePaths.isPlainDirectory(dir)
        } catch (_: Throwable) {
            UpdatePaths.isPlainDirectory(dir)
        }
    }

    private fun decodeUtf8Strict(bytes: ByteArray, offset: Int, length: Int): String? = try {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString()
    } catch (_: Throwable) {
        null
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xFFL) or
            ((bytes[offset + 1].toLong() and 0xFFL) shl 8) or
            ((bytes[offset + 2].toLong() and 0xFFL) shl 16) or
            ((bytes[offset + 3].toLong() and 0xFFL) shl 24)
}
