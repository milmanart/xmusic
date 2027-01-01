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

/** A short-lived offer of a YouTube Music session: the QR another device scans to pull it. */
class YtSyncOffer(val deviceId: String, val sid: String, val key: ByteArray, uri: String) {
    /** Retired (nulled) as soon as the single request consumes the key so the encoded key is not retained. */
    @Volatile
    var uri: String? = uri

    internal fun retireUri() {
        uri = null
    }
}

/** Builds the `xmusic://yt-sync?d=<device_id>&s=<sid>&k=<base64url_32B>` QR payload. */
fun createYtSyncOffer(deviceId: String): YtSyncOffer {
    val random = SecureRandom()
    val encoder = Base64.getUrlEncoder().withoutPadding()
    val sid = encoder.encodeToString(ByteArray(16).also { random.nextBytes(it) })
    val key = ByteArray(32).also { random.nextBytes(it) }
    return YtSyncOffer(deviceId, sid, key, "xmusic://yt-sync?d=$deviceId&s=$sid&k=${encoder.encodeToString(key)}")
}

private const val MAX_YT_SYNC_CIPHERTEXT_BYTES = MAX_YOUTUBE_COOKIE_BYTES + 64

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
    val plainBytes = cookieHeader.toByteArray(Charsets.UTF_8)
    val ct = try {
        cipher.doFinal(plainBytes)
    } finally {
        plainBytes.fill(0)
    }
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
        val sanitized = sanitizeCookieHeader(plain)
            ?: throw IllegalArgumentException(tr("В ответе нет кук YouTube Music", "The response has no YouTube Music cookies"))
        require(hasSapisidCookie(sanitized)) {
            tr("В ответе нет кук YouTube Music", "The response has no YouTube Music cookies")
        }
        return sanitized
    } finally {
        plainBytes.fill(0)
    }
}
