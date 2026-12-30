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
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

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

    /** True once the native handle/workspace is actually retired; synchronous transports are retired on close. */
    fun isRetired(): Boolean = true

    /** Waits up to [timeoutMs] for actual retirement; returns true when retired. */
    fun awaitRetired(timeoutMs: Long): Boolean = isRetired()

    override fun close()
}

/** Opens exactly one selected pipe. Implementations must never enumerate, probe or cycle candidates. */
interface DiscordRpcTransport {
    fun open(pipeIndex: Int): DiscordRpcConnection
}

enum class DiscordImageTrust { AUTHENTICODE_SIGNED }

/** Stable identity of the executable file (volume + file index + size + last write), not merely its path. */
data class DiscordExecutableIdentity(
    val volumeSerial: Long,
    val fileIndexHigh: Long,
    val fileIndexLow: Long,
    val fileSize: Long,
    val lastWriteTimeUtc: Long,
)

/** Signer certificate identity extracted from the Authenticode signature after trust validation. */
data class DiscordSignerIdentity(
    val subject: String,
    val issuer: String,
    val certificateSha256: String,
)

data class DiscordVerifiedImage(
    val installRoot: String,
    val trust: DiscordImageTrust,
    val signer: DiscordSignerIdentity,
    val executableIdentity: DiscordExecutableIdentity,
)

/** Test-only diagnostic result for the native Authenticode path. */
internal data class AuthenticodeProbeResult(
    val signer: DiscordSignerIdentity?,
    val verifyStatus: Int?,
    val failure: String?,
)

/** Verifies a local Discord image; injectable so publisher evidence tests stay deterministic. */
interface DiscordImageVerifier {
    fun verify(rawPath: String?): DiscordVerifiedImage?
}

data class DiscordPeerIdentity(
    val pid: Long,
    val executablePath: String?,
    val sessionId: Int?,
    val startEpochMs: Long?,
    val verifiedInstallRoot: String? = null,
    val imageTrust: DiscordImageTrust? = null,
    val signer: DiscordSignerIdentity? = null,
    val executableIdentity: DiscordExecutableIdentity? = null,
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
        val signer = identity.signer
        if (signer == null || !isApprovedDiscordSigner(signer)) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.TRUST)
        }
        val executable = identity.executableIdentity
        if (executable == null || executable.fileSize <= 0L || executable.lastWriteTimeUtc <= 0L) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.TRUST)
        }
        val processStart = identity.startEpochMs
        if (processStart == null || processStart <= 0L) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.INCARNATION)
        }
        if (executable.lastWriteTimeUtc > processStart) {
            return DiscordPeerVerification.Rejected(DiscordPeerRejection.INCARNATION)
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
        if (firstPath != secondPath) return false
        val firstSigner = first.signer ?: return false
        val secondSigner = second.signer ?: return false
        if (firstSigner != secondSigner || !isApprovedDiscordSigner(firstSigner)) return false
        val firstExecutable = first.executableIdentity ?: return false
        val secondExecutable = second.executableIdentity ?: return false
        return firstExecutable == secondExecutable
    }

    /** Approved Discord publisher signer identity: exact publisher subject plus a known public CA issuer. */
    fun isApprovedDiscordSigner(signer: DiscordSignerIdentity?): Boolean {
        if (signer == null) return false
        if (!subjectNamesDiscordPublisher(signer.subject)) return false
        if (!issuerIsApprovedCa(signer.issuer)) return false
        if (normalizeName(signer.subject) == normalizeName(signer.issuer) && !signer.subject.contains('=')) return false
        val thumb = signer.certificateSha256.trim().lowercase(Locale.ROOT)
        if (thumb.length != 64) return false
        return thumb.all { it in "0123456789abcdef" }
    }

    /** Consistent company/product/executable metadata for the approved Discord installation layout. */
    fun metadataConsistent(company: String?, product: String?, normalizedPath: String): Boolean {
        val expectedProduct = expectedProductName(normalizedPath) ?: return false
        val companyName = normalizePublisherName(company) ?: return false
        val productName = normalizePublisherName(product) ?: return false
        if (companyName != "discord inc") return false
        return productName == expectedProduct
    }

    fun expectedProductName(normalizedPath: String): String? {
        val electron = ELECTRON_LAYOUT.matchEntire(normalizedPath)
        if (electron != null) {
            return when (electron.groupValues[2]) {
                "discord" -> "discord"
                "discordptb" -> "discord ptb"
                "discordcanary" -> "discord canary"
                else -> null
            }
        }
        if (PHOENIX_LAYOUT.matches(normalizedPath)) return "discord"
        return null
    }

    private fun subjectNamesDiscordPublisher(subject: String): Boolean {
        val text = subject.trim()
        if (text.isEmpty()) return false
        if (text.contains('=')) {
            val attrs = parseDistinguishedName(text) ?: return false
            val cn = normalizePublisherName(attrs["cn"]) ?: return false
            val o = normalizePublisherName(attrs["o"]) ?: return false
            return cn == "discord inc" && o == "discord inc"
        }
        return normalizePublisherName(text) == "discord inc"
    }

    private fun issuerIsApprovedCa(issuer: String): Boolean {
        val text = issuer.trim()
        if (text.isEmpty()) return false
        val value = if (text.contains('=')) {
            val attrs = parseDistinguishedName(text) ?: return false
            attrs["o"] ?: attrs["cn"] ?: return false
        } else {
            text
        }
        val normalized = normalizePublisherName(value) ?: return false
        return APPROVED_ISSUER_PREFIXES.any { prefix -> normalized == prefix || normalized.startsWith("$prefix ") || normalized.startsWith("$prefix,") }
    }

    private fun parseDistinguishedName(raw: String): Map<String, String>? {
        val out = HashMap<String, String>()
        val current = StringBuilder()
        var inQuotes = false
        var escaped = false
        val parts = ArrayList<String>()
        for (ch in raw) {
            if (escaped) {
                current.append(ch)
                escaped = false
                continue
            }
            when {
                ch == '\\' -> {
                    escaped = true
                    current.append(ch)
                }
                ch == '"' -> {
                    inQuotes = !inQuotes
                }
                ch == ',' && !inQuotes -> {
                    parts += current.toString()
                    current.setLength(0)
                }
                else -> current.append(ch)
            }
        }
        if (inQuotes) return null
        parts += current.toString()
        for (part in parts) {
            val eq = part.indexOf('=')
            if (eq <= 0) continue
            val key = part.substring(0, eq).trim().lowercase(Locale.ROOT)
            val value = part.substring(eq + 1).trim()
            if (key.isNotEmpty() && value.isNotEmpty() && key !in out) out[key] = value
        }
        return if (out.isEmpty()) null else out
    }

    private fun normalizePublisherName(raw: String?): String? =
        raw?.trim()?.trim('"')?.lowercase(Locale.ROOT)?.replace(Regex("\\s+"), " ")?.trimEnd('.')?.takeIf { it.isNotEmpty() }

    private fun normalizeName(raw: String): String =
        raw.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")

    private val APPROVED_ISSUER_PREFIXES = setOf(
        "digicert",
        "globalsign",
        "sectigo",
        "entrust",
        "microsoft corporation",
    )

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
     * Automatic routing requires complete pipe evidence and exactly one verified current-session client.
     * Zero clients (or unavailable/partial evidence) blocks automatic routing; explicit selection stays allowed.
     */
    fun select(
        discovered: List<Int>,
        selectedIndex: Int?,
        automaticRoutingConfirmed: Boolean,
        truncated: Boolean = false,
        runningClientCount: Int? = null,
        evidenceComplete: Boolean = true,
    ): DiscordRpcPipeSelection {
        val sorted = discovered.filter { it in 0..999 }.distinct().sorted()
        if (selectedIndex != null) {
            if (sorted.isEmpty()) return DiscordRpcPipeSelection.None
            if (selectedIndex !in 0..999) return DiscordRpcPipeSelection.None
            return if (selectedIndex in sorted) DiscordRpcPipeSelection.Selected(selectedIndex) else DiscordRpcPipeSelection.None
        }
        if (sorted.isEmpty()) {
            return if (!evidenceComplete || truncated) DiscordRpcPipeSelection.Choose else DiscordRpcPipeSelection.None
        }
        if (truncated || !evidenceComplete) return DiscordRpcPipeSelection.Choose
        if (runningClientCount == null || runningClientCount != 1) return DiscordRpcPipeSelection.Choose
        if (sorted.size > 1 && !automaticRoutingConfirmed) return DiscordRpcPipeSelection.Choose
        return DiscordRpcPipeSelection.Selected(sorted.first())
    }
}

/**
 * Verifies executable bytes, vendor metadata, approved Discord publisher signer and cache-only Authenticode
 * trust for the local Discord image, and records the stable file identity of the verified executable.
 * Each call revalidates the current file so replacement cannot reuse stale trust.
 */
object WindowsDiscordImageVerifier : DiscordImageVerifier {
    private data class PreparedImagePath(
        val raw: String,
        val normalized: String,
        val layoutRoot: String,
        val path: Path,
        val requiresAsar: Boolean,
    )

    private val fileSystem = RealDiscordFileSystem()

    /** Evaluates the current image through one stable file handle without caching. */
    override fun verify(rawPath: String?): DiscordVerifiedImage? {
        if (!WindowsDiscordProbes.isWindows) return null
        val prepared = preparePath(rawPath) ?: return null
        val handle = openFileHandle(prepared.raw) ?: return null
        return try {
            verifyPreparedWithHandle(prepared, handle)
        } finally {
            runCatching { DiscordIpcNative.api.CloseHandle(handle) }
        }
    }

    /** Verifies a caller-owned stable file handle; the handle must refer to [rawPath] as prepared. */
    internal fun verifyOpenFileHandle(rawPath: String?, fileHandle: Pointer): DiscordVerifiedImage? {
        if (!WindowsDiscordProbes.isWindows) return null
        val prepared = preparePath(rawPath) ?: return null
        return verifyPreparedWithHandle(prepared, fileHandle)
    }

    /** Opens a prepared verification file handle for callers that retain a separate process handle. */
    internal fun openHandleForVerification(rawPath: String?): Pointer? {
        if (!WindowsDiscordProbes.isWindows) return null
        val prepared = preparePath(rawPath) ?: return null
        return openFileHandle(prepared.raw)
    }

    internal fun openHandleForTest(path: String): Pointer? {
        if (!WindowsDiscordProbes.isWindows) return null
        return openFileHandle(path)
    }

    /** Opens a read-only, no-write/no-delete-share handle for any validated local executable pathname. */
    internal fun openHandleForAssociation(rawPath: String?): Pointer? {
        if (!WindowsDiscordProbes.isWindows) return null
        val trimmed = rawPath?.trim().orEmpty()
        val raw = if (trimmed.startsWith("\\\\?\\")) trimmed.removePrefix("\\\\?\\") else trimmed
        if (raw.isEmpty() || DiscordPathSafety.isDisallowedPathForm(raw)) return null
        if (DiscordPeerPolicy.normalizeImagePath(raw) == null) return null
        return openFileHandle(raw)
    }

    internal fun closeHandleForTest(handle: Pointer) {
        runCatching { DiscordIpcNative.api.CloseHandle(handle) }
    }

    /** Native path/handle association check used by the identity-mismatch regression test. */
    internal fun associateHandleIdentityForTest(handle: Pointer, path: String): DiscordExecutableIdentity? {
        if (!WindowsDiscordProbes.isWindows) return null
        return associateHandleIdentity(handle, path)
    }

    internal fun sameExecutableIdentityForTest(
        first: DiscordExecutableIdentity?,
        second: DiscordExecutableIdentity?,
    ): Boolean = sameExecutableIdentity(first, second)

    /** Positive Windows test hook: verifies a real Authenticode signature without requiring the Discord layout. */
    internal fun verifyAuthenticodeSignerForTest(rawPath: String): DiscordSignerIdentity? =
        probeAuthenticodeForTest(rawPath).signer

    /** Diagnostic test hook exposing the WinVerifyTrust status/failure stage without leaking any path data. */
    internal fun probeAuthenticodeForTest(rawPath: String): AuthenticodeProbeResult {
        if (!WindowsDiscordProbes.isWindows) return AuthenticodeProbeResult(null, null, "unsupported")
        val path = rawPath.trim()
        if (path.isEmpty()) return AuthenticodeProbeResult(null, null, "empty")
        val handle = openFileHandle(path) ?: return AuthenticodeProbeResult(null, null, "open")
        return try {
            val outcome = verifyAuthenticodeOutcome(handle, path)
            AuthenticodeProbeResult(outcome.signer, outcome.verifyStatus, outcome.failure)
        } finally {
            runCatching { DiscordIpcNative.api.CloseHandle(handle) }
        }
    }

    private fun preparePath(rawPath: String?): PreparedImagePath? {
        val trimmed = rawPath?.trim().orEmpty()
        val raw = if (trimmed.startsWith("\\\\?\\")) trimmed.removePrefix("\\\\?\\") else trimmed
        if (raw.isEmpty() || DiscordPathSafety.isDisallowedPathForm(raw)) return null
        val normalized = DiscordPeerPolicy.normalizeImagePath(raw) ?: return null
        val layoutRoot = DiscordPeerPolicy.layoutInstallRoot(normalized) ?: return null
        val local = currentLocalAppData() ?: return null
        if (!normalized.startsWith(local + "\\")) return null
        val path = try {
            Paths.get(raw)
        } catch (_: Throwable) {
            return null
        }
        if (!fileSystem.isRegularFile(path) || fileSystem.hasReparsePoint(path)) return null
        return PreparedImagePath(
            raw = raw,
            normalized = normalized,
            layoutRoot = layoutRoot,
            path = path,
            requiresAsar = DiscordPeerPolicy.isElectronLayout(normalized),
        )
    }

    private fun sameExecutableIdentity(
        first: DiscordExecutableIdentity?,
        second: DiscordExecutableIdentity?,
    ): Boolean = first != null && second != null && first == second

    /**
     * Associates a file handle with the exact fully-qualified pathname that opened it, then reads the stable
     * volume/file-index/size/mtime identity from that same handle.
     */
    internal fun associateHandleIdentity(fileHandle: Pointer, rawPath: String): DiscordExecutableIdentity? {
        val normalized = DiscordPeerPolicy.normalizeImagePath(rawPath) ?: return null
        val finalPath = finalPathForHandle(fileHandle) ?: return null
        val normalizedFinal = DiscordPeerPolicy.normalizeImagePath(finalPath) ?: return null
        if (normalizedFinal != normalized) return null
        return readHandleIdentity(fileHandle)
    }

    private fun finalPathForHandle(handle: Pointer): String? {
        val api = DiscordIpcNative.api
        val capacity = 32_768
        val buffer = Memory(capacity.toLong() * 2L)
        return try {
            val length = api.GetFinalPathNameByHandleW(handle, buffer, capacity, 0)
            if (length <= 0 || length >= capacity) null else buffer.getWideString(0L)
        } catch (_: Throwable) {
            null
        } finally {
            releaseMemory(buffer)
        }
    }

    private fun verifyPreparedWithHandle(prepared: PreparedImagePath, fileHandle: Pointer): DiscordVerifiedImage? {
        try {
            // The handle and the pathname used for version/signature checks must denote the same file, and the
            // verification handle is opened denying write/delete sharing so it cannot change during verification.
            val identity = associateHandleIdentity(fileHandle, prepared.raw) ?: return null
            if (identity.fileSize < 256L || identity.fileSize > 512L * 1024L * 1024L) return null
            if (prepared.requiresAsar) {
                val asar = prepared.path.parent?.resolve("resources")?.resolve("app.asar") ?: return null
                if (!fileSystem.isRegularFile(asar) || fileSystem.hasReparsePoint(asar)) return null
            }
            if (!isPeExecutableHandle(fileHandle, identity.fileSize)) return null
            // GetFileVersionInfo uses a pathname; require it to resolve to the same stable identity while the
            // verification handle prevents replacement/modification by denying write and delete sharing.
            val beforeVersionIdentity = openPathIdentity(prepared.raw) ?: return null
            if (!sameExecutableIdentity(beforeVersionIdentity, identity)) return null
            val version = readVersionStrings(prepared.raw) ?: return null
            val afterVersionIdentity = openPathIdentity(prepared.raw) ?: return null
            if (!sameExecutableIdentity(afterVersionIdentity, identity)) return null
            if (!DiscordPeerPolicy.metadataConsistent(version.first, version.second, prepared.normalized)) return null
            val signer = verifyAuthenticodeSignerByHandle(fileHandle, prepared.raw) ?: return null
            if (!DiscordPeerPolicy.isApprovedDiscordSigner(signer)) return null
            return DiscordVerifiedImage(
                installRoot = prepared.layoutRoot,
                trust = DiscordImageTrust.AUTHENTICODE_SIGNED,
                signer = signer,
                executableIdentity = identity,
            )
        } catch (_: Throwable) {
            return null
        }
    }

    private fun openFileHandle(path: String): Pointer? {
        val api = DiscordIpcNative.api
        val handle = try {
            api.CreateFileW(
                WString(path),
                GENERIC_READ,
                // Deny write/delete sharing during verification so the verified bytes/identity cannot change.
                FILE_SHARE_READ,
                null,
                OPEN_EXISTING,
                FILE_ATTRIBUTE_NORMAL or FILE_FLAG_OPEN_REPARSE_POINT,
                null,
            )
        } catch (_: Throwable) {
            null
        }
        val raw = handle?.let { Pointer.nativeValue(it) } ?: 0L
        if (handle == null || raw == 0L || raw == -1L) return null
        return handle
    }

    private fun readHandleIdentity(handle: Pointer): DiscordExecutableIdentity? {
        if (!WindowsDiscordProbes.isWindows) return null
        val api = DiscordIpcNative.api
        val info = Memory(52L)
        try {
            info.clear()
            if (api.GetFileInformationByHandle(handle, info) == 0) return null
            val volume = info.getInt(28L).toLong() and 0xFFFFFFFFL
            val sizeHigh = info.getInt(32L).toLong() and 0xFFFFFFFFL
            val sizeLow = info.getInt(36L).toLong() and 0xFFFFFFFFL
            val indexHigh = info.getInt(44L).toLong() and 0xFFFFFFFFL
            val indexLow = info.getInt(48L).toLong() and 0xFFFFFFFFL
            val writeLow = info.getInt(20L).toLong() and 0xFFFFFFFFL
            val writeHigh = info.getInt(24L).toLong() and 0xFFFFFFFFL
            val fileSize = (sizeHigh shl 32) or sizeLow
            val lastWriteFileTime = (writeHigh shl 32) or writeLow
            if (fileSize <= 0L || lastWriteFileTime <= 0L) return null
            return DiscordExecutableIdentity(
                volumeSerial = volume,
                fileIndexHigh = indexHigh,
                fileIndexLow = indexLow,
                fileSize = fileSize,
                lastWriteTimeUtc = fileTimeToEpochMs(lastWriteFileTime),
            )
        } catch (_: Throwable) {
            return null
        } finally {
            releaseMemory(info)
        }
    }

    private fun openPathIdentity(path: String): DiscordExecutableIdentity? {
        val handle = openFileHandle(path) ?: return null
        return try {
            associateHandleIdentity(handle, path)
        } finally {
            runCatching { DiscordIpcNative.api.CloseHandle(handle) }
        }
    }

    private fun currentLocalAppData(): String? {
        val raw = System.getenv("LOCALAPPDATA")?.trim().orEmpty().ifEmpty {
            Paths.get(System.getProperty("user.home").orEmpty(), "AppData", "Local").toString()
        }
        return DiscordPeerPolicy.normalizeImagePath(raw)
    }

    private fun isPeExecutableHandle(handle: Pointer, fileSize: Long): Boolean {
        val readLen = minOf(fileSize, 65_536L).toInt()
        if (readLen < 64) return false
        val api = DiscordIpcNative.api
        val buffer = Memory(readLen.toLong())
        val bytes = ByteArray(readLen)
        try {
            if (api.SetFilePointer(handle, 0, null, FILE_BEGIN) == -1) return false
            buffer.clear()
            val read = IntByReference(0)
            if (api.ReadFile(handle, buffer, readLen, read, null) == 0) return false
            val got = read.value
            if (got < 64 || got > readLen) return false
            buffer.read(0L, bytes, 0, got)
        } catch (_: Throwable) {
            return false
        } finally {
            releaseMemory(buffer)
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

    private fun utf16Memory(text: String): Memory {
        val bytes = text.toByteArray(StandardCharsets.UTF_16LE)
        val memory = Memory(bytes.size.toLong() + 2L)
        memory.write(0L, bytes, 0, bytes.size)
        memory.setShort(bytes.size.toLong(), 0)
        return memory
    }

    private data class AuthenticodeOutcome(
        val signer: DiscordSignerIdentity?,
        val verifyStatus: Int?,
        val failure: String?,
    )

    private fun verifyAuthenticodeSignerByHandle(fileHandle: Pointer, path: String): DiscordSignerIdentity? =
        verifyAuthenticodeOutcome(fileHandle, path).signer

    private fun verifyAuthenticodeOutcome(fileHandle: Pointer, path: String): AuthenticodeOutcome {
        if (!WindowsDiscordProbes.isWindows) return AuthenticodeOutcome(null, null, "unsupported")
        val actionId = Memory(16L)
        // WINTRUST_FILE_INFO requires a non-null full pathname even when hFile is supplied. Keep both the
        // UTF-16 pathname storage and the handle alive through WinVerifyTrust verification and state cleanup.
        val pathMemory = utf16Memory(path)
        try {
            val fileInfo = WinTrustFileInfo()
            fileInfo.pcwszFilePath = pathMemory
            fileInfo.hFile = fileHandle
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
            var verifyStatus: Int? = null
            var signer: DiscordSignerIdentity? = null
            var failure: String? = null
            try {
                val result = api.WinVerifyTrust(null, actionId, data.pointer)
                verifyStatus = result
                if (result == 0) {
                    val parsed = runCatching {
                        data.read()
                        readSignerIdentity(data)
                    }.getOrNull()
                    if (parsed != null) {
                        signer = parsed
                    } else {
                        failure = "signer"
                    }
                } else {
                    failure = "verify"
                }
            } catch (_: Throwable) {
                failure = "verify_exception"
            } finally {
                runCatching {
                    data.read()
                    data.dwStateAction = WTD_STATEACTION_CLOSE
                    data.write()
                    api.WinVerifyTrust(null, actionId, data.pointer)
                }
            }
            // Keep the WINTRUST_FILE_INFO structure storage live through verification and state cleanup.
            runCatching { fileInfo.read() }
            return AuthenticodeOutcome(signer, verifyStatus, failure)
        } catch (_: Throwable) {
            return AuthenticodeOutcome(null, null, "exception")
        } finally {
            releaseMemory(actionId)
            releaseMemory(pathMemory)
        }
    }

    private fun readSignerIdentity(data: WinTrustData): DiscordSignerIdentity? {
        val stateData = data.hWVTStateData ?: return null
        val helper = DiscordWinTrustHelperApi.INSTANCE
        val provider = helper.WTHelperProvDataFromStateData(stateData) ?: return null
        val signerChain = helper.WTHelperGetProvSignerFromChain(provider, 0, 0, 0) ?: return null
        val providerCertPtr = helper.WTHelperGetProvCertFromChain(signerChain, 0) ?: return null
        val providerCert = CryptProviderCert()
        providerCert.attachMemory(providerCertPtr)
        providerCert.read()
        val certPtr = providerCert.pCert ?: return null
        val cert = CertContext()
        cert.attachMemory(certPtr)
        cert.read()
        val subject = certificateName(certPtr, CERT_NAME_SIMPLE_DISPLAY_TYPE, 0) ?: return null
        val issuer = certificateName(certPtr, CERT_NAME_SIMPLE_DISPLAY_TYPE, CERT_NAME_ISSUER_FLAG) ?: return null
        val encodedPtr = cert.pbCertEncoded ?: return null
        val encodedLen = cert.cbCertEncoded
        if (encodedLen <= 0 || encodedLen > 1_048_576) return null
        val bytes = encodedPtr.getByteArray(0L, encodedLen)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sha = digest.joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        return DiscordSignerIdentity(subject = subject, issuer = issuer, certificateSha256 = sha)
    }

    private fun certificateName(certPtr: Pointer, type: Int, flags: Int): String? {
        val maxChars = 1024
        val buffer = Memory(maxChars.toLong() * 2L)
        return try {
            val length = DiscordCryptoApi.INSTANCE.CertGetNameStringW(certPtr, type, flags, null, buffer, maxChars)
            if (length <= 1) null else buffer.getWideString(0L)
        } catch (_: Throwable) {
            null
        } finally {
            releaseMemory(buffer)
        }
    }
}

private fun fileTimeToEpochMs(fileTime: Long): Long = fileTime / 10_000L - 11_644_473_600_000L

@Structure.FieldOrder("cbStruct", "pCert")
internal class CryptProviderCert : Structure() {
    @JvmField var cbStruct: Int = 0
    @JvmField var pCert: Pointer? = null
    fun attachMemory(ptr: Pointer) { useMemory(ptr) }
}

@Structure.FieldOrder("dwCertEncodingType", "pbCertEncoded", "cbCertEncoded", "pCertInfo", "hCertStore")
internal class CertContext : Structure() {
    @JvmField var dwCertEncodingType: Int = 0
    @JvmField var pbCertEncoded: Pointer? = null
    @JvmField var cbCertEncoded: Int = 0
    @JvmField var pCertInfo: Pointer? = null
    @JvmField var hCertStore: Pointer? = null
    fun attachMemory(ptr: Pointer) { useMemory(ptr) }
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
private const val CERT_NAME_SIMPLE_DISPLAY_TYPE = 4
private const val CERT_NAME_ISSUER_FLAG = 0x1
private const val PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
private const val FILE_SHARE_DELETE = 0x4
private const val FILE_ATTRIBUTE_NORMAL = 0x80
private const val FILE_FLAG_OPEN_REPARSE_POINT = 0x00200000
private const val FILE_BEGIN = 0
private const val STILL_ACTIVE = 259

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

private interface DiscordWinTrustHelperApi : StdCallLibrary {
    fun WTHelperProvDataFromStateData(hStateData: Pointer): Pointer?
    fun WTHelperGetProvSignerFromChain(
        pProvData: Pointer,
        idxSigner: Int,
        fCounterSigner: Int,
        idxCounterSigner: Int,
    ): Pointer?

    fun WTHelperGetProvCertFromChain(pSgnr: Pointer, idxCert: Int): Pointer?

    companion object {
        val INSTANCE: DiscordWinTrustHelperApi by lazy {
            Native.load("wintrust", DiscordWinTrustHelperApi::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

private interface DiscordCryptoApi : StdCallLibrary {
    fun CertGetNameStringW(
        pCertContext: Pointer,
        dwType: Int,
        dwFlags: Int,
        pvTypePara: Pointer?,
        pszNameString: Pointer?,
        cchNameString: Int,
    ): Int

    companion object {
        val INSTANCE: DiscordCryptoApi by lazy {
            Native.load("crypt32", DiscordCryptoApi::class.java, W32APIOptions.DEFAULT_OPTIONS)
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
    fun OpenProcess(dwDesiredAccess: Int, bInheritHandle: Int, dwProcessId: Int): Pointer?
    fun QueryFullProcessImageNameW(
        hProcess: Pointer,
        dwFlags: Int,
        lpExeName: Pointer,
        lpdwSize: IntByReference,
    ): Int

    fun GetProcessTimes(
        hProcess: Pointer,
        lpCreationTime: Pointer,
        lpExitTime: Pointer,
        lpKernelTime: Pointer,
        lpUserTime: Pointer,
    ): Int

    fun GetFileInformationByHandle(hFile: Pointer, lpFileInformation: Pointer): Int
    fun GetFinalPathNameByHandleW(hFile: Pointer, lpszFilePath: Pointer, cchFilePath: Int, dwFlags: Int): Int
    fun SetFilePointer(hFile: Pointer, lDistanceToMove: Int, lpDistanceToMoveHigh: Pointer?, dwMoveMethod: Int): Int
    fun GetExitCodeProcess(hProcess: Pointer, lpExitCode: IntByReference): Int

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
private const val ERROR_OPERATION_ABORTED = 995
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

/** A native resource retained when cancellation completion could not be established. */
internal interface AbandonedNativeResource : AutoCloseable {
    /** True once the pending native operation's completion event has been signaled. */
    fun isComplete(): Boolean

    /** Harvests the completed operation; called once before [close]. */
    fun harvest()
}

private class AbandonedPipeIo(
    private val workspace: IoWorkspace,
    private val handle: Pointer,
    private val onRetired: () -> Unit,
) : AbandonedNativeResource {
    override fun isComplete(): Boolean = try {
        DiscordIpcNative.api.WaitForSingleObject(workspace.eventHandle, 0) == WAIT_OBJECT_0
    } catch (_: Throwable) {
        false
    }

    override fun harvest() {
        val retired = IntByReference(0)
        runCatching { DiscordIpcNative.api.GetOverlappedResult(handle, workspace.overlapped.memory, retired, 0) }
    }

    override fun close() {
        runCatching { workspace.close() }
        runCatching { onRetired() }
    }
}

/**
 * Admission-controlled retention for unconfirmed cancellations. Every native operation holds one permit; an
 * abandoned operation transfers its permit to its retained workspace until a daemon reaper observes completion.
 */
internal class AbandonedIoResources(
    private val maxOutstanding: Int = MAX_OUTSTANDING,
    private val pollIntervalMs: Long = 50L,
) {
    private val lock = Any()
    private var outstanding = 0
    private val retained = ArrayList<AbandonedNativeResource>()
    private var reaper: Thread? = null

    fun tryAcquirePermit(): Boolean = synchronized(lock) {
        if (outstanding >= maxOutstanding) return@synchronized false
        outstanding++
        true
    }

    fun releasePermit() {
        synchronized(lock) {
            if (outstanding > 0) outstanding--
        }
    }

    fun retain(resource: AbandonedNativeResource) {
        synchronized(lock) {
            retained += resource
            ensureReaperLocked()
        }
    }

    internal fun retainedCount(): Int = synchronized(lock) { retained.size }
    internal fun outstandingCount(): Int = synchronized(lock) { outstanding }

    private fun ensureReaperLocked() {
        if (reaper?.isAlive == true) return
        val thread = Thread({ reaperLoop() }, "xmusic-discord-abandoned-io-reaper")
        thread.isDaemon = true
        reaper = thread
        thread.start()
    }

    private fun reaperLoop() {
        while (true) {
            try {
                Thread.sleep(pollIntervalMs)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            val completed = ArrayList<AbandonedNativeResource>()
            synchronized(lock) {
                val iterator = retained.iterator()
                while (iterator.hasNext()) {
                    val resource = iterator.next()
                    val complete = try {
                        resource.isComplete()
                    } catch (_: Throwable) {
                        false
                    }
                    if (complete) {
                        iterator.remove()
                        completed += resource
                    }
                }
            }
            for (resource in completed) {
                runCatching { resource.harvest() }
                runCatching { resource.close() }
                synchronized(lock) {
                    if (outstanding > 0) outstanding--
                }
            }
            synchronized(lock) {
                if (retained.isEmpty()) {
                    reaper = null
                    return
                }
            }
        }
    }

    companion object {
        const val MAX_OUTSTANDING = 16
    }
}

internal val sharedAbandonedIoResources = AbandonedIoResources()

private enum class CancellationOutcome { CANCELLED, COMPLETED, UNCONFIRMED }

private data class CancelledCompletion(val outcome: CancellationOutcome, val bytes: Int)

/**
 * Issues cancellation and waits a strict bounded time for completion. Distinguishes an aborted operation
 * ([CancellationOutcome.CANCELLED]), a late normal completion that may have consumed/produced bytes
 * ([CancellationOutcome.COMPLETED]) and an unconfirmed operation whose workspace must be retained
 * ([CancellationOutcome.UNCONFIRMED], via [onAbandon]).
 */
private fun awaitCancelledCompletion(
    api: DiscordIpcKernel32,
    handle: Pointer,
    state: OverlappedState,
    onAbandon: () -> Unit,
): CancelledCompletion {
    val signaled = try {
        api.WaitForSingleObject(state.event, CANCEL_COMPLETION_WAIT_MS)
    } catch (_: Throwable) {
        WAIT_TIMEOUT
    }
    if (signaled != WAIT_OBJECT_0) {
        onAbandon()
        return CancelledCompletion(CancellationOutcome.UNCONFIRMED, 0)
    }
    val retired = IntByReference(0)
    val result = try {
        api.GetOverlappedResult(handle, state.memory, retired, 0)
    } catch (_: Throwable) {
        -1
    }
    if (result < 0) {
        onAbandon()
        return CancelledCompletion(CancellationOutcome.UNCONFIRMED, 0)
    }
    if (result == 0) {
        // ERROR_OPERATION_ABORTED (or another failed completion) consumed no bytes.
        return CancelledCompletion(CancellationOutcome.CANCELLED, 0)
    }
    val count = retired.value
    if (count < 0) {
        onAbandon()
        return CancelledCompletion(CancellationOutcome.UNCONFIRMED, 0)
    }
    return CancelledCompletion(CancellationOutcome.COMPLETED, count)
}

private fun throwCancelledOutcome(
    api: DiscordIpcKernel32,
    handle: Pointer,
    state: OverlappedState,
    cancelIo: (Pointer, Pointer?) -> Int,
    onAbandon: () -> Unit,
    onLateCompletion: () -> Unit,
    waitWasTimeout: Boolean,
): Nothing {
    runCatching { cancelIo(handle, state.memory) }
    val completion = awaitCancelledCompletion(api, handle, state, onAbandon)
    if (completion.outcome == CancellationOutcome.UNCONFIRMED) {
        throw DiscordRpcIoException("retired")
    }
    if (completion.outcome == CancellationOutcome.COMPLETED) {
        // Windows permits an operation to complete normally despite cancellation; bytes were consumed or
        // written and the operation finished after the deadline, so the stream is no longer trustworthy.
        onLateCompletion()
        if (waitWasTimeout) throw DiscordRpcTimeoutException()
        throw DiscordRpcIoException("late")
    }
    if (waitWasTimeout) throw DiscordRpcTimeoutException()
    throw DiscordRpcIoException("wait")
}

/**
 * Runs one overlapped ReadFile/WriteFile operation bounded by an absolute [deadlineNanos]. The remaining wait
 * is recomputed immediately before WaitForSingleObject and success is never accepted after the deadline.
 * Cancellation completion is awaited bounded; if completion cannot be established, the workspace is retained
 * and never freed early. A late normal completion retires the connection via [onLateCompletion].
 */
private fun runOverlapped(
    handle: Pointer,
    workspace: IoWorkspace,
    deadlineNanos: Long,
    cancelIo: (Pointer, Pointer?) -> Int,
    onAbandon: () -> Unit,
    onLateCompletion: () -> Unit,
    onSubmitted: () -> Unit,
    operation: (overlapped: Pointer, transferred: IntByReference) -> Int,
): Int {
    if (deadlineNanos - System.nanoTime() <= 0L) throw DiscordRpcTimeoutException()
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
    } catch (e: DiscordRpcIoException) {
        throw e
    } catch (_: Throwable) {
        throw DiscordRpcIoException("io")
    }
    val lastError = if (completed == 0) Native.getLastError() else 0
    runCatching { onSubmitted() }
    if (completed != 0) {
        val count = transferred.value
        if (count < 0) throw DiscordRpcIoException("io")
        if (System.nanoTime() - deadlineNanos >= 0L) {
            onLateCompletion()
            throw DiscordRpcTimeoutException()
        }
        return count
    }
    if (lastError != ERROR_IO_PENDING) throw DiscordRpcIoException("io")
    val remainingNanos = deadlineNanos - System.nanoTime()
    if (remainingNanos <= 0L) {
        throwCancelledOutcome(api, handle, state, cancelIo, onAbandon, onLateCompletion, waitWasTimeout = true)
    }
    val waitMs = ((remainingNanos + 999_999L) / 1_000_000L).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    val wait = try {
        api.WaitForSingleObject(state.event, waitMs)
    } catch (_: Throwable) {
        throwCancelledOutcome(api, handle, state, cancelIo, onAbandon, onLateCompletion, waitWasTimeout = false)
    }
    if (wait == WAIT_OBJECT_0) {
        val result = try {
            api.GetOverlappedResult(handle, state.memory, transferred, 0)
        } catch (_: Throwable) {
            throw DiscordRpcIoException("result")
        }
        if (result == 0) throw DiscordRpcIoException("cancelled")
        val count = transferred.value
        if (count < 0) throw DiscordRpcIoException("io")
        if (System.nanoTime() - deadlineNanos >= 0L) {
            onLateCompletion()
            throw DiscordRpcTimeoutException()
        }
        return count
    }
    throwCancelledOutcome(
        api,
        handle,
        state,
        cancelIo,
        onAbandon,
        onLateCompletion,
        waitWasTimeout = wait == WAIT_TIMEOUT,
    )
}

internal class WindowsNamedPipeConnection(
    override val pipeIndex: Int,
    initialHandle: Pointer,
    private val abandonedResources: AbandonedIoResources = sharedAbandonedIoResources,
    private val cancelIo: (Pointer, Pointer?) -> Int = { h, o -> defaultCancelIo(h, o) },
) : DiscordRpcConnection {
    private val stateLock = Any()
    private val operationLock = ReentrantLock()
    private var handle: Pointer? = initialHandle
    private var workspace: IoWorkspace? = null
    private var activeOperations = 0
    private var pendingAbandoned = 0
    private var closed = false
    private var cancelGeneration = 0L
    private val retiredLatch = CountDownLatch(1)
    @Volatile internal var onNativeSubmittedForTest: (() -> Unit)? = null

    private data class RetiredNative(
        val workspace: IoWorkspace?,
        val handle: Pointer?,
        val finished: Boolean,
    )
    private data class NativeAcquisition(val workspace: IoWorkspace, val generation: Long, val handle: Pointer)

    private fun isClosedOrRetired(): Boolean = synchronized(stateLock) { closed }

    private fun retireActiveOwnership(ownedWorkspace: IoWorkspace? = null): RetiredNative {
        val retired = synchronized(stateLock) {
            if (activeOperations > 0) activeOperations--
            var workspaceToClose: IoWorkspace? = null
            var handleToClose: Pointer? = null
            if (closed && activeOperations == 0) {
                val current = workspace
                if (current != null && (ownedWorkspace == null || current === ownedWorkspace)) {
                    workspace = null
                    workspaceToClose = current
                }
                if (pendingAbandoned == 0 && handle != null) {
                    handleToClose = handle
                    handle = null
                }
            }
            val finished = closed && activeOperations == 0 && pendingAbandoned == 0
            RetiredNative(workspaceToClose, handleToClose, finished)
        }
        runCatching { retired.workspace?.close() }
        retired.handle?.let { runCatching { DiscordIpcNative.api.CloseHandle(it) } }
        if (retired.finished) retiredLatch.countDown()
        return retired
    }

    private fun onAbandonedRetired() {
        var handleToClose: Pointer? = null
        var finished = false
        synchronized(stateLock) {
            if (pendingAbandoned > 0) pendingAbandoned--
            if (closed && activeOperations == 0 && pendingAbandoned == 0) {
                finished = true
                if (handle != null) {
                    handleToClose = handle
                    handle = null
                }
            }
        }
        handleToClose?.let { runCatching { DiscordIpcNative.api.CloseHandle(it) } }
        if (finished) retiredLatch.countDown()
    }

    internal fun activeOperationCountForTest(): Int = synchronized(stateLock) { activeOperations }

    override fun isRetired(): Boolean = retiredLatch.count == 0L

    override fun awaitRetired(timeoutMs: Long): Boolean = try {
        retiredLatch.await(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        isRetired()
    }

    private fun markConnectionRetiredByLateCompletion() {
        synchronized(stateLock) {
            if (!closed) {
                closed = true
                cancelGeneration++
            }
        }
    }

    override fun serverProcessId(): Long? {
        val locked = try {
            operationLock.tryLock(SERVER_PID_LOCK_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return null
        }
        if (!locked) return null
        var counted = false
        try {
            val h = synchronized(stateLock) {
                if (closed || handle == null) {
                    null
                } else {
                    activeOperations++
                    counted = true
                    handle
                }
            }
            if (h == null) return null
            val buffer = Memory(Native.POINTER_SIZE.toLong())
            return try {
                buffer.clear()
                val ok = DiscordIpcNative.api.GetNamedPipeServerProcessId(h, buffer)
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
        } finally {
            if (counted) retireActiveOwnership()
            operationLock.unlock()
        }
    }

    private fun <T> runNativeOperation(
        deadlineNanos: Long,
        block: (workspace: IoWorkspace, generation: Long, handle: Pointer, onAbandon: () -> Unit) -> T,
    ): T {
        if (deadlineNanos - System.nanoTime() <= 0L) throw DiscordRpcTimeoutException()
        if (!abandonedResources.tryAcquirePermit()) throw DiscordRpcIoException("busy")
        var permitTransferred = false
        var locked = false
        try {
            val lockWaitNanos = deadlineNanos - System.nanoTime()
            if (lockWaitNanos <= 0L) throw DiscordRpcTimeoutException()
            locked = try {
                operationLock.tryLock(lockWaitNanos, TimeUnit.NANOSECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw DiscordRpcIoException("interrupted")
            }
            if (!locked) throw DiscordRpcTimeoutException()
            val acquisition = synchronized(stateLock) {
                if (closed || handle == null) throw DiscordRpcIoException("closed")
                val current = workspace ?: IoWorkspace().also { workspace = it }
                activeOperations++
                NativeAcquisition(current, cancelGeneration, handle!!)
            }
            val ws = acquisition.workspace
            var abandoned = false
            val onAbandon: () -> Unit = {
                if (!abandoned) {
                    abandoned = true
                    val retainedHandle = synchronized(stateLock) {
                        if (!closed) {
                            closed = true
                            cancelGeneration++
                        }
                        if (workspace === ws) workspace = null
                        val h = handle
                        if (h != null) pendingAbandoned++
                        h
                    }
                    if (retainedHandle != null) {
                        permitTransferred = true
                        abandonedResources.retain(AbandonedPipeIo(ws, retainedHandle, ::onAbandonedRetired))
                    } else {
                        runCatching { ws.close() }
                    }
                }
            }
            try {
                return block(acquisition.workspace, acquisition.generation, acquisition.handle, onAbandon)
            } finally {
                retireActiveOwnership(ws)
            }
        } finally {
            if (locked) operationLock.unlock()
            if (!permitTransferred) abandonedResources.releasePermit()
        }
    }

    private fun ensureActive(generation: Long) {
        synchronized(stateLock) {
            if (closed) throw DiscordRpcIoException("closed")
            if (cancelGeneration != generation) throw DiscordRpcIoException("cancelled")
        }
    }

    private fun submitChecked(generation: Long, call: () -> Int): Int = synchronized(stateLock) {
        if (closed) throw DiscordRpcIoException("closed")
        if (cancelGeneration != generation) throw DiscordRpcIoException("cancelled")
        call()
    }

    override fun writeAll(data: ByteArray, timeoutMs: Int) {
        if (isClosedOrRetired()) throw DiscordRpcIoException("closed")
        if (data.isEmpty()) return
        if (timeoutMs <= 0) throw DiscordRpcTimeoutException()
        val api = DiscordIpcNative.api
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        runNativeOperation(deadlineNanos) { ws, generation, h, onAbandon ->
            var offset = 0
            while (offset < data.size) {
                ensureActive(generation)
                val chunk = minOf(data.size - offset, IO_CHUNK_BYTES)
                ws.writeBuffer.memory.write(0L, data, offset, chunk)
                val written = runOverlapped(
                    h,
                    ws,
                    deadlineNanos,
                    cancelIo,
                    onAbandon,
                    { markConnectionRetiredByLateCompletion() },
                    { onNativeSubmittedForTest?.invoke() },
                ) { overlapped, transferred ->
                    submitChecked(generation) {
                        api.WriteFile(h, ws.writeBuffer.memory, chunk, transferred, overlapped)
                    }
                }
                if (written <= 0 || written > chunk) throw DiscordRpcIoException("write")
                offset += written
            }
        }
    }

    override fun readExact(count: Int, timeoutMs: Int): ByteArray {
        if (isClosedOrRetired()) throw DiscordRpcIoException("closed")
        if (count < 0 || count > DiscordRpcProtocol.MAX_FRAME_BYTES) throw DiscordRpcIoException("size")
        if (count == 0) return ByteArray(0)
        if (timeoutMs <= 0) throw DiscordRpcTimeoutException()
        val api = DiscordIpcNative.api
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        val out = ByteArray(count)
        runNativeOperation(deadlineNanos) { ws, generation, h, onAbandon ->
            var offset = 0
            while (offset < count) {
                ensureActive(generation)
                val chunk = minOf(count - offset, IO_CHUNK_BYTES)
                val read = runOverlapped(
                    h,
                    ws,
                    deadlineNanos,
                    cancelIo,
                    onAbandon,
                    { markConnectionRetiredByLateCompletion() },
                    { onNativeSubmittedForTest?.invoke() },
                ) { overlapped, transferred ->
                    submitChecked(generation) {
                        api.ReadFile(h, ws.readBuffer.memory, chunk, transferred, overlapped)
                    }
                }
                if (read <= 0 || read > chunk) throw DiscordRpcIoException("eof")
                ws.readBuffer.memory.read(0L, out, offset, read)
                offset += read
            }
        }
        return out
    }

    override fun readSome(maxBytes: Int, timeoutMs: Int): ByteArray {
        if (isClosedOrRetired()) throw DiscordRpcIoException("closed")
        if (maxBytes <= 0 || timeoutMs <= 0) return ByteArray(0)
        val limit = minOf(maxBytes, IO_CHUNK_BYTES)
        val api = DiscordIpcNative.api
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        return try {
            runNativeOperation(deadlineNanos) { ws, generation, h, onAbandon ->
                ensureActive(generation)
                val read = runOverlapped(
                    h,
                    ws,
                    deadlineNanos,
                    cancelIo,
                    onAbandon,
                    { markConnectionRetiredByLateCompletion() },
                    { onNativeSubmittedForTest?.invoke() },
                ) { overlapped, transferred ->
                    submitChecked(generation) {
                        api.ReadFile(h, ws.readBuffer.memory, limit, transferred, overlapped)
                    }
                }
                if (read < 0 || read > limit) throw DiscordRpcIoException("io")
                ws.readBuffer.memory.getByteArray(0L, read)
            }
        } catch (_: DiscordRpcTimeoutException) {
            if (isClosedOrRetired()) throw DiscordRpcIoException("closed") else ByteArray(0)
        } catch (e: DiscordRpcIoException) {
            if (isClosedOrRetired()) throw DiscordRpcIoException("closed")
            if (e.message == "cancelled") ByteArray(0) else throw e
        }
    }

    override fun cancelPendingIo() {
        synchronized(stateLock) {
            cancelGeneration++
            val h = handle
            if (h != null) runCatching { cancelIo(h, null) }
        }
    }

    override fun close() {
        var workspaceToClose: IoWorkspace? = null
        var handleToClose: Pointer? = null
        var finished = false
        synchronized(stateLock) {
            val wasClosed = closed
            closed = true
            if (!wasClosed) cancelGeneration++
            val h = handle
            if (h != null && !wasClosed) runCatching { cancelIo(h, null) }
            if (activeOperations == 0) {
                val current = workspace
                workspace = null
                workspaceToClose = current
                if (pendingAbandoned == 0) {
                    finished = true
                    if (h != null) {
                        handleToClose = h
                        handle = null
                    }
                }
            }
        }
        runCatching { workspaceToClose?.close() }
        handleToClose?.let { runCatching { DiscordIpcNative.api.CloseHandle(it) } }
        if (finished) retiredLatch.countDown()
    }
}

private const val SERVER_PID_LOCK_TIMEOUT_MS = 1_000L

internal fun defaultCancelIo(handle: Pointer, overlapped: Pointer?): Int =
    try {
        DiscordIpcNative.api.CancelIoEx(handle, overlapped)
    } catch (_: Throwable) {
        0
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

    internal fun openTestPipeWithHooks(
        pipeName: String,
        resources: AbandonedIoResources,
        cancelIo: (Pointer, Pointer?) -> Int,
    ): DiscordRpcConnection {
        if (!TEST_PIPE_NAME.matches(pipeName)) throw DiscordRpcIoException("name")
        return openPipePath("\\\\.\\pipe\\$pipeName", -1, resources, cancelIo)
    }

    private fun openPipePath(
        path: String,
        pipeIndex: Int,
        resources: AbandonedIoResources = sharedAbandonedIoResources,
        cancelIo: (Pointer, Pointer?) -> Int = { h, o -> defaultCancelIo(h, o) },
    ): DiscordRpcConnection {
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
        return WindowsNamedPipeConnection(pipeIndex, pointer, resources, cancelIo)
    }
}

internal fun discordSessionIdForPid(pid: Int): Int? {
    if (!WindowsDiscordProbes.isWindows) return null
    return try {
        val ref = IntByReference(0)
        val ok = DiscordIpcNative.api.ProcessIdToSessionId(pid, ref)
        if (ok != 0) ref.value else null
    } catch (_: Throwable) {
        null
    }
}

private data class ProcessBindingSnapshot(
    val executablePath: String,
    val startEpochMs: Long,
    val active: Boolean,
)

/** Read-only peer identity lookup retaining the process handle throughout file verification. */
object WindowsDiscordPeerSource : DiscordPeerSource {
    override fun currentSessionId(): Int? {
        if (!WindowsDiscordProbes.isWindows) return null
        return try {
            discordSessionIdForPid(DiscordIpcNative.api.GetCurrentProcessId())
        } catch (_: Throwable) {
            null
        }
    }

    private fun queryProcessBinding(api: DiscordIpcKernel32, process: Pointer): ProcessBindingSnapshot? {
        var executablePath: String? = null
        var startEpochMs: Long? = null
        var active = false
        try {
            val nameBuffer = Memory(32_768L * 2L)
            try {
                val sizeRef = IntByReference(32_768)
                if (api.QueryFullProcessImageNameW(process, 0, nameBuffer, sizeRef) != 0 && sizeRef.value > 0) {
                    executablePath = nameBuffer.getWideString(0L)
                }
            } finally {
                releaseMemory(nameBuffer)
            }
            val times = Memory(32L)
            try {
                times.clear()
                if (api.GetProcessTimes(process, times, times.share(8L), times.share(16L), times.share(24L)) != 0) {
                    val low = times.getInt(0L).toLong() and 0xFFFFFFFFL
                    val high = times.getInt(4L).toLong() and 0xFFFFFFFFL
                    val fileTime = (high shl 32) or low
                    if (fileTime > 0L) {
                        val epochMs = fileTimeToEpochMs(fileTime)
                        if (epochMs > 0L) startEpochMs = epochMs
                    }
                }
            } finally {
                releaseMemory(times)
            }
            val exitCode = IntByReference(0)
            if (api.GetExitCodeProcess(process, exitCode) != 0 && exitCode.value == STILL_ACTIVE) {
                active = true
            }
        } catch (_: Throwable) {
            return null
        }
        val path = executablePath ?: return null
        val start = startEpochMs ?: return null
        return ProcessBindingSnapshot(path, start, active)
    }

    override fun lookup(pid: Long): DiscordPeerIdentity? {
        if (!WindowsDiscordProbes.isWindows) return null
        if (pid <= 0L || pid > Int.MAX_VALUE.toLong()) return null
        val api = DiscordIpcNative.api
        val process = try {
            api.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid.toInt())
        } catch (_: Throwable) {
            null
        }
        val rawProcess = process?.let { Pointer.nativeValue(it) } ?: 0L
        if (process == null || rawProcess == 0L || rawProcess == -1L) return null
        try {
            val before = queryProcessBinding(api, process) ?: return null
            if (!before.active) return null
            // Independently open the process's image pathname with a read-only handle that denies write/delete
            // sharing, and associate that handle with its exact final pathname and stable file identity.
            val associationHandle = try {
                WindowsDiscordImageVerifier.openHandleForAssociation(before.executablePath)
            } catch (_: Throwable) {
                null
            } ?: return null
            try {
                val processAssociatedIdentity = try {
                    WindowsDiscordImageVerifier.associateHandleIdentity(
                        associationHandle,
                        before.executablePath,
                    )
                } catch (_: Throwable) {
                    null
                } ?: return null
                val fileHandle = try {
                    WindowsDiscordImageVerifier.openHandleForVerification(before.executablePath)
                } catch (_: Throwable) {
                    null
                }
                val verified = if (fileHandle != null) {
                    try {
                        WindowsDiscordImageVerifier.verifyOpenFileHandle(before.executablePath, fileHandle)
                    } catch (_: Throwable) {
                        null
                    } finally {
                        runCatching { api.CloseHandle(fileHandle) }
                    }
                } else {
                    null
                }
                val after = queryProcessBinding(api, process) ?: return null
                if (!after.active || after.startEpochMs != before.startEpochMs) return null
                val beforePath = DiscordPeerPolicy.normalizeImagePath(before.executablePath) ?: return null
                val afterPath = DiscordPeerPolicy.normalizeImagePath(after.executablePath) ?: return null
                if (beforePath != afterPath) return null
                if (verified != null &&
                    !WindowsDiscordImageVerifier.sameExecutableIdentityForTest(
                        processAssociatedIdentity,
                        verified.executableIdentity,
                    )
                ) {
                    // The verified handle and the process-associated file identity must be the same file.
                    return null
                }
                return DiscordPeerIdentity(
                    pid = pid,
                    executablePath = before.executablePath,
                    sessionId = discordSessionIdForPid(pid.toInt()),
                    startEpochMs = before.startEpochMs,
                    verifiedInstallRoot = verified?.installRoot,
                    imageTrust = verified?.trust,
                    signer = verified?.signer,
                    executableIdentity = verified?.executableIdentity,
                )
            } finally {
                runCatching { api.CloseHandle(associationHandle) }
            }
        } finally {
            runCatching { api.CloseHandle(process) }
        }
    }
}
