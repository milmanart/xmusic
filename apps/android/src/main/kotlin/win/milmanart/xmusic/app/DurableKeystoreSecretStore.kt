package win.milmanart.xmusic.app

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import java.util.WeakHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import win.milmanart.xmusic.connect.CredentialTransactionLockProvider
import win.milmanart.xmusic.connect.DurableSecretStore
import win.milmanart.xmusic.connect.SECRET_STORE_TOMBSTONE
import win.milmanart.xmusic.connect.SecretReadResult
import win.milmanart.xmusic.connect.StrictSecretStore
import win.milmanart.xmusic.connect.isSecretStoreTombstone

internal const val SECURE_PREFS_FILE = "xmusic.secure"
/** YouTube cookies live in their own preference file so unrelated Connect writes cannot flush rejected values. */
internal const val YOUTUBE_SECURE_PREFS_FILE = "xmusic.youtube.secure"
internal const val YT_COOKIE_PREF_KEY = "yt_cookie"
internal const val YT_COOKIE_RECOVERY_MARKER_KEY = "yt_cookie.recovery"
internal const val YT_COOKIE_LEGACY_MIGRATED_KEY = "yt_cookie.legacy_migrated"

/** Minimal synchronous preference boundary used by [DurableKeystoreSecretStore] (also testable on the JVM). */
internal interface SecurePreferences {
    fun getString(key: String): String?
    fun commitPut(key: String, value: String): Boolean
    fun commitRemove(key: String): Boolean
    /** Keys currently stored; used only for fail-closed legacy sign-out recovery across scoped credentials. */
    fun keys(): Set<String> = emptySet()
    /** Identity of the backing preference file, shared by wrapper instances created for the same app preferences. */
    val identity: Any get() = this
}

private class AndroidSecurePreferences(private val sp: SharedPreferences) : SecurePreferences {
    override val identity: Any get() = sp
    override fun getString(key: String): String? = sp.getString(key, null)
    override fun commitPut(key: String, value: String): Boolean =
        sp.edit().putString(key, value).commit()
    override fun commitRemove(key: String): Boolean =
        sp.edit().remove(key).commit()
    override fun keys(): Set<String> = sp.all.keys.toSet()
}

private val sharedSecretLocksLock = Any()
private val sharedSecretLocks = WeakHashMap<Any, MutableMap<String, Any>>()

/** One process-wide lock per backing preference identity + credential key, shared across store instances. */
private fun sharedSecretLock(prefs: SecurePreferences, prefKey: String): Any =
    synchronized(sharedSecretLocksLock) {
        val perOwner = sharedSecretLocks.getOrPut(prefs.identity) { HashMap() }
        perOwner.getOrPut(prefKey) { Any() }
    }

/** Durable evidence slot that prevents an unverified replacement credential from becoming restart-restorable. */
internal interface SecretRecoveryMarker {
    fun readRawMarker(): String?
    fun writeRawMarker(value: String): Boolean
    fun clearRawMarker(): Boolean
}

/** Raw ciphertext snapshot access used to restore the exact previously committed value during recovery. */
internal interface RawSecretRecoveryStore {
    fun readRawSnapshot(): String?
    fun restoreRawSnapshot(raw: String?): Boolean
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
): DurableSecretStore, StrictSecretStore, CredentialTransactionLockProvider, SecretRecoveryMarker, RawSecretRecoveryStore {
    constructor(c: Context, prefKey: String) : this(
        AndroidSecurePreferences(c.applicationContext.getSharedPreferences(SECURE_PREFS_FILE, Context.MODE_PRIVATE)),
        prefKey,
        { androidKeystoreKey() },
    )

    private val lock: Any = sharedSecretLock(prefs, prefKey)
    private val recoveryMarkerKey: String? =
        if (prefKey == YT_COOKIE_PREF_KEY) YT_COOKIE_RECOVERY_MARKER_KEY else null

    /**
     * True while a legacy `xmusic.secure` cookie migration could not be durably finalized. The isolated slot may
     * contain unverified RAM residue or a copy without its migration marker, so reads stay fail-closed until a later
     * verified put, logout tombstone, or migration resolves the state.
     */
    private var legacyMigrationUnverified: Boolean = false
    private var legacyCookiePrefs: SecurePreferences? = null

    /** Wires the optional legacy `xmusic.secure` file before the initial one-time migration. */
    internal fun attachLegacyCookiePrefs(legacy: SecurePreferences?): DurableKeystoreSecretStore {
        synchronized(lock) { legacyCookiePrefs = legacy }
        return this
    }

    private fun hasDistinctLegacyCookiePrefs(): Boolean =
        legacyCookiePrefs != null && legacyCookiePrefs !== prefs

    override val credentialTransactionLock: Any get() = lock

    override fun readRawSnapshot(): String? = synchronized(lock) {
        check(!legacyMigrationUnverified) { "unverified YouTube legacy cookie migration" }
        prefs.getString(prefKey)
    }

    override fun restoreRawSnapshot(raw: String?): Boolean = synchronized(lock) {
        runCatching {
            val committed = if (raw == null) prefs.commitRemove(prefKey) else prefs.commitPut(prefKey, raw)
            committed && prefs.getString(prefKey) == raw
        }.getOrDefault(false)
    }

    override fun readRawMarker(): String? {
        val key = recoveryMarkerKey ?: return null
        return synchronized(lock) { prefs.getString(key) }
    }

    override fun writeRawMarker(value: String): Boolean {
        val key = recoveryMarkerKey ?: return false
        return synchronized(lock) {
            runCatching { prefs.commitPut(key, value) && prefs.getString(key) == value }.getOrDefault(false)
        }
    }

    override fun clearRawMarker(): Boolean {
        val key = recoveryMarkerKey ?: return true
        return synchronized(lock) {
            val previous = runCatching { prefs.getString(key) }.getOrNull()
            val cleared = runCatching {
                prefs.commitRemove(key) && prefs.getString(key) == null
            }.getOrDefault(false)
            if (!cleared && previous != null) {
                // SharedPreferences can update RAM before a commit reports failure. Restore the recovery evidence
                // so a later whole-map write cannot flush a rejected credential without its marker.
                runCatching { prefs.commitPut(key, previous) }
            }
            cleared
        }
    }

    override fun readStrict(): SecretReadResult = synchronized(lock) {
        if (legacyMigrationUnverified) {
            return SecretReadResult.Unreadable(IllegalStateException("unverified YouTube legacy cookie migration"))
        }
        val packed = try {
            prefs.getString(prefKey)
        } catch (t: Throwable) {
            return SecretReadResult.Unreadable(t)
        } ?: return SecretReadResult.Missing
        val envelope = parseKeystoreEnvelope(packed)
            ?: return SecretReadResult.Unreadable(IllegalStateException("malformed keystore envelope"))
        val plain = try {
            if (envelope.version2) {
                decrypt(envelope.ivB64, envelope.ctB64, keystoreAad(prefKey))
            } else {
                decrypt(envelope.ivB64, envelope.ctB64, aad = null)
            }
        } catch (t: Throwable) {
            return SecretReadResult.Unreadable(t)
        }
        if (!envelope.version2) {
            // Best-effort migration of legacy unbound ciphertext to the AAD-bound versioned envelope.
            runCatching { put(plain) }
        }
        SecretReadResult.Present(plain)
    }

    override fun get(): String? = when (val result = readStrict()) {
        is SecretReadResult.Present -> result.value
        else -> null
    }

    override fun put(json: String) {
        val (iv, ct) = encrypt(json)
        val packed = encodeKeystoreEnvelopeV2(iv, ct)
        synchronized(lock) {
            if (!prefs.commitPut(prefKey, packed)) {
                throw IllegalStateException("DurableKeystoreSecretStore commit failed")
            }
            // A verified replacement supersedes any unverified legacy-migration residue in the isolated slot.
            legacyMigrationUnverified = false
        }
    }

    override fun clear() {
        synchronized(lock) {
            if (hasDistinctLegacyCookiePrefs()) {
                val legacy = legacyCookiePrefs!!
                val hadTombstone = runCatching {
                    prefs.getString(YT_COOKIE_LEGACY_MIGRATED_KEY) == "1"
                }.getOrDefault(false)
                // Establish a durable tombstone BEFORE clearing the isolated slot so a failed legacy migration can
                // never be retried into a later resurrection after logout. Only a verified commit reports success.
                val marked = runCatching {
                    prefs.commitPut(YT_COOKIE_LEGACY_MIGRATED_KEY, "1")
                }.getOrDefault(false)
                val tombstoneVerified = marked && runCatching {
                    prefs.getString(YT_COOKIE_LEGACY_MIGRATED_KEY) == "1"
                }.getOrDefault(false)
                if (!tombstoneVerified) {
                    legacyMigrationUnverified = true
                    if (!hadTombstone) {
                        runCatching { prefs.commitRemove(YT_COOKIE_LEGACY_MIGRATED_KEY) }
                    }
                    throw IllegalStateException("DurableKeystoreSecretStore legacy migration tombstone commit failed")
                }
                legacyMigrationUnverified = false
                // The durable tombstone already prohibits import; legacy removal is best-effort cleanup.
                runCatching { legacy.commitRemove(YT_COOKIE_PREF_KEY) }
            }
            if (!prefs.commitRemove(prefKey)) {
                throw IllegalStateException("DurableKeystoreSecretStore clear commit failed")
            }
        }
    }

    /**
     * Migrates a legacy `xmusic.secure` `yt_cookie` blob once. The legacy key is removed only after the copy and
     * its migration marker are durably committed, so a failed write keeps the old login for retry; any unverified
     * residue is rejected until a later verified migration, login, or logout tombstone resolves it.
     */
    internal fun migrateLegacyYouTubeCookie() {
        val legacy = legacyCookiePrefs ?: return
        if (legacy === prefs) return
        synchronized(lock) {
            val legacyRaw = runCatching { legacy.getString(YT_COOKIE_PREF_KEY) }.getOrNull() ?: return
            val migrated = runCatching {
                prefs.getString(YT_COOKIE_LEGACY_MIGRATED_KEY) == "1"
            }.getOrDefault(false)
            if (migrated) {
                // A previously migrated/tombstoned blob is stale even if the user later logged out.
                legacyMigrationUnverified = false
                runCatching { legacy.commitRemove(YT_COOKIE_PREF_KEY) }
                return
            }
            val existing = runCatching { prefs.getString(YT_COOKIE_PREF_KEY) }.getOrNull()
            var copied = false
            if (existing == null) {
                val committed = runCatching { prefs.commitPut(YT_COOKIE_PREF_KEY, legacyRaw) }.getOrDefault(false)
                val verified = committed && runCatching {
                    prefs.getString(YT_COOKIE_PREF_KEY) == legacyRaw
                }.getOrDefault(false)
                if (!verified) {
                    // A failed commit can still update SharedPreferences RAM; remove that optimistic copy so it
                    // cannot be exposed before a retry or logout.
                    runCatching {
                        if (prefs.getString(YT_COOKIE_PREF_KEY) == legacyRaw) {
                            prefs.commitRemove(YT_COOKIE_PREF_KEY)
                        }
                    }
                    legacyMigrationUnverified = true
                    return // keep legacy for a later retry
                }
                copied = true
            }
            val marked = runCatching {
                prefs.commitPut(YT_COOKIE_LEGACY_MIGRATED_KEY, "1")
            }.getOrDefault(false)
            val markerVerified = marked && runCatching {
                prefs.getString(YT_COOKIE_LEGACY_MIGRATED_KEY) == "1"
            }.getOrDefault(false)
            if (!markerVerified) {
                // Remove any optimistically cached marker first: a later successful rollback commit flushes the whole map.
                runCatching { prefs.commitRemove(YT_COOKIE_LEGACY_MIGRATED_KEY) }
                if (copied) runCatching { prefs.commitRemove(YT_COOKIE_PREF_KEY) }
                legacyMigrationUnverified = true
                return // keep legacy for retry until migration state is durable
            }
            legacyMigrationUnverified = false
            runCatching { legacy.commitRemove(YT_COOKIE_PREF_KEY) }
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

/** Android factory for the isolated YouTube cookie preference file, with one-time legacy migration. */
internal fun youTubeCookieSecretStore(c: Context): DurableKeystoreSecretStore {
    val app = c.applicationContext
    val prefs = AndroidSecurePreferences(app.getSharedPreferences(YOUTUBE_SECURE_PREFS_FILE, Context.MODE_PRIVATE))
    val legacy = AndroidSecurePreferences(app.getSharedPreferences(SECURE_PREFS_FILE, Context.MODE_PRIVATE))
    return youTubeCookieSecretStore(prefs, legacy) { androidKeystoreKey() }
}

/**
 * Opens the isolated YouTube cookie store and migrates a legacy `xmusic.secure` `yt_cookie` blob once. The legacy
 * key is removed only after the copy and its migration marker are committed, so a failed write keeps the old login
 * for retry while a completed migration or a successful logout can never resurrect it.
 */
internal fun youTubeCookieSecretStore(
    prefs: SecurePreferences,
    legacyPrefs: SecurePreferences? = null,
    keyProvider: () -> SecretKey,
): DurableKeystoreSecretStore {
    val store = DurableKeystoreSecretStore(prefs, YT_COOKIE_PREF_KEY, keyProvider)
    store.attachLegacyCookiePrefs(legacyPrefs).migrateLegacyYouTubeCookie()
    return store
}

internal const val LEGACY_CONNECT_SECRET_PREF_KEY = "token"
internal const val CONNECT_SECRET_PREF_KEY_PREFIX = "token_"
internal const val LEGACY_CONNECT_MIGRATED_PREF_KEY = "connect_legacy_migrated"
private const val LEGACY_CONNECT_QUARANTINE_MARKER = "quarantined"
private const val LEGACY_CONNECT_MIGRATED_MARKER = "1"

/** Fail-closed secret store for a disabled/invalid endpoint configuration: restores nothing, never persists. */
internal object DisabledConnectSecretStore : DurableSecretStore, StrictSecretStore {
    override fun get(): String? = null
    override fun readStrict(): SecretReadResult = SecretReadResult.Missing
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
    ownsLegacyData: Boolean = true,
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
    ownsLegacyData: Boolean = true,
    keyProvider: () -> SecretKey,
): DurableSecretStore {
    require(AndroidConnectConfig.isValidEndpointId(endpointId)) { "invalid Connect endpoint id" }
    return EndpointConnectSecretStore(prefs, endpointId, allowLegacyMigration, ownsLegacyData, keyProvider)
}

private class EndpointConnectSecretStore(
    private val prefs: SecurePreferences,
    private val endpointId: String,
    private val allowLegacyMigration: Boolean,
    private val ownsLegacyData: Boolean,
    keyProvider: () -> SecretKey,
): DurableSecretStore, StrictSecretStore, CredentialTransactionLockProvider {
    private val scoped = DurableKeystoreSecretStore(prefs, "$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId", keyProvider)
    private val legacy = DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, keyProvider)
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override val credentialTransactionLock: Any get() = scoped.credentialTransactionLock

    init {
        synchronized(credentialTransactionLock) { handleLegacyOnce() }
    }

    /** Legacy unscoped blobs have no trusted broker evidence, so they are never migrated by destination alone. */
    private fun legacyEvidenceEndpointId(raw: String): String? {
        val obj = runCatching { json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        return listOf("endpoint_id", "broker_endpoint_id")
            .mapNotNull { key -> (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull }
            .firstOrNull()
    }

    private fun handleLegacyOnce() {
        val marker = prefs.getString(LEGACY_CONNECT_MIGRATED_PREF_KEY)
        if (marker != null) {
            if (marker == LEGACY_CONNECT_QUARANTINE_MARKER) invalidateLegacyBestEffort()
            return
        }
        val legacyRead = legacy.readStrict()
        val legacyValue = when (legacyRead) {
            is SecretReadResult.Missing -> return
            // Never overwrite/delete when the legacy slot is transiently unreadable; fail closed without migration.
            is SecretReadResult.Unreadable -> return
            is SecretReadResult.Present -> legacyRead.value
        }
        if (isSecretStoreTombstone(legacyValue)) {
            runCatching { legacy.clear() }
            return
        }
        val evidenceEndpoint = legacyEvidenceEndpointId(legacyValue)
        when {
            evidenceEndpoint == null -> {
                // Ambiguous historical credential (no broker provenance): quarantine/invalidate it.
                quarantineLegacy()
            }
            evidenceEndpoint == endpointId -> {
                // Explicit evidence for this broker: migrate only when policy allows it; otherwise leave untouched.
                if (allowLegacyMigration) migrateWithEvidence(legacyValue)
            }
            else -> {
                // Explicit evidence for another broker: never copy into this endpoint and never destroy it here;
                // the owning endpoint may migrate it, while any endpoint's sign-out still invalidates legacy data.
            }
        }
    }

    private fun migrateWithEvidence(legacyValue: String) {
        when (val scopedRead = scoped.readStrict()) {
            is SecretReadResult.Unreadable -> return // M1: never overwrite an unreadable scoped credential
            is SecretReadResult.Present -> {
                runCatching { legacy.clear() }
                runCatching { prefs.commitPut(LEGACY_CONNECT_MIGRATED_PREF_KEY, LEGACY_CONNECT_MIGRATED_MARKER) }
                return
            }
            is SecretReadResult.Missing -> Unit
        }
        if (runCatching { scoped.put(legacyValue) }.isFailure) return // keep legacy for retry
        val marked = runCatching {
            prefs.commitPut(LEGACY_CONNECT_MIGRATED_PREF_KEY, LEGACY_CONNECT_MIGRATED_MARKER)
        }.getOrDefault(false)
        if (!marked) {
            val cleared = runCatching { scoped.clear() }.isSuccess
            if (!cleared) runCatching { scoped.tombstone() }
            return
        }
        // If legacy deletion fails, the durable marker prevents re-migration; sign-out owns cleanup.
        runCatching { legacy.clear() }
    }

    private fun quarantineLegacy() {
        // Persist the quarantine decision before cleanup so a surviving ambiguous blob can never migrate later.
        runCatching { prefs.commitPut(LEGACY_CONNECT_MIGRATED_PREF_KEY, LEGACY_CONNECT_QUARANTINE_MARKER) }
        invalidateLegacyBestEffort()
    }

    private fun invalidateLegacyBestEffort() {
        val cleared = runCatching { legacy.clear() }.isSuccess
        if (!cleared) runCatching { legacy.tombstone() }
    }

    override fun get(): String? = scoped.get()

    override fun readStrict(): SecretReadResult = scoped.readStrict()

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
