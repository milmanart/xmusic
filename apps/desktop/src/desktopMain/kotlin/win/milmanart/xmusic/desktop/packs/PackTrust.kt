package win.milmanart.xmusic.desktop.packs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.desktop.Ed25519
import win.milmanart.xmusic.ml.Sha256
import java.nio.charset.StandardCharsets
import java.util.Base64

enum class PackKeyStatus {
    ACTIVE,
    ROTATED,
    REVOKED,
}

data class PackTrustedKey(
    val keyId: String,
    val publicKey: ByteArray,
    val validFromEpochMs: Long = 0L,
    val validUntilEpochMs: Long = Long.MAX_VALUE,
    val status: PackKeyStatus = PackKeyStatus.ACTIVE,
) {
    init {
        require(KEY_ID.matches(keyId)) { "invalid key id '$keyId'" }
        require(publicKey.size == 32) { "Ed25519 public key must be 32 bytes" }
        require(validUntilEpochMs >= validFromEpochMs) { "key validity window is inverted" }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PackTrustedKey) return false
        return keyId == other.keyId && publicKey.contentEquals(other.publicKey) &&
            validFromEpochMs == other.validFromEpochMs && validUntilEpochMs == other.validUntilEpochMs && status == other.status
    }

    override fun hashCode(): Int {
        var result = keyId.hashCode()
        result = 31 * result + publicKey.contentHashCode()
        result = 31 * result + validFromEpochMs.hashCode()
        result = 31 * result + validUntilEpochMs.hashCode()
        result = 31 * result + status.hashCode()
        return result
    }

    companion object {
        val KEY_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    }
}

/** Signed key rotation record authored by a still-active trusted key. */
data class PackKeyRotation(
    val fromKeyId: String,
    val toKeyId: String,
    val newPublicKey: ByteArray,
    val effectiveEpochMs: Long,
    val newKeyValidUntilEpochMs: Long = Long.MAX_VALUE,
    val signature: ByteArray,
) {
    init {
        require(PackTrustedKey.KEY_ID.matches(fromKeyId)) { "invalid fromKeyId" }
        require(PackTrustedKey.KEY_ID.matches(toKeyId)) { "invalid toKeyId" }
        require(newPublicKey.size == 32) { "rotated public key must be 32 bytes" }
        require(signature.isNotEmpty() && signature.size <= 256) { "invalid rotation signature length" }
    }

    /** Exact bytes signed by [fromKeyId]. */
    fun signingPayload(): ByteArray {
        val encodedKey = Base64.getEncoder().encodeToString(newPublicKey)
        return "xmusic-pack-key-rotation-v1\n$fromKeyId\n$toKeyId\n$encodedKey\n$effectiveEpochMs\n$newKeyValidUntilEpochMs"
            .toByteArray(StandardCharsets.UTF_8)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PackKeyRotation) return false
        return fromKeyId == other.fromKeyId && toKeyId == other.toKeyId &&
            newPublicKey.contentEquals(other.newPublicKey) && effectiveEpochMs == other.effectiveEpochMs &&
            newKeyValidUntilEpochMs == other.newKeyValidUntilEpochMs && signature.contentEquals(other.signature)
    }

    override fun hashCode(): Int {
        var result = fromKeyId.hashCode()
        result = 31 * result + toKeyId.hashCode()
        result = 31 * result + newPublicKey.contentHashCode()
        result = 31 * result + effectiveEpochMs.hashCode()
        result = 31 * result + newKeyValidUntilEpochMs.hashCode()
        result = 31 * result + signature.contentHashCode()
        return result
    }
}

class PackTrustException(val code: PackFailureCode, message: String) : Exception(message)

/** Immutable trusted key ring with rotation and revocation support. */
class PackKeyRing(
    keys: List<PackTrustedKey>,
    revokedKeyIds: Set<String> = emptySet(),
) {
    private val byId: Map<String, PackTrustedKey>
    private val revoked: Set<String>

    init {
        val map = LinkedHashMap<String, PackTrustedKey>()
        for (key in keys) {
            require(!map.containsKey(key.keyId)) { "duplicate key id '${key.keyId}'" }
            map[key.keyId] = key
        }
        byId = map
        revoked = LinkedHashSet<String>().apply {
            addAll(revokedKeyIds)
            for (key in keys) if (key.status == PackKeyStatus.REVOKED) add(key.keyId)
        }
    }

    fun keys(): List<PackTrustedKey> = byId.values.toList()

    fun key(keyId: String): PackTrustedKey? = byId[keyId]

    fun revokedKeyIds(): Set<String> = revoked.toSet()

    fun isRevoked(keyId: String): Boolean = keyId in revoked || byId[keyId]?.status == PackKeyStatus.REVOKED

    fun checkKey(keyId: String, nowEpochMs: Long, allowRotatedKey: Boolean = false): PackSignatureCheck {
        val key = byId[keyId]
            ?: return PackSignatureCheck.Rejected(PackFailureCode.UNTRUSTED_KEY, "key '$keyId' is not trusted")
        if (isRevoked(keyId)) {
            return PackSignatureCheck.Rejected(PackFailureCode.KEY_REVOKED, "key '$keyId' is revoked")
        }
        if (key.status == PackKeyStatus.ROTATED && !allowRotatedKey) {
            return PackSignatureCheck.Rejected(PackFailureCode.KEY_ROTATED, "key '$keyId' was rotated out")
        }
        if (nowEpochMs < key.validFromEpochMs || nowEpochMs > key.validUntilEpochMs) {
            return PackSignatureCheck.Rejected(PackFailureCode.KEY_NOT_VALID, "key '$keyId' is not valid at $nowEpochMs")
        }
        return PackSignatureCheck.Valid(keyId)
    }

    fun withRevocation(vararg keyIds: String): PackKeyRing {
        val extra = revoked + keyIds.toSet()
        val updated = byId.values.map { key ->
            if (key.keyId in extra) key.copy(status = PackKeyStatus.REVOKED) else key
        }
        return PackKeyRing(updated, extra)
    }

    /**
     * Verifies [rotation] with the current key ring and returns a new ring containing the rotated-in key.
     * The old key becomes [PackKeyStatus.ROTATED]: it stays usable for verification of previously trusted
     * releases during revalidation/recovery but cannot admit new releases.
     */
    fun applyRotation(
        rotation: PackKeyRotation,
        signatureVerifier: PackSignatureVerifier = Ed25519PackSignatureVerifier,
        nowEpochMs: Long,
    ): PackKeyRing {
        val from = byId[rotation.fromKeyId]
            ?: throw PackTrustException(PackFailureCode.UNTRUSTED_KEY, "rotation source key '${rotation.fromKeyId}' is unknown")
        if (isRevoked(from.keyId)) {
            throw PackTrustException(PackFailureCode.KEY_REVOKED, "rotation source key '${from.keyId}' is revoked")
        }
        if (from.status != PackKeyStatus.ACTIVE) {
            throw PackTrustException(PackFailureCode.KEY_ROTATED, "rotation source key '${from.keyId}' is not active")
        }
        if (nowEpochMs < from.validFromEpochMs || nowEpochMs > from.validUntilEpochMs) {
            throw PackTrustException(PackFailureCode.KEY_NOT_VALID, "rotation source key '${from.keyId}' is not valid at $nowEpochMs")
        }
        if (rotation.effectiveEpochMs > nowEpochMs) {
            throw PackTrustException(PackFailureCode.NOT_YET_VALID, "key rotation is not effective yet")
        }
        if (rotation.newKeyValidUntilEpochMs < rotation.effectiveEpochMs) {
            throw PackTrustException(PackFailureCode.INVALID_KEY, "rotated key validity window is inverted")
        }
        val verified = try {
            signatureVerifier.verify(from.publicKey, rotation.signingPayload(), rotation.signature)
        } catch (_: Throwable) {
            false
        }
        if (!verified) {
            throw PackTrustException(PackFailureCode.BAD_SIGNATURE, "key rotation signature is invalid")
        }
        if (byId.containsKey(rotation.toKeyId) || isRevoked(rotation.toKeyId)) {
            throw PackTrustException(PackFailureCode.INVALID_KEY, "rotation target key '${rotation.toKeyId}' already exists or is revoked")
        }
        val updated = byId.values.map { key ->
            if (key.keyId == from.keyId) key.copy(status = PackKeyStatus.ROTATED) else key
        } + PackTrustedKey(
            keyId = rotation.toKeyId,
            publicKey = rotation.newPublicKey,
            validFromEpochMs = rotation.effectiveEpochMs,
            validUntilEpochMs = rotation.newKeyValidUntilEpochMs,
            status = PackKeyStatus.ACTIVE,
        )
        return PackKeyRing(updated, revoked)
    }
}

sealed interface PackSignatureCheck {
    data class Valid(val keyId: String) : PackSignatureCheck
    data class Rejected(val code: PackFailureCode, val message: String) : PackSignatureCheck
}

interface PackSignatureVerifier {
    /** Verifies [signature] over the exact [message] bytes. Must return false, never throw, for bad input. */
    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean
}

object Ed25519PackSignatureVerifier : PackSignatureVerifier {
    override fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean =
        Ed25519.verify(publicKey, message, signature)
}

/** Envelope carrying exact signed manifest bytes; signature covers [manifestBytes] verbatim. */
data class SignedPackRelease(
    val manifestBytes: ByteArray,
    val keyId: String,
    val signature: ByteArray,
) {
    fun manifestSha256(): String = Sha256.hex(manifestBytes)

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SignedPackRelease) return false
        return manifestBytes.contentEquals(other.manifestBytes) && keyId == other.keyId && signature.contentEquals(other.signature)
    }

    override fun hashCode(): Int {
        var result = manifestBytes.contentHashCode()
        result = 31 * result + keyId.hashCode()
        result = 31 * result + signature.contentHashCode()
        return result
    }
}

sealed interface PackEnvelopeResult {
    data class Decoded(val release: SignedPackRelease) : PackEnvelopeResult
    data class Invalid(val code: PackFailureCode, val message: String) : PackEnvelopeResult
}

/** Serializes signed releases without re-encoding the exact signed manifest bytes. */
object PackEnvelopeCodec {
    const val SCHEMA_VERSION = 1
    private val KEYS = setOf("schema", "keyId", "signature", "manifest")

    fun encode(release: SignedPackRelease): ByteArray {
        val obj = buildJsonObject {
            put("schema", SCHEMA_VERSION)
            put("keyId", release.keyId)
            put("signature", Base64.getEncoder().encodeToString(release.signature))
            put("manifest", Base64.getEncoder().encodeToString(release.manifestBytes))
        }
        return obj.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decode(bytes: ByteArray, limits: PackLimits = PackLimits()): PackEnvelopeResult {
        if (bytes.isEmpty() || bytes.size > limits.maxManifestBytes + 8192) {
            return PackEnvelopeResult.Invalid(PackFailureCode.MANIFEST_TOO_LARGE, "envelope size is out of bounds")
        }
        val element = try {
            Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8))
        } catch (_: Throwable) {
            return PackEnvelopeResult.Invalid(PackFailureCode.MALFORMED_JSON, "envelope is not valid JSON")
        }
        val obj = element as? JsonObject
            ?: return PackEnvelopeResult.Invalid(PackFailureCode.MALFORMED_JSON, "envelope must be an object")
        for (key in obj.keys) {
            if (key !in KEYS) return PackEnvelopeResult.Invalid(PackFailureCode.UNKNOWN_FIELD, "unknown envelope field '$key'")
        }
        val schema = intField(obj, "schema")
            ?: return PackEnvelopeResult.Invalid(PackFailureCode.INVALID_FIELD, "invalid envelope schema")
        if (schema != SCHEMA_VERSION) {
            return PackEnvelopeResult.Invalid(PackFailureCode.INVALID_FIELD, "unsupported envelope schema $schema")
        }
        val keyId = stringField(obj, "keyId", 64)
            ?: return PackEnvelopeResult.Invalid(PackFailureCode.INVALID_FIELD, "invalid envelope keyId")
        if (!PackTrustedKey.KEY_ID.matches(keyId)) {
            return PackEnvelopeResult.Invalid(PackFailureCode.INVALID_KEY, "invalid envelope keyId")
        }
        val sigText = stringField(obj, "signature", 4096)
            ?: return PackEnvelopeResult.Invalid(PackFailureCode.INVALID_FIELD, "invalid envelope signature")
        val manifestText = stringField(obj, "manifest", limits.maxManifestBytes * 2 + 64)
            ?: return PackEnvelopeResult.Invalid(PackFailureCode.INVALID_FIELD, "invalid envelope manifest")
        val signature = try {
            Base64.getDecoder().decode(sigText)
        } catch (_: Throwable) {
            return PackEnvelopeResult.Invalid(PackFailureCode.BAD_SIGNATURE, "envelope signature is not valid base64")
        }
        val manifest = try {
            Base64.getDecoder().decode(manifestText)
        } catch (_: Throwable) {
            return PackEnvelopeResult.Invalid(PackFailureCode.MALFORMED_JSON, "envelope manifest is not valid base64")
        }
        if (signature.isEmpty() || signature.size > 256) {
            return PackEnvelopeResult.Invalid(PackFailureCode.BAD_SIGNATURE, "envelope signature length is out of bounds")
        }
        if (manifest.isEmpty() || manifest.size > limits.maxManifestBytes) {
            return PackEnvelopeResult.Invalid(PackFailureCode.MANIFEST_TOO_LARGE, "envelope manifest is out of bounds")
        }
        return PackEnvelopeResult.Decoded(SignedPackRelease(manifest, keyId, signature))
    }

    private fun stringField(obj: JsonObject, key: String, maxLen: Int): String? {
        val prim = obj[key] as? JsonPrimitive ?: return null
        if (!prim.isString) return null
        val value = prim.content
        if (value.isEmpty() || value.length > maxLen) return null
        return value
    }

    private fun intField(obj: JsonObject, key: String): Int? {
        val prim = obj[key] as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.content.toIntOrNull()
    }
}

sealed interface PackAdmissionResult {
    data class Accepted(
        val manifest: PackManifest,
        val keyId: String,
        val manifestSha256: String,
    ) : PackAdmissionResult

    data class Rejected(val code: PackFailureCode, val message: String) : PackAdmissionResult
}

/**
 * Verifies exact manifest bytes against a trusted key ring. Parsing is only performed after the
 * signature over [SignedPackRelease.manifestBytes] has been accepted, so untrusted paths/URLs are
 * never interpreted by callers of this API.
 */
class PackVerifier(
    val keyRing: PackKeyRing,
    val signatureVerifier: PackSignatureVerifier = Ed25519PackSignatureVerifier,
    val limits: PackLimits = PackLimits(),
    val allowlist: PackAllowlist = PackAllowlist(),
) {
    fun verifySignature(
        release: SignedPackRelease,
        nowEpochMs: Long,
        allowRotatedKey: Boolean = false,
    ): PackSignatureCheck {
        val keyCheck = keyRing.checkKey(release.keyId, nowEpochMs, allowRotatedKey)
        if (keyCheck is PackSignatureCheck.Rejected) return keyCheck
        val key = keyRing.key(release.keyId)
            ?: return PackSignatureCheck.Rejected(PackFailureCode.UNTRUSTED_KEY, "key '${release.keyId}' is not trusted")
        if (release.manifestBytes.isEmpty() || release.manifestBytes.size > limits.maxManifestBytes) {
            return PackSignatureCheck.Rejected(PackFailureCode.MANIFEST_TOO_LARGE, "signed manifest bytes are out of bounds")
        }
        if (release.signature.isEmpty() || release.signature.size > 256) {
            return PackSignatureCheck.Rejected(PackFailureCode.BAD_SIGNATURE, "signature length is out of bounds")
        }
        val verified = try {
            signatureVerifier.verify(key.publicKey, release.manifestBytes, release.signature)
        } catch (_: Throwable) {
            false
        }
        return if (verified) {
            PackSignatureCheck.Valid(release.keyId)
        } else {
            PackSignatureCheck.Rejected(PackFailureCode.BAD_SIGNATURE, "manifest signature is invalid")
        }
    }

    fun verifyForAdmission(
        release: SignedPackRelease,
        nowEpochMs: Long,
        allowRotatedKey: Boolean = false,
    ): PackAdmissionResult {
        val signature = verifySignature(release, nowEpochMs, allowRotatedKey)
        if (signature is PackSignatureCheck.Rejected) {
            return PackAdmissionResult.Rejected(signature.code, signature.message)
        }
        val parsed = when (val result = PackManifestParser.parse(release.manifestBytes, limits, allowlist)) {
            is PackManifestParseResult.Valid -> result.manifest
            is PackManifestParseResult.Invalid -> return PackAdmissionResult.Rejected(result.code, result.message)
        }
        if (nowEpochMs < parsed.notBeforeEpochMs) {
            return PackAdmissionResult.Rejected(PackFailureCode.NOT_YET_VALID, "release ${parsed.id}@${parsed.version} is not valid yet")
        }
        if (nowEpochMs >= parsed.notAfterEpochMs) {
            return PackAdmissionResult.Rejected(PackFailureCode.STALE_RELEASE, "release ${parsed.id}@${parsed.version} is stale")
        }
        return PackAdmissionResult.Accepted(parsed, release.keyId, release.manifestSha256())
    }
}
