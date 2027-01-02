package win.milmanart.xmusic.app

import androidx.activity.ComponentActivity
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectException
import win.milmanart.xmusic.connect.linkShownReference
import win.milmanart.xmusic.tr

data class YtSyncPayload(val deviceId: String, val sid: String, val key: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is YtSyncPayload) return false
        return deviceId == other.deviceId && sid == other.sid && key.contentEquals(other.key)
    }

    override fun hashCode(): Int {
        var r = deviceId.hashCode()
        r = 31 * r + sid.hashCode()
        r = 31 * r + key.contentHashCode()
        return r
    }
}

/** Parses `xmusic://yt-sync?d=<pc_device_id>&s=<sid>&k=<base64url_32B>` scanned from the PC QR modal. */
fun parseYtSyncUri(raw: String): YtSyncPayload? = runCatching {
    val uri = URI(raw.trim())
    if (uri.scheme != "xmusic" || (uri.host != "yt-sync" && uri.host != "link")) return null
    val query = uri.rawQuery ?: return null
    val params = LinkedHashMap<String, String>()
    for (part in query.split('&')) {
        val eq = part.indexOf('=')
        if (eq > 0) {
            val k = URLDecoder.decode(part.substring(0, eq), "UTF-8")
            val v = URLDecoder.decode(part.substring(eq + 1), "UTF-8")
            params[k] = v
        }
    }
    val deviceId = params["d"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val sid = params["s"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val keyB64 = params["k"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val key = Base64.getUrlDecoder().decode(keyB64)
    if (key.size != 32) {
        key.fill(0)
        return null
    }
    YtSyncPayload(deviceId = deviceId, sid = sid, key = key)
}.getOrNull()

/** A short-lived offer of this phone's YouTube Music session: the QR another device scans to pull it. */
class YtSyncOffer(val deviceId: String, val sid: String, val key: ByteArray, uri: String) {
    /** Retired (nulled) as soon as the single request consumes the key so the encoded key is not retained. */
    @Volatile
    var uri: String? = uri

    internal fun retireUri() {
        uri = null
    }
}

/** Builds the `xmusic://yt-sync?d=<device_id>&s=<sid>&k=<base64url_32B>` QR payload of this phone. */
fun createYtSyncOffer(deviceId: String): YtSyncOffer {
    val random = SecureRandom()
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val sid = encoder.encodeToString(ByteArray(16).also { random.nextBytes(it) })
    val key = ByteArray(32).also { random.nextBytes(it) }
    return YtSyncOffer(deviceId, sid, key, "xmusic://yt-sync?d=$deviceId&s=$sid&k=${encoder.encodeToString(key)}")
}

private const val MAX_YT_SYNC_CIPHERTEXT_BYTES = MAX_YOUTUBE_COOKIE_BYTES + 64

/** AES-256-GCM encrypts this phone's YouTube Music cookies for one sender/receiver pair, session ID and challenge. */
fun sealYtSync(
    key: ByteArray,
    sid: String,
    senderDeviceId: String,
    receiverDeviceId: String,
    challenge: String,
    cookieHeader: String,
): Pair<String, String> {
    require(key.size == 32) { tr("Неверный ключ шифрования", "Invalid encryption key") }
    val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD("$sid:$senderDeviceId:$receiverDeviceId:$challenge".toByteArray(Charsets.UTF_8))
    val plainBytes = cookieHeader.toByteArray(Charsets.UTF_8)
    val ct = try {
        cipher.doFinal(plainBytes)
    } finally {
        plainBytes.fill(0)
    }
    val enc = Base64.getUrlEncoder().withoutPadding()
    return enc.encodeToString(nonce) to enc.encodeToString(ct)
}

/** AES-256-GCM decrypts YouTube Music session cookies sent by the linked PC over the broker. */
fun decryptYtSync(
    key: ByteArray,
    sid: String,
    senderDeviceId: String,
    myDeviceId: String,
    challenge: String,
    nonceB64: String,
    ctB64: String,
): String = decryptYtSyncObserved(key, sid, senderDeviceId, myDeviceId, challenge, nonceB64, ctB64) { }

internal fun decryptYtSyncObserved(
    key: ByteArray,
    sid: String,
    senderDeviceId: String,
    myDeviceId: String,
    challenge: String,
    nonceB64: String,
    ctB64: String,
    observePlainBytes: (ByteArray) -> Unit,
): String {
    require(key.size == 32) { tr("Неверный ключ шифрования", "Invalid encryption key") }
    val nonceRaw = nonceB64.trim()
    val ctRaw = ctB64.trim()
    val maxEncodedChars = ((MAX_YT_SYNC_CIPHERTEXT_BYTES.toLong() + 2L) / 3L) * 4L
    require(nonceRaw.length <= 32 && ctRaw.length.toLong() <= maxEncodedChars) {
        tr("Повреждённые данные сессии", "Corrupted session data")
    }
    val dec = Base64.getUrlDecoder()
    val nonce = dec.decode(nonceRaw)
    val ct = dec.decode(ctRaw)
    require(nonce.size == 12 && ct.size in 16..MAX_YT_SYNC_CIPHERTEXT_BYTES) {
        tr("Повреждённые данные сессии", "Corrupted session data")
    }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD("$sid:$senderDeviceId:$myDeviceId:$challenge".toByteArray(Charsets.UTF_8))
    val plainBytes = cipher.doFinal(ct)
    try {
        observePlainBytes(plainBytes)
        val plain = String(plainBytes, Charsets.UTF_8)
        val sanitized = sanitizeYouTubeCookieHeader(plain)
            ?: throw IllegalArgumentException(tr("В ответе нет кук YouTube Music", "The response has no YouTube Music cookies"))
        require(hasYouTubeSessionCookie(sanitized)) {
            tr("В ответе нет кук YouTube Music", "The response has no YouTube Music cookies")
        }
        return sanitized
    } finally {
        plainBytes.fill(0)
    }
}

/** Opens Google Play Services' no-permission QR scanner UI and returns the raw scanned string. */
suspend fun scanQrCode(activity: ComponentActivity): Result<String> = suspendCancellableCoroutine { cont ->
    val opts = GmsBarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .enableAutoZoom()
        .build()
    val scanner = GmsBarcodeScanning.getClient(activity, opts)
    scanner.startScan()
        .addOnSuccessListener { barcode ->
            val raw = barcode.rawValue?.trim().orEmpty()
            if (cont.isActive) {
                if (raw.isEmpty()) cont.resume(Result.failure(IllegalStateException(tr("Пустой QR-код", "Empty QR code"))))
                else cont.resume(Result.success(raw))
            }
        }
        .addOnCanceledListener {
            if (cont.isActive) {
                cont.resume(Result.failure(IllegalStateException(tr("Сканирование отменено", "Scan cancelled"))))
            }
        }
        .addOnFailureListener { _ ->
            if (cont.isActive) {
                cont.resume(
                    Result.failure(
                        IllegalStateException(tr("Не удалось открыть сканер QR", "Could not open the QR scanner")),
                    ),
                )
            }
        }
}

private class YtSyncReceiveFailure(val code: String, message: String) : Exception(message)

private fun receiveFailureMessage(): String =
    tr("Не удалось получить сессию с другого устройства", "Could not get the session from the other device")

private fun notXmusicMessage(): String = tr("Это не QR-код xMusic", "This is not an xMusic QR code")

/** Fixed ACK/log categories only; raw exception text never leaves the process or reaches the peer. */
internal fun stableYtSyncAckCategory(t: Throwable): String = when (t) {
    is YtSyncReceiveFailure -> when (t.code) {
        "expired", "not_signed_in", "cancelled", "not_ready", "self", "stale", "save_failed",
        "invalid_qr", "invalid_uri", "bad_qr", "not_xmusic", "replay", "offline", "failed",
        -> t.code
        else -> "failed"
    }
    is ConnectException -> when (t.code) {
        "expired", "not_signed_in", "replay", "offline" -> t.code
        else -> "failed"
    }
    else -> "failed"
}

private fun verifyLive(app: XMusicApp, payload: YtSyncPayload, myDid: String, ticket: ConnectClient.SyncSession) {
    val ui = app.connect.ui.value
    if (!ui.linked || !ui.ready) throw YtSyncReceiveFailure("not_ready", receiveFailureMessage())
    val currentDid = ui.deviceId?.takeIf { it.isNotBlank() }
    if (currentDid == null || currentDid != myDid) throw YtSyncReceiveFailure("not_ready", receiveFailureMessage())
    if (payload.deviceId == currentDid) throw YtSyncReceiveFailure("self", receiveFailureMessage())
    if (app.connect.syncSession.value !== ticket || !app.connect.isCurrent(ticket)) {
        throw YtSyncReceiveFailure("stale", receiveFailureMessage())
    }
}

/** Scans a PC `xmusic://yt-sync` QR code, pulls E2E-encrypted YouTube Music cookies, and saves them locally. */
suspend fun scanAndSyncYouTube(activity: ComponentActivity, app: XMusicApp): Result<Unit> {
    val raw = scanQrCode(activity).getOrElse { return Result.failure(it) }
    return syncYouTubeFromUri(raw, app)
}

/**
 * Pulls E2E-encrypted YouTube Music cookies from an already-scanned/pasted URI and saves them locally.
 * Automatic link prompts pass [expectedLinkId]/[expectedSender]/[expectedRef] and pin [expectedTicket].
 */
suspend fun syncYouTubeFromUri(
    rawUri: String,
    app: XMusicApp,
    expectedLinkId: String? = null,
    expectedSender: String? = null,
    expectedRef: String? = null,
    expectedTicket: ConnectClient.SyncSession? = null,
): Result<Unit> {
    val payload = parseYtSyncUri(rawUri)
        ?: return Result.failure(IllegalStateException(notXmusicMessage()))
    if (expectedSender != null && payload.deviceId != expectedSender) {
        payload.key.fill(0)
        return Result.failure(IllegalStateException(youtubeReceiveFailureMessageCompat()))
    }
    if (expectedLinkId != null && expectedRef != null && linkShownReference(payload.sid) != expectedRef) {
        payload.key.fill(0)
        return Result.failure(IllegalStateException(youtubeReceiveFailureMessageCompat()))
    }
    var gotRes = false
    var pinnedTicket: ConnectClient.SyncSession? = null
    return try {
        val ui = app.connect.ui.value
        val myDid = ui.deviceId?.takeIf { it.isNotBlank() }
            ?: throw YtSyncReceiveFailure("not_ready", tr("Устройство не привязано", "This device is not linked"))
        if (!ui.linked || !ui.ready) throw YtSyncReceiveFailure("not_ready", receiveFailureMessage())
        if (payload.deviceId == myDid) throw YtSyncReceiveFailure("self", receiveFailureMessage())
        val ticket = expectedTicket ?: app.connect.syncSession.value
            ?: throw YtSyncReceiveFailure("not_ready", receiveFailureMessage())
        if (expectedTicket != null && expectedTicket !== app.connect.syncSession.value) {
            throw YtSyncReceiveFailure("stale", receiveFailureMessage())
        }
        if (!app.connect.isCurrent(ticket)) throw YtSyncReceiveFailure("stale", receiveFailureMessage())
        pinnedTicket = ticket
        val ytEpoch = app.ytSessionEpoch
        val challengeBytes = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)
        val response = app.connect.requestYtSync(
            payload.deviceId,
            payload.sid,
            challenge,
            linkId = expectedLinkId,
            expectedSession = ticket,
        )
        gotRes = true
        val (nonce, ct) = response.getOrThrow()
        verifyLive(app, payload, myDid, ticket)
        val cookie = decryptYtSync(payload.key, payload.sid, payload.deviceId, myDid, challenge, nonce, ct)
        verifyLive(app, payload, myDid, ticket)
        val saved = app.saveYouTubeCookieAtEpoch(cookie, ytEpoch)
            ?: throw YtSyncReceiveFailure("stale", receiveFailureMessage())
        if (!saved) {
            throw YtSyncReceiveFailure("save_failed", tr("Не удалось сохранить сессию в хранилище", "Could not save session to storage"))
        }
        val ackSent = app.connect.trySendYtSyncAck(
            payload.deviceId,
            payload.sid,
            ok = true,
            expectedSession = ticket,
        )
        val confirmed = ackSent && (
            expectedLinkId == null ||
                app.connect.awaitLinkEnded(expectedLinkId, ticket) == "completed"
            )
        if (!confirmed) {
            // Cookies were persisted locally, but the broker/peer confirmation did not complete. Surface the
            // distinct saved-locally state instead of claiming a confirmed transfer.
            return Result.failure(
                ConnectException(
                    "confirmation_lost",
                    tr(
                        "Сессия сохранена на устройстве, но подтверждение не получено",
                        "Session saved on this device, but confirmation was not received",
                    ),
                )
            )
        }
        Result.success(Unit)
    } catch (e: CancellationException) {
        if (gotRes) {
            val pinned = pinnedTicket
            withContext(NonCancellable) {
                if (pinned != null) {
                    runCatching {
                        app.connect.sendYtSyncAck(
                            payload.deviceId,
                            payload.sid,
                            ok = false,
                            error = "cancelled",
                            expectedSession = pinned,
                        )
                    }
                }
            }
        }
        throw e
    } catch (e: Throwable) {
        val category = stableYtSyncAckCategory(e)
        val pinned = pinnedTicket
        if (gotRes && pinned != null) {
            withContext(NonCancellable) {
                runCatching {
                    app.connect.sendYtSyncAck(
                        payload.deviceId,
                        payload.sid,
                        ok = false,
                        error = category,
                        expectedSession = pinned,
                    )
                }
            }
        }
        val message = (e as? YtSyncReceiveFailure)?.message ?: receiveFailureMessage()
        Result.failure(IllegalStateException(message))
    } finally {
        payload.key.fill(0)
    }
}

private fun youtubeReceiveFailureMessageCompat(): String = receiveFailureMessage()
