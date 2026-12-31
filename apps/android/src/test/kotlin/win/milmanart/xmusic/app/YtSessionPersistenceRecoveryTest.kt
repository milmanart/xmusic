package win.milmanart.xmusic.app

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.innertube.Prefs

class YtSessionPersistenceRecoveryTest {
    private class DiskRamPrefs(
        initialDisk: Map<String, String> = emptyMap(),
    ) : Prefs {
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

        fun restartedFromDisk(): DiskRamPrefs = DiskRamPrefs(disk)
    }

    private class DiskRamSecurePrefs(
        initialDisk: Map<String, String> = emptyMap(),
    ) : SecurePreferences {
        private val ram = LinkedHashMap(initialDisk)
        private val disk = LinkedHashMap(initialDisk)
        var failCommitPut = false
        var onFailedCommitPut: (() -> Unit)? = null
        override fun getString(key: String): String? = ram[key]

        override fun commitPut(key: String, value: String): Boolean {
            // Android SharedPreferencesImpl updates the in-memory map before disk commit reports failure.
            ram[key] = value
            if (failCommitPut) {
                onFailedCommitPut?.invoke()
                return false
            }
            disk[key] = value
            return true
        }

        override fun commitRemove(key: String): Boolean {
            ram.remove(key)
            if (failCommitPut) return false
            disk.remove(key)
            return true
        }

        override fun keys(): Set<String> = ram.keys.toSet()
        fun diskValue(key: String): String? = disk[key]
        fun diskSnapshot(): Map<String, String> = LinkedHashMap(disk)
        fun restartedFromDisk(): DiskRamSecurePrefs = DiskRamSecurePrefs(disk)
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun ambiguousReplacementWriteRestoresCommittedCookieAndOldOfferNeverDeliversReplacement() {
        val prefs = DiskRamPrefs()
        val secure = DiskRamSecurePrefs()
        val key = aesKey()
        val persistence = YouTubeSessionPersistence(prefs, DurableKeystoreSecretStore(secure, "yt_cookie", { key }))
        val cookieA = "SAPISID=old-sid; __Secure-3PAPISID=old-psid"
        val cookieB = "SAPISID=new-sid; __Secure-3PAPISID=new-psid"
        assertTrue(persistence.save(cookieA))
        val committedCiphertext = assertNotNull(secure.diskValue("yt_cookie"))

        var epoch = 1L
        var publishedEpochIncrement = 0
        var ramCookie: String? = cookieA
        var callbacks = 0
        val gate = YtSessionPublicationGate(
            catalogGeneration = { 1L },
            currentEpoch = { epoch },
            currentCookie = { persistence.current() },
            setCookie = {
                ramCookie = it
                callbacks++
            },
            persistSave = { persistence.save(it) },
            persistClear = { persistence.clear() },
            recoveryRequired = { persistence.recoveryRequired },
            sanitize = { sanitizeYouTubeCookieHeader(it) },
            onEpochPublished = {
                epoch += 1
                publishedEpochIncrement++
            },
        )
        val offerA = assertNotNull(gate.cookieSnapshot())
        assertEquals(1L, offerA.epoch)
        assertEquals(cookieA, offerA.cookie)

        // The write of B updates RAM before commit() reports false, while disk keeps A.
        secure.failCommitPut = true
        val result = gate.save(cookieB)
        val failed = assertIs<YtSessionSaveResult.Failed>(result)
        assertFalse(failed.recoveryRequired, "rollback restored the previous committed cookie")
        assertFalse(persistence.recoveryRequired)
        assertEquals(cookieA, persistence.current(), "failed replacement must not leave B readable in RAM")
        assertEquals(committedCiphertext, secure.diskValue("yt_cookie"), "disk must retain the committed A ciphertext")
        assertEquals(0, callbacks, "failed write must not clear or replace the published cookie callback")
        assertEquals(cookieA, ramCookie, "InnerTube cookie must remain the committed A")
        assertEquals(0, publishedEpochIncrement, "failed write must not publish a new epoch")
        assertEquals(1L, epoch)
        assertNull(gate.cookieForEpoch(1L)?.takeIf { it == cookieB }, "old offer must never receive B")
        assertEquals(cookieA, gate.cookieForEpoch(offerA.epoch))
        assertEquals(offerA, gate.cookieSnapshot())

        // A restart reconstructs the session from the committed disk value, never the failed replacement.
        secure.failCommitPut = false
        val restartedStore = DurableKeystoreSecretStore(secure.restartedFromDisk(), "yt_cookie", { key })
        val restarted = YouTubeSessionPersistence(prefs.restartedFromDisk(), restartedStore)
        assertEquals(cookieA, restarted.restore())
        assertFalse(restarted.recoveryRequired)
    }

    @Test
    fun unrecoverableAmbiguousReplacementInvalidatesQrAndRestartRecoversCommittedCookie() {
        val prefs = DiskRamPrefs()
        val secure = DiskRamSecurePrefs()
        val key = aesKey()
        var failKey = false
        val store = DurableKeystoreSecretStore(secure, "yt_cookie") {
            if (failKey) throw IllegalStateException("simulated key failure while rolling back")
            key
        }
        val persistence = YouTubeSessionPersistence(prefs, store)
        val cookieA = "SAPISID=old-sid; __Secure-3PAPISID=old-psid"
        val cookieB = "SAPISID=new-sid; __Secure-3PAPISID=new-psid"
        assertTrue(persistence.save(cookieA))

        var epoch = 3L
        var ramCookie: String? = cookieA
        var callbacks = 0
        val gate = YtSessionPublicationGate(
            catalogGeneration = { 1L },
            currentEpoch = { epoch },
            currentCookie = { persistence.current() },
            setCookie = {
                ramCookie = it
                callbacks++
            },
            persistSave = { persistence.save(it) },
            persistClear = { persistence.clear() },
            recoveryRequired = { persistence.recoveryRequired },
            sanitize = { sanitizeYouTubeCookieHeader(it) },
            onEpochPublished = { epoch += 1 },
        )
        val offerA = assertNotNull(gate.cookieSnapshot())
        assertEquals(3L, offerA.epoch)

        secure.failCommitPut = true
        secure.onFailedCommitPut = { failKey = true }
        val result = gate.save(cookieB)
        val failed = assertIs<YtSessionSaveResult.Failed>(result)
        assertTrue(failed.recoveryRequired, "unverifiable rollback must fail closed")
        assertTrue(persistence.recoveryRequired)
        assertNull(persistence.current(), "recovery-required session must not expose replacement cookie")
        assertNull(ramCookie, "QR session cookie must be cleared when recovery is required")
        assertEquals(1, callbacks)
        assertEquals(4L, epoch, "recovery must invalidate previous QR offer epoch")
        assertNull(gate.cookieSnapshot())
        assertNull(gate.cookieForEpoch(offerA.epoch), "outstanding A offer must not deliver B or any cookie")

        // Restart with working key restores the committed disk A, not the ambiguous replacement.
        failKey = false
        secure.failCommitPut = false
        val restartedStore = DurableKeystoreSecretStore(secure.restartedFromDisk(), "yt_cookie", { key })
        val restarted = YouTubeSessionPersistence(prefs.restartedFromDisk(), restartedStore)
        assertEquals(cookieA, restarted.restore())
        assertFalse(restarted.recoveryRequired)
    }

    @Test
    fun gateNeverRereadsAmbiguousMemoryUpdatedPersistenceForOldEpoch() {
        var epoch = 5L
        var memoryCookie = "A"
        var ramCookie: String? = "A"
        val gate = YtSessionPublicationGate(
            catalogGeneration = { 1L },
            currentEpoch = { epoch },
            currentCookie = { memoryCookie },
            setCookie = { ramCookie = it },
            persistSave = {
                // Ambiguous write: persistence now exposes B in memory, but reports failure.
                memoryCookie = it
                false
            },
            persistClear = {
                memoryCookie = ""
                true
            },
            recoveryRequired = { false },
            sanitize = { it },
            onEpochPublished = { epoch += 1 },
        )
        val offerA = assertNotNull(gate.cookieSnapshot())
        assertEquals(5L, offerA.epoch)
        assertEquals("A", offerA.cookie)

        val result = gate.save("B")
        assertIs<YtSessionSaveResult.Failed>(result)
        assertEquals("B", memoryCookie, "the failed write left B visible in the backing fake")
        assertEquals("A", ramCookie, "published RAM cookie must not switch to failed B")
        assertEquals("A", gate.cookieForEpoch(offerA.epoch), "old offer must read only the cached committed cookie")
        assertEquals(YtCookieSnapshot(5L, "A"), gate.cookieSnapshot())
    }
}
