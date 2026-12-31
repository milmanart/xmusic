package win.milmanart.xmusic.app

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AndroidConnectSecurityTest {
    private class FakePrefs : SecurePreferences {
        val map = LinkedHashMap<String, String>()
        var failPut = false

        override fun getString(key: String): String? = map[key]
        override fun commitPut(key: String, value: String): Boolean {
            if (failPut) return false
            map[key] = value
            return true
        }
        override fun commitRemove(key: String): Boolean {
            map.remove(key)
            return true
        }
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
        val payload = """{"device_token":"LEGACY-TOKEN-MARKER","account_id":"a1","device_id":"me"}"""

        // Legacy unbound blob under the old unscoped "token" key.
        prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY] = legacyUnboundBlob(key, payload)
        val store = scopedConnectSecretStore(prefs, endpointId) { key }
        assertEquals(payload, store.get(), "legacy token must migrate into the endpoint-scoped key")
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY], "old unscoped key must be cleared")
        assertNotNull(prefs.map[scopedKey])
        assertFalse(prefs.map.getValue(scopedKey).contains("LEGACY-TOKEN-MARKER"))

        // A fresh scoped store instance restores the migrated token.
        val reopened = scopedConnectSecretStore(prefs, endpointId) { key }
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
        val store = scopedConnectSecretStore(prefs, endpointId) { key }
        assertEquals("SCOPED-TOKEN", store.get())
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])

        // Failed migration keeps the legacy blob so a later attempt can retry.
        val retryPrefs = FakePrefs()
        retryPrefs.map[LEGACY_CONNECT_SECRET_PREF_KEY] = legacyUnboundBlob(key, "RETRY-TOKEN")
        retryPrefs.failPut = true
        val failed = scopedConnectSecretStore(retryPrefs, endpointId) { key }
        assertNull(failed.get())
        assertNotNull(retryPrefs.map[LEGACY_CONNECT_SECRET_PREF_KEY], "legacy must be preserved on failed migration")
        retryPrefs.failPut = false
        val retried = scopedConnectSecretStore(retryPrefs, endpointId) { key }
        assertEquals("RETRY-TOKEN", retried.get())
        assertNull(retryPrefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
    }

    @Test
    fun legacyTombstoneIsClearedAndNeverMigrated() {
        val prefs = FakePrefs()
        val key = aesKey()
        val endpointId = AndroidConnectConfig.endpointId("wss://xmusic.milmanart.win/v1/ws")
        val legacy = DurableKeystoreSecretStore(prefs, LEGACY_CONNECT_SECRET_PREF_KEY, { key })
        assertTrue(legacy.tombstone())
        val store = scopedConnectSecretStore(prefs, endpointId) { key }
        assertNull(store.get(), "a legacy tombstone must never become a valid scoped token")
        assertNull(prefs.map[LEGACY_CONNECT_SECRET_PREF_KEY])
    }
}
