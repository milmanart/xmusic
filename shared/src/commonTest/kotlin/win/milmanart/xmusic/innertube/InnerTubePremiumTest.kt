package win.milmanart.xmusic.innertube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InnerTubePremiumTest {
    @Test
    fun cipherAndQueryParamRewritingPreservesUrlAndUpdatesSigAndN() {
        val cipher =
            "sp=sig&s=ABC%2B123%3D&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fid%3Do-abc%26n%3DrawN99%26itag%3D774%26mime%3Daudio%252Fwebm"
        val parsed = InnerTube.parseCipherParams(cipher)
        assertEquals("sig", parsed["sp"])
        assertEquals("ABC+123=", parsed["s"])
        val baseUrl = parsed["url"]!!
        assertEquals("rawN99", InnerTube.queryParam(baseUrl, "n"))
        assertEquals("774", InnerTube.queryParam(baseUrl, "itag"))

        val updated = InnerTube.replaceQueryParams(
            baseUrl,
            mapOf("sig" to "SOLVED_SIG+1", "n" to "SOLVED_N/2"),
        )
        assertEquals("774", InnerTube.queryParam(updated, "itag"))
        assertEquals("audio/webm", InnerTube.queryParam(updated, "mime"))
        assertEquals("SOLVED_SIG+1", InnerTube.queryParam(updated, "sig"))
        assertEquals("SOLVED_N/2", InnerTube.queryParam(updated, "n"))
        assertNull(InnerTube.queryParam(updated, "missing"))
        assertTrue(updated.startsWith("https://rr1.googlevideo.com/videoplayback?"))
    }
}
