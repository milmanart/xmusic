package win.milmanart.xmusic.app

import java.security.MessageDigest
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.ui.YtSyncOfferUi

/**
 * Pure sender-side state for one QR session offer (Android parity with desktop `DesktopYtSyncHost`):
 * one request per code, exact sender/SID binding for ACKs, immediate key wipe when the single request copies the key
 * for sealing (plus expiry/cancel/successful ACK), and allowlisted error UI.
 */
internal class YtSyncOfferState(
    private val nowMs: () -> Long = { Platform.nowMs() },
    private val ttlMs: Long = TTL_MS,
) {
    class HeldRequest(val offer: YtSyncOffer, val key: ByteArray, val generation: Long, val recipient: String)

    var offer: YtSyncOffer? = null
        private set
    var expiresAtMs: Long = 0L
        private set
    var sent: Boolean = false
        private set
    var done: Boolean = false
        private set
    var failure: String? = null
        private set
    var expectedRecipient: String? = null
        private set
    var generation: Long = 0L
        private set

    fun start(fresh: YtSyncOffer) {
        offer?.key?.fill(0)
        offer = fresh
        expiresAtMs = nowMs() + ttlMs
        sent = false
        done = false
        failure = null
        expectedRecipient = null
        generation += 1
    }

    fun clearOffer() {
        offer?.key?.fill(0)
        offer = null
        expiresAtMs = 0L
        sent = false
        done = false
        expectedRecipient = null
        generation += 1
    }

    fun cancel() {
        clearOffer()
        failure = null
    }

    fun fail(message: String) {
        clearOffer()
        failure = message
    }

    fun expireIfDue(): Boolean {
        if (offer == null || nowMs() < expiresAtMs) return false
        clearOffer()
        failure = null
        return true
    }

    fun isLiveNow(): Boolean = offer != null && nowMs() < expiresAtMs

    fun isLive(liveReady: Boolean, deviceId: String?): Boolean {
        val held = offer ?: return false
        if (done || nowMs() >= expiresAtMs) return false
        if (!liveReady) return false
        return deviceId != null && deviceId == held.deviceId
    }

    fun beginRequest(from: String, sid: String, liveReady: Boolean): HeldRequest? {
        val held = offer ?: return null
        if (sent || done || nowMs() >= expiresAtMs || !liveReady) return null
        if (!sameSid(held.sid, sid)) return null
        if (from.isBlank() || from == held.deviceId) return null
        val key = held.key.copyOf()
        // One request per code: wipe the offer's key and retire the URI immediately; only the one-shot seal job
        // holds the key copy.
        held.key.fill(0)
        held.retireUri()
        sent = true
        expectedRecipient = from
        return HeldRequest(held, key, generation, from)
    }

    fun requestStillValid(request: HeldRequest, liveReady: Boolean): Boolean {
        if (!liveReady) return false
        if (nowMs() >= expiresAtMs) return false
        return offer === request.offer && generation == request.generation &&
            expectedRecipient == request.recipient && sent && !done
    }

    /**
     * Returns true when the ACK was addressed to this offer's current recipient/SID and applied.
     * `ok=true` retires the offer and wipes the one-time key; `ok=false` only records an allowlisted failure and
     * keeps the key until retry/cancel/expiry.
     */
    fun onAck(from: String, sid: String, ok: Boolean, error: String): Boolean {
        val held = offer ?: return false
        if (done || !sent) return false
        if (expectedRecipient == null || expectedRecipient != from) return false
        if (!sameSid(held.sid, sid)) return false
        if (ok) {
            clearOffer()
            done = true
            failure = null
        } else {
            failure = normalizeYtSyncAckError(error)
        }
        return true
    }

    fun snapshotUi(): YtSyncOfferUi {
        val held = offer
        return YtSyncOfferUi(
            uri = held?.uri,
            remainingSec = if (held == null || expiresAtMs <= 0L) 0 else ((expiresAtMs - nowMs()) / 1_000).coerceAtLeast(0).toInt(),
            sent = sent,
            done = done,
            error = failure,
        )
    }

    private fun sameSid(a: String, b: String): Boolean =
        MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))

    companion object {
        private const val TTL_MS = 90_000L

        /** Only fixed protocol categories reach the UI; arbitrary peer text is never echoed. */
        fun normalizeYtSyncAckError(error: String): String {
            val clean = error.trim().lowercase()
            return when (clean) {
                "save_failed", "expired", "not_signed_in", "cancelled", "not_xmusic",
                "invalid_qr", "invalid_uri", "bad_qr", "failed",
                -> clean
                else -> "save_failed"
            }
        }
    }
}
