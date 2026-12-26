package win.milmanart.xmusic.diagnostics

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StructuredLogTest {
    @Test
    fun allowlistFiltersUnknownKeysAndRedactsSecrets() {
        StructuredLog.clear()
        val ev = StructuredLog.record(
            code = DiagCode.PLAY_RESOLVE_FAIL,
            severity = DiagSeverity.ERROR,
            params = mapOf(
                "track_title" to "Secret Song Name",
                "reason" to "GET https://example.com/v?sig=abc&token=xyz Cookie=SAPISID=123 user@test.com /data/user/0/app/db",
                "http" to "403",
            ),
            monoMs = 10L,
            utcMs = 20L,
        )
        assertFalse("track_title" in ev.params)
        val r = ev.params.getValue("reason")
        assertFalse("sig=abc" in r)
        assertFalse("SAPISID=123" in r)
        assertFalse("user@test.com" in r)
        assertFalse("/data/user/0/app/db" in r)
        assertTrue("[redacted]" in r)
        assertTrue("[email]" in r)
        assertTrue("[path]" in r)

        val report = StructuredLog.buildManualReport("0.1.62", "TestPhone", 35)
        assertTrue("PLAY_RESOLVE_FAIL" in report)
        assertTrue("http=403" in report)
    }
}
