package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YtSyncOfferStateTest {
    @Test
    fun ackRequiresExpectedRecipientAndSidThenWipesKey() {
        var now = 1_000L
        val state = YtSyncOfferState(nowMs = { now }, ttlMs = 180_000L)
        val offer = createYtSyncOffer("d_phone")
        state.start(offer)
        val request = assertNotNull(state.beginRequest(from = "d_pc", sid = offer.sid, liveReady = true))
        assertTrue(state.requestStillValid(request, liveReady = true))
        assertTrue(offer.key.all { it == 0.toByte() }, "offer key must be wiped immediately on beginRequest")
        assertNull(offer.uri, "encoded-key URI must be retired on consumption")
        assertNull(state.snapshotUi().uri, "UI must not retain the consumed URI")
        // Expiry makes a pending final delivery invalid even without waiting for the ticker.
        now += 180_001L
        assertFalse(state.requestStillValid(request, liveReady = true), "expired request must not pass final gate")
        now -= 180_001L
        assertTrue(request.key.any { it != 0.toByte() }, "one-shot request copy must still hold the key for sealing")
        assertFalse(state.beginRequest(from = "d_other", sid = offer.sid, liveReady = true) != null, "one request per code")

        // ACK from an unexpected sender / wrong SID is ignored and does not wipe or complete the offer.
        assertFalse(state.onAck("d_evil", offer.sid, ok = true, error = ""))
        assertFalse(state.onAck("d_pc", "wrong-sid", ok = true, error = ""))
        assertNotNull(state.offer)
        assertFalse(state.done)

        // Raw peer error text is never stored in UI state; only allowlisted categories survive.
        assertTrue(state.onAck("d_pc", offer.sid, ok = false, error = "SECRET-PEER-MARKER token=abc"))
        assertEquals("save_failed", state.snapshotUi().error)
        assertFalse(state.snapshotUi().error.orEmpty().contains("MARKER"))

        assertTrue(state.onAck("d_pc", offer.sid, ok = true, error = ""))
        assertNull(state.offer)
        assertTrue(state.done)
        assertTrue(offer.key.all { it == 0.toByte() }, "key must be wiped on ACK")
        request.key.fill(0)
    }

    @Test
    fun expiryWipesKeyAndClearsOffer() {
        var now = 1_000L
        val state = YtSyncOfferState(nowMs = { now }, ttlMs = 180_000L)
        val offer = createYtSyncOffer("d_phone")
        state.start(offer)
        assertFalse(state.expireIfDue())
        now += 180_001L
        assertTrue(state.expireIfDue())
        assertNull(state.offer)
        assertNull(state.snapshotUi().uri)
        assertTrue(offer.key.all { it == 0.toByte() }, "key must be wiped on expiry")
        assertFalse(state.beginRequest(from = "d_pc", sid = offer.sid, liveReady = true) != null)
    }

    @Test
    fun defaultOfferTtlIsShortenedTo90Seconds() {
        var now = 1_000L
        val state = YtSyncOfferState(nowMs = { now })
        state.start(createYtSyncOffer("d_phone"))
        assertEquals(90, state.snapshotUi().remainingSec)
        now += 89_999L
        assertFalse(state.expireIfDue())
        now += 1L
        assertTrue(state.expireIfDue())
    }

    @Test
    fun cancelAndFailWipeKeyAndAllowlistErrors() {
        val state = YtSyncOfferState(nowMs = { 500L }, ttlMs = 180_000L)
        val offer1 = createYtSyncOffer("d_phone")
        state.start(offer1)
        state.cancel()
        assertNull(state.offer)
        assertTrue(offer1.key.all { it == 0.toByte() })
        assertEquals("expired", YtSyncOfferState.normalizeYtSyncAckError(" EXPIRED "))
        assertEquals("save_failed", YtSyncOfferState.normalizeYtSyncAckError("raw broker text SECRET"))
    }

    @Test
    fun automaticOfferBindsPromptSenderAndLinkIdBeforeConsumingKey() {
        var now = 5_000L
        val state = YtSyncOfferState(nowMs = { now })
        val offer = createYtSyncOffer("d_phone")
        state.start(offer, linkId = "rid-1", ref = "123456", preboundRecipient = "d_pc", expiresAtMsOverride = now + 30_000L)
        assertEquals("rid-1", state.snapshotUi().linkId)
        assertEquals("123456", state.snapshotUi().ref)
        assertEquals(30, state.snapshotUi().remainingSec)
        // Wrong/missing prompt id or wrong sender is rejected before the one-shot key is spent.
        assertNull(state.beginRequest(from = "d_pc", sid = offer.sid, liveReady = true, requestLinkId = null))
        assertNull(state.beginRequest(from = "d_pc", sid = offer.sid, liveReady = true, requestLinkId = "other"))
        assertNull(state.beginRequest(from = "d_evil", sid = offer.sid, liveReady = true, requestLinkId = "rid-1"))
        assertTrue(offer.key.any { it != 0.toByte() }, "rejected requests must not wipe the key")
        assertTrue(state.snapshotUi().uri != null)
        val request = assertNotNull(state.beginRequest(from = "d_pc", sid = offer.sid, liveReady = true, requestLinkId = "rid-1"))
        assertTrue(offer.key.all { it == 0.toByte() })
        assertTrue(state.snapshotUi().sent)
        request.key.fill(0)
        assertTrue(state.onAck("d_pc", offer.sid, ok = true, error = ""))
        assertTrue(state.snapshotUi().done)
        assertEquals("rid-1", state.snapshotUi().linkId, "terminal done snapshot keeps prompt identity")
        assertEquals("123456", state.snapshotUi().ref)
    }

    @Test
    fun automaticValidationFailureKeepsPromptIdAndWipesMaterial() {
        val state = YtSyncOfferState(nowMs = { 1_000L })
        val old = createYtSyncOffer("d_phone")
        state.start(old)
        state.failForLink("rid-2", "not_signed_in")
        assertNull(state.offer)
        assertTrue(old.key.all { it == 0.toByte() })
        val ui = state.snapshotUi()
        assertEquals("not_signed_in", ui.error)
        assertEquals("rid-2", ui.linkId)
        assertNull(ui.ref)
        assertNull(ui.uri)
        // Manual failure never leaks a previous automatic prompt id.
        val manual = createYtSyncOffer("d_phone")
        state.start(manual)
        state.failManual("offline")
        assertNull(state.snapshotUi().linkId)
        assertNull(state.snapshotUi().error?.let { state.snapshotUi().ref })
    }
}
