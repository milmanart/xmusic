package win.milmanart.xmusic.app

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.connect.SECRET_STORE_TOMBSTONE
import win.milmanart.xmusic.innertube.Prefs

class YouTubeSessionPersistenceTest {
    private class FakePrefs : Prefs {
        val map = LinkedHashMap<String, String>()
        var failDurableRemove = false
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        override fun putDurable(key: String, value: String?): Boolean {
            if (value == null && map[key] == "1" && failDurableRemove) return false
            if (value == null) map.remove(key) else map[key] = value
            return true
        }
    }

    private class FakeSecurePrefs : SecurePreferences {
        val map = LinkedHashMap<String, String>()
        var failRemove = false
        override fun getString(key: String): String? = map[key]
        override fun commitPut(key: String, value: String): Boolean {
            map[key] = value
            return true
        }
        override fun commitRemove(key: String): Boolean {
            if (failRemove) return false
            map.remove(key)
            return true
        }
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private fun stores(secure: FakeSecurePrefs, key: SecretKey): DurableKeystoreSecretStore =
        DurableKeystoreSecretStore(secure, "yt_cookie", { key })

    @Test
    fun markerRemovalFailureOnReloginFailsClosedAndFreshInstanceRecovers() {
        val prefs = FakePrefs()
        val secure = FakeSecurePrefs()
        val key = aesKey()
        val oldCookie = "SAPISID=old-sid; __Secure-3PAPISID=old-psid"
        val newCookie = "SAPISID=new-sid; __Secure-3PAPISID=new-psid"

        val firstStore = stores(secure, key)
        val first = YouTubeSessionPersistence(prefs, firstStore)
        assertTrue(first.save(oldCookie))
        assertEquals(oldCookie, firstStore.get())

        // Simulate a failed logout leaving a durable pending-clear marker and tombstoned secret.
        secure.failRemove = true
        assertFalse(first.clear())
        assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
        assertEquals(SECRET_STORE_TOMBSTONE, firstStore.get())
        secure.failRemove = false

        // Re-login succeeds at Keystore put/clear, but durable marker removal fails.
        prefs.failDurableRemove = true
        assertFalse(first.save(newCookie), "login must fail when the old pending marker cannot be removed")
        assertTrue(first.recoveryRequired)
        assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
        assertNull(firstStore.get(), "newly written credential must be rolled back on marker-removal failure")

        // Fresh application instance: marker still forces cleanup to finish, then stays signed out.
        prefs.failDurableRemove = false
        val freshStore = stores(secure, key)
        val fresh = YouTubeSessionPersistence(prefs, freshStore)
        assertNull(fresh.restore())
        assertFalse(fresh.recoveryRequired)
        assertNull(fresh.current())
        assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
        assertNull(freshStore.get())
    }

    @Test
    fun successfulReloginAfterFailedClearClearsMarkerAndSurvivesRestart() {
        val prefs = FakePrefs()
        val secure = FakeSecurePrefs()
        val key = aesKey()
        val firstStore = stores(secure, key)
        val first = YouTubeSessionPersistence(prefs, firstStore)
        assertTrue(first.save("SAPISID=old; __Secure-3PAPISID=old-psid"))
        secure.failRemove = true
        assertFalse(first.clear())
        secure.failRemove = false
        assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))

        val newCookie = "SAPISID=new; __Secure-3PAPISID=new-psid"
        // New login uses a fresh persistence/store instance after the failed logout marker was left behind.
        val reloginStore = stores(secure, key)
        val relogin = YouTubeSessionPersistence(prefs, reloginStore)
        assertNotNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
        assertTrue(relogin.save(newCookie))
        assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING))

        val restartStore = stores(secure, key)
        val restarted = YouTubeSessionPersistence(prefs, restartStore)
        assertEquals(newCookie, restarted.restore())
        assertFalse(restarted.recoveryRequired)
    }

    @Test
    fun invalidSaveKeepsRecoveryRequiredWhilePendingMarkerRemains() {
        val prefs = FakePrefs()
        val secure = FakeSecurePrefs()
        val key = aesKey()
        val persistence = YouTubeSessionPersistence(prefs, stores(secure, key))
        assertTrue(persistence.save("SAPISID=old; __Secure-3PAPISID=old-psid"))

        // Simulate a failed logout that leaves the durable clear marker in place.
        secure.failRemove = true
        assertFalse(persistence.clear())
        secure.failRemove = false
        assertTrue(persistence.recoveryRequired)
        assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))

        assertFalse(persistence.save(""), "empty cookie must not save")
        assertTrue(persistence.recoveryRequired, "failed save must not clear recovery state while marker remains")
        assertFalse(persistence.save("foo=bar"), "non-session cookie must not save")
        assertTrue(persistence.recoveryRequired)
        assertEquals("1", prefs.get(PREF_YOUTUBE_CLEAR_PENDING))

        // Once marker cleanup can succeed, a valid save clears recoveryRequired again.
        prefs.failDurableRemove = false
        assertTrue(persistence.save("SAPISID=fresh; __Secure-3PAPISID=fresh-psid"))
        assertFalse(persistence.recoveryRequired)
        assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING))
    }
}
