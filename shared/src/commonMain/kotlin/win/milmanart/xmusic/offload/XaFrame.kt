package win.milmanart.xmusic.offload

/**
 * One binary frame of the `xa` channel (docs/ARCHITECTURE.md §7.1): a 24-byte little-endian header and up to
 * 32 KiB of payload. Byte-identical to the desktop host's `pack_frame` (`xmusic/connect/host.py`), which is the
 * reference implementation of the protocol.
 */
data class XaFrame(
    val kind: Int,
    val flags: Int,
    val job: Int,
    val epoch: Int,
    val offset: Long,
    val seq: Int,
    val payload: ByteArray,
) {
    fun pack(): ByteArray = pack(kind, flags, job, epoch, offset, seq, payload)

    companion object {
        const val MAGIC = 0x58
        const val VERSION = 1
        const val HEADER_SIZE = 24
        const val MAX_PAYLOAD = 32 * 1024

        const val KIND_SRC_INIT = 1
        const val KIND_SRC_DATA = 2
        const val KIND_INST_PCM = 3
        const val KIND_INST_FLAC = 4   // reserved by the protocol, never sent by the desktop today
        const val KIND_SRC_END = 5

        /** Set on the last frame of a block: the last init frame, the last frame of a fragment, the last PCM frame. */
        const val FLAG_LAST = 1

        fun pack(
            kind: Int,
            flags: Int,
            job: Int,
            epoch: Int,
            offset: Long,
            seq: Int,
            payload: ByteArray,
        ): ByteArray {
            require(payload.size <= MAX_PAYLOAD) { "payload ${payload.size} exceeds $MAX_PAYLOAD" }
            val out = ByteArray(HEADER_SIZE + payload.size)
            out[0] = MAGIC.toByte()
            out[1] = VERSION.toByte()
            out[2] = kind.toByte()
            out[3] = flags.toByte()
            putInt(out, 4, job)
            putInt(out, 8, epoch)
            putLong(out, 12, offset)
            putInt(out, 20, seq)
            payload.copyInto(out, HEADER_SIZE)
            return out
        }

        /** Parses one frame; refuses a short buffer, a foreign magic/version and an oversized payload. */
        fun unpack(bytes: ByteArray): XaFrame {
            require(bytes.size >= HEADER_SIZE) { "short frame: ${bytes.size} bytes" }
            val payloadLen = bytes.size - HEADER_SIZE
            require(payloadLen <= MAX_PAYLOAD) { "oversized frame payload: $payloadLen" }
            val magic = bytes[0].toInt() and 0xFF
            val version = bytes[1].toInt() and 0xFF
            require(magic == MAGIC && version == VERSION) { "bad header magic=$magic version=$version" }
            val payload = bytes.copyOfRange(HEADER_SIZE, bytes.size)
            return XaFrame(
                kind = bytes[2].toInt() and 0xFF,
                flags = bytes[3].toInt() and 0xFF,
                job = getInt(bytes, 4),
                epoch = getInt(bytes, 8),
                offset = getLong(bytes, 12),
                seq = getInt(bytes, 20),
                payload = payload,
            )
        }

        private fun putInt(dst: ByteArray, at: Int, v: Int) {
            dst[at] = v.toByte()
            dst[at + 1] = (v ushr 8).toByte()
            dst[at + 2] = (v ushr 16).toByte()
            dst[at + 3] = (v ushr 24).toByte()
        }

        private fun putLong(dst: ByteArray, at: Int, v: Long) {
            for (i in 0 until 8) dst[at + i] = (v ushr (8 * i)).toByte()
        }

        private fun getInt(src: ByteArray, at: Int): Int =
            (src[at].toInt() and 0xFF) or
                ((src[at + 1].toInt() and 0xFF) shl 8) or
                ((src[at + 2].toInt() and 0xFF) shl 16) or
                ((src[at + 3].toInt() and 0xFF) shl 24)

        private fun getLong(src: ByteArray, at: Int): Long {
            var v = 0L
            for (i in 0 until 8) v = v or ((src[at + i].toLong() and 0xFF) shl (8 * i))
            return v
        }
    }
}

/** The track sample rate of every offload track: Opus in WebM decodes at 48 kHz (§4.1). */
const val OFFLOAD_SR = 48_000

/** The model window reaches ≈6 s back before the playhead (§7.1): the source must start this early. */
fun sourceStart(from: Long, sr: Int = OFFLOAD_SR): Long = (from - 6L * sr).coerceAtLeast(0)

/** The window the host computes: 12 s ahead of the playhead, never past the end of the track (§7.2). */
fun windowUntil(from: Long, durationSamples: Long, sr: Int = OFFLOAD_SR): Long {
    val until = from + 12L * sr
    val clamped = if (durationSamples > 0) minOf(until, durationSamples) else until
    return clamped.coerceAtLeast(from)
}
