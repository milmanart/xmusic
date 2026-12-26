package win.milmanart.xmusic.offload

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The `xa` frame must be byte-identical to the desktop host's `pack_frame` (xmusic/connect/host.py); the vectors
 * come from the host itself (tests/test_gpu_host.py builds the same layout).
 */
class XaFrameTest {
    private fun hex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((Character.digit(s[2 * it], 16) shl 4) or Character.digit(s[2 * it + 1], 16)).toByte() }

    @Test
    fun srcDataVectorMatchesTheHost() {
        val raw = XaFrame.pack(
            kind = XaFrame.KIND_SRC_DATA,
            flags = 1,
            job = 7,
            epoch = 3,
            offset = 123_456_789_012L,
            seq = 42,
            payload = byteArrayOf(1, 2, 3, 4, 5),
        )
        assertContentEquals(hex("580102010700000003000000141a99be1c0000002a0000000102030405"), raw)
        assertEquals(24 + 5, raw.size)
    }

    @Test
    fun instPcmVectorMatchesTheHost() {
        val raw = XaFrame.pack(
            kind = XaFrame.KIND_INST_PCM,
            flags = 0,
            job = 1,
            epoch = 2,
            offset = 7_056_000L,
            seq = 0,
            payload = ByteArray(0),
        )
        assertContentEquals(hex("58010300010000000200000080aa6b000000000000000000"), raw)
        assertEquals(24, raw.size)
    }

    @Test
    fun unpackReadsEveryFieldBack() {
        val payload = ByteArray(1024) { (it and 0xFF).toByte() }
        val raw = XaFrame.pack(XaFrame.KIND_SRC_INIT, 0, 65537, 9, 0x1122334455667788L, 777, payload)
        val f = XaFrame.unpack(raw)
        assertEquals(XaFrame.KIND_SRC_INIT, f.kind)
        assertEquals(0, f.flags)
        assertEquals(65537, f.job)
        assertEquals(9, f.epoch)
        assertEquals(0x1122334455667788L, f.offset)
        assertEquals(777, f.seq)
        assertContentEquals(payload, f.payload)
        assertContentEquals(raw, f.pack())
    }

    @Test
    fun unpackRejectsForeignMagicAndShortBuffers() {
        val good = XaFrame.pack(XaFrame.KIND_SRC_DATA, 0, 1, 1, 0, 0, byteArrayOf(9))
        assertFailsWith<IllegalArgumentException> { XaFrame.unpack(ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { XaFrame.unpack(good.copyOfRange(0, 23)) }
        assertFailsWith<IllegalArgumentException> { XaFrame.unpack(good.copyOf().also { it[0] = 0x59 }) }
        assertFailsWith<IllegalArgumentException> { XaFrame.unpack(good.copyOf().also { it[1] = 2 }) }
    }

    @Test
    fun packRefusesAnOversizedPayload() {
        assertFailsWith<IllegalArgumentException> {
            XaFrame.pack(XaFrame.KIND_SRC_DATA, 0, 1, 1, 0, 0, ByteArray(XaFrame.MAX_PAYLOAD + 1))
        }
        val oversizedWire = XaFrame.pack(XaFrame.KIND_SRC_DATA, 0, 1, 1, 0, 0, byteArrayOf(1)) + ByteArray(XaFrame.MAX_PAYLOAD)
        assertFailsWith<IllegalArgumentException> {
            XaFrame.unpack(oversizedWire)
        }
    }

    @Test
    fun sourceStartsSixSecondsBeforeThePlayheadAndNeverBeforeZero() {
        assertEquals(0L, sourceStart(0))
        assertEquals(0L, sourceStart(5L * OFFLOAD_SR))
        assertEquals(1L * OFFLOAD_SR, sourceStart(7L * OFFLOAD_SR))
        assertEquals(7_056_000L - 6L * OFFLOAD_SR, sourceStart(7_056_000L))
    }

    @Test
    fun windowIsTwelveSecondsAndStopsAtTheEndOfTheTrack() {
        val cursor = 3_528_000L  // 73.5 s
        assertEquals(cursor + 12L * OFFLOAD_SR, windowUntil(cursor, durationSamples = 0))
        assertEquals(cursor + 12L * OFFLOAD_SR, windowUntil(cursor, durationSamples = 100L * OFFLOAD_SR))
        // near the end of the track the window is clamped to the last sample
        val nearEnd = 100L * OFFLOAD_SR - 48_000L
        assertEquals(100L * OFFLOAD_SR, windowUntil(nearEnd, durationSamples = 100L * OFFLOAD_SR))
        // and it never goes backwards
        val afterEnd = 100L * OFFLOAD_SR + 48_000L
        assertEquals(afterEnd, windowUntil(afterEnd, durationSamples = 100L * OFFLOAD_SR))
    }

    @Test
    fun framesStayWithinThePayloadLimit() {
        assertTrue(XaFrame.MAX_PAYLOAD == 32 * 1024)
        val big = XaFrame.pack(XaFrame.KIND_INST_PCM, 1, 1, 1, 0, 1, ByteArray(XaFrame.MAX_PAYLOAD))
        assertEquals(24 + XaFrame.MAX_PAYLOAD, big.size)
    }
}
