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
    /**
     * Models Android SharedPreferencesImpl for the ordinary `xmusic` preferences: RAM is updated before a failed
     * durable commit, and any later successful commit/apply flushes the WHOLE RAM map to disk.
     */
    private class DiskRamPrefs(
        initialDisk: Map<String, String> = emptyMap(),
    ) : Prefs {
        private val ram = LinkedHashMap(initialDisk)
        private val disk = LinkedHashMap(initialDisk)
        var failDurableRemove = false
        override fun get(key: String): String? = ram[key]
        override fun put(key: String, value: String?) {
            if (value == null) ram.remove(key) else ram[key] = value
            flushWholeMap()
        }

        override fun putDurable(key: String, value: String?): Boolean {
            if (value == null && disk[key] == "1" && failDurableRemove) {
                ram.remove(key)
                return false
            }
            if (value == null) ram.remove(key) else ram[key] = value
            flushWholeMap()
            return true
        }

        private fun flushWholeMap() {
            disk.clear()
            disk.putAll(ram)
        }

        fun diskValue(key: String): String? = disk[key]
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
        var failCommitRemoveWhen: ((String) -> Boolean)? = null
        var onFailedCommitPut: (() -> Unit)? = null
        var onFailedCommitRemove: (() -> Unit)? = null
        var afterCommitPut: ((String, String) -> Unit)? = null
        override fun getString(key: String): String? = ram[key]

        override fun commitPut(key: String, value: String): Boolean {
            ram[key] = value
            val fail = failCommitPut || failCommitPutWhen?.invoke(key, value) == true
            if (fail) {
                onFailedCommitPut?.invoke()
                return false
            }
            flushWholeMap()
            afterCommitPut?.invoke(key, value)
            return true
        }

        override fun commitRemove(key: String): Boolean {
            ram.remove(key)
            val failRemove = failCommitRemove || failCommitRemoveWhen?.invoke(key) == true
            if (failCommitPut || failRemove) {
                if (failRemove) onFailedCommitRemove?.invoke() else onFailedCommitPut?.invoke()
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

    @Test
    fun failedLegacyMigrationLogoutDurablyProhibitsImportBeforeRetry() {
        val key = aesKey()

        // Failed copy: the commit updates RAM before reporting failure; no verified value may be exposed, and a
        // successful logout must durably prohibit importing the retained legacy blob on restart.
        val copyLegacy = DiskRamSecurePrefs()
        DurableKeystoreSecretStore(copyLegacy, "yt_cookie", { key }).put(cookieA)
        val copyYt = DiskRamSecurePrefs()
        copyYt.failCommitPut = true
        val copyStore = youTubeCookieSecretStore(copyYt, copyLegacy, { key })
        val copyPersistence = YouTubeSessionPersistence(DiskRamPrefs(), copyStore)
        assertNull(copyPersistence.restore(), "failed copy must not expose unverified cookie residue")
        assertNull(copyPersistence.current())
        assertNull(copyYt.diskValue("yt_cookie"))
        assertNotNull(copyLegacy.diskValue("yt_cookie"), "failed copy must keep legacy for retry")

        // Logout cannot report success while the legacy-import prohibition cannot be persisted.
        assertFalse(copyPersistence.clear(), "logout must not report success without durable legacy prohibition")
        assertTrue(copyPersistence.recoveryRequired)

        copyYt.failCommitPut = false
        assertTrue(copyPersistence.clear(), "logout must persist legacy-import prohibition after recovery")
        val copyRestartedYt = copyYt.restartedFromDisk()
        val copyRestartedLegacy = copyLegacy.restartedFromDisk()
        val copyRestarted = YouTubeSessionPersistence(
            DiskRamPrefs(),
            youTubeCookieSecretStore(copyRestartedYt, copyRestartedLegacy, { key }),
        )
        assertNull(copyRestarted.restore(), "logged-out legacy cookie must not resurrect after failed copy")
        assertNull(copyRestarted.current())
        assertFalse(copyRestarted.recoveryRequired)
        assertNull(copyRestartedLegacy.diskValue("yt_cookie"))
        assertNull(copyRestartedYt.diskValue("yt_cookie"))

        // Failed marker: the copy was committed but its marker and rollback removals fail, leaving an unverified
        // cookie on disk with the legacy blob retained; logout must still durably prohibit resurrection.
        val markerLegacy = DiskRamSecurePrefs()
        DurableKeystoreSecretStore(markerLegacy, "yt_cookie", { key }).put(cookieA)
        val markerYt = DiskRamSecurePrefs()
        markerYt.failCommitPutWhen = { keyName, _ -> keyName == YT_COOKIE_LEGACY_MIGRATED_KEY }
        markerYt.failCommitRemove = true
        val markerStore = youTubeCookieSecretStore(markerYt, markerLegacy, { key })
        val markerPersistence = YouTubeSessionPersistence(DiskRamPrefs(), markerStore)
        assertNotNull(markerYt.diskValue("yt_cookie"), "failed marker leaves the copied cookie on disk")
        assertNull(markerYt.diskValue(YT_COOKIE_LEGACY_MIGRATED_KEY))
        assertNull(markerPersistence.restore(), "cookie copied without a durable marker must stay unavailable")
        assertNull(markerPersistence.current())
        assertNotNull(markerLegacy.diskValue("yt_cookie"), "failed marker must keep legacy for retry")

        markerYt.failCommitPutWhen = null
        markerYt.failCommitRemove = false
        assertTrue(markerPersistence.clear(), "logout must durably prohibit legacy import after failed marker")
        val markerRestartedYt = markerYt.restartedFromDisk()
        val markerRestartedLegacy = markerLegacy.restartedFromDisk()
        val markerRestarted = YouTubeSessionPersistence(
            DiskRamPrefs(),
            youTubeCookieSecretStore(markerRestartedYt, markerRestartedLegacy, { key }),
        )
        assertNull(markerRestarted.restore(), "logged-out legacy cookie must not resurrect after failed marker")
        assertNull(markerRestarted.current())
        assertFalse(markerRestarted.recoveryRequired)
        assertNull(markerRestartedLegacy.diskValue("yt_cookie"))
        assertNull(markerRestartedYt.diskValue("yt_cookie"))
    }

    @Test
    fun failedPendingMarkerFinalizationKeepsRejectedLoginUnavailableAfterUnrelatedSettingsFlush() {
        val prefs = DiskRamPrefs(mapOf(PREF_YOUTUBE_CLEAR_PENDING to "1"))
        val secure = DiskRamSecurePrefs()
        val legacy = DiskRamSecurePrefs()
        val key = aesKey()
        val persistence = YouTubeSessionPersistence(
            prefs,
            youTubeCookieSecretStore(secure, legacy) { key },
        )
        var failuresArmed = false
        secure.afterCommitPut = { keyName, _ ->
            if (keyName == "yt_cookie" && !failuresArmed) {
                failuresArmed = true
                // Marker removal removes RAM first then fails; cookie deletion/tombstoning/evidence updates fail too.
                prefs.failDurableRemove = true
                secure.failCommitPut = true
                secure.failCommitRemove = true
            }
        }

        assertFalse(persistence.save(cookieB), "login B must fail when pending-marker finalization fails")
        assertTrue(failuresArmed, "replacement B reached its commit before finalization failed")
        assertTrue(persistence.recoveryRequired)
        assertNull(persistence.current())
        assertNotNull(secure.diskValue("yt_cookie"), "rejected B was committed before finalization failed")
        assertNotNull(secure.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY), "recovery evidence must precede B")
        assertNull(prefs.get(PREF_YOUTUBE_CLEAR_PENDING), "failed marker removal clears the RAM view")
        assertEquals("1", prefs.diskValue(PREF_YOUTUBE_CLEAR_PENDING), "failed marker removal leaves disk marker")

        // A later unrelated setting write successfully flushes the whole ordinary preferences map to disk,
        // dropping the pending-clear marker that existed only in the old disk file.
        prefs.put("settings.theme", "dark")
        assertEquals("dark", prefs.diskValue("settings.theme"))
        assertNull(prefs.diskValue(PREF_YOUTUBE_CLEAR_PENDING))

        // Reconstruct both files: durable recovery evidence must still invalidate rejected B.
        val restartedPrefs = prefs.restartedFromDisk()
        val restartedSecure = secure.restartedFromDisk()
        val restartedLegacy = legacy.restartedFromDisk()
        assertNull(restartedPrefs.get(PREF_YOUTUBE_CLEAR_PENDING))
        val restarted = YouTubeSessionPersistence(
            restartedPrefs,
            youTubeCookieSecretStore(restartedSecure, restartedLegacy) { key },
        )
        assertNull(restarted.restore(), "rejected B must remain unavailable after restart")
        assertNull(restarted.current())
        assertFalse(restarted.recoveryRequired)
        assertNull(restartedSecure.diskValue("yt_cookie"))
        assertNull(restartedSecure.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY))
        assertNull(restartedLegacy.diskValue("yt_cookie"))
    }

    @Test
    fun failedRecoveryEvidenceRemovalWithLegacyTombstoneCommitNeverExposesRejectedLogin() {
        val prefs = DiskRamPrefs(mapOf(PREF_YOUTUBE_CLEAR_PENDING to "1"))
        val secure = DiskRamSecurePrefs()
        val legacy = DiskRamSecurePrefs()
        val key = aesKey()
        val store = youTubeCookieSecretStore(secure, legacy) { key }
        val persistence = YouTubeSessionPersistence(prefs, store)
        var failuresArmed = false
        secure.afterCommitPut = { keyName, _ ->
            if (keyName == YT_COOKIE_PREF_KEY && !failuresArmed) {
                failuresArmed = true
                // Ordinary pending-marker removal is allowed to succeed. Recovery-marker removal fails after RAM
                // deletion; the migration tombstone still commits, while cookie deletion and tombstoning fail.
                secure.failCommitRemoveWhen = { removedKey ->
                    removedKey == YT_COOKIE_RECOVERY_MARKER_KEY || removedKey == YT_COOKIE_PREF_KEY
                }
                secure.failCommitPutWhen = { putKey, _ -> putKey == YT_COOKIE_PREF_KEY }
            }
        }

        assertFalse(persistence.save(cookieB), "login B must fail when recovery evidence cannot be finalized")
        assertTrue(failuresArmed, "replacement B reached its commit before recovery finalization failed")
        assertTrue(persistence.recoveryRequired)
        assertNull(persistence.current())
        assertNull(prefs.diskValue(PREF_YOUTUBE_CLEAR_PENDING), "ordinary pending marker removal succeeded")
        assertEquals(
            "1",
            secure.diskValue(YT_COOKIE_LEGACY_MIGRATED_KEY),
            "legacy-import preference committed before cookie deletion failed",
        )
        assertNotNull(
            secure.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY),
            "failed recovery-evidence removal must not leave rejected B without durable evidence",
        )
        assertNotNull(secure.diskValue(YT_COOKIE_PREF_KEY), "rejected B may remain on disk only behind evidence")

        // Reconstruct both preference files from disk: the durable recovery marker must invalidate rejected B.
        val restartedPrefs = prefs.restartedFromDisk()
        val restartedYt = secure.restartedFromDisk()
        val restartedLegacy = legacy.restartedFromDisk()
        val restarted = YouTubeSessionPersistence(
            restartedPrefs,
            youTubeCookieSecretStore(restartedYt, restartedLegacy) { key },
        )
        assertNull(restarted.restore(), "rejected B must remain unavailable after restart")
        assertNull(restarted.current())
        assertFalse(restarted.recoveryRequired)
        assertNull(restartedYt.diskValue(YT_COOKIE_PREF_KEY))
        assertNull(restartedYt.diskValue(YT_COOKIE_RECOVERY_MARKER_KEY))
        assertNull(restartedLegacy.diskValue(YT_COOKIE_PREF_KEY))
    }

    @Test
    fun pendingMarkerReplacementAbortsBeforeCommitWhenRecoveryEvidenceCannotPersist() {
        val prefs = DiskRamPrefs(mapOf(PREF_YOUTUBE_CLEAR_PENDING to "1"))
        val secure = DiskRamSecurePrefs()
        secure.failCommitPutWhen = { keyName, _ -> keyName == YT_COOKIE_RECOVERY_MARKER_KEY }
        val key = aesKey()
        val persistence = YouTubeSessionPersistence(
            prefs,
            DurableKeystoreSecretStore(secure, "yt_cookie", { key }),
        )

        assertFalse(persistence.save(cookieB), "login must abort when durable recovery evidence cannot be created")
        assertTrue(persistence.recoveryRequired)
        assertNull(persistence.current())
        assertNull(secure.diskValue("yt_cookie"), "B must not be committed before recovery evidence is durable")
        assertEquals("1", prefs.diskValue(PREF_YOUTUBE_CLEAR_PENDING))

        val restartedPrefs = prefs.restartedFromDisk()
        val restartedSecure = secure.restartedFromDisk()
        val restarted = YouTubeSessionPersistence(
            restartedPrefs,
            DurableKeystoreSecretStore(restartedSecure, "yt_cookie", { key }),
        )
        assertNull(restarted.restore())
        assertNull(restarted.current())
        assertNull(restartedSecure.diskValue("yt_cookie"))
    }
}
