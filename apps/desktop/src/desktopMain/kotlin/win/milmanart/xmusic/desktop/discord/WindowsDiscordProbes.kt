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
    override fun observe(): DiscordPipeObservation = DiscordPipeObservation(emptyList(), complete = true)
}

private interface DiscordKernel32Snapshot : StdCallLibrary {
    fun CreateToolhelp32Snapshot(dwFlags: Int, th32ProcessID: Int): Pointer?
    fun Process32FirstW(hSnapshot: Pointer, lppe: Pointer): Int
    fun Process32NextW(hSnapshot: Pointer, lppe: Pointer): Int
    fun CloseHandle(hObject: Pointer): Int

    companion object {
        val INSTANCE: DiscordKernel32Snapshot by lazy {
            Native.load("kernel32", DiscordKernel32Snapshot::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

/** Toolhelp basenames are available for protected processes without opening them or reading command lines. */
private fun toolhelpProcessNames(): Map<Long, String>? {
    if (!WindowsDiscordProbes.isWindows) return null
    try {
        val api = DiscordKernel32Snapshot.INSTANCE
        val snapshot = api.CreateToolhelp32Snapshot(0x2, 0)
        val raw = snapshot?.let { Pointer.nativeValue(it) } ?: 0L
        if (snapshot == null || raw == 0L || raw == -1L) return null
        try {
            val data = Memory(600L)
            data.clear()
            val structureSize = if (Native.POINTER_SIZE == 8) 568 else 556
            val nameOffset = if (Native.POINTER_SIZE == 8) 44L else 36L
            data.setInt(0L, structureSize)
            val out = LinkedHashMap<Long, String>()
            if (api.Process32FirstW(snapshot, data) == 0) return null
            while (true) {
                val pid = data.getInt(8L).toLong() and 0xFFFFFFFFL
                val bytes = data.getByteArray(nameOffset, 520)
                var end = 0
                while (end + 1 < bytes.size && !(bytes[end] == 0.toByte() && bytes[end + 1] == 0.toByte())) end += 2
                val name = if (end > 0) String(bytes, 0, end, StandardCharsets.UTF_16LE) else ""
                if (pid > 0L) {
                    if (out.size >= 4096) return null
                    out[pid] = name
                }
                if (api.Process32NextW(snapshot, data) == 0) {
                    val error = Native.getLastError()
                    if (error != 0 && error != 18) return null // ERROR_NO_MORE_FILES is normal completion
                    break
                }
            }
            return out
        } finally {
            runCatching { api.CloseHandle(snapshot) }
        }
    } catch (_: Throwable) {
        return null
    }
}

/** Read-only process snapshot using ProcessHandle plus Toolhelp basenames (never command-line arguments). */
class ProcessHandleDiscordProcessSource(private val maxRecords: Int = 4096) : DiscordProcessSource {
    override fun snapshot(): List<DiscordProcess> = snapshotComplete().processes

    override fun snapshotComplete(): DiscordProcessSnapshot {
        val out = ArrayList<DiscordProcess>()
        var complete = true
        val toolhelp = if (WindowsDiscordProbes.isWindows) toolhelpProcessNames() else null
        if (WindowsDiscordProbes.isWindows && toolhelp == null) complete = false
        val seen = HashSet<Long>()
        try {
            val handles = ProcessHandle.allProcesses().limit((maxRecords + 1).toLong()).toList()
            if (handles.size > maxRecords) complete = false
            for (h in handles.take(maxRecords)) {
                val pid = h.pid()
                if (pid <= 0L) {
                    complete = false
                    continue
                }
                seen += pid
                val info = try { h.info() } catch (_: Throwable) {
                    complete = false
                    null
                }
                val cmd = if (info != null) {
                    try { info.command().orElse(null) } catch (_: Throwable) {
                        complete = false
                        null
                    }
                } else {
                    null
                }
                val toolhelpName = toolhelp?.get(pid)?.trim().orEmpty()
                val pathName = if (cmd != null) {
                    try { Path.of(cmd).fileName?.toString().orEmpty() } catch (_: Throwable) {
                        complete = false
                        ""
                    }
                } else {
                    ""
                }
                val name = toolhelpName.ifEmpty { pathName }
                if (name.isEmpty()) complete = false
                val session = if (pid in 1..Int.MAX_VALUE.toLong()) discordSessionIdForPid(pid.toInt()) else null
                out += DiscordProcess(pid = pid, name = name, imagePath = cmd, sessionId = session)
            }
            if (toolhelp != null) {
                for ((pid, toolhelpName) in toolhelp) {
                    if (pid in seen) continue
                    val alive = try {
                        ProcessHandle.of(pid).orElse(null)?.isAlive == true
                    } catch (_: Throwable) {
                        false
                    }
                    if (!alive) continue
                    if (out.size >= maxRecords) {
                        complete = false
                        break
                    }
                    val session = if (pid in 1..Int.MAX_VALUE.toLong()) discordSessionIdForPid(pid.toInt()) else null
                    out += DiscordProcess(pid = pid, name = toolhelpName.trim(), imagePath = null, sessionId = session)
                    complete = false
                }
            }
        } catch (_: Throwable) {
            return DiscordProcessSnapshot(out, complete = false)
        }
        return DiscordProcessSnapshot(out, complete)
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
    override fun names(): List<String> = observe().names

    override fun observe(): DiscordPipeObservation {
        if (!WindowsDiscordProbes.isWindows) return DiscordPipeObservation(emptyList(), complete = true)
        val out = ArrayList<String>()
        var complete = true
        try {
            val data = Memory(592)
            data.clear()
            val handle = DiscordKernel32Find.INSTANCE.FindFirstFileW("\\\\.\\pipe\\discord-ipc-*", data)
            val raw = handle?.let { Pointer.nativeValue(it) } ?: 0L
            if (handle == null || raw == 0L || raw == -1L) {
                val error = Native.getLastError()
                val emptyIsComplete = error == 2 || error == 18 // ERROR_FILE_NOT_FOUND / ERROR_NO_MORE_FILES
                return DiscordPipeObservation(emptyList(), complete = emptyIsComplete)
            }
            try {
                while (true) {
                    val bytes = data.getByteArray(44, 520)
                    var end = 0
                    while (end + 1 < bytes.size && !(bytes[end] == 0.toByte() && bytes[end + 1] == 0.toByte())) end += 2
                    if (end > 0) out += String(bytes, 0, end, StandardCharsets.UTF_16LE)
                    if (out.size >= 256) {
                        complete = false
                        break
                    }
                    if (DiscordKernel32Find.INSTANCE.FindNextFileW(handle, data) == 0) {
                        val error = Native.getLastError()
                        if (error != 18) complete = false // ERROR_NO_MORE_FILES is the normal end of enumeration
                        break
                    }
                }
            } finally {
                DiscordKernel32Find.INSTANCE.FindClose(handle)
            }
        } catch (_: Throwable) {
            return DiscordPipeObservation(emptyList(), complete = false)
        }
        return DiscordPipeObservation(out, complete)
    }
}
