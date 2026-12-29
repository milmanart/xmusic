package win.milmanart.xmusic.desktop.discord

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.util.concurrent.atomic.AtomicBoolean

/** One opened local Discord IPC pipe. Calls block no longer than the supplied timeout budget. */
interface DiscordRpcConnection : AutoCloseable {
    val pipeIndex: Int

    /** PID of the pipe server from GetNamedPipeServerProcessId, or null when unavailable. */
    fun serverProcessId(): Long?

    fun writeAll(data: ByteArray, timeoutMs: Int)

    fun readExact(count: Int, timeoutMs: Int): ByteArray

    override fun close()
}

/** Opens exactly one selected pipe. Implementations must never enumerate, probe or cycle candidates. */
interface DiscordRpcTransport {
    fun open(pipeIndex: Int): DiscordRpcConnection
}

data class DiscordPeerIdentity(
    val pid: Long,
    val executablePath: String?,
    val sessionId: Int?,
    val startEpochMs: Long?,
)

/** Read-only process identity lookup used after GetNamedPipeServerProcessId; tests inject a fake. */
interface DiscordPeerSource {
    fun currentSessionId(): Int?
    fun lookup(pid: Long): DiscordPeerIdentity?
}

enum class DiscordPeerRejection { UNKNOWN, IMAGE, SESSION, HOST, INCARNATION, SELF }

sealed interface DiscordPeerVerification {
    data class Approved(val identity: DiscordPeerIdentity) : DiscordPeerVerification
    data class Rejected(val reason: DiscordPeerRejection) : DiscordPeerVerification
}

/**
 * Peer policy: approved Discord executable basename and drive path, same logon session, known process
 * incarnation (start time) and, when a host was selected, containment under that host's install path.
 */
object DiscordPeerPolicy {
    private val APPROVED_NAMES = setOf("discord.exe", "discordptb.exe", "discordcanary.exe")

    fun verify(
        identity: DiscordPeerIdentity?,
        currentSessionId: Int?,
        selectedHostInstallPath: String?,
        selfPid: Long,
    ): DiscordPeerVerification {
        if (identity == null) return DiscordPeerVerification.Rejected(DiscordPeerRejection.UNKNOWN)
        if (identity.pid <= 0L) return DiscordPeerVerification.Rejected(DiscordPeerRejection.UNKNOWN)
        if (identity.pid == selfPid) return DiscordPeerVerification.Rejected(DiscordPeerRejection.SELF)
        val rawPath = identity.executablePath?.trim().orEmpty()
        if (rawPath.isEmpty()) return DiscordPeerVerification.Rejected(DiscordPeerRejection.UNKNOWN)
        val normalized = normalizeImagePath(rawPath)
            ?: return DiscordPeerVerification.Rejected(DiscordPeerRejection.IMAGE)
        val baseName = normalized.substringAfterLast('\\').lowercase()
        if (baseName !in APPROVED_NAMES) return DiscordPeerVerification.Rejected(DiscordPeerRejection.IMAGE)
        if (normalized.split('\\').any { it == ".." }) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.IMAGE)
        }
        if (selectedHostInstallPath != null) {
            val hostRoot = normalizeImagePath(selectedHostInstallPath)
                ?: return DiscordPeerVerification.Rejected(DiscordPeerRejection.HOST)
            if (!isSameOrDescendant(normalized, hostRoot)) {
                return DiscordPeerVerification.Rejected(DiscordPeerRejection.HOST)
            }
        }
        if (currentSessionId == null || identity.sessionId == null || identity.sessionId != currentSessionId) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.SESSION)
        }
        val start = identity.startEpochMs
        if (start == null || start <= 0L) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.INCARNATION)
        }
        return DiscordPeerVerification.Approved(identity)
    }

    fun sameIncarnation(first: DiscordPeerIdentity, second: DiscordPeerIdentity): Boolean {
        if (first.pid != second.pid || first.pid <= 0L) return false
        if (first.startEpochMs == null || second.startEpochMs == null) return false
        if (first.startEpochMs != second.startEpochMs) return false
        if (first.sessionId == null || second.sessionId == null || first.sessionId != second.sessionId) return false
        val firstPath = first.executablePath?.let { normalizeImagePath(it) } ?: return false
        val secondPath = second.executablePath?.let { normalizeImagePath(it) } ?: return false
        return firstPath == secondPath
    }

    internal fun normalizeImagePath(raw: String): String? {
        var text = raw.trim()
        if (text.isEmpty() || text.any { it == '\u0000' || it == '\n' || it == '\r' }) return null
        if (text.startsWith("\\\\?\\")) text = text.removePrefix("\\\\?\\")
        text = text.replace('/', '\\')
        val colon = text.indexOf(':')
        if (colon != 1 || text.length < 4) return null
        val drive = text[0]
        if (!drive.isLetter()) return null
        if (text[1] != ':' || text[2] != '\\') return null
        if (text.indexOf(':', 2) >= 0) return null
        if (text.length > 4096) return null
        return text.trimEnd('\\').lowercase()
    }

    private fun isSameOrDescendant(path: String, root: String): Boolean {
        if (path == root) return true
        val prefix = if (root.endsWith('\\')) root else root + "\\"
        return path.startsWith(prefix)
    }
}

/** Pure pipe selection: exact discovered index, or lowest index only when automatic routing is allowed. */
sealed interface DiscordRpcPipeSelection {
    data class Selected(val index: Int) : DiscordRpcPipeSelection
    data object Choose : DiscordRpcPipeSelection
    data object None : DiscordRpcPipeSelection
}

object DiscordRpcPipeSelector {
    fun select(
        discovered: List<Int>,
        selectedIndex: Int?,
        automaticRoutingConfirmed: Boolean,
    ): DiscordRpcPipeSelection {
        val sorted = discovered.filter { it in 0..999 }.distinct().sorted()
        if (sorted.isEmpty()) return DiscordRpcPipeSelection.None
        if (selectedIndex != null) {
            if (selectedIndex !in 0..999) return DiscordRpcPipeSelection.None
            return if (selectedIndex in sorted) DiscordRpcPipeSelection.Selected(selectedIndex) else DiscordRpcPipeSelection.None
        }
        if (sorted.size > 1 && !automaticRoutingConfirmed) return DiscordRpcPipeSelection.Choose
        return DiscordRpcPipeSelection.Selected(sorted.first())
    }
}

private interface DiscordIpcKernel32 : StdCallLibrary {
    fun CreateFileW(
        lpFileName: WString,
        dwDesiredAccess: Int,
        dwShareMode: Int,
        lpSecurityAttributes: Pointer?,
        dwCreationDisposition: Int,
        dwFlagsAndAttributes: Int,
        hTemplateFile: Pointer?,
    ): Pointer?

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

    fun CreateEventW(
        lpEventAttributes: Pointer?,
        bManualReset: Int,
        bInitialState: Int,
        lpName: WString?,
    ): Pointer?

    fun WaitForSingleObject(hHandle: Pointer, dwMilliseconds: Int): Int
    fun GetOverlappedResult(
        hFile: Pointer,
        lpOverlapped: Pointer,
        lpNumberOfBytesTransferred: IntByReference,
        bWait: Int,
    ): Int

    fun CancelIoEx(hFile: Pointer, lpOverlapped: Pointer?): Int
    fun CloseHandle(hObject: Pointer): Int
    fun GetNamedPipeServerProcessId(pipe: Pointer, serverProcessId: Pointer): Int
    fun ProcessIdToSessionId(dwProcessId: Int, pSessionId: IntByReference): Int
    fun GetCurrentProcessId(): Int

    companion object {
        val INSTANCE: DiscordIpcKernel32 by lazy {
            Native.load("kernel32", DiscordIpcKernel32::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

private object DiscordIpcNative {
    val api: DiscordIpcKernel32 get() = DiscordIpcKernel32.INSTANCE
}

private const val GENERIC_READ = -2147483648 // 0x80000000
private const val GENERIC_WRITE = 0x40000000
private const val FILE_SHARE_READ = 0x1
private const val FILE_SHARE_WRITE = 0x2
private const val OPEN_EXISTING = 3
private const val FILE_FLAG_OVERLAPPED = 0x40000000

private const val ERROR_IO_PENDING = 997
private const val WAIT_OBJECT_0 = 0
private const val WAIT_TIMEOUT = 258
private const val OVERLAPPED_BYTES = 32L
private const val OVERLAPPED_EVENT_OFFSET_X64 = 24L
private const val OVERLAPPED_EVENT_OFFSET_X86 = 16L
private const val IO_CHUNK_BYTES = 64 * 1024

private class OverlappedState(val event: Pointer, val memory: Memory) : AutoCloseable {
    override fun close() {
        runCatching { DiscordIpcNative.api.CloseHandle(event) }
    }
}

private fun createOverlapped(): OverlappedState {
    val api = DiscordIpcNative.api
    val event = try {
        api.CreateEventW(null, 1, 0, null)
    } catch (_: Throwable) {
        throw DiscordRpcIoException("event")
    }
    val raw = event?.let { Pointer.nativeValue(it) } ?: 0L
    if (event == null || raw == 0L || raw == -1L) throw DiscordRpcIoException("event")
    val memory = Memory(OVERLAPPED_BYTES)
    memory.clear()
    val offset = if (Native.POINTER_SIZE == 8) OVERLAPPED_EVENT_OFFSET_X64 else OVERLAPPED_EVENT_OFFSET_X86
    memory.setPointer(offset, event)
    return OverlappedState(event, memory)
}

/**
 * Runs one overlapped ReadFile/WriteFile operation bounded by [timeoutMs]. On timeout CancelIoEx is issued and
 * the cancellation is awaited before freeing the OVERLAPPED memory.
 */
private fun runOverlapped(
    handle: Pointer,
    timeoutMs: Int,
    operation: (overlapped: Pointer, transferred: IntByReference) -> Int,
): Int {
    if (timeoutMs <= 0) throw DiscordRpcTimeoutException()
    val api = DiscordIpcNative.api
    val state = createOverlapped()
    try {
        val transferred = IntByReference(0)
        val completed = try {
            operation(state.memory, transferred)
        } catch (_: Throwable) {
            throw DiscordRpcIoException("io")
        }
        if (completed != 0) {
            val count = transferred.value
            if (count < 0) throw DiscordRpcIoException("io")
            return count
        }
        val error = Native.getLastError()
        if (error != ERROR_IO_PENDING) throw DiscordRpcIoException("io")
        val wait = try {
            api.WaitForSingleObject(state.event, timeoutMs.coerceAtLeast(1))
        } catch (_: Throwable) {
            throw DiscordRpcIoException("wait")
        }
        if (wait == WAIT_TIMEOUT) {
            runCatching { api.CancelIoEx(handle, state.memory) }
            val ignored = IntByReference(0)
            runCatching { api.GetOverlappedResult(handle, state.memory, ignored, 1) }
            throw DiscordRpcTimeoutException()
        }
        if (wait != WAIT_OBJECT_0) {
            runCatching { api.CancelIoEx(handle, state.memory) }
            val ignored = IntByReference(0)
            runCatching { api.GetOverlappedResult(handle, state.memory, ignored, 1) }
            throw DiscordRpcIoException("wait")
        }
        val result = try {
            api.GetOverlappedResult(handle, state.memory, transferred, 0)
        } catch (_: Throwable) {
            throw DiscordRpcIoException("result")
        }
        if (result == 0) throw DiscordRpcIoException("result")
        val count = transferred.value
        if (count < 0) throw DiscordRpcIoException("io")
        return count
    } finally {
        state.close()
    }
}

private fun remainingTimeoutMs(deadlineNanos: Long): Int {
    val remainingNanos = deadlineNanos - System.nanoTime()
    if (remainingNanos <= 0L) throw DiscordRpcTimeoutException()
    val millis = (remainingNanos + 999_999L) / 1_000_000L
    return millis.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
}

private class WindowsNamedPipeConnection(
    override val pipeIndex: Int,
    private val handle: Pointer,
) : DiscordRpcConnection {
    private val closed = AtomicBoolean(false)

    override fun serverProcessId(): Long? {
        if (closed.get()) return null
        return try {
            val buffer = Memory(Native.POINTER_SIZE.toLong())
            buffer.clear()
            val ok = DiscordIpcNative.api.GetNamedPipeServerProcessId(handle, buffer)
            if (ok == 0) return null
            val pid = if (Native.POINTER_SIZE == 8) buffer.getLong(0L) else buffer.getInt(0L).toLong() and 0xFFFFFFFFL
            pid.takeIf { it > 0L }
        } catch (_: Throwable) {
            null
        }
    }

    override fun writeAll(data: ByteArray, timeoutMs: Int) {
        if (closed.get()) throw DiscordRpcIoException("closed")
        if (data.isEmpty()) return
        if (timeoutMs <= 0) throw DiscordRpcTimeoutException()
        val api = DiscordIpcNative.api
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        var offset = 0
        while (offset < data.size) {
            val remaining = remainingTimeoutMs(deadlineNanos)
            val chunk = minOf(data.size - offset, IO_CHUNK_BYTES)
            val buffer = Memory(chunk.toLong())
            buffer.write(0L, data, offset, chunk)
            val written = runOverlapped(handle, remaining) { overlapped, transferred ->
                api.WriteFile(handle, buffer, chunk, transferred, overlapped)
            }
            if (written <= 0 || written > chunk) throw DiscordRpcIoException("write")
            offset += written
        }
    }

    override fun readExact(count: Int, timeoutMs: Int): ByteArray {
        if (closed.get()) throw DiscordRpcIoException("closed")
        if (count < 0 || count > DiscordRpcProtocol.MAX_FRAME_BYTES) throw DiscordRpcIoException("size")
        if (count == 0) return ByteArray(0)
        if (timeoutMs <= 0) throw DiscordRpcTimeoutException()
        val api = DiscordIpcNative.api
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val remaining = remainingTimeoutMs(deadlineNanos)
            val chunk = minOf(count - offset, IO_CHUNK_BYTES)
            val buffer = Memory(chunk.toLong())
            val read = runOverlapped(handle, remaining) { overlapped, transferred ->
                api.ReadFile(handle, buffer, chunk, transferred, overlapped)
            }
            if (read <= 0 || read > chunk) throw DiscordRpcIoException("eof")
            buffer.read(0L, out, offset, read)
            offset += read
        }
        return out
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { DiscordIpcNative.api.CancelIoEx(handle, null) }
        runCatching { DiscordIpcNative.api.CloseHandle(handle) }
    }
}

/** Opens only `\\.\pipe\discord-ipc-<index>` for a previously discovered index (0..999). */
class WindowsNamedPipeTransport : DiscordRpcTransport {
    override fun open(pipeIndex: Int): DiscordRpcConnection {
        if (pipeIndex !in 0..999) throw DiscordRpcIoException("index")
        if (!WindowsDiscordProbes.isWindows) throw DiscordRpcIoException("unsupported")
        val path = "\\\\.\\pipe\\discord-ipc-$pipeIndex"
        val pointer = try {
            DiscordIpcNative.api.CreateFileW(
                WString(path),
                GENERIC_READ or GENERIC_WRITE,
                FILE_SHARE_READ or FILE_SHARE_WRITE,
                null,
                OPEN_EXISTING,
                FILE_FLAG_OVERLAPPED,
                null,
            )
        } catch (_: Throwable) {
            throw DiscordRpcIoException("open")
        }
        val raw = pointer?.let { Pointer.nativeValue(it) } ?: 0L
        if (pointer == null || raw == 0L || raw == -1L) throw DiscordRpcIoException("open")
        return WindowsNamedPipeConnection(pipeIndex, pointer)
    }
}

private fun sessionIdForPid(pid: Int): Int? {
    if (!WindowsDiscordProbes.isWindows) return null
    return try {
        val ref = IntByReference(0)
        val ok = DiscordIpcNative.api.ProcessIdToSessionId(pid, ref)
        if (ok != 0) ref.value else null
    } catch (_: Throwable) {
        null
    }
}

/** Read-only peer identity lookup using ProcessHandle and ProcessIdToSessionId; never reads arguments/tokens. */
object WindowsDiscordPeerSource : DiscordPeerSource {
    override fun currentSessionId(): Int? {
        if (!WindowsDiscordProbes.isWindows) return null
        return try {
            sessionIdForPid(DiscordIpcNative.api.GetCurrentProcessId())
        } catch (_: Throwable) {
            null
        }
    }

    override fun lookup(pid: Long): DiscordPeerIdentity? {
        if (!WindowsDiscordProbes.isWindows) return null
        if (pid <= 0L || pid > Int.MAX_VALUE.toLong()) return null
        val handle = try {
            ProcessHandle.of(pid).orElse(null)
        } catch (_: Throwable) {
            null
        } ?: return null
        val info = try {
            handle.info()
        } catch (_: Throwable) {
            return null
        }
        val path = try {
            info.command().orElse(null)
        } catch (_: Throwable) {
            null
        }
        val start = try {
            info.startInstant().orElse(null)?.toEpochMilli()
        } catch (_: Throwable) {
            null
        }
        return DiscordPeerIdentity(
            pid = pid,
            executablePath = path,
            sessionId = sessionIdForPid(pid.toInt()),
            startEpochMs = start,
        )
    }
}
