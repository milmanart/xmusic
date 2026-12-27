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
import kotlinx.coroutines.suspendCancellableCoroutine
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
    if (uri.scheme != "xmusic" || uri.host != "yt-sync") return null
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
    if (key.size != 32) return null
    YtSyncPayload(deviceId = deviceId, sid = sid, key = key)
}.getOrNull()

/** A short-lived offer of this phone's YouTube Music session: the QR another device scans to pull it. */
class YtSyncOffer(val deviceId: String, val sid: String, val key: ByteArray, val uri: String)

/** Builds the `xmusic://yt-sync?d=<device_id>&s=<sid>&k=<base64url_32B>` QR payload of this phone. */
fun createYtSyncOffer(deviceId: String): YtSyncOffer {
    val random = SecureRandom()
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val sid = encoder.encodeToString(ByteArray(16).also { random.nextBytes(it) })
    val key = ByteArray(32).also { random.nextBytes(it) }
    return YtSyncOffer(deviceId, sid, key, "xmusic://yt-sync?d=$deviceId&s=$sid&k=${encoder.encodeToString(key)}")
}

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
    val ct = cipher.doFinal(cookieHeader.toByteArray(Charsets.UTF_8))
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
): String {
    require(key.size == 32) { tr("Неверный ключ шифрования", "Invalid encryption key") }
    val dec = Base64.getUrlDecoder()
    val nonce = dec.decode(nonceB64.trim())
    val ct = dec.decode(ctB64.trim())
    require(nonce.size == 12 && ct.size >= 16) {
        tr("Повреждённые данные сессии", "Corrupted session data")
    }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD("$sid:$senderDeviceId:$myDeviceId:$challenge".toByteArray(Charsets.UTF_8))
    val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
    require("__Secure-3PAPISID=" in plain || "SAPISID=" in plain) {
        tr("В ответе нет кук YouTube Music", "The response has no YouTube Music cookies")
    }
    return plain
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
        .addOnFailureListener { e ->
            if (cont.isActive) {
                val msg = e.message?.takeIf { it.isNotBlank() }
                    ?: tr("Не удалось открыть сканер QR", "Could not open the QR scanner")
                cont.resume(Result.failure(IllegalStateException(msg)))
            }
        }
}

/** Scans a PC `xmusic://yt-sync` QR code, pulls E2E-encrypted YouTube Music cookies, and saves them locally. */
suspend fun scanAndSyncYouTube(activity: ComponentActivity, app: XMusicApp): Result<Unit> {
    val raw = scanQrCode(activity).getOrElse { return Result.failure(it) }
    val payload = parseYtSyncUri(raw)
        ?: return Result.failure(IllegalStateException(tr("Это не QR-код xMusic", "This is not an xMusic QR code")))
    val challengeBytes = ByteArray(18).also { SecureRandom().nextBytes(it) }
    val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(challengeBytes)
    var gotRes = false
    return try {
        val (nonce, ct) = app.connect.requestYtSync(payload.deviceId, payload.sid, challenge).getOrThrow()
        gotRes = true
        val myDid = app.connect.ui.value.deviceId?.takeIf { it.isNotBlank() }
            ?: return Result.failure(
                IllegalStateException(tr("Устройство не привязано", "This device is not linked")),
            )
        val cookie = decryptYtSync(payload.key, payload.sid, payload.deviceId, myDid, challenge, nonce, ct)
        if (!app.saveYouTubeCookie(cookie)) {
            throw IllegalStateException(tr("Не удалось сохранить сессию в хранилище", "Could not save session to storage"))
        }
        app.connect.sendYtSyncAck(payload.deviceId, payload.sid, ok = true)
        Result.success(Unit)
    } catch (e: Throwable) {
        val msg = e.message ?: tr("Не удалось получить сессию с другого устройства", "Could not get the session from the other device")
        if (gotRes) app.connect.sendYtSyncAck(payload.deviceId, payload.sid, ok = false, error = msg)
        Result.failure(IllegalStateException(msg))
    } finally {
        payload.key.fill(0)
    }
}
