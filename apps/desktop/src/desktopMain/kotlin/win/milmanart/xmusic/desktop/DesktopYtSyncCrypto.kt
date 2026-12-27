package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.tr
import java.net.URI
import java.net.URLDecoder
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Wire-compatible desktop port of the Android `QrSync.kt` E2EE YouTube session transfer:
 * `xmusic://yt-sync?d=<device>&s=<sid>&k=<base64url_32B>`, AES-256-GCM (12-byte nonce, 128-bit tag),
 * AAD `"$sid:$senderDeviceId:$receiverDeviceId:$challenge"`, Base64 URL-safe without padding.
 */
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

/** Parses `xmusic://yt-sync?d=<device_id>&s=<sid>&k=<base64url_32B>` scanned from a QR code. */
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

/** A short-lived offer of a YouTube Music session: the QR another device scans to pull it. */
class YtSyncOffer(val deviceId: String, val sid: String, val key: ByteArray, val uri: String)

/** Builds the `xmusic://yt-sync?d=<device_id>&s=<sid>&k=<base64url_32B>` QR payload. */
fun createYtSyncOffer(deviceId: String): YtSyncOffer {
    val random = SecureRandom()
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val sid = encoder.encodeToString(ByteArray(16).also { random.nextBytes(it) })
    val key = ByteArray(32).also { random.nextBytes(it) }
    return YtSyncOffer(deviceId, sid, key, "xmusic://yt-sync?d=$deviceId&s=$sid&k=${encoder.encodeToString(key)}")
}

/** AES-256-GCM encrypts YouTube Music cookies for one sender/receiver pair, session ID and challenge. */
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

/**
 * AES-256-GCM decrypts YouTube Music session cookies sent by the linked device.
 * [myDeviceId] is this device's ID; the AAD binds the session, both device IDs and the challenge.
 */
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
