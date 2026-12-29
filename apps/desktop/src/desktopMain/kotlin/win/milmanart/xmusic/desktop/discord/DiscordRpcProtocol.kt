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

    fun reset() {
        headerFill = 0
        expected = null
        payload = ByteArray(0)
        payloadFill = 0
    }

    fun feed(chunk: ByteArray, offset: Int = 0, length: Int = chunk.size - offset): List<DiscordRpcFrame> {
        if (offset < 0 || length < 0 || offset + length > chunk.size) {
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
                    val parsed = DiscordRpcProtocol.decodeHeader(header)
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

    private fun skipString() {
        expectByte(0x22)
        while (true) {
            if (atEnd()) throw DiscordRpcProtocolException("json")
            val b = bytes[pos].toInt() and 0xFF
            pos++
            if (b == 0x22) return
            if (b == 0x5C) {
                if (atEnd()) throw DiscordRpcProtocolException("json")
                pos++
            }
        }
    }

    /** Returns null for overflow (> [limit] chars); the string is still fully consumed. */
    private fun readString(limit: Int): String? {
        expectByte(0x22)
        val out = StringBuilder()
        var count = 0
        var overflow = false
        while (true) {
            if (atEnd()) throw DiscordRpcProtocolException("json")
            val b = bytes[pos].toInt() and 0xFF
            pos++
            if (b == 0x22) break
            if (b == 0x5C) {
                if (atEnd()) throw DiscordRpcProtocolException("json")
                val esc = bytes[pos].toInt() and 0xFF
                pos++
                when (esc) {
                    0x22 -> appendChar(out, '"', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x5C -> appendChar(out, '\\', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x2F -> appendChar(out, '/', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x62 -> appendChar(out, '\b', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x66 -> appendChar(out, '\u000C', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x6E -> appendChar(out, '\n', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x72 -> appendChar(out, '\r', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x74 -> appendChar(out, '\t', limit, count, overflow).also { count = it.first; overflow = it.second }
                    0x75 -> {
                        if (pos + 4 > bytes.size) throw DiscordRpcProtocolException("json")
                        var code = 0
                        for (i in 0 until 4) {
                            val h = hexValue(bytes[pos + i].toInt() and 0xFF)
                            if (h < 0) throw DiscordRpcProtocolException("json")
                            code = (code shl 4) or h
                        }
                        pos += 4
                        appendChar(out, code.toChar(), limit, count, overflow).also { count = it.first; overflow = it.second }
                    }
                    else -> throw DiscordRpcProtocolException("json")
                }
            } else if (b < 0x80) {
                if (b < 0x20) throw DiscordRpcProtocolException("json")
                appendChar(out, b.toChar(), limit, count, overflow).also { count = it.first; overflow = it.second }
            } else {
                val extra = when {
                    b and 0xE0 == 0xC0 -> 1
                    b and 0xF0 == 0xE0 -> 2
                    b and 0xF8 == 0xF0 -> 3
                    else -> throw DiscordRpcProtocolException("json")
                }
                if (pos + extra > bytes.size) throw DiscordRpcProtocolException("json")
                var code = when (extra) {
                    1 -> b and 0x1F
                    2 -> b and 0x0F
                    else -> b and 0x07
                }
                for (i in 0 until extra) {
                    val cont = bytes[pos].toInt() and 0xFF
                    pos++
                    if (cont and 0xC0 != 0x80) throw DiscordRpcProtocolException("json")
                    code = (code shl 6) or (cont and 0x3F)
                }
                if (!overflow && count < limit) {
                    if (code < 0x10000) {
                        out.append(code.toChar())
                        count++
                    } else {
                        out.appendCodePoint(code)
                        count += 2
                    }
                } else {
                    overflow = true
                }
            }
        }
        if (overflow) return null
        return out.toString()
    }

    private fun appendChar(
        out: StringBuilder,
        ch: Char,
        limit: Int,
        count: Int,
        overflow: Boolean,
    ): Pair<Int, Boolean> {
        if (overflow || count >= limit) return count to true
        out.append(ch)
        return (count + 1) to false
    }

    private fun hexValue(c: Int): Int = when (c) {
        in '0'.code..'9'.code -> c - '0'.code
        in 'a'.code..'f'.code -> c - 'a'.code + 10
        in 'A'.code..'F'.code -> c - 'A'.code + 10
        else -> -1
    }

    private fun skipNumber() {
        val start = pos
        while (pos < bytes.size) {
            val b = bytes[pos].toInt() and 0xFF
            val ok = (b in '0'.code..'9'.code) || b == '-'.code || b == '+'.code || b == '.'.code ||
                b == 'e'.code || b == 'E'.code
            if (!ok) break
            pos++
        }
        if (pos == start) throw DiscordRpcProtocolException("json")
    }

    private fun skipValue(depth: Int = 0) {
        if (depth > DiscordRpcProtocol.MAX_JSON_DEPTH) throw DiscordRpcProtocolException("json_depth")
        skipWs()
        when (val b = peek()) {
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
            else -> {
                if (b == '-'.code || b in '0'.code..'9'.code) skipNumber() else throw DiscordRpcProtocolException("json")
            }
        }
    }

    private fun readBoolean(): Boolean? {
        skipWs()
        return when (peek()) {
            0x74 -> {
                expectLiteral("true")
                true
            }
            0x66 -> {
                expectLiteral("false")
                false
            }
            else -> {
                skipValue()
                null
            }
        }
    }

    private fun readIntToken(): Int? {
        val start = pos
        while (pos < bytes.size) {
            val b = bytes[pos].toInt() and 0xFF
            val ok = (b in '0'.code..'9'.code) || b == '-'.code || b == '+'.code
            if (!ok) break
            pos++
        }
        if (pos == start) return null
        return String(bytes, start, pos - start, StandardCharsets.US_ASCII).toIntOrNull()
    }

    private fun parseErrorObject(depth: Int = 1): Int? {
        expectByte(0x7B)
        skipWs()
        var code: Int? = null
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
                when (peek()) {
                    0x22 -> code = readString(DiscordRpcProtocol.MAX_PAYLOAD_TOKENS)?.toIntOrNull()
                    '-'.code, '+'.code -> code = readIntToken()
                    else -> {
                        if (peek() in '0'.code..'9'.code) code = readIntToken() else skipValue(depth)
                    }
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
            when (key) {
                "cmd" -> cmd = if (peek() == 0x22) readString(DiscordRpcProtocol.MAX_ENVELOPE_STRING) else { skipValue(); null }
                "evt" -> evt = if (peek() == 0x22) readString(DiscordRpcProtocol.MAX_ENVELOPE_STRING) else { skipValue(); null }
                "nonce" -> nonce = if (peek() == 0x22) readString(DiscordRpcProtocol.MAX_ENVELOPE_STRING) else { skipValue(); null }
                "success" -> success = readBoolean()
                "error" -> {
                    if (peek() == 0x6E) {
                        expectLiteral("null")
                        hasError = false
                        errorCode = null
                    } else {
                        hasError = true
                        if (peek() == 0x7B) {
                            errorCode = parseErrorObject()
                        } else {
                            skipValue()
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
}
