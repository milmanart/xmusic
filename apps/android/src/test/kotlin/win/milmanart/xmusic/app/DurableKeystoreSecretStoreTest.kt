package win.milmanart.xmusic.app

import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.connect.SECRET_STORE_TOMBSTONE
import win.milmanart.xmusic.connect.SecretReadResult
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.connect.StrictSecretStore
import win.milmanart.xmusic.connect.readStrict

class DurableKeystoreSecretStoreTest {
    private class FakePrefs : SecurePreferences {
        val map = LinkedHashMap<String, String>()
        var failPut = false
        var failRemove = false
        var removeCommits = 0

        override fun getString(key: String): String? = map[key]
        override fun commitPut(key: String, value: String): Boolean {
            if (failPut) return false
            map[key] = value
            return true
        }
        override fun commitRemove(key: String): Boolean {
            removeCommits++
            if (failRemove) return false
            map.remove(key)
            return true
        }
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun legacyBlob(key: SecretKey, plain: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val ct = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        val enc = Base64.getEncoder()
        return "${enc.encodeToString(cipher.iv)}:${enc.encodeToString(ct)}"
    }

    @Test
    fun putGetUseVersionedAadEnvelopeAndClearUsesFailingCommit() {
        val prefs = FakePrefs()
        val key = aesKey()
        val store = DurableKeystoreSecretStore(prefs, "token", { key })
        store.put("""{"device_token":"MARKER-KEYSTORE-SECRET"}""")
        val packed = assertNotNull(prefs.map["token"])
        assertTrue(packed.startsWith("v2:"))
        assertFalse(packed.contains("MARKER-KEYSTORE-SECRET"))
        assertEquals("""{"device_token":"MARKER-KEYSTORE-SECRET"}""", store.get())

        prefs.failPut = true
        assertFailsWith<IllegalStateException> { store.put("new") }
        assertEquals("""{"device_token":"MARKER-KEYSTORE-SECRET"}""", store.get(), "failed commit must keep old value")
        prefs.failPut = false

        val before = prefs.removeCommits
        prefs.failRemove = true
        assertFailsWith<IllegalStateException> { store.clear() }
        assertEquals(before + 1, prefs.removeCommits, "clear must use synchronous commit")
        assertEquals("""{"device_token":"MARKER-KEYSTORE-SECRET"}""", store.get(), "failed clear must not drop the value")
        prefs.failRemove = false
        store.clear()
        assertNull(store.get())
    }

    @Test
    fun ciphertextSwapBetweenPurposesFailsAadAuthenticationAndLegacyBlobMigrates() {
        val prefs = FakePrefs()
        val key = aesKey()
        val tokenStore = DurableKeystoreSecretStore(prefs, "token", { key })
        val ytStore = DurableKeystoreSecretStore(prefs, "yt_cookie", { key })

        tokenStore.put("TOKEN-MARKER")
        val tokenCiphertext = prefs.map.getValue("token")
        prefs.map["yt_cookie"] = tokenCiphertext
        assertNull(ytStore.get(), "v2 ciphertext from token purpose must not decrypt as yt_cookie")

        // Legacy unbound blobs are still readable once and are migrated to the AAD-bound v2 envelope.
        prefs.map["yt_cookie"] = legacyBlob(key, "LEGACY-COOKIE-MARKER")
        assertEquals("LEGACY-COOKIE-MARKER", ytStore.get())
        val migrated = assertNotNull(prefs.map["yt_cookie"])
        assertTrue(migrated.startsWith("v2:"), "legacy blob must be migrated to v2 AAD envelope")
        assertFalse(migrated.contains("LEGACY-COOKIE-MARKER"))

        // Swapping the migrated ciphertext back to the token key fails.
        prefs.map["token"] = migrated
        assertNull(tokenStore.get())
    }

    @Test
    fun readStrictClassifiesTransientKeyFailureAsUnreadableInsteadOfAbsent() {
        val prefs = FakePrefs()
        val key = aesKey()
        var failKey = false
        val store = DurableKeystoreSecretStore(prefs, "token", {
            if (failKey) throw IllegalStateException("simulated transient key/decrypt failure")
            key
        })
        assertTrue(store.readStrict() is SecretReadResult.Missing)
        store.put("SECRET-READ-STRICT")
        assertEquals(SecretReadResult.Present("SECRET-READ-STRICT"), store.readStrict())

        failKey = true
        assertTrue(store.readStrict() is SecretReadResult.Unreadable, "transient key failure must be explicit Unreadable")
        assertNull(store.get(), "legacy get stays null-compatible")
        failKey = false
        assertEquals(
            SecretReadResult.Present("SECRET-READ-STRICT"),
            store.readStrict(),
            "transient failure must not modify or delete the prior ciphertext",
        )

        prefs.map["token"] = "not-a-valid-envelope"
        assertTrue(store.readStrict() is SecretReadResult.Unreadable)
        prefs.map.remove("token")
        assertTrue(store.readStrict() is SecretReadResult.Missing)
    }

    @Test
    fun readStrictExtensionDispatchesStrictImplementationThroughSecretStoreReference() {
        val store: SecretStore = object : StrictSecretStore {
            override fun get(): String? = null
            override fun put(json: String) = Unit
            override fun clear() = Unit
            override fun readStrict(): SecretReadResult =
                SecretReadResult.Unreadable(IllegalStateException("simulated strict read failure"))
        }
        assertNull(store.get(), "compatibility get must stay null-compatible")
        val result = store.readStrict()
        assertTrue(
            result is SecretReadResult.Unreadable,
            "SecretStore.readStrict() must dispatch to StrictSecretStore instead of mapping get()==null to Missing",
        )
    }

    @Test
    fun tombstoneIsEncryptedAndNonRestorable() {
        val prefs = FakePrefs()
        val key = aesKey()
        val store = DurableKeystoreSecretStore(prefs, "token", { key })
        store.put("OLD-SECRET")
        assertTrue(store.tombstone())
        assertEquals(SECRET_STORE_TOMBSTONE, store.get())
        val packed = prefs.map.getValue("token")
        assertTrue(packed.startsWith("v2:"))
        assertFalse(packed.contains("OLD-SECRET"))
    }
}
