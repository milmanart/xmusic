package win.milmanart.xmusic.desktop.discord

import win.milmanart.xmusic.desktop.DesktopPathSafety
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
}

class RealDiscordFileSystem : DiscordFileSystem {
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

    override fun list(path: Path): List<Path> = try {
        Files.list(path).use { it.toList() }
    } catch (_: Throwable) {
        emptyList()
    }

    override fun readBounded(path: Path, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0 || !isRegularFile(path) || hasReparsePoint(path)) return null
        val size = size(path) ?: return null
        if (size < 0 || size > maxBytes) return null
        return try {
            Files.readAllBytes(path).takeIf { it.size <= maxBytes }
        } catch (_: Throwable) {
            null
        }
    }

    override fun size(path: Path): Long? = try {
        Files.size(path)
    } catch (_: Throwable) {
        null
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
