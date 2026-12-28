package win.milmanart.xmusic.desktop.discord

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Memory
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.nio.charset.StandardCharsets
import java.nio.file.Path

/** Windows-only read-only probes. They never open Discord IPC pipes. */
object WindowsDiscordProbes {
    val isWindows: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    fun processSource(): DiscordProcessSource = ProcessHandleDiscordProcessSource()
    fun pipeSource(): DiscordPipeSource =
        if (isWindows) JnaDiscordPipeSource() else EmptyDiscordPipeSource

    fun defaultFileSystem(): DiscordFileSystem = RealDiscordFileSystem()
    fun defaultRoots(profileDir: Path): DiscordRoots = WindowsDiscordRoots.resolve(profileDir)
}

object EmptyDiscordPipeSource : DiscordPipeSource {
    override fun names(): List<String> = emptyList()
}

/** Read-only process snapshot using ProcessHandle (no arguments, modules, memory or account data). */
class ProcessHandleDiscordProcessSource(private val maxRecords: Int = 4096) : DiscordProcessSource {
    override fun snapshot(): List<DiscordProcess> {
        val out = ArrayList<DiscordProcess>()
        try {
            val handles = ProcessHandle.allProcesses().limit(maxRecords.toLong()).toList()
            for (h in handles) {
                if (out.size >= maxRecords) break
                if (h.pid() <= 0L) continue
                val info = try { h.info() } catch (_: Throwable) { continue }
                val cmd = info.command().orElse(null)
                val name = try {
                    if (cmd != null) Path.of(cmd).fileName?.toString() ?: ""
                    else info.commandLine().orElse("").substringAfterLast('\\').substringAfterLast('/')
                } catch (_: Throwable) {
                    ""
                }
                out += DiscordProcess(pid = h.pid(), name = name, imagePath = cmd)
            }
        } catch (_: Throwable) {
            // Caller observes an empty/partial snapshot; never crash the inventory scan.
        }
        return out
    }
}

private interface DiscordKernel32Find : StdCallLibrary {
    fun FindFirstFileW(fileName: String, findData: Pointer): Pointer?
    fun FindNextFileW(handle: Pointer, findData: Pointer): Int
    fun FindClose(handle: Pointer): Int

    companion object {
        val INSTANCE: DiscordKernel32Find by lazy {
            Native.load("kernel32", DiscordKernel32Find::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

/**
 * Enumerates pipe names only (FindFirstFileW/FindNextFileW on \\.\pipe\discord-ipc-*).
 * Zero opens, exists, connect or handshake probes are made.
 */
class JnaDiscordPipeSource : DiscordPipeSource {
    override fun names(): List<String> {
        if (!WindowsDiscordProbes.isWindows) return emptyList()
        val out = ArrayList<String>()
        try {
            val data = Memory(592)
            data.clear()
            val handle = DiscordKernel32Find.INSTANCE.FindFirstFileW("\\\\.\\pipe\\discord-ipc-*", data)
                ?: return emptyList()
            if (Pointer.nativeValue(handle) == -1L || Pointer.nativeValue(handle) == 0L) return emptyList()
            try {
                do {
                    val bytes = data.getByteArray(44, 520)
                    var end = 0
                    while (end + 1 < bytes.size && !(bytes[end] == 0.toByte() && bytes[end + 1] == 0.toByte())) end += 2
                    if (end > 0) out += String(bytes, 0, end, StandardCharsets.UTF_16LE)
                    if (out.size >= 256) break
                } while (DiscordKernel32Find.INSTANCE.FindNextFileW(handle, data) != 0)
            } finally {
                DiscordKernel32Find.INSTANCE.FindClose(handle)
            }
        } catch (_: Throwable) {
            // A denied or unavailable pipe namespace is simply an empty observation.
        }
        return out
    }
}
