package win.milmanart.xmusic.desktop.discord

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.ptr.PointerByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One opened local Discord IPC pipe. Calls block no longer than the supplied timeout budget. */
interface DiscordRpcConnection : AutoCloseable {
    val pipeIndex: Int

    /** PID of the pipe server from GetNamedPipeServerProcessId, or null when unavailable. */
    fun serverProcessId(): Long?

    fun writeAll(data: ByteArray, timeoutMs: Int)

    fun readExact(count: Int, timeoutMs: Int): ByteArray

    /** Reads 1..maxBytes in one bounded operation; returns an empty array on timeout/cancel. */
    fun readSome(maxBytes: Int, timeoutMs: Int): ByteArray

    /** Cancels a currently pending read/write without closing the pipe handle. */
    fun cancelPendingIo()

    override fun close()
}

/** Opens exactly one selected pipe. Implementations must never enumerate, probe or cycle candidates. */
interface DiscordRpcTransport {
    fun open(pipeIndex: Int): DiscordRpcConnection
}

enum class DiscordImageTrust { AUTHENTICODE_SIGNED }

data class DiscordPeerIdentity(
    val pid: Long,
    val executablePath: String?,
    val sessionId: Int?,
    val startEpochMs: Long?,
    val verifiedInstallRoot: String? = null,
    val imageTrust: DiscordImageTrust? = null,
)

/** Read-only process identity lookup used after GetNamedPipeServerProcessId; tests inject a fake. */
interface DiscordPeerSource {
    fun currentSessionId(): Int?
    fun lookup(pid: Long): DiscordPeerIdentity?
}

enum class DiscordPeerRejection { UNKNOWN, IMAGE, TRUST, SESSION, HOST, INCARNATION, SELF }

sealed interface DiscordPeerVerification {
    data class Approved(val identity: DiscordPeerIdentity) : DiscordPeerVerification
    data class Rejected(val reason: DiscordPeerRejection) : DiscordPeerVerification
}

/**
 * Peer policy: approved Discord installation layout, verified executable trust, same logon session, known
 * process incarnation (start time) and, when a host was selected, containment under that host's install path.
 * The identity must be bound to the pipe server PID and incarnation by the caller.
 */
object DiscordPeerPolicy {
    private val APPROVED_NAMES = setOf("discord.exe", "discordptb.exe", "discordcanary.exe")
    private val ELECTRON_LAYOUT = Regex(
        "^(.*\\\\appdata\\\\local\\\\(discord|discordptb|discordcanary)\\\\app-[0-9]+(?:\\.[0-9]+)*)\\\\(discord|discordptb|discordcanary)\\.exe$",
    )
    private val PHOENIX_LAYOUT = Regex(
        "^(.*\\\\appdata\\\\local\\\\(?:phoenix-[a-z0-9._-]+|discordphoenix\\\\app))\\\\(discord)\\.exe$",
    )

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
        val baseName = normalized.substringAfterLast('\\')
        if (baseName !in APPROVED_NAMES) return DiscordPeerVerification.Rejected(DiscordPeerRejection.IMAGE)
        if (normalized.split('\\').any { it == ".." }) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.IMAGE)
        }
        val layoutRoot = layoutInstallRoot(normalized)
            ?: return DiscordPeerVerification.Rejected(DiscordPeerRejection.IMAGE)
        val verifiedRoot = identity.verifiedInstallRoot?.let { normalizeImagePath(it) }
            ?: return DiscordPeerVerification.Rejected(DiscordPeerRejection.TRUST)
        if (verifiedRoot != layoutRoot) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.TRUST)
        }
        if (identity.imageTrust != DiscordImageTrust.AUTHENTICODE_SIGNED) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.TRUST)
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
        if (first.imageTrust == null || first.imageTrust != second.imageTrust) return false
        val firstRoot = first.verifiedInstallRoot?.let { normalizeImagePath(it) } ?: return false
        val secondRoot = second.verifiedInstallRoot?.let { normalizeImagePath(it) } ?: return false
        if (firstRoot != secondRoot) return false
        val firstPath = first.executablePath?.let { normalizeImagePath(it) } ?: return false
        val secondPath = second.executablePath?.let { normalizeImagePath(it) } ?: return false
        return firstPath == secondPath
    }

    internal fun layoutInstallRoot(normalizedPath: String): String? {
        val electron = ELECTRON_LAYOUT.matchEntire(normalizedPath)
        if (electron != null) {
            val dirChannel = electron.groupValues[2]
            val exeChannel = electron.groupValues[3]
            if (dirChannel != exeChannel) return null
            return electron.groupValues[1]
        }
        val phoenix = PHOENIX_LAYOUT.matchEntire(normalizedPath)
        if (phoenix != null) return phoenix.groupValues[1]
        return null
    }

    internal fun isElectronLayout(normalizedPath: String): Boolean = ELECTRON_LAYOUT.matches(normalizedPath)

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

/** Pure pipe selection: exact discovered index, or lowest index only when automatic routing is unambiguous. */
sealed interface DiscordRpcPipeSelection {
    data class Selected(val index: Int) : DiscordRpcPipeSelection
    data object Choose : DiscordRpcPipeSelection
    data object None : DiscordRpcPipeSelection
}

object DiscordRpcPipeSelector {
    /**
     * [runningClientCount] is null when process evidence is unavailable; [truncated] marks an incomplete pipe
     * scan. Either condition blocks automatic routing and requires an explicit selection.
     */
    fun select(
        discovered: List<Int>,
        selectedIndex: Int?,
        automaticRoutingConfirmed: Boolean,
        truncated: Boolean = false,
        runningClientCount: Int? = 0,
    ): DiscordRpcPipeSelection {
        val sorted = discovered.filter { it in 0..999 }.distinct().sorted()
        if (sorted.isEmpty()) return DiscordRpcPipeSelection.None
        if (selectedIndex != null) {
            if (selectedIndex !in 0..999) return DiscordRpcPipeSelection.None
            return if (selectedIndex in sorted) DiscordRpcPipeSelection.Selected(selectedIndex) else DiscordRpcPipeSelection.None
        }
        if (truncated) return DiscordRpcPipeSelection.Choose
        if (runningClientCount == null) return DiscordRpcPipeSelection.Choose
        if (runningClientCount > 1) return DiscordRpcPipeSelection.Choose
        if (sorted.size > 1 && !automaticRoutingConfirmed) return DiscordRpcPipeSelection.Choose
        return DiscordRpcPipeSelection.Selected(sorted.first())
    }
}

/**
 * Verifies executable bytes, vendor metadata and cache-only Authenticode trust for the local Discord image.
 * Each call revalidates the current file so replacement cannot reuse stale trust.
 */
internal object WindowsDiscordImageVerifier {
    data class Verified(val installRoot: String, val trust: DiscordImageTrust)

    private val fileSystem = RealDiscordFileSystem()

    /** Evaluates the current image on disk without caching so file replacement cannot reuse stale trust. */
    fun verify(rawPath: String?): Verified? {
        if (!WindowsDiscordProbes.isWindows) return null
        val trimmed = rawPath?.trim().orEmpty()
        val raw = if (trimmed.startsWith("\\\\?\\")) trimmed.removePrefix("\\\\?\\") else trimmed
        if (raw.isEmpty() || DiscordPathSafety.isDisallowedPathForm(raw)) return null
        val normalized = DiscordPeerPolicy.normalizeImagePath(raw) ?: return null
        val requiresAsar = DiscordPeerPolicy.isElectronLayout(normalized)
        val layoutRoot = DiscordPeerPolicy.layoutInstallRoot(normalized) ?: return null
        val local = currentLocalAppData() ?: return null
        if (!normalized.startsWith(local + "\\")) return null
        val path = try {
            Paths.get(raw)
        } catch (_: Throwable) {
            return null
        }
        val size = try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null
            Files.size(path)
        } catch (_: Throwable) {
            return null
        }
        return verifyUncached(raw, path, layoutRoot, requiresAsar, size)
    }

    private fun verifyUncached(
        raw: String,
        path: Path,
        layoutRoot: String,
        requiresAsar: Boolean,
        size: Long,
    ): Verified? {
        try {
            if (size < 256L || size > 512L * 1024L * 1024L) return null
            if (DiscordPathSafety.isDisallowedPathForm(raw)) return null
            if (fileSystem.hasReparsePoint(path)) return null
            if (requiresAsar) {
                val asar = path.parent?.resolve("resources")?.resolve("app.asar") ?: return null
                if (!fileSystem.isRegularFile(asar) || fileSystem.hasReparsePoint(asar)) return null
            }
            if (!isPeExecutable(path, size)) return null
            val (company, product) = readVersionStrings(raw) ?: return null
            val vendor = ((company ?: "") + " " + (product ?: "")).lowercase(Locale.ROOT)
            if (!vendor.contains("discord")) return null
            if (!isAuthenticodeTrusted(raw)) return null
            return Verified(layoutRoot, DiscordImageTrust.AUTHENTICODE_SIGNED)
        } catch (_: Throwable) {
            return null
        }
    }

    private fun currentLocalAppData(): String? {
        val raw = System.getenv("LOCALAPPDATA")?.trim().orEmpty().ifEmpty {
            Paths.get(System.getProperty("user.home").orEmpty(), "AppData", "Local").toString()
        }
        return DiscordPeerPolicy.normalizeImagePath(raw)
    }

    private fun isPeExecutable(path: Path, fileSize: Long): Boolean {
        val readLen = minOf(fileSize, 65_536L).toInt()
        if (readLen < 64) return false
        val bytes = ByteArray(readLen)
        try {
            Files.newInputStream(path).use { input ->
                var offset = 0
                while (offset < readLen) {
                    val n = input.read(bytes, offset, readLen - offset)
                    if (n <= 0) return false
                    offset += n
                }
            }
        } catch (_: Throwable) {
            return false
        }
        if (bytes[0] != 'M'.code.toByte() || bytes[1] != 'Z'.code.toByte()) return false
        val peOffset = readIntLe32(bytes, 0x3C)
        if (peOffset < 0x40 || peOffset > readLen - 24) return false
        if (bytes[peOffset] != 'P'.code.toByte() || bytes[peOffset + 1] != 'E'.code.toByte() ||
            bytes[peOffset + 2] != 0.toByte() || bytes[peOffset + 3] != 0.toByte()
        ) {
            return false
        }
        val machine = (bytes[peOffset + 4].toInt() and 0xFF) or ((bytes[peOffset + 5].toInt() and 0xFF) shl 8)
        if (machine != 0x8664 && machine != 0x014C) return false
        val optionalMagic = (bytes[peOffset + 24].toInt() and 0xFF) or
            ((bytes[peOffset + 25].toInt() and 0xFF) shl 8)
        return optionalMagic == 0x20B || optionalMagic == 0x10B
    }

    private fun readIntLe32(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun readVersionStrings(path: String): Pair<String?, String?>? {
        if (!WindowsDiscordProbes.isWindows) return null
        return try {
            val api = DiscordVersionApi.INSTANCE
            val handle = IntByReference(0)
            val size = api.GetFileVersionInfoSizeW(WString(path), handle)
            if (size <= 0 || size > 4 * 1024 * 1024) return null
            val data = Memory(size.toLong())
            try {
                if (api.GetFileVersionInfoW(WString(path), 0, size, data) == 0) return null
                val translations = ArrayList<String>()
                val ptrRef = PointerByReference()
                val lenRef = IntByReference()
                if (api.VerQueryValueW(data, WString("\\VarFileInfo\\Translation"), ptrRef, lenRef) != 0) {
                    val pointer = ptrRef.value
                    val byteCount = lenRef.value
                    if (pointer != null && byteCount >= 4) {
                        var offset = 0
                        while (offset + 4 <= byteCount && translations.size < 4) {
                            val lang = pointer.getShort(offset.toLong()).toInt() and 0xFFFF
                            val codePage = pointer.getShort((offset + 2).toLong()).toInt() and 0xFFFF
                            translations += lang.toString(16).padStart(4, '0') +
                                codePage.toString(16).padStart(4, '0')
                            offset += 4
                        }
                    }
                }
                if (translations.isEmpty()) translations += "040904b0"
                var company: String? = null
                var product: String? = null
                for (translation in translations) {
                    if (company == null) company = queryVersionString(api, data, translation, "CompanyName")
                    if (product == null) product = queryVersionString(api, data, translation, "ProductName")
                    if (company != null && product != null) break
                }
                company to product
            } finally {
                releaseMemory(data)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryVersionString(
        api: DiscordVersionApi,
        block: Pointer,
        translation: String,
        name: String,
    ): String? {
        return try {
            val ptrRef = PointerByReference()
            val lenRef = IntByReference()
            val ok = api.VerQueryValueW(block, WString("\\StringFileInfo\\$translation\\$name"), ptrRef, lenRef)
            if (ok == 0 || lenRef.value <= 0) return null
            val pointer = ptrRef.value ?: return null
            pointer.getWideString(0L)
        } catch (_: Throwable) {
            null
        }
    }

    private fun isAuthenticodeTrusted(path: String): Boolean {
        if (!WindowsDiscordProbes.isWindows) return false
        val encoded = (path + "\u0000").toByteArray(StandardCharsets.UTF_16LE)
        val pathMemory = Memory(encoded.size.toLong())
        val actionId = Memory(16L)
        return try {
            pathMemory.write(0L, encoded, 0, encoded.size)
            val fileInfo = WinTrustFileInfo()
            fileInfo.pcwszFilePath = pathMemory
            fileInfo.write()
            val data = WinTrustData()
            data.dwUIChoice = WTD_UI_NONE
            data.fdwRevocationChecks = WTD_REVOKE_NONE
            data.dwUnionChoice = WTD_CHOICE_FILE
            data.pFile = fileInfo.pointer
            data.dwStateAction = WTD_STATEACTION_VERIFY
            data.dwProvFlags = WTD_CACHE_ONLY_URL_RETRIEVAL or WTD_REVOCATION_CHECK_NONE
            data.write()
            actionId.setInt(0L, 0x00AAC56B)
            actionId.setShort(4L, 0xCD44.toShort())
            actionId.setShort(6L, 0x11D0.toShort())
            actionId.setByte(8L, 0x8C.toByte())
            actionId.setByte(9L, 0xC2.toByte())
            actionId.setByte(10L, 0x00.toByte())
            actionId.setByte(11L, 0xC0.toByte())
            actionId.setByte(12L, 0x4F.toByte())
            actionId.setByte(13L, 0xC2.toByte())
            actionId.setByte(14L, 0x95.toByte())
            actionId.setByte(15L, 0xEE.toByte())
            val api = DiscordWinTrustApi.INSTANCE
            val result = api.WinVerifyTrust(null, actionId, data.pointer)
            runCatching {
                data.read()
                data.dwStateAction = WTD_STATEACTION_CLOSE
                data.write()
                api.WinVerifyTrust(null, actionId, data.pointer)
            }
            result == 0
        } catch (_: Throwable) {
            false
        } finally {
            releaseMemory(pathMemory)
            releaseMemory(actionId)
        }
    }
}

@Structure.FieldOrder("cbStruct", "pcwszFilePath", "hFile", "pgKnownSubject")
internal class WinTrustFileInfo : Structure() {
    @JvmField var cbStruct: Int = 0
    @JvmField var pcwszFilePath: Pointer? = null
    @JvmField var hFile: Pointer? = null
    @JvmField var pgKnownSubject: Pointer? = null

    init {
        cbStruct = size()
    }
}

@Structure.FieldOrder(
    "cbStruct",
    "pPolicyCallbackData",
    "pSIPClientData",
    "dwUIChoice",
    "fdwRevocationChecks",
    "dwUnionChoice",
    "pFile",
    "dwStateAction",
    "hWVTStateData",
    "pwszURLReference",
    "dwProvFlags",
    "dwUIContext",
    "pSignatureSettings",
)
internal class WinTrustData : Structure() {
    @JvmField var cbStruct: Int = 0
    @JvmField var pPolicyCallbackData: Pointer? = null
    @JvmField var pSIPClientData: Pointer? = null
    @JvmField var dwUIChoice: Int = 0
    @JvmField var fdwRevocationChecks: Int = 0
    @JvmField var dwUnionChoice: Int = 0
    @JvmField var pFile: Pointer? = null
    @JvmField var dwStateAction: Int = 0
    @JvmField var hWVTStateData: Pointer? = null
    @JvmField var pwszURLReference: Pointer? = null
    @JvmField var dwProvFlags: Int = 0
    @JvmField var dwUIContext: Int = 0
    @JvmField var pSignatureSettings: Pointer? = null

    init {
        cbStruct = size()
    }
}

private const val WTD_UI_NONE = 2
private const val WTD_REVOKE_NONE = 0
private const val WTD_CHOICE_FILE = 1
private const val WTD_STATEACTION_VERIFY = 1
private const val WTD_STATEACTION_CLOSE = 2
private const val WTD_REVOCATION_CHECK_NONE = 0x10
private const val WTD_CACHE_ONLY_URL_RETRIEVAL = 0x1000

private interface DiscordVersionApi : StdCallLibrary {
    fun GetFileVersionInfoSizeW(lptstrFilename: WString, lpdwHandle: IntByReference): Int
    fun GetFileVersionInfoW(lptstrFilename: WString, dwHandle: Int, dwLen: Int, lpData: Pointer): Int
    fun VerQueryValueW(pBlock: Pointer, lpSubBlock: WString, lplpBuffer: PointerByReference, puLen: IntByReference): Int

    companion object {
        val INSTANCE: DiscordVersionApi by lazy {
            Native.load("version", DiscordVersionApi::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

private interface DiscordWinTrustApi : StdCallLibrary {
    fun WinVerifyTrust(hwnd: Pointer?, pgActionID: Pointer, pWVTData: Pointer): Int

    companion object {
        val INSTANCE: DiscordWinTrustApi by lazy {
            Native.load("wintrust", DiscordWinTrustApi::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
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

    fun ResetEvent(hEvent: Pointer): Int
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
private const val SECURITY_SQOS_PRESENT = 0x00100000
private const val SECURITY_IDENTIFICATION = 0x00010000

private const val ERROR_IO_PENDING = 997
private const val WAIT_OBJECT_0 = 0
private const val WAIT_TIMEOUT = 258
private const val OVERLAPPED_BYTES = 32L
private const val OVERLAPPED_EVENT_OFFSET_X64 = 24L
private const val OVERLAPPED_EVENT_OFFSET_X86 = 16L
private const val IO_CHUNK_BYTES = 64 * 1024
private const val CANCEL_COMPLETION_WAIT_MS = 1_000
private val TEST_PIPE_NAME = Regex("^xmusic-test-ipc-[A-Za-z0-9._-]{1,96}$")

/** Explicitly releases a JNA native allocation when the runtime exposes Memory.close()/dispose(). */
private fun releaseMemory(memory: Memory) {
    try {
        Memory::class.java.getMethod("close").invoke(memory)
        return
    } catch (_: Throwable) {
        // Try the older explicit dispose hook below.
    }
    try {
        val dispose = Memory::class.java.getDeclaredMethod("dispose")
        dispose.isAccessible = true
        dispose.invoke(memory)
    } catch (_: Throwable) {
        // Last-resort cleaner-based reclamation on runtimes without either hook.
    }
}

private class OwnedMemory(val memory: Memory) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (released.compareAndSet(false, true)) releaseMemory(memory)
    }
}

private class OverlappedState(val event: Pointer, val memory: Memory) : AutoCloseable {
    private val released = AtomicBoolean(false)

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        runCatching { DiscordIpcNative.api.CloseHandle(event) }
        releaseMemory(memory)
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

private class IoWorkspace : AutoCloseable {
    val readBuffer = OwnedMemory(Memory(IO_CHUNK_BYTES.toLong()))
    val writeBuffer = OwnedMemory(Memory(IO_CHUNK_BYTES.toLong()))
    val overlapped = createOverlapped()
    private val released = AtomicBoolean(false)

    val eventHandle: Pointer get() = overlapped.event

    override fun close() {
        if (!released.compareAndSet(false, true)) return
        runCatching { overlapped.close() }
        runCatching { readBuffer.close() }
        runCatching { writeBuffer.close() }
    }
}

private data class AbandonedIoWorkspace(val workspace: IoWorkspace, val event: Pointer)

/** Retains cancellation-unconfirmed workspaces until their completion event is observed. */
private object AbandonedIoResources {
    private val retained = ArrayList<AbandonedIoWorkspace>()

    @Synchronized
    fun retain(workspace: IoWorkspace) {
        val iterator = retained.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next()
            val signaled = try {
                DiscordIpcNative.api.WaitForSingleObject(item.event, 0) == WAIT_OBJECT_0
            } catch (_: Throwable) {
                false
            }
            if (signaled) {
                runCatching { item.workspace.close() }
                iterator.remove()
            }
        }
        retained.add(AbandonedIoWorkspace(workspace, workspace.eventHandle))
    }
}

/**
 * Issues CancelIoEx and waits a strict bounded time for completion. Returns true when completion is
 * established; otherwise [onAbandon] retains the workspace (and its overlapped/buffers) without freeing it.
 */
private fun awaitCancelledCompletion(
    api: DiscordIpcKernel32,
    handle: Pointer,
    state: OverlappedState,
    onAbandon: () -> Unit,
): Boolean {
    val signaled = try {
        api.WaitForSingleObject(state.event, CANCEL_COMPLETION_WAIT_MS)
    } catch (_: Throwable) {
        WAIT_TIMEOUT
    }
    if (signaled != WAIT_OBJECT_0) {
        onAbandon()
        return false
    }
    val retired = IntByReference(0)
    runCatching { api.GetOverlappedResult(handle, state.memory, retired, 0) }
    return true
}

/**
 * Runs one overlapped ReadFile/WriteFile operation bounded by [timeoutMs]. Cancellation completion is awaited
 * bounded; if completion cannot be established, the workspace is retained and never freed early.
 */
private fun runOverlapped(
    handle: Pointer,
    workspace: IoWorkspace,
    timeoutMs: Int,
    onAbandon: () -> Unit,
    operation: (overlapped: Pointer, transferred: IntByReference) -> Int,
): Int {
    if (timeoutMs <= 0) throw DiscordRpcTimeoutException()
    val api = DiscordIpcNative.api
    val state = workspace.overlapped
    val eventOffset = if (Native.POINTER_SIZE == 8) OVERLAPPED_EVENT_OFFSET_X64 else OVERLAPPED_EVENT_OFFSET_X86
    state.memory.clear()
    state.memory.setPointer(eventOffset, state.event)
    try {
        api.ResetEvent(state.event)
    } catch (_: Throwable) {
        throw DiscordRpcIoException("event")
    }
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
        runCatching { api.CancelIoEx(handle, state.memory) }
        awaitCancelledCompletion(api, handle, state, onAbandon)
        throw DiscordRpcIoException("wait")
    }
    if (wait == WAIT_OBJECT_0) {
        val result = try {
            api.GetOverlappedResult(handle, state.memory, transferred, 0)
        } catch (_: Throwable) {
            throw DiscordRpcIoException("result")
        }
        if (result == 0) throw DiscordRpcIoException("result")
        val count = transferred.value
        if (count < 0) throw DiscordRpcIoException("io")
        return count
    }
    runCatching { api.CancelIoEx(handle, state.memory) }
    val established = awaitCancelledCompletion(api, handle, state, onAbandon)
    if (established) {
        val retired = IntByReference(0)
        val result = try {
            api.GetOverlappedResult(handle, state.memory, retired, 0)
        } catch (_: Throwable) {
            0
        }
        if (result != 0 && retired.value > 0) return retired.value
    }
    if (wait == WAIT_TIMEOUT) throw DiscordRpcTimeoutException()
    throw DiscordRpcIoException("wait")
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
    private val cancelGeneration = AtomicLong(0L)
    private val activeOperations = AtomicInteger(0)
    private val workspaceLock = Any()
    private var workspace: IoWorkspace? = null

    override fun serverProcessId(): Long? {
        if (closed.get()) return null
        val buffer = Memory(Native.POINTER_SIZE.toLong())
        val result = try {
            buffer.clear()
            val ok = DiscordIpcNative.api.GetNamedPipeServerProcessId(handle, buffer)
            if (ok == 0) {
                null
            } else {
                val pid = if (Native.POINTER_SIZE == 8) {
                    buffer.getLong(0L)
                } else {
                    buffer.getInt(0L).toLong() and 0xFFFFFFFFL
                }
                pid.takeIf { it > 0L }
            }
        } catch (_: Throwable) {
            null
        } finally {
            releaseMemory(buffer)
        }
        return result
    }

    private fun <T> withWorkspace(block: (IoWorkspace, () -> Unit) -> T): T {
        val ws = synchronized(workspaceLock) {
            if (closed.get()) throw DiscordRpcIoException("closed")
            val existing = workspace ?: IoWorkspace().also { workspace = it }
            activeOperations.incrementAndGet()
            existing
        }
        val abandoned = AtomicBoolean(false)
        val onAbandon = {
            if (abandoned.compareAndSet(false, true)) {
                synchronized(workspaceLock) {
                    if (workspace === ws) workspace = null
                }
                AbandonedIoResources.retain(ws)
            }
        }
        try {
            return block(ws, onAbandon)
        } finally {
            val toRelease = synchronized(workspaceLock) {
                val remaining = activeOperations.decrementAndGet()
                if (!abandoned.get() && closed.get() && remaining == 0) {
                    val current = workspace
                    if (current === ws) workspace = null
                    current
                } else {
                    null
                }
            }
            toRelease?.close()
        }
    }

    override fun writeAll(data: ByteArray, timeoutMs: Int) {
        if (closed.get()) throw DiscordRpcIoException("closed")
        if (data.isEmpty()) return
        if (timeoutMs <= 0) throw DiscordRpcTimeoutException()
        val api = DiscordIpcNative.api
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        var offset = 0
        withWorkspace { ws, onAbandon ->
            while (offset < data.size) {
                val remaining = remainingTimeoutMs(deadlineNanos)
                val chunk = minOf(data.size - offset, IO_CHUNK_BYTES)
                ws.writeBuffer.memory.write(0L, data, offset, chunk)
                val written = runOverlapped(handle, ws, remaining, onAbandon) { overlapped, transferred ->
                    api.WriteFile(handle, ws.writeBuffer.memory, chunk, transferred, overlapped)
                }
                if (written <= 0 || written > chunk) throw DiscordRpcIoException("write")
                offset += written
            }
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
        withWorkspace { ws, onAbandon ->
            while (offset < count) {
                val remaining = remainingTimeoutMs(deadlineNanos)
                val chunk = minOf(count - offset, IO_CHUNK_BYTES)
                val read = runOverlapped(handle, ws, remaining, onAbandon) { overlapped, transferred ->
                    api.ReadFile(handle, ws.readBuffer.memory, chunk, transferred, overlapped)
                }
                if (read <= 0 || read > chunk) throw DiscordRpcIoException("eof")
                ws.readBuffer.memory.read(0L, out, offset, read)
                offset += read
            }
        }
        return out
    }

    override fun readSome(maxBytes: Int, timeoutMs: Int): ByteArray {
        if (closed.get()) throw DiscordRpcIoException("closed")
        if (maxBytes <= 0 || timeoutMs <= 0) return ByteArray(0)
        val limit = minOf(maxBytes, IO_CHUNK_BYTES)
        val generation = cancelGeneration.get()
        val api = DiscordIpcNative.api
        return try {
            withWorkspace { ws, onAbandon ->
                if (cancelGeneration.get() != generation) {
                    ByteArray(0)
                } else {
                    val read = runOverlapped(handle, ws, timeoutMs, onAbandon) { overlapped, transferred ->
                        api.ReadFile(handle, ws.readBuffer.memory, limit, transferred, overlapped)
                    }
                    if (read < 0 || read > limit) throw DiscordRpcIoException("io")
                    ws.readBuffer.memory.getByteArray(0L, read)
                }
            }
        } catch (_: DiscordRpcTimeoutException) {
            ByteArray(0)
        } catch (e: DiscordRpcIoException) {
            if (closed.get() || cancelGeneration.get() != generation) ByteArray(0) else throw e
        }
    }

    override fun cancelPendingIo() {
        cancelGeneration.incrementAndGet()
        if (!closed.get()) {
            runCatching { DiscordIpcNative.api.CancelIoEx(handle, null) }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { DiscordIpcNative.api.CancelIoEx(handle, null) }
        runCatching { DiscordIpcNative.api.CloseHandle(handle) }
        val toRelease = synchronized(workspaceLock) {
            if (activeOperations.get() == 0) {
                val current = workspace
                workspace = null
                current
            } else {
                null
            }
        }
        toRelease?.close()
    }
}

/** Opens only `\\.\pipe\discord-ipc-<index>` for a previously discovered index (0..999). */
class WindowsNamedPipeTransport : DiscordRpcTransport {
    override fun open(pipeIndex: Int): DiscordRpcConnection {
        if (pipeIndex !in 0..999) throw DiscordRpcIoException("index")
        return openPipePath("\\\\.\\pipe\\discord-ipc-$pipeIndex", pipeIndex)
    }

    /** Test-only isolated namespace per spec §8.2; production open() never accepts arbitrary pipe names. */
    internal fun openTestPipe(pipeName: String): DiscordRpcConnection {
        if (!TEST_PIPE_NAME.matches(pipeName)) throw DiscordRpcIoException("name")
        return openPipePath("\\\\.\\pipe\\$pipeName", -1)
    }

    private fun openPipePath(path: String, pipeIndex: Int): DiscordRpcConnection {
        if (!WindowsDiscordProbes.isWindows) throw DiscordRpcIoException("unsupported")
        val flags = FILE_FLAG_OVERLAPPED or SECURITY_SQOS_PRESENT or SECURITY_IDENTIFICATION
        val pointer = try {
            DiscordIpcNative.api.CreateFileW(
                WString(path),
                GENERIC_READ or GENERIC_WRITE,
                FILE_SHARE_READ or FILE_SHARE_WRITE,
                null,
                OPEN_EXISTING,
                flags,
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
        val verified = WindowsDiscordImageVerifier.verify(path)
        return DiscordPeerIdentity(
            pid = pid,
            executablePath = path,
            sessionId = sessionIdForPid(pid.toInt()),
            startEpochMs = start,
            verifiedInstallRoot = verified?.installRoot,
            imageTrust = verified?.trust,
        )
    }
}
