package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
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
