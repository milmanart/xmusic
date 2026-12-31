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
    private class FakePrefs(
        initialDisk: Map<String, String> = emptyMap(),
    ) : Prefs {
        /** Separate RAM and disk maps model SharedPreferencesImpl updating RAM before disk commit can fail. */
        private val ram = LinkedHashMap(initialDisk)
        private val disk = LinkedHashMap(initialDisk)
        var failDurableRemove = false
        override fun get(key: String): String? = ram[key]
        override fun put(key: String, value: String?) {
            if (value == null) {
                ram.remove(key)
                disk.remove(key)
            } else {
                ram[key] = value
                disk[key] = value
            }
        }
        override fun putDurable(key: String, value: String?): Boolean {
            if (value == null && disk[key] == "1" && failDurableRemove) {
                // Worst-case Android behavior: RAM already reflects removal while disk still has "1".
                ram.remove(key)
                return false
            }
            if (value == null) {
                ram.remove(key)
                disk.remove(key)
            } else {
                ram[key] = value
                disk[key] = value
            }
            return true
        }
        fun diskMarker(): String? = disk[PREF_YOUTUBE_CLEAR_PENDING]
        fun restartedFromDisk(): FakePrefs = FakePrefs(disk)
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
        assertEquals("1", prefs.diskMarker(), "disk marker must remain after failed durable removal")
        assertNull(firstStore.get(), "newly written credential must be rolled back on marker-removal failure")

        // Fresh application instance reloads RAM from disk: marker still forces cleanup, then stays signed out.
        prefs.failDurableRemove = false
        val restarted = prefs.restartedFromDisk()
        val freshStore = stores(secure, key)
        val fresh = YouTubeSessionPersistence(restarted, freshStore)
        assertNull(fresh.restore())
        assertFalse(fresh.recoveryRequired)
        assertNull(fresh.current())
        assertNull(restarted.get(PREF_YOUTUBE_CLEAR_PENDING))
        assertNull(restarted.diskMarker())
        assertNull(freshStore.get())
    }

    @Test
    fun transientKeyFailureIsTreatedAsUnavailableAndNeverClearsStoredCookie() {
        val prefs = FakePrefs()
        val secure = FakeSecurePrefs()
        val key = aesKey()
        var failKey = false
        val store = DurableKeystoreSecretStore(secure, "yt_cookie", {
            if (failKey) throw IllegalStateException("simulated transient key failure")
            key
        })
        val cookie = "SAPISID=persist; __Secure-3PAPISID=persist-psid"
        val persistence = YouTubeSessionPersistence(prefs, store)
        assertTrue(persistence.save(cookie))
        failKey = true
        assertNull(persistence.current(), "unreadable cookie must be unavailable")
        assertNull(persistence.restore(), "unreadable cookie must not restore")
        assertNotNull(secure.map["yt_cookie"], "transient read failure must not delete ciphertext")
        assertFalse(persistence.recoveryRequired)
        failKey = false
        assertEquals(cookie, persistence.current(), "ciphertext must remain recoverable after transient failure")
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

    @Test
    fun markerRemovalFailureStaysLatchedAcrossRepeatedLoginsWhenRamForgetsMarker() {
        val prefs = FakePrefs()
        val secure = FakeSecurePrefs()
        val key = aesKey()
        val firstStore = stores(secure, key)
        val persistence = YouTubeSessionPersistence(prefs, firstStore)
        assertTrue(persistence.save("SAPISID=old; __Secure-3PAPISID=old-psid"))
        secure.failRemove = true
        assertFalse(persistence.clear())
        secure.failRemove = false
        assertTrue(persistence.recoveryRequired)
        assertEquals("1", prefs.diskMarker())

        prefs.failDurableRemove = true
        assertFalse(persistence.save("SAPISID=new1; __Secure-3PAPISID=new1-psid"))
        assertTrue(persistence.recoveryRequired)
        assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "SharedPreferences RAM may optimistically show removed")
        assertEquals("1", prefs.diskMarker(), "disk marker is still present")
        assertNull(firstStore.get())

        // A repeated login in the same process must not trust the now-null RAM marker and report success.
        assertFalse(persistence.save("SAPISID=new2; __Secure-3PAPISID=new2-psid"))
        assertTrue(persistence.recoveryRequired, "recovery must stay latched until checked durable removal")
        assertEquals("1", prefs.diskMarker())
        assertNull(firstStore.get())
        assertFalse(persistence.save(""), "invalid save must also keep the latch")
        assertTrue(persistence.recoveryRequired)

        // Restart with working durability: disk marker forces cleanup, then login works again.
        prefs.failDurableRemove = false
        val restarted = prefs.restartedFromDisk()
        val restartedStore = stores(secure, key)
        val fresh = YouTubeSessionPersistence(restarted, restartedStore)
        assertNull(fresh.restore())
        assertFalse(fresh.recoveryRequired)
        assertNull(restarted.get(PREF_YOUTUBE_CLEAR_PENDING))
        assertNull(restarted.diskMarker())
        assertNull(restartedStore.get())
        assertTrue(fresh.save("SAPISID=after; __Secure-3PAPISID=after-psid"))
    }
}
