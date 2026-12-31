package win.milmanart.xmusic.app

import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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

    /**
     * Models Android SharedPreferencesImpl: memory is updated before disk commit, and a successful commit flushes
     * the whole in-memory map to disk (not a single key).
     */
    private class DiskRamSecurePrefs(
        initialDisk: Map<String, String> = emptyMap(),
    ) : SecurePreferences {
        private val ram = LinkedHashMap(initialDisk)
        private val disk = LinkedHashMap(initialDisk)
        var failCommitPut = false
        var failCommitRemove = false
        var failCommitPutWhen: ((String, String) -> Boolean)? = null
        var onFailedCommitPut: (() -> Unit)? = null
        var onFailedCommitRemove: (() -> Unit)? = null
        override fun getString(key: String): String? = ram[key]

        override fun commitPut(key: String, value: String): Boolean {
            ram[key] = value
            val fail = failCommitPut || failCommitPutWhen?.invoke(key, value) == true
            if (fail) {
                onFailedCommitPut?.invoke()
                return false
            }
            flushWholeMap()
            return true
        }

        override fun commitRemove(key: String): Boolean {
            ram.remove(key)
            if (failCommitPut || failCommitRemove) {
                if (failCommitRemove) onFailedCommitRemove?.invoke() else onFailedCommitPut?.invoke()
                return false
            }
            flushWholeMap()
            return true
        }

        private fun flushWholeMap() {
            disk.clear()
            disk.putAll(ram)
        }

        override fun keys(): Set<String> = ram.keys.toSet()
        fun diskValue(key: String): String? = disk[key]
        fun diskSnapshot(): Map<String, String> = LinkedHashMap(disk)
        fun restartedFromDisk(): DiskRamSecurePrefs = DiskRamSecurePrefs(disk)
    }

    private fun aesKey(): SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    private val cookieA = "SAPISID=old-sid; __Secure-3PAPISID=old-psid"
    private val cookieB = "SAPISID=new-sid; __Secure-3PAPISID=new-psid"

    @Test
    fun ambiguousReplacementWriteRestoresCommittedCookieAndOldOfferNeverDeliversReplacement() {
        val prefs = DiskRamPrefs()
        val secure = DiskRamSecurePrefs()
        val key = aesKey()
        val persistence = YouTubeSessionPersistence(prefs, DurableKeystoreSecretStore(secure, "yt_cookie", { key }))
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

        // The write of B updates RAM before commit() reports false, while disk keeps A. Rollback succeeds afterwards.
        secure.failCommitPut = true
        secure.onFailedCommitPut = { secure.failCommitPut = false }
        val result = gate.save(cookieB)
        val failed = assertIs<YtSessionSaveResult.Failed>(result)
        assertFalse(failed.recoveryRequired, "rollback restored the previous committed cookie")
        assertFalse(persistence.recoveryRequired)
        assertEquals(cookieA, persistence.current(), "failed replacement must not leave B readable in RAM")
        assertEquals(
            cookieA,
            DurableKeystoreSecretStore(secure, "yt_cookie", { key }).get(),
            "disk must retain the committed A cookie",
        )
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
        assertTrue(persistence.save(cookieA))
        val committedCiphertext = assertNotNull(secure.diskValue("yt_cookie"))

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

        // B's commit fails (RAM keeps B), then the key fails so rollback throws before touching memory; the durable
        // recovery marker commit flushes the whole map (including rejected B) to disk together with the evidence.
        secure.failCommitPut = true
        secure.onFailedCommitPut = {
            failKey = true
            secure.failCommitPut = false
        }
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
        assertNotNull(secure.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY), "recovery evidence must be durable")
        assertNotEquals(committedCiphertext, secure.diskValue("yt_cookie"), "rejected B was flushed with the marker")

        // Restart with working key restores the committed disk A, not the ambiguous replacement.
        failKey = false
        secure.failCommitPut = false
        val restartedPrefs = secure.restartedFromDisk()
        val restartedStore = DurableKeystoreSecretStore(restartedPrefs, "yt_cookie", { key })
        val restarted = YouTubeSessionPersistence(prefs.restartedFromDisk(), restartedStore)
        assertEquals(cookieA, restarted.restore())
        assertFalse(restarted.recoveryRequired)
        assertNull(restartedPrefs.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY))
        assertEquals(committedCiphertext, restartedPrefs.diskValue("yt_cookie"))
    }

    @Test
    fun failedReplacementRollbackStaysUnavailableWhenUnrelatedConnectKeyCommits() {
        val legacy = DiskRamSecurePrefs()
        val yt = DiskRamSecurePrefs()
        val key = aesKey()
        var failKey = false
        val store = youTubeCookieSecretStore(yt, legacy) {
            if (failKey) throw IllegalStateException("simulated key failure while rolling back")
            key
        }
        val persistence = YouTubeSessionPersistence(DiskRamPrefs(), store)
        assertTrue(persistence.save(cookieA))
        val committedCiphertext = assertNotNull(yt.diskValue("yt_cookie"))

        // Fail both B's write and rollback; the marker write also fails, leaving B only in memory while disk keeps A.
        yt.failCommitPut = true
        yt.onFailedCommitPut = { failKey = true }
        assertFalse(persistence.save(cookieB))
        assertTrue(persistence.recoveryRequired)
        assertNull(persistence.current(), "failed rollback must never expose B")
        assertNull(yt.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY))
        assertEquals(committedCiphertext, yt.diskValue("yt_cookie"))

        // A later successful Connect credential write flushes the whole legacy xmusic.secure map, not the isolated file.
        yt.failCommitPut = false
        yt.onFailedCommitPut = null
        failKey = false
        val connectStore = DurableKeystoreSecretStore(legacy, "token_endpoint", { key })
        connectStore.put("""{"device_token":"UNRELATED-CONNECT-TOKEN"}""")
        assertNotNull(legacy.diskValue("token_endpoint"))

        // Same-process recovery must restore the previous cookie, never the rejected in-memory B.
        assertEquals(cookieA, persistence.restore())
        assertFalse(persistence.recoveryRequired)
        assertNull(persistence.current()?.takeIf { it == cookieB })

        // Reconstructing from disk must not make rejected B available.
        val restartedYt = yt.restartedFromDisk()
        val restartedStore = youTubeCookieSecretStore(restartedYt, legacy.restartedFromDisk()) { key }
        val restarted = YouTubeSessionPersistence(DiskRamPrefs(), restartedStore)
        assertEquals(cookieA, restarted.restore())
        assertFalse(restarted.recoveryRequired)
        assertNull(restarted.current()?.takeIf { it == cookieB })
        assertEquals(committedCiphertext, restartedYt.diskValue("yt_cookie"))
    }

    @Test
    fun durableRecoveryMarkerRestoresPreviousCookieAfterRejectedValueFlushedThroughConnectWrite() {
        val legacy = DiskRamSecurePrefs()
        val yt = DiskRamSecurePrefs()
        val key = aesKey()
        var failKey = false
        val store = youTubeCookieSecretStore(yt, legacy) {
            if (failKey) throw IllegalStateException("simulated key failure while rolling back")
            key
        }
        val persistence = YouTubeSessionPersistence(DiskRamPrefs(), store)
        assertTrue(persistence.save(cookieA))
        val committedCiphertext = assertNotNull(yt.diskValue("yt_cookie"))

        // B's commit fails (RAM has B), rollback fails on the key, and the marker commit flushes B+marker to disk.
        yt.failCommitPut = true
        yt.onFailedCommitPut = {
            failKey = true
            yt.failCommitPut = false
        }
        assertFalse(persistence.save(cookieB))
        assertTrue(persistence.recoveryRequired)
        assertNotNull(yt.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY))
        assertNotEquals(committedCiphertext, yt.diskValue("yt_cookie"))

        // Unrelated Connect write succeeds on its own preference file.
        val connectStore = DurableKeystoreSecretStore(legacy, "token_endpoint", { key })
        connectStore.put("""{"device_token":"UNRELATED-CONNECT-TOKEN"}""")
        assertNotNull(legacy.diskValue("token_endpoint"))

        // Restart resolves the marker by restoring the exact previous ciphertext and clearing the evidence.
        failKey = false
        val restartedYt = yt.restartedFromDisk()
        val restartedStore = youTubeCookieSecretStore(restartedYt, legacy.restartedFromDisk()) { key }
        val restarted = YouTubeSessionPersistence(DiskRamPrefs(), restartedStore)
        assertEquals(cookieA, restarted.restore())
        assertFalse(restarted.recoveryRequired)
        assertNull(restarted.current()?.takeIf { it == cookieB })
        assertEquals(committedCiphertext, restartedYt.diskValue("yt_cookie"))
        assertNull(restartedYt.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY))
    }

    @Test
    fun legacyCookieMigratesOnceToIsolatedFileAndNormalLoginAndClearSurviveRestart() {
        val legacy = DiskRamSecurePrefs()
        val yt = DiskRamSecurePrefs()
        val key = aesKey()
        val legacyStore = DurableKeystoreSecretStore(legacy, "yt_cookie", { key })
        legacyStore.put(cookieA)
        assertNotNull(legacy.diskValue("yt_cookie"))

        val store = youTubeCookieSecretStore(yt, legacy, { key })
        val persistence = YouTubeSessionPersistence(DiskRamPrefs(), store)
        assertEquals(cookieA, persistence.restore(), "legacy login must survive migration")
        assertNull(legacy.getString("yt_cookie"), "legacy key must be cleared after safe migration")
        assertEquals("1", yt.diskValue(YT_COOKIE_LEGACY_MIGRATED_KEY))
        assertNotNull(yt.diskValue("yt_cookie"))

        // Fresh process still restores the migrated login.
        val restartedYt = yt.restartedFromDisk()
        val restartedLegacy = legacy.restartedFromDisk()
        val restarted = YouTubeSessionPersistence(
            DiskRamPrefs(),
            youTubeCookieSecretStore(restartedYt, restartedLegacy) { key },
        )
        assertEquals(cookieA, restarted.restore())
        assertFalse(restarted.recoveryRequired)

        // Normal login replacement and explicit clear work on the isolated file.
        val cookieC = "SAPISID=fresh-sid; __Secure-3PAPISID=fresh-psid"
        assertTrue(restarted.save(cookieC))
        val afterReloginYt = restartedYt.restartedFromDisk()
        val afterReloginLegacy = restartedLegacy.restartedFromDisk()
        val afterRelogin = YouTubeSessionPersistence(
            DiskRamPrefs(),
            youTubeCookieSecretStore(afterReloginYt, afterReloginLegacy) { key },
        )
        assertEquals(cookieC, afterRelogin.restore())
        assertTrue(afterRelogin.clear())
        assertNull(afterRelogin.current())
        val afterClear = YouTubeSessionPersistence(
            DiskRamPrefs(),
            youTubeCookieSecretStore(afterReloginYt.restartedFromDisk(), afterReloginLegacy.restartedFromDisk()) { key },
        )
        assertNull(afterClear.restore())
        assertFalse(afterClear.recoveryRequired)
        assertNull(legacy.diskValue("yt_cookie"))
    }

    @Test
    fun legacyMigrationKeepsLegacyOnFailedCopyOrMarkerAndRetries() {
        val legacy = DiskRamSecurePrefs()
        val key = aesKey()
        DurableKeystoreSecretStore(legacy, "yt_cookie", { key }).put(cookieA)

        // Failed copy keeps the legacy key so a later attempt can migrate it.
        val failedCopy = DiskRamSecurePrefs()
        failedCopy.failCommitPut = true
        youTubeCookieSecretStore(failedCopy, legacy, { key })
        assertNull(failedCopy.diskValue("yt_cookie"))
        assertNotNull(legacy.diskValue("yt_cookie"), "failed copy must keep legacy for retry")

        // Failed marker write rolls back the copy and also keeps legacy untouched.
        val failedMarker = DiskRamSecurePrefs()
        failedMarker.failCommitPutWhen = { keyName, _ -> keyName == YT_COOKIE_LEGACY_MIGRATED_KEY }
        youTubeCookieSecretStore(failedMarker, legacy, { key })
        assertNotNull(legacy.diskValue("yt_cookie"), "failed marker must keep legacy for retry")
        assertNull(failedMarker.diskValue("yt_cookie"), "copy without durable marker must be rolled back")

        // Retry succeeds and clears legacy.
        val retryYt = DiskRamSecurePrefs()
        val retryStore = youTubeCookieSecretStore(retryYt, legacy, { key })
        assertEquals(cookieA, YouTubeSessionPersistence(DiskRamPrefs(), retryStore).restore())
        assertNull(legacy.getString("yt_cookie"))
    }

    @Test
    fun migratedLegacyBlobIsNotResurrectedAfterLogoutEvenIfLegacyRemovalFailed() {
        val legacy = DiskRamSecurePrefs()
        val yt = DiskRamSecurePrefs()
        val key = aesKey()
        DurableKeystoreSecretStore(legacy, "yt_cookie", { key }).put(cookieA)
        legacy.failCommitRemove = true
        val store = youTubeCookieSecretStore(yt, legacy, { key })
        val persistence = YouTubeSessionPersistence(DiskRamPrefs(), store)
        assertEquals(cookieA, persistence.restore())
        assertNotNull(legacy.diskValue("yt_cookie"), "simulated failed legacy cleanup")
        legacy.failCommitRemove = false

        assertTrue(persistence.clear())
        val restartedLegacy = legacy.restartedFromDisk()
        val restartedYt = yt.restartedFromDisk()
        val restarted = YouTubeSessionPersistence(
            DiskRamPrefs(),
            youTubeCookieSecretStore(restartedYt, restartedLegacy, { key }),
        )
        assertNull(restarted.restore(), "migrated legacy blob must not resurrect after logout")
        assertNull(restartedLegacy.getString("yt_cookie"))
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
