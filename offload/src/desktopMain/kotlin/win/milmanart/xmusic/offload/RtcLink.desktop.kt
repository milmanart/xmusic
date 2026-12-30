package win.milmanart.xmusic.offload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

// Bounded wire protocol shared byte-for-byte with native/win_rtc/src/protocol.h. No raw pointers, credentials or
// SDP/candidate/audio logging: SDP, candidates and addresses stay inside the proxy and the worker pipe.

internal const val RTC_PROTOCOL_MAJOR = 1
internal const val RTC_PROTOCOL_MINOR = 1
internal const val RTC_MAX_FRAME_BODY = 64 * 1024
internal const val RTC_MAX_XA_FRAME_BYTES = 24 + 32 * 1024  // XaFrame header + MAX_PAYLOAD (32792)
internal const val RTC_MAX_XC_BYTES = 8 * 1024
internal const val RTC_MAX_SDP_BYTES = 32 * 1024
internal const val RTC_MAX_CANDIDATE_BYTES = 2048
internal const val RTC_MAX_MID_BYTES = 128
internal const val RTC_MAX_MESSAGE_BYTES = 256
internal const val RTC_MAX_XA_BUFFERED_BYTES = 1024L * 1024L
internal const val RTC_MAX_BUFFERED_REPORT = 1L shl 40
internal const val RTC_MAX_MLINE_INDEX = 1024
internal const val RTC_MIN_FRAME_BYTES = 1024
internal const val RTC_MIN_XA_FRAME_BYTES = 1024
internal const val RTC_MIN_XC_BYTES = 256
internal const val RTC_MIN_SDP_BYTES = 512
internal const val RTC_MIN_XA_BUFFERED_BYTES = 64L * 1024L
internal const val RTC_ICE_CAP = 64
internal const val RTC_XA_CAP = 256
internal const val RTC_XC_CAP = 64
private const val RTC_WORKER_OUTBOUND_CAP = 1024 * 1024

internal val RTC_REQUIRED_FEATURES = listOf("rtc", "xa-binary", "xc-text", "lan-ice")

internal enum class RtcRole(val code: Int, val wire: String) {
    OFFERER(0, "offerer"),
    ANSWERER(1, "answerer"),
}

internal data class RtcLimits(
    val maxFrameBytes: Int = RTC_MAX_FRAME_BODY,
    val maxXaFrameBytes: Int = RTC_MAX_XA_FRAME_BYTES,
    val maxXcBytes: Int = RTC_MAX_XC_BYTES,
    val maxSdpBytes: Int = RTC_MAX_SDP_BYTES,
    val maxXaBufferedBytes: Long = RTC_MAX_XA_BUFFERED_BYTES,
) {
    fun tightened(): RtcLimits = RtcLimits(
        maxFrameBytes = minOf(maxFrameBytes, RTC_MAX_FRAME_BODY),
        maxXaFrameBytes = minOf(maxXaFrameBytes, RTC_MAX_XA_FRAME_BYTES),
        maxXcBytes = minOf(maxXcBytes, RTC_MAX_XC_BYTES),
        maxSdpBytes = minOf(maxSdpBytes, RTC_MAX_SDP_BYTES),
        maxXaBufferedBytes = minOf(maxXaBufferedBytes, RTC_MAX_XA_BUFFERED_BYTES),
    )

    fun isValidAccepted(): Boolean =
        maxFrameBytes in RTC_MIN_FRAME_BYTES..RTC_MAX_FRAME_BODY &&
            maxXaFrameBytes in RTC_MIN_XA_FRAME_BYTES..RTC_MAX_XA_FRAME_BYTES &&
            maxXcBytes in RTC_MIN_XC_BYTES..RTC_MAX_XC_BYTES &&
            maxSdpBytes in RTC_MIN_SDP_BYTES..RTC_MAX_SDP_BYTES &&
            maxXaBufferedBytes in RTC_MIN_XA_BUFFERED_BYTES..RTC_MAX_XA_BUFFERED_BYTES
}

internal class RtcProtocolException(message: String) : IllegalArgumentException(message)

internal sealed class RtcFrame {
    data class Hello(
        val major: Int,
        val minor: Int,
        val role: RtcRole,
        val appBuild: String,
        val platform: String,
        val arch: String,
        val runtimeAbi: String,
        val features: List<String>,
        val nonce: String,
        val limits: RtcLimits,
    ) : RtcFrame()

    data class Accepted(
        val major: Int,
        val minor: Int,
        val nonce: String,
        val features: List<String>,
        val limits: RtcLimits,
    ) : RtcFrame()

    data class Rejected(val code: Int, val message: String) : RtcFrame()
    data class Error(val code: Int, val message: String) : RtcFrame()
    object Offer : RtcFrame()
    data class AcceptOffer(val sdp: String) : RtcFrame()
    data class ApplyAnswer(val sdp: String) : RtcFrame()
    data class AddRemoteIce(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int) : RtcFrame()
    object Close : RtcFrame()
    object Reset : RtcFrame()
    data class SdpOffer(val sdp: String) : RtcFrame()
    data class SdpAnswer(val sdp: String) : RtcFrame()
    data class LocalIce(val candidate: String, val sdpMid: String?, val sdpMLineIndex: Int) : RtcFrame()
    object LocalIceEnd : RtcFrame()
    data class State(val state: LinkState) : RtcFrame()
    data class XaData(val bytes: ByteArray) : RtcFrame()
    data class XcText(val text: String) : RtcFrame()
    data class XaResult(val accepted: Boolean, val buffered: Long) : RtcFrame()
    data class XaBuffered(val buffered: Long) : RtcFrame()
}

internal object RtcWire {
    private const val T_HELLO = 0x01
    private const val T_ACCEPTED = 0x02
    private const val T_REJECTED = 0x03
    private const val T_ERROR = 0x04
    private const val T_OFFER = 0x10
    private const val T_ACCEPT_OFFER = 0x11
    private const val T_APPLY_ANSWER = 0x12
    private const val T_ADD_REMOTE_ICE = 0x13
    private const val T_CLOSE = 0x14
    private const val T_RESET = 0x15
    private const val T_SDP_OFFER = 0x20
    private const val T_SDP_ANSWER = 0x21
    private const val T_LOCAL_ICE = 0x22
    private const val T_LOCAL_ICE_END = 0x23
    private const val T_STATE = 0x24
    private const val T_XA_DATA = 0x30
    private const val T_XC_TEXT = 0x31
    private const val T_XA_RESULT = 0x32
    private const val T_XA_BUFFERED = 0x33

    fun encode(frame: RtcFrame): ByteArray {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        when (frame) {
            is RtcFrame.Hello -> {
                out.writeByte(T_HELLO)
                out.writeByte(checkedByte(frame.major, "major"))
                out.writeByte(checkedByte(frame.minor, "minor"))
                out.writeByte(frame.role.code)
                writeString(out, frame.appBuild, 64, allowEmpty = true)
                writeString(out, frame.platform, 32, allowEmpty = false)
                writeString(out, frame.arch, 32, allowEmpty = false)
                writeString(out, frame.runtimeAbi, 64, allowEmpty = false)
                require(frame.features.size <= 16) { "too many features" }
                out.writeShort(frame.features.size)
                for (feature in frame.features) writeString(out, feature, 32, allowEmpty = false)
                writeString(out, frame.nonce, 64, allowEmpty = false)
                writeLimits(out, frame.limits)
            }
            is RtcFrame.Accepted -> {
                out.writeByte(T_ACCEPTED)
                out.writeByte(checkedByte(frame.major, "major"))
                out.writeByte(checkedByte(frame.minor, "minor"))
                writeString(out, frame.nonce, 64, allowEmpty = false)
                require(frame.features.size <= 16) { "too many features" }
                out.writeShort(frame.features.size)
                for (feature in frame.features) writeString(out, feature, 32, allowEmpty = false)
                writeLimits(out, frame.limits)
            }
            is RtcFrame.Rejected -> {
                out.writeByte(T_REJECTED)
                out.writeShort(checkedU16(frame.code, "code"))
                writeString(out, frame.message, RTC_MAX_MESSAGE_BYTES, allowEmpty = true)
            }
            is RtcFrame.Error -> {
                out.writeByte(T_ERROR)
                out.writeShort(checkedU16(frame.code, "code"))
                writeString(out, frame.message, RTC_MAX_MESSAGE_BYTES, allowEmpty = true)
            }
            RtcFrame.Offer -> out.writeByte(T_OFFER)
            is RtcFrame.AcceptOffer -> {
                out.writeByte(T_ACCEPT_OFFER)
                writeString(out, frame.sdp, RTC_MAX_SDP_BYTES, allowEmpty = false)
            }
            is RtcFrame.ApplyAnswer -> {
                out.writeByte(T_APPLY_ANSWER)
                writeString(out, frame.sdp, RTC_MAX_SDP_BYTES, allowEmpty = false)
            }
            is RtcFrame.AddRemoteIce -> {
                out.writeByte(T_ADD_REMOTE_ICE)
                writeIce(out, frame.candidate, frame.sdpMid, frame.sdpMLineIndex)
            }
            RtcFrame.Close -> out.writeByte(T_CLOSE)
            RtcFrame.Reset -> out.writeByte(T_RESET)
            is RtcFrame.SdpOffer -> {
                out.writeByte(T_SDP_OFFER)
                writeString(out, frame.sdp, RTC_MAX_SDP_BYTES, allowEmpty = false)
            }
            is RtcFrame.SdpAnswer -> {
                out.writeByte(T_SDP_ANSWER)
                writeString(out, frame.sdp, RTC_MAX_SDP_BYTES, allowEmpty = false)
            }
            is RtcFrame.LocalIce -> {
                out.writeByte(T_LOCAL_ICE)
                writeIce(out, frame.candidate, frame.sdpMid, frame.sdpMLineIndex)
            }
            RtcFrame.LocalIceEnd -> out.writeByte(T_LOCAL_ICE_END)
            is RtcFrame.State -> {
                out.writeByte(T_STATE)
                out.writeByte(stateCode(frame.state))
            }
            is RtcFrame.XaData -> {
                require(frame.bytes.size in 1..RTC_MAX_XA_FRAME_BYTES) { "invalid xa frame size" }
                out.writeByte(T_XA_DATA)
                out.write(frame.bytes)
            }
            is RtcFrame.XcText -> {
                val text = frame.text.toByteArray(StandardCharsets.UTF_8)
                require(text.size <= RTC_MAX_XC_BYTES) { "xc text too large" }
                require(!frame.text.contains('\u0000')) { "xc text contains NUL" }
                out.writeByte(T_XC_TEXT)
                out.write(text)
            }
            is RtcFrame.XaResult -> {
                require(frame.buffered in 0..RTC_MAX_BUFFERED_REPORT) { "invalid buffered report" }
                out.writeByte(T_XA_RESULT)
                out.writeByte(if (frame.accepted) 1 else 0)
                out.writeLong(frame.buffered)
            }
            is RtcFrame.XaBuffered -> {
                require(frame.buffered in 0..RTC_MAX_BUFFERED_REPORT) { "invalid buffered report" }
                out.writeByte(T_XA_BUFFERED)
                out.writeLong(frame.buffered)
            }
        }
        out.flush()
        val body = bytes.toByteArray()
        require(body.isNotEmpty() && body.size <= RTC_MAX_FRAME_BODY) { "frame exceeds limit" }
        return body
    }

    fun decode(body: ByteArray): RtcFrame {
        if (body.isEmpty() || body.size > RTC_MAX_FRAME_BODY) throw RtcProtocolException("invalid frame length")
        val buf = ByteBuffer.wrap(body).order(ByteOrder.BIG_ENDIAN)
        try {
            val type = buf.get().toInt() and 0xFF
            val frame: RtcFrame = when (type) {
                T_HELLO -> {
                    val major = buf.get().toInt() and 0xFF
                    val minor = buf.get().toInt() and 0xFF
                    val roleCode = buf.get().toInt() and 0xFF
                    val role = RtcRole.entries.firstOrNull { it.code == roleCode }
                        ?: throw RtcProtocolException("invalid role")
                    val appBuild = readString(buf, 64, allowEmpty = true)
                    val platform = readString(buf, 32, allowEmpty = false)
                    val arch = readString(buf, 32, allowEmpty = false)
                    val runtimeAbi = readString(buf, 64, allowEmpty = false)
                    val features = readFeatures(buf)
                    val nonce = readString(buf, 64, allowEmpty = false)
                    val limits = readLimits(buf)
                    RtcFrame.Hello(major, minor, role, appBuild, platform, arch, runtimeAbi, features, nonce, limits)
                }
                T_ACCEPTED -> {
                    val major = buf.get().toInt() and 0xFF
                    val minor = buf.get().toInt() and 0xFF
                    val nonce = readString(buf, 64, allowEmpty = false)
                    val features = readFeatures(buf)
                    val limits = readLimits(buf)
                    RtcFrame.Accepted(major, minor, nonce, features, limits)
                }
                T_REJECTED -> RtcFrame.Rejected(buf.unsignedShort(), readString(buf, RTC_MAX_MESSAGE_BYTES, allowEmpty = true))
                T_ERROR -> RtcFrame.Error(buf.unsignedShort(), readString(buf, RTC_MAX_MESSAGE_BYTES, allowEmpty = true))
                T_OFFER -> RtcFrame.Offer
                T_ACCEPT_OFFER -> RtcFrame.AcceptOffer(readString(buf, RTC_MAX_SDP_BYTES, allowEmpty = false))
                T_APPLY_ANSWER -> RtcFrame.ApplyAnswer(readString(buf, RTC_MAX_SDP_BYTES, allowEmpty = false))
                T_ADD_REMOTE_ICE -> {
                    val ice = readIce(buf)
                    RtcFrame.AddRemoteIce(ice.candidate, ice.mid, ice.mline)
                }
                T_CLOSE -> RtcFrame.Close
                T_RESET -> RtcFrame.Reset
                T_SDP_OFFER -> RtcFrame.SdpOffer(readString(buf, RTC_MAX_SDP_BYTES, allowEmpty = false))
                T_SDP_ANSWER -> RtcFrame.SdpAnswer(readString(buf, RTC_MAX_SDP_BYTES, allowEmpty = false))
                T_LOCAL_ICE -> {
                    val ice = readIce(buf)
                    RtcFrame.LocalIce(ice.candidate, ice.mid, ice.mline)
                }
                T_LOCAL_ICE_END -> RtcFrame.LocalIceEnd
                T_STATE -> RtcFrame.State(stateFromCode(buf.get().toInt() and 0xFF))
                T_XA_DATA -> {
                    val remaining = buf.remaining()
                    if (remaining !in 1..RTC_MAX_XA_FRAME_BYTES) throw RtcProtocolException("invalid xa frame size")
                    val data = ByteArray(remaining)
                    buf.get(data)
                    RtcFrame.XaData(data)
                }
                T_XC_TEXT -> {
                    val remaining = buf.remaining()
                    if (remaining > RTC_MAX_XC_BYTES) throw RtcProtocolException("xc text too large")
                    val data = ByteArray(remaining)
                    buf.get(data)
                    RtcFrame.XcText(decodeUtf8(data, 0, data.size, allowNul = false))
                }
                T_XA_RESULT -> {
                    val flag = buf.get().toInt() and 0xFF
                    if (flag > 1) throw RtcProtocolException("invalid xa result flag")
                    val buffered = buf.getLong()
                    if (buffered !in 0..RTC_MAX_BUFFERED_REPORT) throw RtcProtocolException("invalid buffered report")
                    RtcFrame.XaResult(accepted = flag == 1, buffered = buffered)
                }
                T_XA_BUFFERED -> {
                    val buffered = buf.getLong()
                    if (buffered !in 0..RTC_MAX_BUFFERED_REPORT) throw RtcProtocolException("invalid buffered report")
                    RtcFrame.XaBuffered(buffered)
                }
                else -> throw RtcProtocolException("unknown frame type")
            }
            if (buf.hasRemaining()) throw RtcProtocolException("trailing frame bytes")
            return frame
        } catch (e: RtcProtocolException) {
            throw e
        } catch (_: Exception) {
            throw RtcProtocolException("malformed frame")
        }
    }

    private data class Ice(val candidate: String, val mid: String?, val mline: Int)

    private fun writeLimits(out: DataOutputStream, limits: RtcLimits) {
        out.writeInt(limits.maxFrameBytes)
        out.writeInt(limits.maxXaFrameBytes)
        out.writeInt(limits.maxXcBytes)
        out.writeInt(limits.maxSdpBytes)
        out.writeLong(limits.maxXaBufferedBytes)
    }

    private fun readLimits(buf: ByteBuffer): RtcLimits = RtcLimits(
        maxFrameBytes = buf.getInt(),
        maxXaFrameBytes = buf.getInt(),
        maxXcBytes = buf.getInt(),
        maxSdpBytes = buf.getInt(),
        maxXaBufferedBytes = buf.getLong(),
    )

    private fun writeString(out: DataOutputStream, value: String, maxBytes: Int, allowEmpty: Boolean) {
        require(!value.contains('\u0000')) { "string contains NUL" }
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        require(bytes.size <= maxBytes) { "string too large" }
        require(allowEmpty || bytes.isNotEmpty()) { "empty string" }
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    private fun readString(buf: ByteBuffer, maxBytes: Int, allowEmpty: Boolean): String {
        val len = buf.getInt()
        if (len < 0 || len > maxBytes || len > buf.remaining()) throw RtcProtocolException("invalid string")
        if (!allowEmpty && len == 0) throw RtcProtocolException("empty string")
        val bytes = ByteArray(len)
        buf.get(bytes)
        return decodeUtf8(bytes, 0, len, allowNul = false)
    }

    private fun readFeatures(buf: ByteBuffer): List<String> {
        val count = buf.getShort().toInt() and 0xFFFF
        if (count > 16) throw RtcProtocolException("too many features")
        val out = ArrayList<String>(count)
        repeat(count) {
            val feature = readString(buf, 32, allowEmpty = false)
            out.add(feature)
        }
        return out
    }

    private fun writeIce(out: DataOutputStream, candidate: String, sdpMid: String?, mline: Int) {
        writeString(out, candidate, RTC_MAX_CANDIDATE_BYTES, allowEmpty = true)
        val hasMid = sdpMid != null
        out.writeByte(if (hasMid) 1 else 0)
        if (hasMid) writeString(out, sdpMid!!, RTC_MAX_MID_BYTES, allowEmpty = true)
        require(mline in 0..RTC_MAX_MLINE_INDEX) { "invalid mline index" }
        out.writeInt(mline)
    }

    private fun readIce(buf: ByteBuffer): Ice {
        val candidate = readString(buf, RTC_MAX_CANDIDATE_BYTES, allowEmpty = true)
        val hasMid = buf.get().toInt() and 0xFF
        if (hasMid > 1) throw RtcProtocolException("invalid mid flag")
        val mid = if (hasMid == 1) readString(buf, RTC_MAX_MID_BYTES, allowEmpty = true) else null
        val mline = buf.getInt()
        if (mline !in 0..RTC_MAX_MLINE_INDEX) throw RtcProtocolException("invalid mline index")
        return Ice(candidate, mid, mline)
    }

    private fun decodeUtf8(bytes: ByteArray, offset: Int, len: Int, allowNul: Boolean): String {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val decoded = try {
            decoder.decode(ByteBuffer.wrap(bytes, offset, len)).toString()
        } catch (_: CharacterCodingException) {
            throw RtcProtocolException("invalid utf8")
        }
        if (!allowNul && decoded.contains('\u0000')) throw RtcProtocolException("NUL in text")
        return decoded
    }

    private fun checkedByte(value: Int, name: String): Int {
        require(value in 0..255) { "$name out of range" }
        return value
    }

    private fun checkedU16(value: Int, name: String): Int {
        require(value in 0..0xFFFF) { "$name out of range" }
        return value
    }

    private fun ByteBuffer.unsignedShort(): Int = getShort().toInt() and 0xFFFF

    private fun stateCode(state: LinkState): Int = when (state) {
        LinkState.NEW -> 0
        LinkState.CONNECTING -> 1
        LinkState.OPEN -> 2
        LinkState.FAILED -> 3
        LinkState.CLOSED -> 4
    }

    private fun stateFromCode(code: Int): LinkState = when (code) {
        0 -> LinkState.NEW
        1 -> LinkState.CONNECTING
        2 -> LinkState.OPEN
        3 -> LinkState.FAILED
        4 -> LinkState.CLOSED
        else -> throw RtcProtocolException("invalid state")
    }
}

internal data class RtcWorkerConfig(
    val handshakeTimeoutMs: Long = 3_000L,
    val sdpTimeoutMs: Long = 3_000L,
    val closeTimeoutMs: Long = 500L,
    val maxLaunchAttempts: Int = 2,
) {
    init {
        require(handshakeTimeoutMs > 0) { "handshakeTimeoutMs must be positive" }
        require(sdpTimeoutMs > 0) { "sdpTimeoutMs must be positive" }
        require(closeTimeoutMs > 0) { "closeTimeoutMs must be positive" }
        require(maxLaunchAttempts in 1..8) { "maxLaunchAttempts must be in 1..8" }
    }
}

internal interface RtcWorkerListener {
    fun onFrame(frame: RtcFrame)
    fun onExit()
    fun onProtocolError(message: String)
}

internal interface RtcWorkerProcess {
    fun send(frame: RtcFrame): Boolean
    fun close()
}

internal interface RtcWorkerLauncher {
    fun isAvailable(): Boolean
    fun launch(role: RtcRole, config: RtcWorkerConfig, listener: RtcWorkerListener): RtcWorkerProcess?
}

internal data class RtcWorkerPathInputs(
    val explicitWorker: String? = null,
    val explicitDir: String? = null,
    val envWorker: String? = null,
    val envDir: String? = null,
    val userDir: String? = null,
    val codeSourceDir: String? = null,
    val resourcesDir: String? = null,
    val jpackageAppPath: String? = null,
) {
    companion object {
        fun fromSystem(): RtcWorkerPathInputs {
            fun prop(name: String): String? = try {
                System.getProperty(name)
            } catch (_: Exception) {
                null
            }
            fun env(name: String): String? = try {
                System.getenv(name)
            } catch (_: Exception) {
                null
            }
            val codeSourceDir: String? = try {
                val location = RtcWorkerLocator::class.java.protectionDomain?.codeSource?.location
                if (location == null) {
                    null
                } else {
                    val file = File(location.toURI())
                    (if (file.isFile) file.parentFile else file)?.absolutePath
                }
            } catch (_: Exception) {
                null
            }
            return RtcWorkerPathInputs(
                explicitWorker = prop("xmusic.rtc.worker"),
                explicitDir = prop("xmusic.rtc.worker.dir"),
                envWorker = env("XMUSIC_RTC_WORKER"),
                envDir = env("XMUSIC_RTC_WORKER_DIR"),
                userDir = prop("user.dir"),
                codeSourceDir = codeSourceDir,
                resourcesDir = prop("compose.application.resources.dir"),
                jpackageAppPath = prop("jpackage.app-path"),
            )
        }
    }
}

private fun plainRtcWorkerFile(candidate: File, workerName: String): File? {
    if (!candidate.isAbsolute) return null
    val normalized = try {
        candidate.toPath().toAbsolutePath().normalize()
    } catch (_: Exception) {
        return null
    }
    if (normalized.fileName?.toString() != workerName) return null
    if (try { Files.isSymbolicLink(normalized) } catch (_: Exception) { true }) return null
    val plain = try {
        val attrs = Files.readAttributes(
            normalized,
            java.nio.file.attribute.BasicFileAttributes::class.java,
            java.nio.file.LinkOption.NOFOLLOW_LINKS,
        )
        attrs.isRegularFile && !attrs.isSymbolicLink && !attrs.isOther
    } catch (_: Exception) {
        false
    }
    if (!plain) return null
    return normalized.toFile()
}

/**
 * Resolves only an existing, absolute, normalized, regular non-symlink worker executable with the expected
 * filename. Explicit overrides (`xmusic.rtc.worker` / `xmusic.rtc.worker.dir`, then env equivalents) are
 * validated fail-closed and take precedence; packaged candidates live next to the app (cwd, jar/codeSource
 * dir and its parent app dir, Compose resources dir, jpackage.app-path parent). Legacy relative repository
 * layout candidates are resolved against `userDir`, so an isolated temp cwd never picks a developer build.
 */
internal fun resolveRtcWorkerExecutable(
    inputs: RtcWorkerPathInputs,
    isWindows: Boolean = isWindowsHost(),
): File? {
    val workerName = if (isWindows) "xmusic-rtc-worker.exe" else "xmusic-rtc-worker"
    fun parseDir(raw: String?, base: File?): File? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            val parsed = File(trimmed).toPath()
            val resolved = if (parsed.isAbsolute) parsed else base?.toPath()?.resolve(parsed)
            resolved?.toAbsolutePath()?.normalize()?.toFile()
        } catch (_: Exception) {
            null
        }
    }

    val userBase: File? = parseDir(inputs.userDir, null)
    fun explicitFile(raw: String?): File? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return try {
            val parsed = File(trimmed)
            if (!parsed.isAbsolute) return null
            plainRtcWorkerFile(parsed, workerName)
        } catch (_: Exception) {
            null
        }
    }
    fun explicitDirFile(raw: String?): File? {
        val dir = parseDir(raw, userBase) ?: return null
        return plainRtcWorkerFile(File(dir, workerName), workerName)
    }

    val explicitWorkerRaw = inputs.explicitWorker?.trim()?.takeIf { it.isNotEmpty() }
    if (explicitWorkerRaw != null) return explicitFile(explicitWorkerRaw)
    val explicitDirRaw = inputs.explicitDir?.trim()?.takeIf { it.isNotEmpty() }
    if (explicitDirRaw != null) return explicitDirFile(explicitDirRaw)
    val envWorkerRaw = inputs.envWorker?.trim()?.takeIf { it.isNotEmpty() }
    if (envWorkerRaw != null) return explicitFile(envWorkerRaw)
    val envDirRaw = inputs.envDir?.trim()?.takeIf { it.isNotEmpty() }
    if (envDirRaw != null) return explicitDirFile(envDirRaw)

    val candidates = LinkedHashSet<File>()
    fun addInDir(dir: File?) {
        if (dir == null) return
        val candidate = try {
            dir.toPath().resolve(workerName).toAbsolutePath().normalize().toFile()
        } catch (_: Exception) {
            null
        }
        if (candidate != null && candidate.isAbsolute) candidates.add(candidate)
    }

    addInDir(userBase)
    parseDir(inputs.resourcesDir, userBase)?.let { resourcesDir -> addInDir(resourcesDir) }
    parseDir(inputs.codeSourceDir, userBase)?.let { codeDir ->
        addInDir(codeDir)
        addInDir(File(codeDir, "resources"))
        codeDir.parentFile?.let { parent ->
            addInDir(parent)
            addInDir(File(parent, "resources"))
        }
    }
    parseDir(inputs.jpackageAppPath, userBase)?.let { appPath ->
        appPath.parentFile?.let(::addInDir)
        if (Files.isDirectory(appPath.toPath())) addInDir(appPath)
    }
    userBase?.let { base ->
        addInDir(File(base, "native/win_rtc/build/windows-x64"))
        base.parentFile?.let { addInDir(File(it, "native/win_rtc/build/windows-x64")) }
        addInDir(File(base, "native/win_rtc/build/linux-x64"))
        base.parentFile?.let { addInDir(File(it, "native/win_rtc/build/linux-x64")) }
    }
    return candidates.firstOrNull { candidate -> plainRtcWorkerFile(candidate, workerName) != null }
}

internal object RtcWorkerLocator {
    fun find(): File? = resolveRtcWorkerExecutable(RtcWorkerPathInputs.fromSystem())

    internal fun resolve(
        inputs: RtcWorkerPathInputs,
        isWindows: Boolean = isWindowsHost(),
    ): File? = resolveRtcWorkerExecutable(inputs, isWindows)
}

internal object DefaultRtcWorkerLauncher : RtcWorkerLauncher {
    override fun isAvailable(): Boolean = RtcWorkerLocator.find() != null

    override fun launch(role: RtcRole, config: RtcWorkerConfig, listener: RtcWorkerListener): RtcWorkerProcess? {
        val exe = RtcWorkerLocator.find() ?: return null
        val command = listOf(exe.absolutePath, "--parent-pid", ProcessHandle.current().pid().toString())
        return runCatching { StdioRtcWorkerProcess(command, role, config, listener) }.getOrNull()
    }
}

internal class StdioRtcWorkerProcess(
    command: List<String>,
    private val role: RtcRole,
    private val config: RtcWorkerConfig,
    private val listener: RtcWorkerListener,
) : RtcWorkerProcess {
    private val process: Process
    private val stdin: BufferedOutputStream
    private val stdout: DataInputStream
    private val queueLock = ReentrantLock()
    private val queueSignal = queueLock.newCondition()
    private val outQueue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var queueClosed = false
    private val closed = AtomicBoolean(false)
    private val closeStarted = AtomicBoolean(false)
    private val exitNotified = AtomicBoolean(false)
    private val protocolErrorNotified = AtomicBoolean(false)
    private val readerThread: Thread
    private val writerThread: Thread
    private val stderrThread: Thread

    init {
        val builder = ProcessBuilder(command)
        builder.redirectErrorStream(false)
        // Clear inherited environment: no cookies, tokens, proxy credentials or profile paths reach the worker.
        val env = builder.environment()
        env.clear()
        if (isWindowsHost()) {
            System.getenv("SYSTEMROOT")?.let { env["SYSTEMROOT"] = it }
            System.getenv("WINDIR")?.let { env["WINDIR"] = it }
        }
        process = builder.start()
        stdin = BufferedOutputStream(process.outputStream, 64 * 1024)
        stdout = DataInputStream(BufferedInputStream(process.inputStream, 64 * 1024))
        readerThread = Thread({ readLoop() }, "xmusic-rtc-reader-$role")
        writerThread = Thread({ writeLoop() }, "xmusic-rtc-writer-$role")
        stderrThread = Thread({ drainStderr() }, "xmusic-rtc-stderr-$role")
        readerThread.isDaemon = true
        writerThread.isDaemon = true
        stderrThread.isDaemon = true
        readerThread.start()
        writerThread.start()
        stderrThread.start()
    }

    override fun send(frame: RtcFrame): Boolean {
        if (closed.get()) return false
        val body = try {
            RtcWire.encode(frame)
        } catch (_: IllegalArgumentException) {
            return false
        }
        queueLock.lock()
        try {
            if (queueClosed || closed.get()) return false
            if (queuedBytes + body.size + 4 > RTC_WORKER_OUTBOUND_CAP) return false
            outQueue.addLast(body)
            queuedBytes += body.size + 4
            queueSignal.signalAll()
            return true
        } finally {
            queueLock.unlock()
        }
    }

    override fun close() {
        if (!closeStarted.compareAndSet(false, true)) return
        closed.set(true)
        queueLock.lock()
        try {
            queueClosed = true
            outQueue.clear()
            queuedBytes = 0
            queueSignal.signalAll()
        } finally {
            queueLock.unlock()
        }
        runCatching { stdin.close() }
        try {
            if (!process.waitFor(config.closeTimeoutMs, TimeUnit.MILLISECONDS)) {
                process.destroy()
                if (!process.waitFor(minOf(200L, config.closeTimeoutMs), TimeUnit.MILLISECONDS)) {
                    process.destroyForcibly()
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            runCatching { process.destroyForcibly() }
        } catch (_: Exception) {
            runCatching { process.destroyForcibly() }
        }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        runCatching { process.outputStream.close() }
        joinBounded(writerThread)
        joinBounded(readerThread)
        joinBounded(stderrThread)
    }

    private fun joinBounded(thread: Thread) {
        if (thread === Thread.currentThread()) return
        runCatching { thread.join(minOf(250L, config.closeTimeoutMs)) }
    }

    private fun writeLoop() {
        while (true) {
            val body = nextOutbound() ?: return
            val len = body.size
            try {
                stdin.write(
                    byteArrayOf(
                        (len ushr 24).toByte(),
                        (len ushr 16).toByte(),
                        (len ushr 8).toByte(),
                        len.toByte(),
                    ),
                )
                stdin.write(body)
                stdin.flush()
            } catch (_: IOException) {
                notifyExit()
                return
            }
        }
    }

    private fun nextOutbound(): ByteArray? {
        queueLock.lock()
        try {
            while (outQueue.isEmpty()) {
                if (queueClosed) return null
                try {
                    queueSignal.await()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return null
                }
            }
            val body = outQueue.removeFirst()
            queuedBytes -= body.size + 4
            return body
        } finally {
            queueLock.unlock()
        }
    }

    private fun readLoop() {
        try {
            while (true) {
                val len = stdout.readInt()
                if (len !in 1..RTC_MAX_FRAME_BODY) {
                    notifyProtocolError("invalid worker frame length")
                    return
                }
                val body = ByteArray(len)
                stdout.readFully(body)
                val frame = try {
                    RtcWire.decode(body)
                } catch (_: IllegalArgumentException) {
                    notifyProtocolError("malformed worker frame")
                    return
                }
                try {
                    listener.onFrame(frame)
                } catch (_: Throwable) {
                    // The session owns failure cleanup; a listener error must not kill the reader silently.
                    notifyProtocolError("worker frame handler failed")
                    return
                }
            }
        } catch (_: EOFException) {
            notifyExit()
        } catch (_: IOException) {
            notifyExit()
        } catch (_: Throwable) {
            notifyExit()
        }
    }

    private fun drainStderr() {
        val buffer = ByteArray(4096)
        try {
            while (process.errorStream.read(buffer) >= 0) {
                // Worker stderr is discarded: logs are redacted on the worker side and never mixed with stdout frames.
            }
        } catch (_: IOException) {
            // Process closed.
        }
    }

    private fun notifyExit() {
        if (!exitNotified.compareAndSet(false, true)) return
        try {
            listener.onExit()
        } catch (_: Throwable) {
            // Session failure handling is idempotent.
        }
    }

    private fun notifyProtocolError(message: String) {
        if (!protocolErrorNotified.compareAndSet(false, true)) return
        try {
            listener.onProtocolError(message)
        } catch (_: Throwable) {
            // Session failure handling is idempotent.
        }
    }
}

private class RetryableAttemptException(message: String) : Exception(message)
private class FatalAttemptException(message: String) : Exception(message)

internal abstract class DesktopRtcSession(
    protected val role: RtcRole,
    private val launcher: RtcWorkerLauncher,
    protected val config: RtcWorkerConfig = RtcWorkerConfig(),
    private val log: (String) -> Unit = {},
    localLanProvider: () -> List<String>? = { discoverLocalLanAddresses() },
) {
    private val lock = Any()
    private val available: Boolean = runCatching { launcher.isAvailable() }.getOrDefault(false)
    private val _state = MutableStateFlow(if (available) LinkState.NEW else LinkState.FAILED)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    private val ice = Channel<IceCand?>(RTC_ICE_CAP, BufferOverflow.DROP_OLDEST)
    val localIce: Flow<IceCand?> = ice.receiveAsFlow()
    private val xaBytes = Channel<ByteArray>(RTC_XA_CAP)
    val xaIn: Flow<ByteArray> = xaBytes.receiveAsFlow()
    private val xcText = Channel<String>(RTC_XC_CAP)
    val xcIn: Flow<String> = xcText.receiveAsFlow()

    private val localLan: List<String>? by lazy { localLanProvider() }

    private var worker: RtcWorkerProcess? = null
    private var finished = false
    private var started = false
    private var negotiating = false
    private var generation = 0
    private var activeGeneration = 0
    private var handshakeDeferred: CompletableDeferred<RtcFrame.Accepted>? = null
    private var sdpDeferred: CompletableDeferred<String>? = null
    private var expectedNonce: String? = null
    private var negotiated = RtcLimits()
    private val inFlightLengths = ArrayDeque<Int>()
    private var inFlightBytes = 0L
    private var workerBuffered = 0L
    private var answerSent = false

    fun sendXa(bytes: ByteArray): Boolean {
        var failed = false
        val result = synchronized(lock) {
            if (finished || _state.value != LinkState.OPEN) return false
            val process = worker ?: return false
            val maxFrame = minOf(RTC_MAX_XA_FRAME_BYTES, negotiated.maxXaFrameBytes)
            if (bytes.isEmpty() || bytes.size > maxFrame) return false
            val len = bytes.size.toLong()
            val cap = minOf(negotiated.maxXaBufferedBytes, RTC_MAX_XA_BUFFERED_BYTES)
            if (workerBuffered > cap || inFlightBytes > cap) return false
            if (workerBuffered < 0 || inFlightBytes < 0) return false
            if (cap - workerBuffered - inFlightBytes < len) return false
            inFlightLengths.addLast(bytes.size)
            inFlightBytes += len
            val sent = process.send(RtcFrame.XaData(bytes))
            if (!sent) failed = true
            sent
        }
        if (failed) failSession("RTC worker send failed")
        return result
    }

    fun sendXc(text: String): Boolean {
        var failed = false
        val result = synchronized(lock) {
            if (finished || _state.value != LinkState.OPEN) return false
            val process = worker ?: return false
            val encoded = text.toByteArray(StandardCharsets.UTF_8)
            val maxBytes = minOf(RTC_MAX_XC_BYTES, negotiated.maxXcBytes)
            if (encoded.size > maxBytes || text.contains('\u0000')) return false
            val sent = process.send(RtcFrame.XcText(text))
            if (!sent) failed = true
            sent
        }
        if (failed) failSession("RTC worker send failed")
        return result
    }

    val xaBuffered: Long
        get() = synchronized(lock) {
            if (finished) 0L else (workerBuffered + inFlightBytes).coerceAtLeast(0L)
        }

    fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
        if (candidate.isBlank()) return
        if (candidate.length > RTC_MAX_CANDIDATE_BYTES) return
        if (sdpMid != null && sdpMid.length > RTC_MAX_MID_BYTES) return
        if (sdpMLineIndex !in 0..RTC_MAX_MLINE_INDEX) return
        if (!IceFilter.isHostCandidate(candidate, localLan)) return
        var failed = false
        synchronized(lock) {
            if (finished) return
            val process = worker ?: return
            if (!started) return
            if (!process.send(RtcFrame.AddRemoteIce(candidate, sdpMid, sdpMLineIndex))) failed = true
        }
        if (failed) failSession("RTC worker send failed")
    }

    suspend fun offererAnswer(sdp: String) {
        val filtered = filterOutboundSdp(sdp, "answer")
        var failed = false
        synchronized(lock) {
            if (finished) throw IllegalStateException("RTC session closed")
            if (!started) throw IllegalStateException("RTC offer was not created")
            if (answerSent) throw IllegalStateException("RTC answer already applied")
            val process = worker ?: throw IllegalStateException("RTC worker unavailable")
            if (_state.value == LinkState.FAILED || _state.value == LinkState.CLOSED) {
                throw IllegalStateException("RTC session terminal")
            }
            answerSent = true
            if (!process.send(RtcFrame.ApplyAnswer(filtered))) failed = true
        }
        if (failed) {
            failSession("RTC worker send failed")
            throw IllegalStateException("RTC worker unavailable")
        }
    }

    suspend fun negotiateAnswerer(offerSdp: String): String {
        val filtered = filterOutboundSdp(offerSdp, "offer")
        return negotiate({ RtcFrame.AcceptOffer(filtered) }, "accept")
    }

    suspend fun negotiateOffer(): String = negotiate({ RtcFrame.Offer }, "offer")

    private suspend fun negotiate(startFrame: () -> RtcFrame, label: String): String {
        synchronized(lock) {
            if (!available) throw IllegalStateException("RTC worker unavailable: binary not found")
            if (finished) throw IllegalStateException("RTC session closed")
            if (started) throw IllegalStateException("RTC session already started")
            if (_state.value == LinkState.FAILED || _state.value == LinkState.CLOSED) {
                throw IllegalStateException("RTC session unavailable")
            }
            started = true
            negotiating = true
            _state.value = LinkState.CONNECTING
        }
        var attempts = 0
        try {
            while (attempts < config.maxLaunchAttempts) {
                attempts++
                var gen = 0
                val acceptedDeferred = CompletableDeferred<RtcFrame.Accepted>()
                val sdpAnswerDeferred = CompletableDeferred<String>()
                val nonce = UUID.randomUUID().toString().replace("-", "")
                synchronized(lock) {
                    if (finished) throw FatalAttemptException("RTC session closed")
                    gen = ++generation
                    activeGeneration = gen
                    handshakeDeferred = acceptedDeferred
                    sdpDeferred = sdpAnswerDeferred
                    expectedNonce = nonce
                    negotiated = RtcLimits()
                }
                val listener = object : RtcWorkerListener {
                    override fun onFrame(frame: RtcFrame) = handleFrame(gen, frame)
                    override fun onExit() = handleExit(gen)
                    override fun onProtocolError(message: String) = handleProtocolError(gen, message)
                }
                val process = try {
                    launcher.launch(role, config, listener)
                } catch (_: Throwable) {
                    null
                }
                if (process == null) {
                    throw FatalAttemptException("RTC worker unavailable: launch failed")
                }
                try {
                    var assigned = false
                    var sessionFinished = false
                    synchronized(lock) {
                        sessionFinished = finished
                        if (!finished && activeGeneration == gen) {
                            worker = process
                            assigned = true
                        }
                    }
                    if (!assigned) {
                        process.close()
                        if (sessionFinished) throw FatalAttemptException("RTC session closed")
                        throw RetryableAttemptException("RTC worker exited")
                    }
                    if (!process.send(
                            RtcFrame.Hello(
                                major = RTC_PROTOCOL_MAJOR,
                                minor = RTC_PROTOCOL_MINOR,
                                role = role,
                                appBuild = "xmusic-desktop",
                                platform = platformName(),
                                arch = archName(),
                                runtimeAbi = "rtc-1",
                                features = RTC_REQUIRED_FEATURES,
                                nonce = nonce,
                                limits = RtcLimits(),
                            ),
                        )
                    ) {
                        throw RetryableAttemptException("RTC worker handshake send failed")
                    }
                    val accepted = withTimeoutOrNull(config.handshakeTimeoutMs) { acceptedDeferred.await() }
                        ?: throw FatalAttemptException("RTC worker handshake timeout")
                    if (accepted.major != RTC_PROTOCOL_MAJOR) throw FatalAttemptException("RTC worker protocol mismatch")
                    val start = startFrame()
                    if (!process.send(start)) throw RetryableAttemptException("RTC worker $label send failed")
                    val sdp = withTimeoutOrNull(config.sdpTimeoutMs) { sdpAnswerDeferred.await() }
                        ?: throw FatalAttemptException("RTC worker $label timeout")
                    synchronized(lock) {
                        if (finished) throw FatalAttemptException("RTC session closed")
                        negotiating = false
                        handshakeDeferred = null
                        sdpDeferred = null
                    }
                    return sdp
                } catch (e: CancellationException) {
                    clearAttempt(gen, process)
                    finish(LinkState.CLOSED)
                    throw e
                } catch (e: RetryableAttemptException) {
                    clearAttempt(gen, process)
                    if (attempts >= config.maxLaunchAttempts) {
                        finish(LinkState.FAILED)
                        throw IllegalStateException(e.message ?: "RTC worker exited")
                    }
                } catch (e: Throwable) {
                    clearAttempt(gen, process)
                    finish(LinkState.FAILED)
                    if (e is IllegalStateException) throw e
                    throw IllegalStateException(e.message ?: "RTC worker failure")
                }
            }
        } catch (e: CancellationException) {
            finish(LinkState.CLOSED)
            throw e
        } catch (e: FatalAttemptException) {
            finish(LinkState.FAILED)
            throw IllegalStateException(e.message ?: "RTC worker failure")
        }
        finish(LinkState.FAILED)
        throw IllegalStateException("RTC worker unavailable")
    }

    fun close() = finish(LinkState.CLOSED)

    private fun clearAttempt(gen: Int, process: RtcWorkerProcess?) {
        var toClose: RtcWorkerProcess? = null
        synchronized(lock) {
            if (activeGeneration == gen) activeGeneration = 0
            if (process != null && worker === process) {
                worker = null
                toClose = process
            }
            handshakeDeferred = null
            sdpDeferred = null
            expectedNonce = null
            inFlightLengths.clear()
            inFlightBytes = 0
            workerBuffered = 0
        }
        toClose?.close()
    }

    private fun failSession(reason: String) {
        val cause = IllegalStateException(reason)
        val pending = synchronized(lock) {
            if (finished) return
            val list = listOfNotNull(handshakeDeferred, sdpDeferred)
            list
        }
        log(reason)
        pending.forEach { it.completeExceptionally(cause) }
        finish(LinkState.FAILED)
    }

    private fun finish(finalState: LinkState) {
        var toClose: RtcWorkerProcess? = null
        var pendingH: CompletableDeferred<RtcFrame.Accepted>? = null
        var pendingS: CompletableDeferred<String>? = null
        synchronized(lock) {
            if (finished) return
            finished = true
            negotiating = false
            activeGeneration = 0
            if (!(finalState == LinkState.CLOSED && _state.value == LinkState.FAILED)) {
                _state.value = finalState
            }
            toClose = worker
            worker = null
            pendingH = handshakeDeferred
            pendingS = sdpDeferred
            handshakeDeferred = null
            sdpDeferred = null
            expectedNonce = null
            inFlightLengths.clear()
            inFlightBytes = 0
            workerBuffered = 0
            ice.close()
            xaBytes.close()
            xcText.close()
        }
        val closedError = IllegalStateException("RTC session closed")
        pendingH?.completeExceptionally(closedError)
        pendingS?.completeExceptionally(closedError)
        toClose?.close()
    }

    private fun handleExit(gen: Int) {
        var retryable = false
        var toFinish = false
        var pendingH: CompletableDeferred<RtcFrame.Accepted>? = null
        var pendingS: CompletableDeferred<String>? = null
        synchronized(lock) {
            if (gen != activeGeneration || finished) return
            if (negotiating) {
                retryable = true
                activeGeneration = 0
                pendingH = handshakeDeferred
                pendingS = sdpDeferred
                handshakeDeferred = null
                sdpDeferred = null
            } else {
                toFinish = true
            }
        }
        if (retryable) {
            val error = RetryableAttemptException("RTC worker exited")
            pendingH?.completeExceptionally(error)
            pendingS?.completeExceptionally(error)
        }
        if (toFinish) {
            log("RTC worker exited")
            finish(LinkState.FAILED)
        }
    }

    private fun handleProtocolError(gen: Int, message: String) {
        var pendingH: CompletableDeferred<RtcFrame.Accepted>? = null
        var pendingS: CompletableDeferred<String>? = null
        synchronized(lock) {
            if (gen != activeGeneration || finished) return
            pendingH = handshakeDeferred
            pendingS = sdpDeferred
        }
        val error = FatalAttemptException(message)
        pendingH?.completeExceptionally(error)
        pendingS?.completeExceptionally(error)
        failSession("RTC worker protocol error")
    }

    private fun handleFrame(gen: Int, frame: RtcFrame) {
        var failure: String? = null
        var terminal: LinkState? = null
        var pendingH: CompletableDeferred<RtcFrame.Accepted>? = null
        var pendingS: CompletableDeferred<String>? = null
        var acceptedResult: RtcFrame.Accepted? = null
        var sdpResult: String? = null
        var completionError: Throwable? = null
        var outboundIce: IceCand? = null
        var outboundIceEnd = false
        synchronized(lock) {
            if (gen != activeGeneration || finished) return
            when (frame) {
                is RtcFrame.Accepted -> {
                    val pendingAccept = handshakeDeferred
                    if (pendingAccept == null || pendingAccept.isCompleted) {
                        failure = "RTC worker unexpected acceptance"
                    } else if (frame.major != RTC_PROTOCOL_MAJOR || frame.minor !in 1..RTC_PROTOCOL_MINOR ||
                        frame.nonce != expectedNonce || !RTC_REQUIRED_FEATURES.all { it in frame.features } ||
                        !frame.limits.isValidAccepted()
                    ) {
                        failure = "RTC worker invalid acceptance"
                        completionError = FatalAttemptException(failure!!)
                        pendingH = pendingAccept
                    } else {
                        negotiated = frame.limits
                        pendingH = pendingAccept
                        acceptedResult = frame
                    }
                }
                is RtcFrame.Rejected, is RtcFrame.Error -> {
                    val code = (frame as? RtcFrame.Rejected)?.code ?: (frame as RtcFrame.Error).code
                    failure = "RTC worker error code=$code"
                    completionError = FatalAttemptException(failure!!)
                    pendingH = handshakeDeferred
                    pendingS = sdpDeferred
                    terminal = LinkState.FAILED
                }
                is RtcFrame.SdpOffer -> {
                    if (role != RtcRole.OFFERER || sdpDeferred == null || sdpDeferred!!.isCompleted) {
                        failure = "RTC worker unexpected offer"
                    } else {
                        val filtered = filterInboundSdp(frame.sdp)
                        if (filtered == null) {
                            failure = "RTC worker malformed offer"
                        } else {
                            pendingS = sdpDeferred
                            sdpResult = filtered
                        }
                    }
                }
                is RtcFrame.SdpAnswer -> {
                    if (role != RtcRole.ANSWERER || sdpDeferred == null || sdpDeferred!!.isCompleted) {
                        failure = "RTC worker unexpected answer"
                    } else {
                        val filtered = filterInboundSdp(frame.sdp)
                        if (filtered == null) {
                            failure = "RTC worker malformed answer"
                        } else {
                            pendingS = sdpDeferred
                            sdpResult = filtered
                        }
                    }
                }
                is RtcFrame.LocalIce -> {
                    val candidate = frame.candidate
                    val mid = frame.sdpMid
                    if (candidate.isEmpty() || candidate.length > RTC_MAX_CANDIDATE_BYTES ||
                        (mid != null && mid.length > RTC_MAX_MID_BYTES) ||
                        frame.sdpMLineIndex !in 0..RTC_MAX_MLINE_INDEX
                    ) {
                        failure = "RTC worker malformed local candidate"
                    } else if (IceFilter.isHostCandidate(candidate, localLan)) {
                        outboundIce = IceCand(candidate, mid, frame.sdpMLineIndex)
                    }
                }
                RtcFrame.LocalIceEnd -> outboundIceEnd = true
                is RtcFrame.State -> {
                    when (frame.state) {
                        LinkState.NEW -> Unit
                        LinkState.CONNECTING -> if (_state.value == LinkState.NEW) _state.value = LinkState.CONNECTING
                        LinkState.OPEN -> if (!finished) _state.value = LinkState.OPEN
                        LinkState.FAILED -> terminal = LinkState.FAILED
                        LinkState.CLOSED -> terminal = LinkState.CLOSED
                    }
                }
                is RtcFrame.XaData -> {
                    val maxBytes = minOf(RTC_MAX_XA_FRAME_BYTES, negotiated.maxXaFrameBytes)
                    if (frame.bytes.isEmpty() || frame.bytes.size > maxBytes) {
                        failure = "RTC worker oversized xa frame"
                    } else if (!xaBytes.trySend(frame.bytes).isSuccess) {
                        failure = "RTC xa queue overflow"
                    }
                }
                is RtcFrame.XcText -> {
                    val maxBytes = minOf(RTC_MAX_XC_BYTES, negotiated.maxXcBytes)
                    if (frame.text.toByteArray(StandardCharsets.UTF_8).size > maxBytes ||
                        frame.text.contains('\u0000')
                    ) {
                        failure = "RTC worker oversized xc message"
                    } else if (!xcText.trySend(frame.text).isSuccess) {
                        failure = "RTC xc queue overflow"
                    }
                }
                is RtcFrame.XaResult -> {
                    if (inFlightLengths.isEmpty() || frame.buffered !in 0..RTC_MAX_BUFFERED_REPORT) {
                        failure = "RTC worker unexpected xa result"
                    } else {
                        val length = inFlightLengths.removeFirst()
                        inFlightBytes = (inFlightBytes - length).coerceAtLeast(0L)
                        workerBuffered = if (frame.accepted) {
                            frame.buffered
                        } else {
                            maxOf(frame.buffered, RTC_MAX_XA_BUFFERED_BYTES + 1)
                        }
                    }
                }
                is RtcFrame.XaBuffered -> {
                    if (frame.buffered !in 0..RTC_MAX_BUFFERED_REPORT) {
                        failure = "RTC worker invalid buffered report"
                    } else {
                        workerBuffered = frame.buffered
                    }
                }
                else -> failure = "RTC worker unexpected frame"
            }
        }
        if (completionError != null) {
            pendingH?.completeExceptionally(completionError!!)
            pendingS?.completeExceptionally(completionError!!)
        } else {
            acceptedResult?.let { pendingH?.complete(it) }
            sdpResult?.let { pendingS?.complete(it) }
        }
        outboundIce?.let { ice.trySend(it) }
        if (outboundIceEnd) ice.trySend(null)
        if (failure != null) {
            failSession(failure!!)
        } else if (terminal != null) {
            finish(terminal!!)
        }
    }

    private fun filterInboundSdp(sdp: String): String? {
        if (sdp.isEmpty()) return null
        val filtered = try {
            IceFilter.lanOnlySdp(sdp, localLan)
        } catch (_: Throwable) {
            return null
        }
        if (filtered.isEmpty()) return null
        if (filtered.toByteArray(StandardCharsets.UTF_8).size > minOf(RTC_MAX_SDP_BYTES, negotiated.maxSdpBytes)) {
            return null
        }
        return filtered
    }

    private fun filterOutboundSdp(sdp: String, label: String): String {
        if (sdp.isEmpty()) throw IllegalArgumentException("RTC $label SDP is empty")
        val filtered = IceFilter.lanOnlySdp(sdp, localLan)
        if (filtered.toByteArray(StandardCharsets.UTF_8).size > RTC_MAX_SDP_BYTES) {
            throw IllegalArgumentException("RTC $label SDP is too large")
        }
        return filtered
    }
}

internal class DesktopRtcLink internal constructor(
    launcher: RtcWorkerLauncher = DefaultRtcWorkerLauncher,
    config: RtcWorkerConfig = RtcWorkerConfig(),
    log: (String) -> Unit = {},
    localLanProvider: () -> List<String>? = { discoverLocalLanAddresses() },
) : DesktopRtcSession(RtcRole.OFFERER, launcher, config, log, localLanProvider), RtcLink {
    override suspend fun offer(): String = negotiateOffer()

    override suspend fun answer(sdp: String) = offererAnswer(sdp)
}

internal class DesktopRtcAnswerer internal constructor(
    launcher: RtcWorkerLauncher = DefaultRtcWorkerLauncher,
    config: RtcWorkerConfig = RtcWorkerConfig(),
    log: (String) -> Unit = {},
    localLanProvider: () -> List<String>? = { discoverLocalLanAddresses() },
) : DesktopRtcSession(RtcRole.ANSWERER, launcher, config, log, localLanProvider), RtcAnswerer {
    override suspend fun accept(offerSdp: String): String = negotiateAnswerer(offerSdp)
}

private fun isWindowsHost(): Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

private fun platformName(): String {
    val os = System.getProperty("os.name").orEmpty().lowercase()
    return when {
        os.startsWith("windows") -> "windows"
        os.contains("mac") || os.contains("darwin") -> "macos"
        else -> "linux"
    }
}

private fun archName(): String = when (val arch = System.getProperty("os.arch").orEmpty().lowercase()) {
    "amd64", "x86_64" -> "x64"
    "aarch64", "arm64" -> "arm64"
    "x86", "i386", "i686" -> "x86"
    else -> arch.take(32).ifEmpty { "unknown" }
}

internal fun discoverLocalLanAddresses(): List<String>? {
    val out = ArrayList<String>()
    runCatching {
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr.isLoopbackAddress || addr.isAnyLocalAddress || addr.isMulticastAddress) continue
                addr.hostAddress?.substringBefore('%')?.let(out::add)
            }
        }
    }
    return out.ifEmpty { null }
}

actual fun createRtcLink(): RtcLink = DesktopRtcLink()

actual fun createRtcAnswerer(): RtcAnswerer = DesktopRtcAnswerer()
