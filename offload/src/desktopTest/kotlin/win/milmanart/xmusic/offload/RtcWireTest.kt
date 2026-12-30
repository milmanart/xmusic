package win.milmanart.xmusic.offload

import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Wire codec vectors shared byte-for-byte with native/win_rtc/tests/win_rtc_tests.cpp. */
class RtcWireTest {
    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    private fun fromHex(text: String): ByteArray =
        ByteArray(text.length / 2) { ((Character.digit(text[2 * it], 16) shl 4) or Character.digit(text[2 * it + 1], 16)).toByte() }

    private fun hello(): RtcFrame.Hello = RtcFrame.Hello(
        major = 1,
        minor = 1,
        role = RtcRole.OFFERER,
        appBuild = "xmusic-test",
        platform = "windows",
        arch = "x64",
        runtimeAbi = "rtc-1",
        features = listOf("rtc", "xa-binary", "xc-text", "lan-ice"),
        nonce = "0123456789abcdef0123456789abcdef",
        limits = RtcLimits(),
    )

    @Test
    fun helloGoldenVectorMatchesTheWorker() {
        val expected =
            "010101000000000b786d757369632d746573740000000777696e646f777300000003783634000000057274632d31000400" +
                "0000037274630000000978612d62696e6172790000000778632d74657874000000076c616e2d6963650000002030313233" +
                "343536373839616263646566303132333435363738396162636465660001000000008018000020000000800000000000" +
                "00100000"
        val encoded = RtcWire.encode(hello())
        assertEquals(expected, hex(encoded))
        val decoded = RtcWire.decode(encoded) as RtcFrame.Hello
        assertEquals(1, decoded.major)
        assertEquals(RtcRole.OFFERER, decoded.role)
        assertEquals(hello().nonce, decoded.nonce)
        assertEquals(32792, decoded.limits.maxXaFrameBytes)
    }

    @Test
    fun iceResultAndStateGoldenVectorsMatchTheWorker() {
        val ice = RtcFrame.AddRemoteIce("candidate:1 1 udp 1 192.168.1.5 5000 typ host", "0", 0)
        assertEquals(
            "130000002d63616e6469646174653a312031207564702031203139322e3136382e312e3520353030302074797020686f7374" +
                "01000000013000000000",
            hex(RtcWire.encode(ice)),
        )
        val decodedIce = RtcWire.decode(RtcWire.encode(ice)) as RtcFrame.AddRemoteIce
        assertEquals("0", decodedIce.sdpMid)
        assertEquals(0, decodedIce.sdpMLineIndex)

        val result = RtcFrame.XaResult(accepted = true, buffered = 4096)
        assertEquals("32010000000000001000", hex(RtcWire.encode(result)))
        val decodedResult = RtcWire.decode(RtcWire.encode(result)) as RtcFrame.XaResult
        assertTrue(decodedResult.accepted)
        assertEquals(4096L, decodedResult.buffered)

        assertEquals("2402", hex(RtcWire.encode(RtcFrame.State(LinkState.OPEN))))
        assertEquals(LinkState.OPEN, (RtcWire.decode(fromHex("2402")) as RtcFrame.State).state)
    }

    @Test
    fun everyFrameTypeRoundTrips() {
        val frames = listOf(
            hello(),
            RtcFrame.Accepted(1, 1, "n", listOf("rtc"), RtcLimits()),
            RtcFrame.Rejected(7, "bad"),
            RtcFrame.Error(13, "internal"),
            RtcFrame.Offer,
            RtcFrame.AcceptOffer("v=0\r\n"),
            RtcFrame.ApplyAnswer("v=0\r\n"),
            RtcFrame.AddRemoteIce("candidate:x", null, 2),
            RtcFrame.Close,
            RtcFrame.Reset,
            RtcFrame.SdpOffer("v=0\r\n"),
            RtcFrame.SdpAnswer("v=0\r\n"),
            RtcFrame.LocalIce("candidate:y", "audio", 1),
            RtcFrame.LocalIceEnd,
            RtcFrame.State(LinkState.FAILED),
            RtcFrame.XaData(byteArrayOf(0x58, 1, 2, 3)),
            RtcFrame.XcText("{\"t\":\"host.state\"}"),
            RtcFrame.XaResult(false, 1048576L),
            RtcFrame.XaBuffered(0L),
        )
        for (frame in frames) {
            val decoded = RtcWire.decode(RtcWire.encode(frame))
            assertEquals(frame::class, decoded::class)
            when (frame) {
                is RtcFrame.XaData -> assertContentEquals(frame.bytes, (decoded as RtcFrame.XaData).bytes)
                is RtcFrame.XcText -> assertEquals(frame.text, (decoded as RtcFrame.XcText).text)
                is RtcFrame.Hello -> assertEquals(frame.nonce, (decoded as RtcFrame.Hello).nonce)
                is RtcFrame.Accepted -> assertEquals(frame.limits, (decoded as RtcFrame.Accepted).limits)
                is RtcFrame.Rejected -> assertEquals(frame, decoded)
                is RtcFrame.Error -> assertEquals(frame, decoded)
                is RtcFrame.AcceptOffer -> assertEquals(frame, decoded)
                is RtcFrame.ApplyAnswer -> assertEquals(frame, decoded)
                is RtcFrame.AddRemoteIce -> assertEquals(frame, decoded)
                is RtcFrame.SdpOffer -> assertEquals(frame, decoded)
                is RtcFrame.SdpAnswer -> assertEquals(frame, decoded)
                is RtcFrame.LocalIce -> assertEquals(frame, decoded)
                is RtcFrame.State -> assertEquals(frame, decoded)
                is RtcFrame.XaResult -> assertEquals(frame, decoded)
                is RtcFrame.XaBuffered -> assertEquals(frame, decoded)
                RtcFrame.Offer, RtcFrame.Close, RtcFrame.Reset, RtcFrame.LocalIceEnd -> assertEquals(frame, decoded)
            }
        }
    }

    @Test
    fun malformedBodiesAreRejectedStrictly() {
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(ByteArray(0)) }
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(ByteArray(RTC_MAX_FRAME_BODY + 1)) }
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x7F)) }
        // Truncated and trailing bytes.
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x24.toByte())) }
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x24, 0x02, 0x00)) }
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x24, 0x09)) }
        // Invalid helper flag and role.
        assertFailsWith<IllegalArgumentException> {
            RtcWire.decode(fromHex("32020000000000000000"))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.decode(fromHex("0101010200000000"))
        }
        // Invalid UTF-8 / NUL text.
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x31, 0xC0.toByte(), 0xAF.toByte())) }
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x31, 0xED.toByte(), 0xA0.toByte(), 0x80.toByte())) }
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x31, 'a'.code.toByte(), 0, 'b'.code.toByte())) }
        // Zero/oversized binary data and text.
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(byteArrayOf(0x30)) }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.decode(ByteArray(1 + RTC_MAX_XA_FRAME_BYTES + 1).also { it[0] = 0x30 })
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.decode(ByteArray(1 + RTC_MAX_XC_BYTES + 1).also { it[0] = 0x31; for (i in 1 until it.size) it[i] = 'a'.code.toByte() })
        }
        // Oversized / empty SDP strings: type 0x20 + u32 len 0.
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(fromHex("2000000000")) }
        val bigSdp = RTC_MAX_SDP_BYTES + 1
        val sdpBody = ByteBuffer.allocate(5 + bigSdp).order(java.nio.ByteOrder.BIG_ENDIAN)
            .put(0x20.toByte()).putInt(bigSdp).put(ByteArray(bigSdp) { 's'.code.toByte() }).array()
        assertFailsWith<IllegalArgumentException> { RtcWire.decode(sdpBody) }
        // Invalid mline index and buffered report.
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.AddRemoteIce("x", "0", RTC_MAX_MLINE_INDEX + 1))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.XaBuffered(RTC_MAX_BUFFERED_REPORT + 1))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.XaData(ByteArray(0)))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.XaData(ByteArray(RTC_MAX_XA_FRAME_BYTES + 1)))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.XcText("a".repeat(RTC_MAX_XC_BYTES + 1)))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.XcText("bad\u0000text"))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.SdpOffer("a".repeat(RTC_MAX_SDP_BYTES + 1)))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.AddRemoteIce("c".repeat(RTC_MAX_CANDIDATE_BYTES + 1), "0", 0))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.AddRemoteIce("c", "m".repeat(RTC_MAX_MID_BYTES + 1), 0))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(hello().copy(nonce = "n".repeat(65)))
        }
        assertFailsWith<IllegalArgumentException> {
            RtcWire.encode(RtcFrame.Error(1, "m".repeat(RTC_MAX_MESSAGE_BYTES + 1)))
        }
    }

    @Test
    fun limitsTightenToWorkerHardCaps() {
        val huge = RtcLimits(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Long.MAX_VALUE)
        val tight = huge.tightened()
        assertEquals(RTC_MAX_FRAME_BODY, tight.maxFrameBytes)
        assertEquals(RTC_MAX_XA_FRAME_BYTES, tight.maxXaFrameBytes)
        assertEquals(RTC_MAX_XC_BYTES, tight.maxXcBytes)
        assertEquals(RTC_MAX_SDP_BYTES, tight.maxSdpBytes)
        assertEquals(RTC_MAX_XA_BUFFERED_BYTES, tight.maxXaBufferedBytes)
        assertTrue(RtcLimits().isValidAccepted())
        assertTrue(!RtcLimits(maxFrameBytes = 0).isValidAccepted())
        assertTrue(!RtcLimits(maxXaFrameBytes = RTC_MAX_XA_FRAME_BYTES + 1).isValidAccepted())
        assertTrue(!RtcLimits(maxXaBufferedBytes = 0L).isValidAccepted())
    }
}
