package win.milmanart.xmusic.desktop.discord

import win.milmanart.xmusic.desktop.DesktopPathSafety
import win.milmanart.xmusic.desktop.DesktopOs
import win.milmanart.xmusic.desktop.JnaWinFileBackend
import win.milmanart.xmusic.desktop.WinFileBackend
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

data class DiscordRoots(
    val localAppData: Path,
    val roamingAppData: Path,
    val profileDir: Path,
)

interface DiscordClock {
    val utcMs: Long
    val monoMs: Long
}

object SystemDiscordClock : DiscordClock {
    override val utcMs: Long get() = System.currentTimeMillis()
    override val monoMs: Long get() = System.nanoTime() / 1_000_000L
}

data class DiscordDirListing(
    val entries: List<Path>,
    val truncated: Boolean = false,
    val expired: Boolean = false,
)

interface DiscordFileSystem {
    fun exists(path: Path): Boolean
    fun isRegularFile(path: Path): Boolean
    fun isDirectory(path: Path): Boolean
    fun hasReparsePoint(path: Path): Boolean
    fun list(path: Path): List<Path>
    fun readBounded(path: Path, maxBytes: Int): ByteArray?
    fun readTextBounded(path: Path, maxBytes: Int): String? =
        readBounded(path, maxBytes)?.toString(StandardCharsets.UTF_8)
    fun size(path: Path): Long?

    /** Bounded directory listing: stops after [maxEntries] and honors a cooperative deadline. */
    fun listBounded(path: Path, maxEntries: Int, expired: () -> Boolean = { false }): DiscordDirListing {
        if (expired()) return DiscordDirListing(emptyList(), truncated = false, expired = true)
        val all = try { list(path) } catch (_: Throwable) { emptyList() }
        if (all.size > maxEntries) return DiscordDirListing(all.take(maxEntries), truncated = true)
        return DiscordDirListing(all)
    }

    /** Optional local-volume validation override; null falls back to generic reparse/canonical checks. */
    fun validateLocalDirectory(root: Path, forbiddenRoots: List<Path>, mustExist: Boolean): DiscordPathSafety.Check? = null

    /** Optional local validation for a descendant; returns a rejection reason or null when safe/unimplemented. */
    fun validateLocalChild(child: Path, parent: Path): String? = null
}

class RealDiscordFileSystem internal constructor(
    private val backend: WinFileBackend?,
) : DiscordFileSystem {
    constructor() : this(if (DesktopOs.current() == DesktopOs.WINDOWS) JnaWinFileBackend() else null)

    override fun exists(path: Path): Boolean = Files.exists(path, LinkOption.NOFOLLOW_LINKS)
    override fun isRegularFile(path: Path): Boolean =
        try { Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) } catch (_: Throwable) { false }
    override fun isDirectory(path: Path): Boolean =
        try { Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) } catch (_: Throwable) { false }

    /** Checks the path itself and every existing ancestor for symlinks/junctions/reparse points. */
    override fun hasReparsePoint(path: Path): Boolean {
        var current: Path? = path.toAbsolutePath().normalize()
        var guard = 0
        while (current != null && guard++ < 64) {
            if (exists(current) && DesktopPathSafety.isLinkOrReparsePoint(current)) return true
            current = current.parent
        }
        return false
    }

    override fun list(path: Path): List<Path> = listBounded(path, 1024).entries

    override fun listBounded(path: Path, maxEntries: Int, expired: () -> Boolean): DiscordDirListing {
        if (maxEntries <= 0) return DiscordDirListing(emptyList(), truncated = true)
        val entries = ArrayList<Path>()
        var truncated = false
        try {
            Files.newDirectoryStream(path).use { stream ->
                for (entry in stream) {
                    if (expired()) return DiscordDirListing(entries, truncated = truncated, expired = true)
                    if (entries.size >= maxEntries) {
                        truncated = true
                        break
                    }
                    entries.add(entry)
                }
            }
        } catch (_: Throwable) {
            return DiscordDirListing(emptyList(), truncated = false, expired = expired())
        }
        return DiscordDirListing(entries, truncated = truncated)
    }

    override fun readBounded(path: Path, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0 || !isRegularFile(path) || hasReparsePoint(path)) return null
        val size = size(path) ?: return null
        if (size < 0 || size > maxBytes) return null
        return try {
            Files.newInputStream(path).use { input ->
                val out = ByteArrayOutputStream(minOf(size, maxBytes.toLong()).toInt().coerceAtLeast(0))
                val buffer = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) return null
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        } catch (_: Throwable) {
            null
        }
    }

    override fun size(path: Path): Long? = try {
        Files.size(path)
    } catch (_: Throwable) {
        null
    }

    override fun validateLocalDirectory(root: Path, forbiddenRoots: List<Path>, mustExist: Boolean): DiscordPathSafety.Check? {
        val backend = backend ?: return null
        return DiscordPathSafety.validateDirectoryLocal(root, forbiddenRoots, this, backend, mustExist)
    }

    override fun validateLocalChild(child: Path, parent: Path): String? {
        val backend = backend ?: return null
        val check = DiscordPathSafety.validateDirectoryLocal(
            child,
            forbiddenRoots = emptyList(),
            fs = this,
            backend = backend,
            mustExist = false,
            requireDirectory = false,
        )
        return if (check.ok) null else check.reason ?: "UNSAFE_PATH"
    }
}

data class DiscordProcess(
    val pid: Long,
    val name: String,
    val imagePath: String?,
    val sessionId: Int? = null,
)

/** Complete snapshot evidence; [complete] is false when enumeration failed, was capped or lost fields. */
data class DiscordProcessSnapshot(
    val processes: List<DiscordProcess>,
    val complete: Boolean,
)

interface DiscordProcessSource {
    fun snapshot(): List<DiscordProcess>

    /** Defaults to incomplete so legacy sources never authorize automatic routing implicitly. */
    fun snapshotComplete(): DiscordProcessSnapshot = DiscordProcessSnapshot(snapshot(), complete = false)
}

/** Pipe enumeration evidence; [complete] is false on probe failure, error or cap truncation. */
data class DiscordPipeObservation(
    val names: List<String>,
    val complete: Boolean,
)

interface DiscordPipeSource {
    fun names(): List<String>

    /** Defaults to incomplete so legacy sources never authorize automatic routing implicitly. */
    fun observe(): DiscordPipeObservation = DiscordPipeObservation(names(), complete = false)
}

object DiscordPipeRules {
    private val PIPE_NAME = Regex("^discord-ipc-(0|[1-9][0-9]{0,2})$")
    const val MAX_PIPES = 64

    data class PipeScan(val indices: List<Int>, val truncated: Boolean)

    fun parseAndSort(rawNames: List<String>): PipeScan {
        val out = sortedSetOf<Int>()
        var truncated = false
        for (name in rawNames) {
            if (name.startsWith("\\\\.\\pipe\\")) {
                val short = name.substringAfterLast('\\')
                if (PIPE_NAME.matches(short)) {
                    val idx = short.substringAfter("discord-ipc-").toIntOrNull() ?: continue
                    if (out.size >= MAX_PIPES && idx !in out) {
                        truncated = true
                        continue
                    }
                    out += idx
                }
            } else if (PIPE_NAME.matches(name)) {
                val idx = name.substringAfter("discord-ipc-").toIntOrNull() ?: continue
                if (out.size >= MAX_PIPES && idx !in out) {
                    truncated = true
                    continue
                }
                out += idx
            }
        }
        return PipeScan(out.toList(), truncated)
    }
}

/** Windows Known Folder roots; tests inject their own roots and never rely on environment variables. */
object WindowsDiscordRoots {
    fun resolve(profileDir: Path): DiscordRoots {
        val local = System.getenv("LOCALAPPDATA")?.trim().orEmpty().ifEmpty {
            Paths.get(System.getProperty("user.home"), "AppData", "Local").toString()
        }
        val roaming = System.getenv("APPDATA")?.trim().orEmpty().ifEmpty {
            Paths.get(System.getProperty("user.home"), "AppData", "Roaming").toString()
        }
        return DiscordRoots(Paths.get(local), Paths.get(roaming), profileDir)
    }
}
