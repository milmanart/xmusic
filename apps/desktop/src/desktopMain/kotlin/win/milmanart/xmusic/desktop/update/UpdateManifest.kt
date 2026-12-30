package win.milmanart.xmusic.desktop.update

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.desktop.DesktopLauncherProtocol
import win.milmanart.xmusic.desktop.Ed25519
import java.util.Locale

/** Bounds shared by the desktop updater, feed client and safe archive extractor. */
internal object UpdateLimits {
    const val MAX_MANIFEST_BYTES = 256 * 1024
    const val MAX_SIG_BYTES = 4 * 1024
    const val MAX_ARCHIVE_BYTES = 350L * 1024 * 1024
    const val MAX_UNPACKED_BYTES = 1024L * 1024 * 1024
    const val MAX_ENTRIES = 10_000
    const val MAX_ENTRY_NAME_CHARS = 512
    const val MAX_COMPRESSION_RATIO = 100.0
    const val MAX_JVMTXT_BYTES = 256 * 1024
    const val MAX_NOTES_CHARS = 4000
    const val MAX_MANIFEST_VERSION_CHARS = 40
    const val MAX_ARCHIVE_FILE_CHARS = 128
    const val MAX_FEED_FILE_BYTES = 4096
    const val MAX_FEED_URL_CHARS = 1024
    const val MANIFEST_TIMEOUT_MS = 15_000
    const val ARCHIVE_TIMEOUT_MS = 30_000
}

/**
 * The signed update feed manifest. A manifest is never trusted before its raw bytes verify against the pinned
 * Ed25519 key; field validation happens strictly after the signature check.
 */
@Serializable
data class UpdateManifest(
    val version: String,
    val file: String,
    val size: Long,
    val sha256: String,
    val notes: String = "",
    @SerialName("notes_en") val notesEn: String = "",
)

internal object UpdateManifestCodec {
    private val VersionPattern = Regex("^\\d+(?:\\.\\d+){1,3}$")
    private val FilePattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,119}\\.zip$", RegexOption.IGNORE_CASE)
    private val Sha256Pattern = Regex("^[0-9a-fA-F]{64}$")
    private val InstalledPrefix = Regex("^(\\d+(?:\\.\\d+){0,3})")
    private val ReservedNames = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).flatMap { listOf("COM$it", "LPT$it") }

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    fun decodeHex(text: String): ByteArray? {
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.length % 2 != 0) return null
        val out = ByteArray(trimmed.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(trimmed[i * 2], 16)
            val lo = Character.digit(trimmed[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    fun decodePublicKey(hex: String): ByteArray? {
        val key = decodeHex(hex) ?: return null
        return if (key.size == 32) key else null
    }

    fun decodeSignature(sigBytes: ByteArray): ByteArray? {
        if (sigBytes.isEmpty() || sigBytes.size > UpdateLimits.MAX_SIG_BYTES) return null
        val signature = decodeHex(String(sigBytes, Charsets.UTF_8)) ?: return null
        return if (signature.size == 64) signature else null
    }

    /**
     * Verifies [raw] against [sigBytes] (hex text) with [publicKeyHex] before decoding anything, then applies
     * strict manifest limits. Throws [UpdateFailureException] with a safe category on any violation.
     */
    fun verifyAndParse(raw: ByteArray, sigBytes: ByteArray, publicKeyHex: String): UpdateManifest {
        if (raw.size > UpdateLimits.MAX_MANIFEST_BYTES) {
            throw UpdateFailureException(UpdateFailureKind.MANIFEST_TOO_LARGE)
        }
        val key = decodePublicKey(publicKeyHex) ?: throw UpdateFailureException(UpdateFailureKind.BAD_SIGNATURE)
        val sig = decodeSignature(sigBytes) ?: throw UpdateFailureException(UpdateFailureKind.BAD_SIGNATURE)
        if (!Ed25519.verify(key, raw, sig)) {
            throw UpdateFailureException(UpdateFailureKind.BAD_SIGNATURE)
        }
        val parsed = runCatching {
            json.decodeFromString(UpdateManifest.serializer(), String(raw, Charsets.UTF_8))
        }.getOrNull() ?: throw UpdateFailureException(UpdateFailureKind.BAD_MANIFEST)
        return validate(parsed)
    }

    fun validate(manifest: UpdateManifest): UpdateManifest {
        val version = manifest.version.trim()
        if (version.length > UpdateLimits.MAX_MANIFEST_VERSION_CHARS || !VersionPattern.matches(version)) {
            throw UpdateFailureException(UpdateFailureKind.BAD_VERSION)
        }
        if (!DesktopLauncherProtocol.isSafeVersionName(version)) {
            throw UpdateFailureException(UpdateFailureKind.BAD_VERSION)
        }
        val file = manifest.file
        if (file.length > UpdateLimits.MAX_ARCHIVE_FILE_CHARS ||
            !FilePattern.matches(file) ||
            file.contains("..") ||
            file.any { it == '/' || it == '\\' || it == ':' || it.code < 0x20 } ||
            file.substringBefore('.').uppercase(Locale.ROOT) in ReservedNames
        ) {
            throw UpdateFailureException(UpdateFailureKind.BAD_FILE)
        }
        if (manifest.size < 1L || manifest.size > UpdateLimits.MAX_ARCHIVE_BYTES) {
            throw UpdateFailureException(UpdateFailureKind.BAD_SIZE)
        }
        if (!Sha256Pattern.matches(manifest.sha256)) {
            throw UpdateFailureException(UpdateFailureKind.BAD_SHA)
        }
        if (manifest.notes.length > UpdateLimits.MAX_NOTES_CHARS ||
            manifest.notesEn.length > UpdateLimits.MAX_NOTES_CHARS
        ) {
            throw UpdateFailureException(UpdateFailureKind.BAD_MANIFEST)
        }
        return manifest.copy(
            version = version,
            sha256 = manifest.sha256.lowercase(Locale.ROOT),
            notes = manifest.notes.trim(),
            notesEn = manifest.notesEn.trim(),
        )
    }

    fun manifestVersionParts(version: String): List<Int>? {
        if (!VersionPattern.matches(version)) return null
        val parts = version.split('.').map { it.toIntOrNull() ?: return null }
        return parts
    }

    /** Numeric prefix of an installed version such as `0.5.0-unified`; null when it has no numeric prefix. */
    fun installedVersionParts(version: String): List<Int>? {
        val match = InstalledPrefix.find(version.trim()) ?: return null
        val parts = match.groupValues[1].split('.').map { it.toIntOrNull() ?: return null }
        return parts.ifEmpty { null }
    }

    /** True only when [candidate] is a valid canonical manifest version newer than [installedVersion]. */
    fun isNewer(candidate: String, installedVersion: String): Boolean {
        val c = manifestVersionParts(candidate) ?: return false
        val i = installedVersionParts(installedVersion) ?: return false
        val size = maxOf(c.size, i.size)
        for (index in 0 until size) {
            val cv = c.getOrElse(index) { 0 }
            val iv = i.getOrElse(index) { 0 }
            if (cv != iv) return cv > iv
        }
        return false
    }

    fun offer(manifest: UpdateManifest, installedVersion: String): Boolean =
        isNewer(manifest.version, installedVersion)
}
