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
    /** Keys currently stored; used only for fail-closed legacy sign-out recovery across scoped credentials. */
    fun keys(): Set<String> = emptySet()
}

private class AndroidSecurePreferences(private val sp: SharedPreferences) : SecurePreferences {
    override fun getString(key: String): String? = sp.getString(key, null)
    override fun commitPut(key: String, value: String): Boolean =
        sp.edit().putString(key, value).commit()
    override fun commitRemove(key: String): Boolean =
        sp.edit().remove(key).commit()
    override fun keys(): Set<String> = sp.all.keys.toSet()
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
internal const val LEGACY_CONNECT_MIGRATED_PREF_KEY = "connect_legacy_migrated"

/** Fail-closed secret store for a disabled/invalid endpoint configuration: restores nothing, never persists. */
internal object DisabledConnectSecretStore : DurableSecretStore {
    override fun get(): String? = null
    override fun put(json: String) = throw IllegalStateException("Connect endpoint is disabled")
    override fun clear() = Unit
    override fun tombstone(): Boolean = false
}

/** Removes every legacy/scoped Connect credential plus the legacy migration marker; fails if any removal fails. */
internal fun recoverLegacyConnectSignOut(prefs: SecurePreferences): Boolean {
    val credentialKeys = prefs.keys().filter {
        it == LEGACY_CONNECT_SECRET_PREF_KEY || it.startsWith(CONNECT_SECRET_PREF_KEY_PREFIX)
    }
    for (key in credentialKeys) {
        if (!runCatching { prefs.commitRemove(key) }.getOrDefault(false)) return false
    }
    if (prefs.getString(LEGACY_CONNECT_MIGRATED_PREF_KEY) != null &&
        !runCatching { prefs.commitRemove(LEGACY_CONNECT_MIGRATED_PREF_KEY) }.getOrDefault(false)
    ) {
        return false
    }
    return true
}

internal fun recoverLegacyConnectSignOut(c: Context): Boolean {
    val prefs = AndroidSecurePreferences(
        c.applicationContext.getSharedPreferences("xmusic.secure", Context.MODE_PRIVATE),
    )
    return recoverLegacyConnectSignOut(prefs)
}

/** Opens the Android Connect token store scoped to [endpointId]. Legacy migration requires trusted provenance. */
internal fun connectScopedSecretStore(
    c: Context,
    endpointId: String,
    allowLegacyMigration: Boolean = false,
    ownsLegacyData: Boolean = allowLegacyMigration,
): DurableSecretStore {
    require(AndroidConnectConfig.isValidEndpointId(endpointId)) { "invalid Connect endpoint id" }
    val prefs = AndroidSecurePreferences(
        c.applicationContext.getSharedPreferences("xmusic.secure", Context.MODE_PRIVATE),
    )
    return scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration, ownsLegacyData) { androidKeystoreKey() }
}

/**
 * Endpoint-scoped Connect token store with one-time, trust-gated legacy migration:
 * - `token_<endpointId>` always wins and only that endpoint's credential is restored;
 * - legacy unscoped `"token"` migrates only when the caller establishes trusted provenance and no prior migration
 *   marker exists; a failed scoped write keeps legacy for retry, while a successful migration writes a durable marker
 *   before clearing legacy so a surviving legacy blob can never migrate again after sign-out;
 * - [ownsLegacyData] makes sign-out/tombstone also invalidate any remaining legacy blob, and failures propagate so the
 *   caller records durable pending sign-out recovery.
 */
internal fun scopedConnectSecretStore(
    prefs: SecurePreferences,
    endpointId: String,
    allowLegacyMigration: Boolean = false,
    ownsLegacyData: Boolean = allowLegacyMigration,
    keyProvider: () -> SecretKey,
): DurableSecretStore {
    require(AndroidConnectConfig.isValidEndpointId(endpointId)) { "invalid Connect endpoint id" }
    return EndpointConnectSecretStore(prefs, endpointId, allowLegacyMigration, ownsLegacyData, keyProvider)
}

private class EndpointConnectSecretStore(
    private val prefs: SecurePreferences,
    endpointId: String,
    allowLegacyMigration: Boolean,
    private val ownsLegacyData: Boolean,
    keyProvider: () -> SecretKey,
) : DurableSecretStore {
    private val scoped = DurableKeystoreSecretStore(prefs, "$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId", keyProvider)
    private val legacy = DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, keyProvider)

    init {
        if (allowLegacyMigration) migrateLegacyOnce()
    }

    private fun migrateLegacyOnce() {
        if (prefs.getString(LEGACY_CONNECT_MIGRATED_PREF_KEY) != null) return
        val legacyValue = runCatching { legacy.get() }.getOrNull()
        if (legacyValue == null) return
        if (isSecretStoreTombstone(legacyValue)) {
            runCatching { legacy.clear() }
            return
        }
        val existing = runCatching { scoped.get() }.getOrNull()
        if (existing != null) {
            // Existing scoped credential wins; record that legacy must never be considered for migration again.
            runCatching { legacy.clear() }
            runCatching { prefs.commitPut(LEGACY_CONNECT_MIGRATED_PREF_KEY, "1") }
            return
        }
        if (runCatching { scoped.put(legacyValue) }.isFailure) return // keep legacy for a retry
        val marked = runCatching { prefs.commitPut(LEGACY_CONNECT_MIGRATED_PREF_KEY, "1") }.getOrDefault(false)
        if (!marked) {
            val cleared = runCatching { scoped.clear() }.isSuccess
            if (!cleared) runCatching { scoped.tombstone() }
            return
        }
        // If legacy deletion fails, the durable migration marker still prevents re-migration; sign-out owns cleanup.
        runCatching { legacy.clear() }
    }

    override fun get(): String? = scoped.get()

    override fun put(json: String) {
        scoped.put(json)
    }

    override fun clear() {
        var failure: Throwable? = null
        runCatching { scoped.clear() }.onFailure { failure = it }
        if (ownsLegacyData) {
            runCatching { legacy.clear() }.onFailure { if (failure == null) failure = it }
        }
        failure?.let { throw it }
    }

    override fun tombstone(): Boolean {
        val scopedOk = runCatching { scoped.tombstone() }.getOrDefault(false)
        val legacyOk = !ownsLegacyData || runCatching { legacy.tombstone() }.getOrDefault(false)
        return scopedOk && legacyOk
    }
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
