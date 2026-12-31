package win.milmanart.xmusic.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive
import win.milmanart.xmusic.app.personalization.AnalyticsBackupCrypto
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.InMemoryPersonalizationStore
import win.milmanart.xmusic.personalization.Season

class BackupAndFocusHardeningTest {
    private class MapPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun backupRoundTripRejectsWrongPasswordOrTamperAndReimportIsIdempotent() {
        val store = InMemoryPersonalizationStore()
        store.saveSnapshot(
            ContextSnapshot("s1", 100L, 60, "2026-12-20", 12, 0, 7, true, 12, Season.WINTER),
        )
        store.saveChoice(
            ChoiceRecord("c1", "sess1", "ps1", 1L, snapshotId = "s1", createdUtcMs = 100L, origin = ChoiceOrigin.PHONE_LOCAL, source = ChoiceSource.SEARCH, trackId = "t1"),
        )
        val snap = store.exportSnapshot(200L)
        val blob = AnalyticsBackupCrypto.encrypt(snap, "secret-pass".toCharArray())

        val restored = AnalyticsBackupCrypto.decrypt(blob, "secret-pass".toCharArray())
        assertEquals(1, restored.choices.size)
        assertEquals(1, restored.snapshots.size)

        // Wrong password fails authentication.
        assertFails { AnalyticsBackupCrypto.decrypt(blob, "wrong-pass".toCharArray()) }

        // Tampered ciphertext fails GCM authentication.
        val tampered = blob.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
        assertFails { AnalyticsBackupCrypto.decrypt(tampered, "secret-pass".toCharArray()) }

        // Idempotent re-import deduplicates existing records.
        val target = InMemoryPersonalizationStore()
        val first = target.importSnapshot(restored)
        val second = target.importSnapshot(restored)
        assertEquals(2, first.added)
        assertEquals(0, second.added)
        assertEquals(2, second.skippedDuplicates)
    }

    @Test
    fun backupFailureTelemetryOmitsRawExceptionMessage() {
        val marker = "SECRET-RAW-MESSAGE-TOKEN=abc123"
        val payload = backupFailureTelemetryPayload(IllegalStateException(marker))
        assertFalse("message" in payload, "raw exception message field must not be uploaded")
        assertFalse(marker in payload.toString(), "telemetry payload leaked raw exception text")
        assertEquals("IllegalStateException", payload["errorType"]?.jsonPrimitive?.content)
    }

    @Test
    fun backupPasswordsAreZeroedOnCancelAndDerivedKeyBytesAreWiped() {
        val pending = PendingBackupPassword()
        val cancelled = "cancel-secret".toCharArray()
        pending.set(cancelled)
        assertNull(pending.consume(uriPresent = false), "cancelled picker must return no password")
        assertTrue(cancelled.all { it == '\u0000' }, "cancelled SAF picker must zero the pending password")
        assertNull(pending.consume(uriPresent = true), "password is single-use")

        val accepted = "accept-secret".toCharArray()
        pending.set(accepted)
        val consumed = assertNotNull(pending.consume(uriPresent = true))
        assertTrue(consumed.contentEquals("accept-secret".toCharArray()))
        consumed.fill('\u0000')

        var rawRef: ByteArray? = null
        var rawCopy: ByteArray? = null
        val key = AnalyticsBackupCrypto.deriveKeyObserved(
            password = "backup-pass".toCharArray(),
            salt = ByteArray(16) { it.toByte() },
            iters = 10_000,
        ) { raw ->
            rawRef = raw
            rawCopy = raw.copyOf()
        }
        assertTrue(assertNotNull(rawCopy).isNotEmpty())
        assertTrue(assertNotNull(rawRef).all { it == 0.toByte() }, "raw PBKDF2 key bytes must be zeroed")
        assertTrue(assertNotNull(rawCopy).contentEquals(key.encoded), "returned AES key must remain usable")
    }

    @Test
    fun backupPasswordWorkWipesOnCancellationBeforeEntryAndThrowingFailureReporter() {
        val queued = ArrayDeque<Runnable>()
        val queueDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                queued.addLast(block)
            }
        }
        val cancelled = "cancel-before-entry".toCharArray()
        val scope = CoroutineScope(SupervisorJob() + queueDispatcher)
        var bodyRan = false
        val job = launchBackupPasswordWork(
            scope = scope,
            dispatcher = queueDispatcher,
            password = cancelled,
            onFailure = {},
        ) {
            bodyRan = true
            error("body must not run after cancellation")
        }
        job.cancel()
        while (queued.isNotEmpty()) queued.removeFirst().run()
        assertFalse(bodyRan, "cancelled continuation must not enter the block")
        assertTrue(cancelled.all { it == '\u0000' }, "cancellation before entry must still wipe the password")

        val failed = "failure-report-secret".toCharArray()
        val failScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var reported = 0
        val failJob = launchBackupPasswordWork(
            scope = failScope,
            dispatcher = Dispatchers.Unconfined,
            password = failed,
            onFailure = {
                reported++
                throw IllegalStateException("failure reporter threw")
            },
        ) {
            throw IllegalStateException("backup operation failed")
        }
        runBlocking { failJob.join() }
        assertEquals(1, reported)
        assertTrue(failed.all { it == '\u0000' }, "throwing failure reporter must not skip password cleanup")

        val pending = PendingBackupPassword()
        val outstanding = "outstanding-picker-secret".toCharArray()
        pending.set(outstanding)
        pending.clear()
        assertTrue(outstanding.all { it == '\u0000' }, "destroying activity must clear outstanding picker password")
        assertNull(pending.consume(uriPresent = true))
    }

    @Test
    fun focusPinFingerprintChangesOnAnyCompatibilityInput() {
        val baseManifest = FocusPackManifest(
            version = 1,
            base = "https://xmusic.milmanart.win/updates/focus/",
            qnn = "2.52.0",
            files = listOf(FocusPackFile("m.onnx", "model", 100L, 50L, "aaa", null)),
        )
        val base = LocalFocusEngine.computeFocusPinFingerprint(baseManifest, listOf("qnn-u16u8", "cpu"), "fp1", "rt1")
        assertEquals(base, LocalFocusEngine.computeFocusPinFingerprint(baseManifest, listOf("qnn-u16u8", "cpu"), "fp1", "rt1"))
        assertNotEquals(base, LocalFocusEngine.computeFocusPinFingerprint(baseManifest, listOf("cpu"), "fp1", "rt1"))
        assertNotEquals(base, LocalFocusEngine.computeFocusPinFingerprint(baseManifest, listOf("qnn-u16u8", "cpu"), "fp2", "rt1"))
        assertNotEquals(base, LocalFocusEngine.computeFocusPinFingerprint(baseManifest, listOf("qnn-u16u8", "cpu"), "fp1", "rt2"))
        val changedModel = baseManifest.copy(files = listOf(FocusPackFile("m.onnx", "model", 100L, 50L, "bbb", null)))
        assertNotEquals(base, LocalFocusEngine.computeFocusPinFingerprint(changedModel, listOf("qnn-u16u8", "cpu"), "fp1", "rt1"))
    }

    @Test
    fun focusDiagnosticsPersistsSummaryWithThermalAndBatteryContext() {
        val prefs = MapPrefs()
        val d1 = FocusDiagnostics(blockMs = 500L, prefs = prefs, contextProvider = { 2 to true }, nowMs = { 999L })
        d1.chunk("CPU", first = true, stft = 20, inference = 400, istft = 20, total = 440)
        d1.chunk("CPU", first = false, stft = 10, inference = 200, istft = 10, total = 220)
        d1.chunk("CPU", first = false, stft = 12, inference = 520, istft = 10, total = 542)

        val d2 = FocusDiagnostics(blockMs = 500L, prefs = prefs)
        val s = d2.lastPersistedSummary()
        assertNotNull(s)
        assertEquals("CPU", s.backend)
        assertEquals(2, s.steadyBlocks)
        assertEquals(2, s.thermalStatus)
        assertEquals(true, s.batterySaver)
        assertEquals(1, s.lateCount)
    }
}
