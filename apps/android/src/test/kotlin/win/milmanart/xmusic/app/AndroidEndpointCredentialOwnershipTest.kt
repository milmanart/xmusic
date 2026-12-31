package win.milmanart.xmusic.app

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import win.milmanart.xmusic.connect.CredentialTransactionLockProvider

class AndroidEndpointCredentialOwnershipTest {
    private class FakePrefs : SecurePreferences {
        val map = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = map[key]
        override fun commitPut(key: String, value: String): Boolean {
            map[key] = value
            return true
        }
        override fun commitRemove(key: String): Boolean {
            map.remove(key)
            return true
        }
        override fun keys(): Set<String> = map.keys.toSet()
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun reopenedEndpointStoresShareOneCredentialTransactionLockPerEndpointAndSlot() {
        val prefs = FakePrefs()
        val key = aesKey()
        val url = "wss://broker.example.test/v1/ws"
        val endpointId = AndroidConnectConfig.endpointId(url)
        val first = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = false, ownsLegacyData = true) { key }
        val second = scopedConnectSecretStore(prefs, endpointId, allowLegacyMigration = false, ownsLegacyData = true) { key }
        val lock1 = (first as CredentialTransactionLockProvider).credentialTransactionLock
        val lock2 = (second as CredentialTransactionLockProvider).credentialTransactionLock
        assertTrue(lock1 === lock2, "recreated endpoint stores must share the same transaction lock")

        // Raw stores for the same backing preferences and credential slot share that same lock.
        val rawKey = "$CONNECT_SECRET_PREF_KEY_PREFIX$endpointId"
        val raw1 = DurableKeystoreSecretStore(prefs, rawKey, { key })
        val raw2 = DurableKeystoreSecretStore(prefs, rawKey, { key })
        assertTrue(raw1.credentialTransactionLock === lock1)
        assertTrue(raw2.credentialTransactionLock === lock1)

        // Another endpoint has an independent lock, and wrapper instances read each other's committed state.
        val other = scopedConnectSecretStore(
            prefs,
            AndroidConnectConfig.endpointId("wss://other.example.test/v1/ws"),
            allowLegacyMigration = false,
            ownsLegacyData = true,
        ) { key }
        assertFalse((other as CredentialTransactionLockProvider).credentialTransactionLock === lock1)

        first.put("""{"device_token":"tok-one","account_id":"a1","device_id":"me"}""")
        assertEquals("""{"device_token":"tok-one","account_id":"a1","device_id":"me"}""", second.get())
    }
}
