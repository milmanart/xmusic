package win.milmanart.xmusic.app

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.connect.SECRET_STORE_TOMBSTONE
import win.milmanart.xmusic.connect.readStrict
import win.milmanart.xmusic.connect.SecretReadResult

class AndroidConnectSecurityTest {
    private class FakePrefs : SecurePreferences {
        val map = LinkedHashMap<String, String>()
        var failPut = false
        var failMarkerPut = false
        var failRemove: (String) -> Boolean = { false }

        override fun getString(key: String): String? = map[key]
        override fun commitPut(key: String, value: String): Boolean {
            if (failPut || (failMarkerPut && key == LEGACY_CONNECT_MIGRATED_PREF_KEY)) return false
            map[key] = value
            return true
        }
        override fun commitRemove(key: String): Boolean {
            if (failRemove(key)) return false
            map.remove(key)
            return true
        }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun legacyUnboundBlob(key: SecretKey, plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return "${enc.encodeToString(cipher.iv)}:${enc.encodeToString(ct)}"
    }

    @Test
    fun validatesConnectUrlLikeDesktopAndFailsClosedForExplicitInvalidPref() {
        assertEquals("wss://xmusic.milmanart.win/v1/ws", AndroidConnectConfig.validateUrl("  wss://xmusic.milmanart.win/v1/ws  "))
        assertEquals("ws://127.0.0.1:8095/v1/ws", AndroidConnectConfig.validateUrl("ws://127.0.0.1:8095/v1/ws"))
        assertEquals("ws://[::1]:8095/v1/ws", AndroidConnectConfig.validateUrl("ws://[::1]:8095/v1/ws"))
        assertEquals("ws://localhost:8095/", AndroidConnectConfig.validateUrl("ws://localhost:8095/"))

        assertNull(AndroidConnectConfig.validateUrl("http://xmusic.milmanart.win/v1/ws"), "cleartext remote URL")
        assertNull(AndroidConnectConfig.validateUrl("ws://broker.example.test/v1/ws"), "plain ws remote host")
        assertNull(AndroidConnectConfig.validateUrl("wss://user:pass@xmusic.milmanart.win/v1/ws"), "credentials")
        assertNull(AndroidConnectConfig.validateUrl("wss://xmusic.milmanart.win/v1/ws#frag"), "fragment")
        assertNull(AndroidConnectConfig.validateUrl("wss://xmusic.milmanart.win/v1/ws?access_token=abc"), "sensitive query")
        assertNull(AndroidConnectConfig.validateUrl("wss://xmusic.milmanart.win/v1/../ws"), "path traversal")
        assertNull(AndroidConnectConfig.validateUrl("wss://xmusic.milmanart.win:0/v1/ws"), "port 0")
        assertNull(AndroidConnectConfig.validateUrl("wss://xmusic.milmanart.win:70000/v1/ws"), "port out of range")
        assertNull(AndroidConnectConfig.validateUrl("not a url"))
        assertNull(AndroidConnectConfig.validateUrl(""))

        // Blank pref uses the default; an explicit invalid pref disables Connect (never silently falls back).
        val default = "wss://xmusic.milmanart.win/v1/ws"
        assertEquals(default, AndroidConnectConfig.resolveUrl(null, default))
        assertEquals(default, AndroidConnectConfig.resolveUrl("   ", default))
        assertNull(AndroidConnectConfig.resolveUrl("http://evil.example/v1/ws", default))
    }

    @Test
    fun endpointIdIsCanonicalAndStablePerBroker() {
        val a = AndroidConnectConfig.endpointId("WSS://XMusic.Milmanart.Win:443/v1/ws/")
        val b = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val c = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws2")
        val d = AndroidConnectConfig.endpointId("wss://other.milmanart.win/v1/ws")
        assertEquals(a, b, "scheme/host/default-port/trailing-slash differences must canonicalize")
        assertTrue(AndroidConnectConfig.isValidEndpointId(a))
        assertTrue(a != c)
        assertTrue(a != d)
    }

    @Test
    fun scopedStoreMigratesLegacyTokenThenClearsOldKey() {
        val prefs = FakePrefs()
        val key = aesKey()
        val endpointId = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val scopedKey = "$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId"
        val payload = """{"device_token":"LEGACY-TOKEN-MARKER","account_id":"a1","device_id":"me","endpoint_id":"$endpointId"}"""

        // Legacy unbound blob under the old unscoped "token" key.
        prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY] = legacyUnboundBlob(key, payload)
        val store = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertEquals(payload, store.get(), "legacy token must migrate into the endpoint-scoped key")
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY], "old unscoped key must be cleared")
        assertNotNull(prefs.map[scopedKey])
        assertFalse(prefs.map.getValue(scopedKey).contains("LEGACY-TOKEN-MARKER"))

        // A fresh scoped store instance restores the migrated token.
        val reopened = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertEquals(payload, reopened.get())
        // Another endpoint never sees the first endpoint's token.
        val other = scopedConnectSecretStore(prefs, AndroidConnectConfig.endpointId("wss://other.example/v1/ws")) { key }
        assertNull(other.get())
    }

    @Test
    fun existingScopedWinsAndLegacyMigrationFailureKeepsLegacyForRetry() {
        val prefs = FakePrefs()
        val key = aesKey()
        val endpointId = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val scopedKey = "$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId"

        // Existing scoped token wins over a stale legacy token, which is cleared.
        DurableKeystoreSecretStore(prefs, scopedKey, { key }).put("SCOPED-TOKEN")
        DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, { key }).put("OLD-TOKEN")
        val store = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertEquals("SCOPED-TOKEN", store.get())
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])

        // Failed migration keeps the legacy blob so a later attempt can retry.
        val retryPrefs = FakePrefs()
        val retryPayload =
            """{"device_token":"RETRY-TOKEN","account_id":"a1","device_id":"me","endpoint_id":"$endpointId"}"""
        retryPrefs.map[LEGACY_CONNECT_SECRET_PREF_KEY] = legacyUnboundBlob(key, retryPayload)
        retryPrefs.failPut = true
        val failed = scopedConnectSecretStore(retryPrefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertNull(failed.get())
        assertNotNull(retryPrefs.map[LEGACY_CONNECT_SECRET_PREF_KEY], "legacy must be preserved on failed migration")
        retryPrefs.failPut = false
        val retried = scopedConnectSecretStore(retryPrefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertEquals(retryPayload, retried.get())
        assertNull(retryPrefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
    }

    @Test
    fun legacyTombstoneIsClearedAndNeverMigrated() {
        val prefs = FakePrefs()
        val key = aesKey()
        val endpointId = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val legacy = DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, { key })
        assertTrue(legacy.tombstone())
        val store = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertNull(store.get(), "a legacy tombstone must never become a valid scoped token")
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
    }

    @Test
    fun legacyMigrationRequiresProvenanceAndFailedMigrationNeverLeaksOrCrossesEndpoints() {
        val prefs = FakePrefs()
        val key = aesKey()
        val defaultUrl = "wss://xmusic.milmanart.win/v1/ws"
        val defaultId = AndroidConnectConfig.endpointId(defaultUrl)
        val otherId = AndroidConnectConfig.endpointId("wss://other.example/v1/ws")
        val payload = """{"device_token":"LEGACY-TRUST-MARKER","account_id":"a1","device_id":"me","endpoint_id":"$defaultId"}"""
        prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY] = legacyUnboundBlob(key, payload)

        // Another endpoint with explicit evidence for the default endpoint must never copy or destroy it.
        val untrusted = scopedConnectSecretStore(
            prefs, otherId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertNull(untrusted.get())
        assertNotNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY], "other endpoint must leave evidenced legacy untouched")
        assertNull(prefs.map["$CONNECT_SECRET_PREF_KEY_PREFIX$otherId"])
        assertNull(prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY])

        // Failed scoped write keeps legacy for retry without a migration marker.
        prefs.failPut = true
        val failed = scopedConnectSecretStore(
            prefs, defaultId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertNull(failed.get())
        assertNotNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
        assertNull(prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY])

        // Marker write failure rolls back the scoped copy and keeps legacy for a retry.
        prefs.failPut = false
        prefs.failMarkerPut = true
        val markerFailed = scopedConnectSecretStore(
            prefs, defaultId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertNull(markerFailed.get())
        assertNull(prefs.map["$CONNECT_SECRET_PREF_KEY_PREFIX$defaultId"])
        assertNotNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])

        // Healthy retry migrates, records provenance marker and clears legacy.
        prefs.failMarkerPut = false
        val migrated = scopedConnectSecretStore(
            prefs, defaultId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertEquals(payload, migrated.get())
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
        assertEquals("1", prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY])
        // Another endpoint still sees nothing from the default endpoint's store.
        val other = scopedConnectSecretStore(
            prefs, otherId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertNull(other.get())
    }

    @Test
    fun ambiguousLegacyCustomBrokerCredentialIsQuarantinedAndNeverBecomesDefaultEndpointCredential() {
        val prefs = FakePrefs()
        val key = aesKey()
        val defaultId = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val customB = AndroidConnectConfig.endpointId("wss://broker-b.example/v1/ws")
        // Historical unscoped blob carries no endpoint provenance; it could belong to either broker.
        val legacyPayload = """{"device_token":"LEGACY-B-TOKEN","account_id":"a1","device_id":"me"}"""
        prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY] = legacyUnboundBlob(key, legacyPayload)

        // First upgraded endpoint (B) quarantines the ambiguous credential before any migration can occur.
        val bStore = scopedConnectSecretStore(prefs, customB, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertNull(bStore.get())
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY], "ambiguous legacy blob must be invalidated")
        assertEquals("quarantined", prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY])
        assertNull(prefs.map["$CONNECT_SECRET_PREF_KEY_PREFIX$customB"])

        // Sign out on B, restart, then switch to the default endpoint A: B's token can never be selected by A.
        bStore.clear()
        val restartedB = scopedConnectSecretStore(prefs, customB, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertNull(restartedB.get())
        val aStore = scopedConnectSecretStore(prefs, defaultId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertTrue(aStore.readStrict() is SecretReadResult.Missing, "default endpoint must have no credential to send")
        assertNull(prefs.map["$CONNECT_SECRET_PREF_KEY_PREFIX$defaultId"])
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
    }

    @Test
    fun unreadableScopedCredentialIsNeverOverwrittenByEvidencedLegacyMigration() {
        val prefs = FakePrefs()
        val key = aesKey()
        val endpointId = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val scopedKey = "$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId"
        val scopedStore = DurableKeystoreSecretStore(prefs, scopedKey, { key })
        scopedStore.put("SCOPED-CURRENT")
        val legacyPayload = """{"device_token":"LEGACY-OLD","account_id":"a1","device_id":"me","endpoint_id":"$endpointId"}"""
        DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, { key }).put(legacyPayload)

        // First key use decrypts legacy evidence; second decrypts the existing scoped credential and fails transiently.
        var keyCalls = 0
        val transient = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) {
            keyCalls++
            if (keyCalls == 2) throw IllegalStateException("simulated transient scoped decrypt failure")
            key
        }
        assertTrue(transient.readStrict() is SecretReadResult.Present)
        assertEquals(
            "SCOPED-CURRENT",
            DurableKeystoreSecretStore(prefs, scopedKey, { key }).get(),
            "migration must not overwrite an unreadable existing scoped credential",
        )
        assertEquals(
            "SCOPED-CURRENT",
            transient.get(),
        )
        // With healthy keys the existing scoped credential wins and the stale legacy copy is cleared.
        val healthy = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true) { key }
        assertEquals("SCOPED-CURRENT", healthy.get())
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
        assertEquals("1", prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY])
    }

    @Test
    fun survivingLegacyCredentialIsNeverRemigratedAfterSignOutEvenWhenClearFails() {
        val prefs = FakePrefs()
        val key = aesKey()
        val endpointId = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val payload = """{"device_token":"LEGACY-SIGNOUT-MARKER","account_id":"a1","device_id":"me","endpoint_id":"$endpointId"}"""
        prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY] = legacyUnboundBlob(key, payload)
        prefs.failRemove = { it == LEGACY_CONNECT_SECRET_PREF_KEY }

        val store = scopedConnectSecretStore(
            prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertEquals(payload, store.get(), "migration writes scoped credential even if legacy delete fails")
        assertNotNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
        assertEquals("1", prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY])

        // Sign-out clears scoped data but the surviving legacy delete failure must propagate for durable recovery.
        assertFailsWith<IllegalStateException> { store.clear() }
        assertNull(prefs.map["$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId"])
        assertNotNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])

        // A fresh store must not migrate the surviving legacy credential again after sign-out.
        val fresh = scopedConnectSecretStore(
            prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertNull(fresh.get(), "surviving legacy credential must not resurrect a signed-out login")
        assertNull(prefs.map["$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId"])

        // Tombstone fallback invalidates both scoped and remaining legacy material.
        prefs.failRemove = { false }
        val retryStore = scopedConnectSecretStore(
            prefs, endpointId, allowLegacyMigration = true, ownsLegacyData = true,
        ) { key }
        assertNull(retryStore.get())
        assertTrue(retryStore.tombstone())
        assertEquals(SECRET_STORE_TOMBSTONE, prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY]?.let {
            DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, { key }).get()
        })
    }

    @Test
    fun legacyGlobalSignOutRecoveryClearsAllEndpointCredentialsOrFailsClosed() {
        val prefs = FakePrefs()
        val key = aesKey()
        val a = AndroidConnectConfig.endpointId("wss://a.example/v1/ws")
        val b = AndroidConnectConfig.endpointId("wss://b.example/v1/ws")
        DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, { key }).put("legacy")
        DurableKeystoreSecretStore(prefs, "$CONNECT_SECRET_PREF_KEY_PREFIX$a", { key }).put("token-a")
        DurableKeystoreSecretStore(prefs, "$CONNECT_SECRET_PREF_KEY_PREFIX$b", { key }).put("token-b")
        prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY] = "1"

        prefs.failRemove = { it == "$CONNECT_SECRET_PREF_KEY_PREFIX$b" }
        assertFalse(recoverLegacyConnectSignOut(prefs), "partial cleanup must report failure")
        assertTrue(recoverLegacyConnectSignOut(prefs).not(), "failed scope remains recoverable")
        prefs.failRemove = { false }
        assertTrue(recoverLegacyConnectSignOut(prefs))
        assertTrue(prefs.keys().none { it == LEGACY_CONNECT_SECRET_PREF_KEY || it.startsWith(CONNECT_SECRET_PREF_KEY_PREFIX) })
        assertNull(prefs.map[LEGACY_CONNECT_MIGRATED_PREF_KEY])
    }

}
