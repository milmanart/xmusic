package win.milmanart.xmusic.desktop.discord

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.nio.charset.StandardCharsets

/** Base failure for the bounded local Discord IPC client; messages are codes only, never user data. */
open class DiscordRpcException(message: String) : Exception(message)

class DiscordRpcProtocolException(message: String) : DiscordRpcException(message)

class DiscordRpcTimeoutException(message: String = "timeout") : DiscordRpcException(message)

class DiscordRpcIoException(message: String = "io") : DiscordRpcException(message)

/** One Discord IPC frame: 8-byte little-endian opcode + payload length followed by UTF-8 JSON/bytes. */
class DiscordRpcFrame(val opcode: Int, val payload: ByteArray = ByteArray(0)) {
    init {
        if (payload.size > DiscordRpcProtocol.MAX_FRAME_BYTES) {
            throw DiscordRpcProtocolException("frame_too_large")
        }
    }

    override fun equals(other: Any?): Boolean =
        other is DiscordRpcFrame && opcode == other.opcode && payload.contentEquals(other.payload)

    override fun hashCode(): Int = 31 * opcode + payload.contentHashCode()

    override fun toString(): String = "DiscordRpcFrame(opcode=$opcode, bytes=${payload.size})"
}

data class DiscordRpcHeader(val opcode: Int, val length: Int)

/**
 * Envelope fields only. Discord responses carry a `data` object with user/activity data; the parser skips
 * that value without decoding or storing it.
 */
data class DiscordRpcEnvelope(
    val cmd: String? = null,
    val evt: String? = null,
    val nonce: String? = null,
    val success: Boolean? = null,
    val hasError: Boolean = false,
    val errorCode: Int? = null,
)

/** Minimal Discord local RPC wire protocol (§4.2): framing, handshake, SET_ACTIVITY and envelope parsing. */
object DiscordRpcProtocol {
    const val OP_HANDSHAKE = 0
    const val OP_FRAME = 1
    const val OP_CLOSE = 2
    const val OP_PING = 3
    const val OP_PONG = 4

    const val PROTOCOL_VERSION = 1
    const val HEADER_BYTES = 8
    const val MAX_FRAME_BYTES = 64 * 1024

    const val HANDSHAKE_TIMEOUT_MS = 10_000L
    const val REQUEST_TIMEOUT_MS = 3_000L
    const val CLOSE_TIMEOUT_MS = 250L

    internal const val MAX_ENVELOPE_STRING = 256
    internal const val MAX_ENVELOPE_KEY = 64
    internal const val MAX_JSON_DEPTH = 64
    internal const val MAX_PAYLOAD_TOKENS = 64

    fun encodeFrame(frame: DiscordRpcFrame): ByteArray {
        if (frame.opcode !in OP_HANDSHAKE..OP_PONG) throw DiscordRpcProtocolException("opcode")
        val length = frame.payload.size
        if (length !in 0..MAX_FRAME_BYTES) throw DiscordRpcProtocolException("frame_too_large")
        val out = ByteArray(HEADER_BYTES + length)
        writeIntLe(out, 0, frame.opcode)
        writeIntLe(out, 4, length)
        if (length > 0) frame.payload.copyInto(out, HEADER_BYTES)
        return out
    }

    fun encodeFrame(opcode: Int, payload: ByteArray = ByteArray(0)): ByteArray =
        encodeFrame(DiscordRpcFrame(opcode, payload))

    fun decodeHeader(header: ByteArray): DiscordRpcHeader {
        if (header.size != HEADER_BYTES) throw DiscordRpcProtocolException("header_size")
        val opcode = readIntLe(header, 0)
        val length = readIntLe(header, 4)
        if (length !in 0..MAX_FRAME_BYTES) throw DiscordRpcProtocolException("frame_too_large")
        if (opcode !in OP_HANDSHAKE..OP_PONG) throw DiscordRpcProtocolException("opcode")
        return DiscordRpcHeader(opcode, length)
    }

    fun headerFromBytes(header: ByteArray): DiscordRpcHeader = decodeHeader(header)

    fun buildHandshake(clientId: String): DiscordRpcFrame {
        val canonical = DiscordPolicy.canonicalActivityAppId(clientId)
            ?: throw DiscordRpcProtocolException("invalid_client_id")
        val obj = buildJsonObject {
            put("v", JsonPrimitive(PROTOCOL_VERSION))
            put("client_id", JsonPrimitive(canonical))
        }
        return DiscordRpcFrame(OP_HANDSHAKE, obj.toString().toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * SET_ACTIVITY request. When [activity] is null this is the clear form from the Discord serializer:
     * `args` contains only this PID and omits `activity` entirely.
     */
    fun buildSetActivity(pid: Long, activity: JsonObject?, nonce: String): DiscordRpcFrame {
        if (pid <= 0L) throw DiscordRpcProtocolException("pid")
        if (nonce.isBlank() || nonce.length > 128) throw DiscordRpcProtocolException("nonce")
        val args = buildJsonObject {
            put("pid", JsonPrimitive(pid))
            if (activity != null) put("activity", activity)
        }
        val obj = buildJsonObject {
            put("cmd", JsonPrimitive("SET_ACTIVITY"))
            put("args", args)
            put("nonce", JsonPrimitive(nonce))
        }
        return DiscordRpcFrame(OP_FRAME, obj.toString().toByteArray(StandardCharsets.UTF_8))
    }

    fun buildSetActivityClear(pid: Long, nonce: String): DiscordRpcFrame =
        buildSetActivity(pid, null, nonce)

    fun buildSetActivityRequest(pid: Long, activity: JsonObject?, nonce: String): DiscordRpcFrame =
        buildSetActivity(pid, activity, nonce)

    fun buildClose(clientId: String? = null): DiscordRpcFrame {
        val obj = buildJsonObject {
            put("v", JsonPrimitive(PROTOCOL_VERSION))
            val canonical = clientId?.let { DiscordPolicy.canonicalActivityAppId(it) }
            if (canonical != null) put("client_id", JsonPrimitive(canonical))
        }
        return DiscordRpcFrame(OP_CLOSE, obj.toString().toByteArray(StandardCharsets.UTF_8))
    }

    fun buildPong(payload: ByteArray): DiscordRpcFrame = DiscordRpcFrame(OP_PONG, payload)

    fun payloadUtf8(json: JsonObject): ByteArray = json.toString().toByteArray(StandardCharsets.UTF_8)

    /** Parses only envelope fields and skips `data` and all other nested values without materializing them. */
    fun parseEnvelope(payload: ByteArray): DiscordRpcEnvelope? = try {
        EnvelopeParser(payload).parse()
    } catch (_: Throwable) {
        null
    }

    private fun writeIntLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun readIntLe(source: ByteArray, offset: Int): Int =
        (source[offset].toInt() and 0xFF) or
            ((source[offset + 1].toInt() and 0xFF) shl 8) or
            ((source[offset + 2].toInt() and 0xFF) shl 16) or
            ((source[offset + 3].toInt() and 0xFF) shl 24)
}

/**
 * Incremental frame decoder used to prove partial-read framing. It enforces the 64 KiB cap as soon as the
 * header arrives, before allocating the payload.
 */
class DiscordRpcFrameAccumulator {
    private val header = ByteArray(DiscordRpcProtocol.HEADER_BYTES)
    private var headerFill = 0
    private var expected: DiscordRpcHeader? = null
    private var payload = ByteArray(0)
    private var payloadFill = 0

    /** True when at least one header or payload byte has been consumed for an incomplete frame. */
    fun hasPartialFrame(): Boolean = expected != null || headerFill != 0

    fun reset() {
        headerFill = 0
        expected = null
        payload = ByteArray(0)
        payloadFill = 0
    }

    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<DiscordRpcFrame> {
        if (offset < 0 || length < 0 || offset > chunk.size || length > chunk.size - offset) {
            throw DiscordRpcProtocolException("chunk_range")
        }
        val frames = ArrayList<DiscordRpcFrame>()
        var pos = offset
        val end = offset + length
        while (pos < end) {
            val pending = expected
            if (pending == null) {
                val need = DiscordRpcProtocol.HEADER_BYTES - headerFill
                val take = minOf(need, end - pos)
                chunk.copyInto(header, headerFill, pos, pos + take)
                headerFill += take
                pos += take
                if (headerFill == DiscordRpcProtocol.HEADER_BYTES) {
                    val parsed = try {
                        DiscordRpcProtocol.decodeHeader(header)
                    } catch (t: Throwable) {
                        reset()
                        throw t
                    }
                    if (parsed.length == 0) {
                        frames.add(DiscordRpcFrame(parsed.opcode))
                        headerFill = 0
                    } else {
                        expected = parsed
                        payload = ByteArray(parsed.length)
                        payloadFill = 0
                    }
                }
            } else {
                val need = pending.length - payloadFill
                val take = minOf(need, end - pos)
                chunk.copyInto(payload, payloadFill, pos, pos + take)
                payloadFill += take
                pos += take
                if (payloadFill == pending.length) {
                    frames.add(DiscordRpcFrame(pending.opcode, payload))
                    expected = null
                    payload = ByteArray(0)
                    payloadFill = 0
                    headerFill = 0
                }
            }
        }
        return frames
    }
}

/**
 * Strict streaming envelope scanner. It validates UTF-8, JSON string escapes, number grammar and envelope
 * field conflicts for the entire payload, while skipping nested `data` values without decoding or retaining
 * them. Only envelope fields are returned.
 */
private class EnvelopeParser(private val bytes: ByteArray) {
    private var pos = 0

    private fun peek(): Int = if (pos < bytes.size) bytes[pos].toInt() and 0xFF else -1
    private fun atEnd(): Boolean = pos >= bytes.size

    private fun skipWs() {
        while (pos < bytes.size) {
            when (bytes[pos].toInt() and 0xFF) {
                0x20, 0x09, 0x0A, 0x0D -> pos++
                else -> return
            }
        }
    }

    private fun expectByte(code: Int) {
        if (atEnd() || (bytes[pos].toInt() and 0xFF) != code) throw DiscordRpcProtocolException("json")
        pos++
    }

    private fun expectLiteral(literal: String) {
        if (pos + literal.length > bytes.size) throw DiscordRpcProtocolException("json")
        for (i in literal.indices) {
            if ((bytes[pos + i].toInt() and 0xFF) != literal[i].code) throw DiscordRpcProtocolException("json")
        }
        pos += literal.length
    }

    private fun hexValue(c: Int): Int = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

    private fun readHex4(): Int {
        if (pos + 4 > bytes.size) throw DiscordRpcProtocolException("json")
        var code = 0
        for (i in 0 until 4) {
            val h = hexValue(bytes[pos + i].toInt() and 0xFF)
            if (h < 0) throw DiscordRpcProtocolException("json")
            code = (code shl 4) or h
        }
        pos += 4
        return code
    }

    private fun readContinuation(): Int {
        if (atEnd()) throw DiscordRpcProtocolException("json")
        val b = bytes[pos].toInt() and 0xFF
        if (b and 0xC0 != 0x80) throw DiscordRpcProtocolException("json")
        pos++
        return b and 0x3F
    }

    /** Reads and strictly validates one UTF-8 scalar starting at the current lead byte. */
    private fun readUtf8CodePoint(): Int {
        val first = bytes[pos].toInt() and 0xFF
        pos++
        return when (first) {
            in 0xC2..0xDF -> {
                val cp = ((first and 0x1F) shl 6) or readContinuation()
                if (cp < 0x80) throw DiscordRpcProtocolException("utf8")
                cp
            }
            in 0xE0..0xEF -> {
                val cp = ((first and 0x0F) shl 12) or (readContinuation() shl 6) or readContinuation()
                if (cp < 0x800 || cp in 0xD800..0xDFFF) throw DiscordRpcProtocolException("utf8")
                cp
            }
            in 0xF0..0xF4 -> {
                val cp = ((first and 0x07) shl 18) or (readContinuation() shl 12) or
                    (readContinuation() shl 6) or readContinuation()
                if (cp < 0x10000 || cp > 0x10FFFF) throw DiscordRpcProtocolException("utf8")
                cp
            }
            else -> throw DiscordRpcProtocolException("utf8")
        }
    }

    private fun skipString() {
        scanString(decode = false, limit = 0)
    }

    /**
     * Reads a bounded string. Recognized envelope fields set [rejectOverflow] so an oversized value is a protocol
     * error instead of silently becoming null; unknown keys are consumed and reported as overflow (null).
     */
    private fun readString(limit: Int, rejectOverflow: Boolean = false): String? =
        scanString(decode = true, limit = limit, rejectOverflow = rejectOverflow)

    private fun scanString(decode: Boolean, limit: Int, rejectOverflow: Boolean = false): String? {
        expectByte(0x22)
        val out = if (decode) StringBuilder() else null
        var scalars = 0
        var overflow = false
        fun append(cp: Int) {
            if (!decode || overflow) return
            val builder = out ?: return
            if (scalars >= limit) {
                if (rejectOverflow) throw DiscordRpcProtocolException("field_too_long")
                overflow = true
                return
            }
            builder.appendCodePoint(cp)
            scalars++
        }
        while (true) {
            if (atEnd()) throw DiscordRpcProtocolException("json")
            val b = bytes[pos].toInt() and 0xFF
            when {
                b == 0x22 -> {
                    pos++
                    break
                }
                b == 0x5C -> {
                    pos++
                    if (atEnd()) throw DiscordRpcProtocolException("json")
                    val esc = bytes[pos].toInt() and 0xFF
                    pos++
                    when (esc) {
                        0x22 -> append(0x22)
                        0x5C -> append(0x5C)
                        0x2F -> append(0x2F)
                        0x62 -> append(0x08)
                        0x66 -> append(0x0C)
                        0x6E -> append(0x0A)
                        0x72 -> append(0x0D)
                        0x74 -> append(0x09)
                        0x75 -> {
                            val unit = readHex4()
                            if (unit in 0xD800..0xDBFF) {
                                val hasLowEscape = pos + 2 <= bytes.size &&
                                    (bytes[pos].toInt() and 0xFF) == 0x5C &&
                                    (bytes[pos + 1].toInt() and 0xFF) == 0x75
                                if (hasLowEscape) {
                                    pos += 2
                                    val low = readHex4()
                                    if (low !in 0xDC00..0xDFFF) {
                                        if (decode) throw DiscordRpcProtocolException("json")
                                    } else {
                                        append(0x10000 + ((unit - 0xD800) shl 10) + (low - 0xDC00))
                                    }
                                } else if (decode) {
                                    throw DiscordRpcProtocolException("json")
                                }
                            } else if (unit in 0xDC00..0xDFFF) {
                                if (decode) throw DiscordRpcProtocolException("json")
                            } else {
                                append(unit)
                            }
                        }
                        else -> throw DiscordRpcProtocolException("json")
                    }
                }
                b < 0x20 -> throw DiscordRpcProtocolException("json")
                b < 0x80 -> {
                    pos++
                    append(b)
                }
                else -> {
                    val cp = readUtf8CodePoint()
                    append(cp)
                }
            }
        }
        if (decode && overflow) return null
        return out?.toString()
    }

    /** Strict RFC 8259 number grammar; rejects leading zeros, '+' and missing fraction/exponent digits. */
    private fun readNumberToken(): String {
        val start = pos
        if (peek() == 0x2D) {
            pos++
            if (atEnd()) throw DiscordRpcProtocolException("json")
        }
        when (peek()) {
            0x30 -> {
                pos++
                if (!atEnd() && peek() in 0x30..0x39) throw DiscordRpcProtocolException("json")
            }
            in 0x31..0x39 -> {
                pos++
                while (!atEnd() && peek() in 0x30..0x39) pos++
            }
            else -> throw DiscordRpcProtocolException("json")
        }
        if (!atEnd() && peek() == 0x2E) {
            pos++
            if (atEnd() || peek() !in 0x30..0x39) throw DiscordRpcProtocolException("json")
            while (!atEnd() && peek() in 0x30..0x39) pos++
        }
        if (!atEnd() && (peek() == 0x65 || peek() == 0x45)) {
            pos++
            if (!atEnd() && (peek() == 0x2B || peek() == 0x2D)) pos++
            if (atEnd() || peek() !in 0x30..0x39) throw DiscordRpcProtocolException("json")
            while (!atEnd() && peek() in 0x30..0x39) pos++
        }
        return String(bytes, start, pos - start, StandardCharsets.US_ASCII)
    }

    private fun skipValue(depth: Int = 0) {
        if (depth > DiscordRpcProtocol.MAX_JSON_DEPTH) throw DiscordRpcProtocolException("json_depth")
        skipWs()
        when (peek()) {
            0x22 -> skipString()
            0x7B -> {
                expectByte(0x7B)
                skipWs()
                if (peek() == 0x7D) {
                    pos++
                    return
                }
                while (true) {
                    skipWs()
                    if (peek() != 0x22) throw DiscordRpcProtocolException("json")
                    skipString()
                    skipWs()
                    expectByte(0x3A)
                    skipValue(depth + 1)
                    skipWs()
                    when (peek()) {
                        0x2C -> pos++
                        0x7D -> {
                            pos++
                            return
                        }
                        else -> throw DiscordRpcProtocolException("json")
                    }
                }
            }
            0x5B -> {
                expectByte(0x5B)
                skipWs()
                if (peek() == 0x5D) {
                    pos++
                    return
                }
                while (true) {
                    skipValue(depth + 1)
                    skipWs()
                    when (peek()) {
                        0x2C -> pos++
                        0x5D -> {
                            pos++
                            return
                        }
                        else -> throw DiscordRpcProtocolException("json")
                    }
                }
            }
            0x74 -> expectLiteral("true")
            0x66 -> expectLiteral("false")
            0x6E -> expectLiteral("null")
            -1 -> throw DiscordRpcProtocolException("json")
            else -> {
                if (peek() == 0x2D || peek() in 0x30..0x39) {
                    readNumberToken()
                } else {
                    throw DiscordRpcProtocolException("json")
                }
            }
        }
    }

    private fun readNullableStringField(): String? = when (peek()) {
        0x22 -> readString(DiscordRpcProtocol.MAX_ENVELOPE_STRING, rejectOverflow = true)
        0x6E -> {
            expectLiteral("null")
            null
        }
        else -> throw DiscordRpcProtocolException("json")
    }

    private fun readBooleanField(): Boolean? = when (peek()) {
        0x74 -> {
            expectLiteral("true")
            true
        }
        0x66 -> {
            expectLiteral("false")
            false
        }
        0x6E -> {
            expectLiteral("null")
            null
        }
        else -> throw DiscordRpcProtocolException("json")
    }

    private fun parseErrorObject(depth: Int = 1): Int? {
        expectByte(0x7B)
        skipWs()
        var code: Int? = null
        var seenCode = false
        if (peek() == 0x7D) {
            pos++
            return null
        }
        while (true) {
            skipWs()
            if (peek() != 0x22) throw DiscordRpcProtocolException("json")
            val key = readString(DiscordRpcProtocol.MAX_ENVELOPE_KEY)
            skipWs()
            expectByte(0x3A)
            skipWs()
            if (key == "code") {
                if (seenCode) throw DiscordRpcProtocolException("duplicate_field")
                seenCode = true
                when (peek()) {
                    0x22 -> code = readString(DiscordRpcProtocol.MAX_PAYLOAD_TOKENS, rejectOverflow = true)?.toIntOrNull()
                    0x2D, in 0x30..0x39 -> code = readNumberToken().toIntOrNull()
                    else -> skipValue(depth)
                }
            } else {
                skipValue(depth)
            }
            skipWs()
            when (peek()) {
                0x2C -> pos++
                0x7D -> {
                    pos++
                    return code
                }
                else -> throw DiscordRpcProtocolException("json")
            }
        }
    }

    fun parse(): DiscordRpcEnvelope {
        skipWs()
        expectByte(0x7B)
        skipWs()
        var cmd: String? = null
        var evt: String? = null
        var nonce: String? = null
        var success: Boolean? = null
        var hasError = false
        var errorCode: Int? = null
        val seen = HashSet<String>()
        if (peek() == 0x7D) {
            pos++
            skipWs()
            if (!atEnd()) throw DiscordRpcProtocolException("json")
            return DiscordRpcEnvelope()
        }
        while (true) {
            skipWs()
            if (peek() != 0x22) throw DiscordRpcProtocolException("json")
            val key = readString(DiscordRpcProtocol.MAX_ENVELOPE_KEY)
            skipWs()
            expectByte(0x3A)
            skipWs()
            val envelopeField = key != null && key in ENVELOPE_FIELDS
            if (envelopeField && !seen.add(key!!)) throw DiscordRpcProtocolException("duplicate_field")
            when (key) {
                "cmd" -> cmd = readNullableStringField()
                "evt" -> evt = readNullableStringField()
                "nonce" -> nonce = readNullableStringField()
                "success" -> success = readBooleanField()
                "error" -> {
                    if (peek() == 0x6E) {
                        expectLiteral("null")
                        hasError = false
                        errorCode = null
                    } else {
                        hasError = true
                        errorCode = if (peek() == 0x7B) parseErrorObject(1) else {
                            skipValue(1)
                            null
                        }
                    }
                }
                else -> skipValue()
            }
            skipWs()
            when (peek()) {
                0x2C -> pos++
                0x7D -> {
                    pos++
                    break
                }
                else -> throw DiscordRpcProtocolException("json")
            }
        }
        skipWs()
        if (!atEnd()) throw DiscordRpcProtocolException("json")
        return DiscordRpcEnvelope(cmd = cmd, evt = evt, nonce = nonce, success = success, hasError = hasError, errorCode = errorCode)
    }

    private companion object {
        val ENVELOPE_FIELDS = setOf("cmd", "evt", "nonce", "success", "error")
    }
}
