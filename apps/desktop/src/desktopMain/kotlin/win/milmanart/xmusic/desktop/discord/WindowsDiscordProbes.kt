package win.milmanart.xmusic.desktop.discord

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Memory
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.Locale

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
    fun OpenProcess(dwDesiredAccess: Int, bInheritHandle: Int, dwProcessId: Int): Pointer?
    fun QueryFullProcessImageNameW(
        hProcess: Pointer,
        dwFlags: Int,
        lpExeName: Pointer,
        lpdwSize: IntByReference,
    ): Int

    companion object {
        val INSTANCE: DiscordKernel32Snapshot by lazy {
            Native.load("kernel32", DiscordKernel32Snapshot::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

private const val PROBE_PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
private const val PROBE_MAX_TOOLHELP_RECORDS = 4096
private val PROBE_DISCORD_CLIENT_IMAGES = setOf("discord.exe", "discordptb.exe", "discordcanary.exe")

internal fun isKnownSystemPseudoProcess(pid: Long, rawName: String): Boolean {
    if (pid <= 0L) return true
    val name = rawName.trim()
    if (name.equals("System Idle Process", ignoreCase = true)) return true
    return pid == 4L && name.equals("System", ignoreCase = true)
}

private data class ToolhelpNameSnapshot(
    val names: LinkedHashMap<Long, String>,
    val complete: Boolean,
)

/** Toolhelp basenames are available for protected processes without opening them or reading command lines. */
private fun toolhelpProcessNames(): ToolhelpNameSnapshot? {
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
            var complete = true
            if (api.Process32FirstW(snapshot, data) == 0) return null
            while (true) {
                val pid = data.getInt(8L).toLong() and 0xFFFFFFFFL
                val bytes = data.getByteArray(nameOffset, 520)
                var end = 0
                while (end + 1 < bytes.size && !(bytes[end] == 0.toByte() && bytes[end + 1] == 0.toByte())) end += 2
                val name = if (end > 0) String(bytes, 0, end, StandardCharsets.UTF_16LE) else ""
                if (!isKnownSystemPseudoProcess(pid, name)) {
                    if (out.size >= PROBE_MAX_TOOLHELP_RECORDS) {
                        complete = false
                        break
                    }
                    out[pid] = name
                }
                if (api.Process32NextW(snapshot, data) == 0) {
                    val error = Native.getLastError()
                    if (error != 0 && error != 18) complete = false // ERROR_NO_MORE_FILES is normal completion
                    break
                }
            }
            return ToolhelpNameSnapshot(out, complete)
        } finally {
            runCatching { api.CloseHandle(snapshot) }
        }
    } catch (_: Throwable) {
        return null
    }
}

private fun queryCandidateImagePath(pid: Long): String? {
    if (!WindowsDiscordProbes.isWindows) return null
    if (pid <= 0L || pid > Int.MAX_VALUE.toLong()) return null
    try {
        val api = DiscordKernel32Snapshot.INSTANCE
        val process = api.OpenProcess(PROBE_PROCESS_QUERY_LIMITED_INFORMATION, 0, pid.toInt())
        val raw = process?.let { Pointer.nativeValue(it) } ?: 0L
        if (process == null || raw == 0L || raw == -1L) return null
        try {
            val buffer = Memory(32_768L * 2L)
            val sizeRef = IntByReference(32_768)
            if (api.QueryFullProcessImageNameW(process, 0, buffer, sizeRef) == 0) return null
            if (sizeRef.value <= 0) return null
            return buffer.getWideString(0L)
        } finally {
            runCatching { api.CloseHandle(process) }
        }
    } catch (_: Throwable) {
        return null
    }
}

/**
 * Builds the process evidence from a single Toolhelp enumeration. Only Discord-named candidates are opened
 * (PROCESS_QUERY_LIMITED_INFORMATION) to read their image pathname. Unrelated inaccessible processes stay
 * complete because their basename is known; unresolved or contradictory Discord candidates are preserved and
 * make the snapshot incomplete so automatic routing cannot silently skip them.
 */
internal fun buildDiscordProcessSnapshot(
    toolhelp: Map<Long, String>,
    maxRecords: Int,
    toolhelpComplete: Boolean,
    queryImagePath: (Long, String) -> String?,
    sessionIdForPid: (Long) -> Int?,
): DiscordProcessSnapshot {
    val out = ArrayList<DiscordProcess>()
    var complete = toolhelpComplete
    for ((pid, rawName) in toolhelp) {
        val name = rawName.trim()
        if (isKnownSystemPseudoProcess(pid, name)) continue
        if (out.size >= maxRecords) {
            complete = false
            break
        }
        val session = try {
            sessionIdForPid(pid)
        } catch (_: Throwable) {
            null
        }
        if (name.isEmpty()) {
            complete = false
            out += DiscordProcess(pid = pid, name = "", imagePath = null, sessionId = session)
            continue
        }
        val lowerName = name.lowercase(Locale.ROOT)
        if (lowerName in PROBE_DISCORD_CLIENT_IMAGES) {
            val image = try {
                queryImagePath(pid, name)?.trim()?.takeIf { it.isNotEmpty() }
            } catch (_: Throwable) {
                null
            }
            if (image == null) {
                complete = false
                out += DiscordProcess(pid = pid, name = name, imagePath = null, sessionId = session)
            } else {
                val imageBase = image.substringAfterLast('\\').substringAfterLast('/').trim().lowercase(Locale.ROOT)
                if (imageBase.isNotEmpty() && imageBase != lowerName) {
                    // Contradictory basenames are rejected rather than trusting either source blindly.
                    complete = false
                }
                out += DiscordProcess(pid = pid, name = name, imagePath = image, sessionId = session)
            }
        } else {
            out += DiscordProcess(pid = pid, name = name, imagePath = null, sessionId = session)
        }
    }
    return DiscordProcessSnapshot(out, complete)
}

/**
 * Read-only process snapshot using one Toolhelp enumeration plus direct limited-right image queries for Discord
 * candidates only. It never reads command lines, account names or OpenJDK ProcessHandle.info().
 */
class ProcessHandleDiscordProcessSource(private val maxRecords: Int = 4096) : DiscordProcessSource {
    override fun snapshot(): List<DiscordProcess> = snapshotComplete().processes

    override fun snapshotComplete(): DiscordProcessSnapshot {
        if (!WindowsDiscordProbes.isWindows) return DiscordProcessSnapshot(emptyList(), complete = true)
        val toolhelp = toolhelpProcessNames()
            ?: return DiscordProcessSnapshot(emptyList(), complete = false)
        return buildDiscordProcessSnapshot(
            toolhelp = toolhelp.names,
            maxRecords = maxRecords,
            toolhelpComplete = toolhelp.complete,
            queryImagePath = { pid, _ -> queryCandidateImagePath(pid) },
            sessionIdForPid = { pid ->
                if (pid in 1..Int.MAX_VALUE.toLong()) discordSessionIdForPid(pid.toInt()) else null
            },
        )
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
