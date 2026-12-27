package win.milmanart.xmusic.app.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The feed manifest. Nothing here is trusted until the signature over the exact bytes has been verified. */
@Serializable
data class UpdateManifest(
    val version: String,
    @SerialName("versionCode") val versionCode: Long,
    val file: String,
    val size: Long,
    val sha256: String,
    val notes: String = "",
    /** English "what's new" (optional): an English UI never shows the Russian [notes]. */
    @SerialName("notes_en") val notesEn: String = "",
    val minSdk: Int = 0,
)

/** 300 MiB: anything bigger is not our APK. */
private const val MAX_APK_SIZE = 300L * 1024 * 1024
private const val MAX_NOTES = 4000
private const val MAX_VERSION = 40

private val FileName = Regex("^xMusic-[0-9A-Za-z._-]{1,40}\\.apk$")
private val Sha256 = Regex("^[0-9a-fA-F]{64}$")
private val ManifestJson = Json { ignoreUnknownKeys = true }

/**
 * Verifies [raw] against [sigText] (hex, whitespace around it is allowed) with the pinned [publicKeyHex], and only
 * then parses and validates the manifest. Null means "no usable manifest": bad signature, bad JSON or a field that
 * breaks the rules (file name, size, sha256, version, notes).
 */
fun parseVerified(raw: ByteArray, sigText: String, publicKeyHex: String): UpdateManifest? {
    val sig = hexOrNull(sigText.trim()) ?: return null
    val key = hexOrNull(publicKeyHex.trim()) ?: return null
    if (!Ed25519.verify(key, raw, sig)) return null
    val m = runCatching { ManifestJson.decodeFromString(UpdateManifest.serializer(), raw.decodeToString()) }
        .getOrNull() ?: return null
    val notes = m.notes.trim()
    val notesEn = m.notesEn.trim()
    val ok = FileName.matches(m.file) && !m.file.contains("..") &&
        m.size in 1..MAX_APK_SIZE && Sha256.matches(m.sha256) &&
        m.version.isNotEmpty() && m.version.length <= MAX_VERSION && notes.length <= MAX_NOTES &&
        notesEn.length <= MAX_NOTES
    return if (ok) m.copy(notes = notes, notesEn = notesEn) else null
}

/** Rule 2: newer than what is installed, and it must run on this device. */
fun offer(m: UpdateManifest, installedCode: Long, sdk: Int): Boolean = m.versionCode > installedCode && m.minSdk <= sdk

/** Hex to bytes; null for odd lengths or characters that are not hex digits. */
internal fun hexOrNull(text: String): ByteArray? {
    if (text.isEmpty() || text.length % 2 != 0) return null
    val out = ByteArray(text.length / 2)
    for (i in out.indices) {
        val hi = Character.digit(text[i * 2], 16)
        val lo = Character.digit(text[i * 2 + 1], 16)
        if (hi < 0 || lo < 0) return null
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}
