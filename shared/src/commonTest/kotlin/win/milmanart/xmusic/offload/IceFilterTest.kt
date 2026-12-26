package win.milmanart.xmusic.offload

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A-2: the same semantics as `_is_host_candidate` / `_lan_only_sdp` in `xmusic/connect/host.py`. */
class IceFilterTest {
    @Test
    fun emptyCandidateIsEndOfCandidates() {
        assertTrue(IceFilter.isHostCandidate(""))
        assertFalse(IceFilter.isHostCandidate(" "))
        assertFalse(IceFilter.isHostCandidate("   "))
    }

    @Test
    fun onlyTypHostIsAccepted() {
        assertTrue(IceFilter.isHostCandidate("candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host"))
        assertTrue(IceFilter.isHostCandidate("candidate:2 1 udp 2130706431 192.168.1.5 50001 typ HOST"))
        assertTrue(IceFilter.isHostCandidate("candidate:3 1 udp 2130706431 fe80::1 50002 typ host generation 0"))
        assertFalse(IceFilter.isHostCandidate("candidate:4 1 udp 1686052607 203.0.113.5 50003 typ srflx raddr 192.168.1.5 rport 50000"))
        assertFalse(IceFilter.isHostCandidate("candidate:5 1 udp 41885439 198.51.100.7 50004 typ relay raddr 0.0.0.0 rport 0"))
        assertFalse(IceFilter.isHostCandidate("candidate:6 1 udp 1694498815 192.168.1.5 50005 typ prflx raddr 10.0.0.1 rport 1234"))
    }

    @Test
    fun malformedCandidateIsNotHost() {
        assertFalse(IceFilter.isHostCandidate("candidate:1 1 udp 1 192.168.1.5 50000"))
        assertFalse(IceFilter.isHostCandidate("typ"))
        assertFalse(IceFilter.isHostCandidate("candidate:1 1 udp 1 192.168.1.5 50000 typ"))
        assertFalse(IceFilter.isHostCandidate("garbage without typ token"))
    }

    @Test
    fun lanOnlySdpDropsNonHostCandidateLinesAndNormalizesLineEndings() {
        val sdp = listOf(
            "v=0",
            "o=- 1 2 IN IP4 192.168.1.5",
            "a=candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host",
            "a=candidate:2 1 udp 1686052607 203.0.113.5 50003 typ srflx raddr 192.168.1.5 rport 50000",
            "a=candidate:3 1 udp 1694498815 192.168.1.5 50005 typ prflx",
            "a=candidate:4 1 udp 41885439 198.51.100.7 50004 typ relay",
            "a=end-of-candidates",
            "",
        ).joinToString("\r\n")
        val out = IceFilter.lanOnlySdp(sdp)
        assertEquals(
            listOf(
                "v=0",
                "o=- 1 2 IN IP4 192.168.1.5",
                "a=candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host",
                "a=end-of-candidates",
            ).joinToString("\r\n") + "\r\n",
            out,
        )
        assertTrue(out.endsWith("\r\n"))
        assertFalse(out.contains("srflx"))
        assertFalse(out.contains("typ relay"))
    }

    @Test
    fun lanOnlySdpAcceptsLfOnlyAndEmptyInput() {
        val out = IceFilter.lanOnlySdp("v=0\na=candidate:1 1 udp 1 10.0.0.2 1 typ srflx\n")
        assertEquals("v=0\r\n", out)
        assertEquals("\r\n", IceFilter.lanOnlySdp(""))
    }

    @Test
    fun rejectsCgnatLoopbackUnspecifiedMulticastAndEnforcesSubnets() {
        val local = listOf("192.168.1.5", "fd12:3456:789a::5")
        assertTrue(IceFilter.isHostCandidate("candidate:1 1 udp 1 192.168.1.77 5000 typ host", local))
        assertTrue(IceFilter.isHostCandidate("candidate:2 1 udp 1 fd12:3456:789a::99 5000 typ host", local))
        assertTrue(IceFilter.isHostCandidate("candidate:3 1 udp 1 fe80::1%wlan0 5000 typ host", local))
        assertTrue(IceFilter.isHostCandidate("candidate:4 1 udp 1 peer.local 5000 typ host", local))

        assertFalse(IceFilter.isHostCandidate("candidate:5 1 udp 1 100.64.0.1 5000 typ host", local))
        assertFalse(IceFilter.isHostCandidate("candidate:6 1 udp 1 127.0.0.1 5000 typ host", local))
        assertFalse(IceFilter.isHostCandidate("candidate:7 1 udp 1 ::1 5000 typ host", local))
        assertFalse(IceFilter.isHostCandidate("candidate:8 1 udp 1 0.0.0.0 5000 typ host", local))
        assertFalse(IceFilter.isHostCandidate("candidate:9 1 udp 1 8.8.8.8 5000 typ host", local))
        assertFalse(IceFilter.isHostCandidate("candidate:10 1 udp 1 10.0.0.5 5000 typ host", local))
        assertFalse(IceFilter.isHostCandidate("candidate:11 1 udp 1 fd99::1 5000 typ host", local))
    }
}
