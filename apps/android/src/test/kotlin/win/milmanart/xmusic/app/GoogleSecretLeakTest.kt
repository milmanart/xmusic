package win.milmanart.xmusic.app

import win.milmanart.xmusic.connect.ConnectException
import win.milmanart.xmusic.diagnostics.DiagCode
import win.milmanart.xmusic.diagnostics.DiagSeverity
import win.milmanart.xmusic.diagnostics.StructuredLog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GoogleSecretLeakTest {
    private val idMarker = "SYNTH_ID_TOKEN_ANDROID_1"
    private val cookieMarker = "SYNTH_COOKIE_ANDROID_2"
    private val emailMarker = "SYNTH_EMAIL_ANDROID_3@example.test"
    private val qrKeyMarker = "SYNTH_QR_KEY_ANDROID_4"

    @Test
    fun qrAndConnectErrorCategoriesNeverEchoMarkers() {
        val raw = "SECRET $qrKeyMarker $idMarker $cookieMarker $emailMarker"
        val categories = listOf(
            stableYtSyncAckCategory(IllegalStateException(raw)),
            stableYtSyncAckCategory(ConnectException("weird", raw)),
            YtSyncOfferState.normalizeYtSyncAckError(raw),
        )
        for (category in categories) {
            assertFalse(qrKeyMarker in category)
            assertFalse(idMarker in category)
            assertFalse(cookieMarker in category)
            assertFalse(emailMarker in category)
        }
        assertEquals("failed", stableYtSyncAckCategory(IllegalStateException(raw)))
        assertEquals("save_failed", YtSyncOfferState.normalizeYtSyncAckError(raw))

        val state = YtSyncOfferState(nowMs = { 1_000L }, ttlMs = 180_000L)
        val offer = createYtSyncOffer("d_phone")
        state.start(offer)
        assertTrue(state.beginRequest("d_pc", offer.sid, liveReady = true) != null)
        assertTrue(state.onAck("d_pc", offer.sid, ok = false, error = raw))
        val ui = state.snapshotUi()
        assertFalse(qrKeyMarker in ui.error.orEmpty())
        assertFalse(idMarker in ui.error.orEmpty())
        assertFalse(cookieMarker in ui.error.orEmpty())
        assertFalse(emailMarker in ui.error.orEmpty())
    }

    @Test
    fun diagnosticsRedactGoogleSecretMarkerClasses() {
        val reason = "id_token=$idMarker SAPISID=$cookieMarker email=$emailMarker qr_key=$qrKeyMarker " +
            "https://accounts.google.com/?access_token=$idMarker"
        val extra = "cookie=$cookieMarker token=$idMarker $emailMarker qr_key=$qrKeyMarker"
        val inputs = reason + " " + extra
        for (marker in listOf(idMarker, cookieMarker, emailMarker, qrKeyMarker)) {
            assertTrue(marker in inputs, "diagnostic input must actually contain marker $marker")
        }
        StructuredLog.record(
            code = DiagCode.CONNECT_FLAP,
            severity = DiagSeverity.WARN,
            params = mapOf("reason" to reason),
        )
        val report = StructuredLog.buildManualReport(
            version = "test",
            device = "test",
            androidApi = 0,
            extraSection = extra,
        )
        assertTrue(report.contains("[redacted]"), "redaction must have run over diagnostic inputs")
        for (marker in listOf(idMarker, cookieMarker, emailMarker, qrKeyMarker)) {
            assertFalse(marker in report, "diagnostics report leaked marker $marker")
        }
    }
}
