package win.milmanart.xmusic.app

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import win.milmanart.xmusic.connect.DurableSecretStore
import win.milmanart.xmusic.connect.SECRET_STORE_TOMBSTONE
import win.milmanart.xmusic.connect.isSecretStoreTombstone

/** Minimal synchronous preference boundary used by [DurableKeystoreSecretStore] (also testable on the JVM). */
internal interface SecurePreferences {
    fun getString(key: String): String?
    fun commitPut(key: String, value: String): Boolean
    fun commitRemove(key: String): Boolean
}

private class AndroidSecurePreferences(private val sp: SharedPreferences) : SecurePreferences {
    override fun getString(key: String): String? = sp.getString(key, null)
    override fun commitPut(key: String, value: String): Boolean =
        sp.edit().putString(key, value).commit()
    override fun commitRemove(key: String): Boolean =
        sp.edit().remove(key).commit()
}

internal data class KeystoreEnvelope(val version2: Boolean, val ivB64: String, val ctB64: String)

internal const val KEYSTORE_ENVELOPE_V2_PREFIX = "v2:"

/** GCM AAD binding the ciphertext to its preference purpose/key and envelope version. */
internal fun keystoreAad(prefKey: String): ByteArray =
    "xmusic.secure/v2/$prefKey".toByteArray(Charsets.UTF_8)

internal fun encodeKeystoreEnvelopeV2(ivB64: String, ctB64: String): String =
    "$KEYSTORE_ENVELOPE_V2_PREFIX$ivB64:$ctB64"

internal fun parseKeystoreEnvelope(packed: String): KeystoreEnvelope? {
    if (packed.startsWith(KEYSTORE_ENVELOPE_V2_PREFIX)) {
        val parts = packed.substring(KEYSTORE_ENVELOPE_V2_PREFIX.length).split(':')
        if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
        return KeystoreEnvelope(version2 = true, ivB64 = parts[0], ctB64 = parts[1])
    }
    val parts = packed.split(':')
    if (parts.size != 2 || parts[0].isEmpty() || parts[1].isEmpty()) return null
    return KeystoreEnvelope(version2 = false, ivB64 = parts[0], ctB64 = parts[1])
}

/**
 * Durable AndroidKeyStore-backed [DurableSecretStore]:
 * - writes and clears use synchronous `.commit()` and throw when persistence fails;
 * - AES-256-GCM ciphertext is bound to [prefKey] via AAD in the versioned `v2:` envelope, so Connect and YouTube
 *   blobs (and any future purpose) cannot be swapped; legacy `iv:ct` blobs remain readable once and migration to
 *   `v2:` is best effort (a failed migration leaves the legacy blob for a later attempt);
 * - [clear] failures propagate so callers can persist a pending sign-out marker and tombstone fallback.
 */
class DurableKeystoreSecretStore internal constructor(
    private val prefs: SecurePreferences,
    private val prefKey: String,
    private val keyProvider: () -> SecretKey,
) : DurableSecretStore {
    constructor(c: Context, prefKey: String) : this(
        AndroidSecurePreferences(c.applicationContext.getSharedPreferences("xmusic.secure", Context.MODE_PRIVATE)),
        prefKey,
        { androidKeystoreKey() },
    )

    private val lock = Any()

    override fun get(): String? = synchronized(lock) {
        val packed = prefs.getString(prefKey) ?: return null
        val envelope = parseKeystoreEnvelope(packed) ?: return null
        val plain = try {
            if (envelope.version2) {
                decrypt(envelope.ivB64, envelope.ctB64, keystoreAad(prefKey))
            } else {
                decrypt(envelope.ivB64, envelope.ctB64, aad = null)
            }
        } catch (_: Exception) {
            return null
        }
        if (!envelope.version2) {
            // Best-effort migration of legacy unbound ciphertext to the AAD-bound versioned envelope.
            runCatching { put(plain) }
        }
        plain
    }

    override fun put(json: String) {
        val (iv, ct) = encrypt(json)
        val packed = encodeKeystoreEnvelopeV2(iv, ct)
        synchronized(lock) {
            if (!prefs.commitPut(prefKey, packed)) {
                throw IllegalStateException("DurableKeystoreSecretStore commit failed")
            }
        }
    }

    override fun clear() {
        synchronized(lock) {
            if (!prefs.commitRemove(prefKey)) {
                throw IllegalStateException("DurableKeystoreSecretStore clear commit failed")
            }
        }
    }

    override fun tombstone(): Boolean = synchronized(lock) {
        runCatching {
            put(SECRET_STORE_TOMBSTONE)
            get() == SECRET_STORE_TOMBSTONE
        }.getOrDefault(false)
    }

    private fun encrypt(plain: String): Pair<String, String> {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, keyProvider())
        cipher.updateAAD(keystoreAad(prefKey))
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return b64(cipher.iv) to b64(ct)
    }

    private fun decrypt(ivB64: String, ctB64: String, aad: ByteArray?): String {
        val iv = Base64.getDecoder().decode(ivB64)
        val ct = Base64.getDecoder().decode(ctB64)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, keyProvider(), GCMParameterSpec(128, iv))
        if (aad != null) cipher.updateAAD(aad)
        return cipher.doFinal(ct).toString(Charsets.UTF_8)
    }

    private fun b64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    private companion object {
        const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

internal const val LEGACY_CONNECT_SECRET_PREF_KEY = "token"
internal const val CONNECT_SECRET_PREF_KEY_PREFIX = "token_"

/** Opens the Android Connect token store scoped to [endpointId], migrating/clearing the legacy unscoped key. */
internal fun connectScopedSecretStore(c: Context, endpointId: String): DurableKeystoreSecretStore {
    require(AndroidConnectConfig.isValidEndpointId(endpointId)) { "invalid Connect endpoint id" }
    val prefs = AndroidSecurePreferences(
        c.applicationContext.getSharedPreferences("xmusic.secure", Context.MODE_PRIVATE),
    )
    return scopedConnectSecretStore(prefs, endpointId) { androidKeystoreKey() }
}

/**
 * Endpoint-scoped Connect token store with one-time legacy migration: a pre-existing `"token"` blob is copied to
 * `token_<endpointId>` (keeping the legacy blob for retry if that write fails), then `"token"` is removed. A legacy
 * tombstone is never migrated and is cleared; an existing scoped credential wins over legacy data.
 */
internal fun scopedConnectSecretStore(
    prefs: SecurePreferences,
    endpointId: String,
    keyProvider: () -> SecretKey,
): DurableKeystoreSecretStore {
    require(AndroidConnectConfig.isValidEndpointId(endpointId)) { "invalid Connect endpoint id" }
    val scoped = DurableKeystoreSecretStore(prefs, "$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId", keyProvider)
    val legacy = DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, keyProvider)
    val legacyValue = runCatching { legacy.get() }.getOrNull()
    if (legacyValue != null && isSecretStoreTombstone(legacyValue)) {
        runCatching { legacy.clear() }
        return scoped
    }
    val existingScoped = runCatching { scoped.get() }.getOrNull()
    if (existingScoped == null && legacyValue != null) {
        val migrated = runCatching { scoped.put(legacyValue) }.isSuccess
        if (!migrated) return scoped // keep legacy for a retry; current scoped key stays fail-closed
    }
    val scopedNow = runCatching { scoped.get() }.getOrNull()
    if (scopedNow != null || legacyValue == null) {
        runCatching { legacy.clear() }
    }
    return scoped
}

private const val LEGACY_ALIAS = "xmusic.connect"

private val keyLock = Any()

/** Generates/loads the AndroidKeyStore AES-256-GCM key (same legacy alias so existing blobs migrate cleanly). */
private fun androidKeystoreKey(): SecretKey = synchronized(keyLock) {
    val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    (ks.getEntry(LEGACY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return@synchronized it.secretKey }
    val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
    gen.init(
        KeyGenParameterSpec.Builder(LEGACY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build(),
    )
    gen.generateKey()
}
