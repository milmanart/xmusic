package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.FeatureSchemaV2
import win.milmanart.xmusic.personalization.HabitSnapshot
import win.milmanart.xmusic.personalization.MoodSource
import win.milmanart.xmusic.personalization.PredictionRecord
import win.milmanart.xmusic.personalization.QualificationStatus
import win.milmanart.xmusic.personalization.Season
import win.milmanart.xmusic.personalization.ThemeClass
import win.milmanart.xmusic.personalization.TrackAudioFeatureRecord
import win.milmanart.xmusic.personalization.TrackCorrectionRecord
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.personalization.TrackMoodRecord
import win.milmanart.xmusic.personalization.TrainingExample
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.GZIPOutputStream
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DesktopBackupBoundsTest {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-backup-bounds-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private fun snap(id: String, ts: Long, hour: Int = 10) = ContextSnapshot(
        snapshotId = id,
        capturedUtcMs = ts,
        tzOffsetMin = 60,
        localDate = "2026-12-27",
        localHour = hour,
        localMinute = 0,
        dayOfWeek = 6,
        isWeekend = true,
        month = 12,
        season = Season.WINTER,
    )

    private fun choice(id: String, ts: Long, title: String = "") = ChoiceRecord(
        choiceId = id,
        sessionId = "s-$id",
        playbackSessionId = "p-$id",
        playbackEpoch = 1L,
        snapshotId = "snap-1",
        createdUtcMs = ts,
        origin = ChoiceOrigin.PHONE_LOCAL,
        source = ChoiceSource.HOME_CHIP,
        trackId = "t-$id",
        trackTitle = title,
        playlistId = "pl-1",
        candidateId = "cand-$id",
        moodCategoryId = "focus",
        qualificationStatus = QualificationStatus.QUALIFIED,
        qualifiedUtcMs = ts,
        effectiveWeight = 1.0,
        resolvedTheme = ThemeClass.ENERGY,
        moodSource = MoodSource.CURATED,
    )

    private fun prediction(id: String, ts: Long) = PredictionRecord(
        predictionId = id,
        sessionId = "s1",
        snapshotId = "snap-1",
        createdUtcMs = ts,
        generatorVersion = "g1",
        rulesVersion = "r1",
        schemaHash = FeatureSchemaV2.SCHEMA_HASH,
        candidates = emptyList(),
        rulesProbs = emptyList(),
        servedProbs = emptyList(),
    )

    private fun trainingExample(id: String, choiceId: String, ts: Long, s: ContextSnapshot) = TrainingExample(
        exampleId = id,
        choiceId = choiceId,
        createdUtcMs = ts,
        tzOffsetMin = 60,
        schemaVersion = FeatureSchemaV2.VERSION,
        schemaHash = FeatureSchemaV2.SCHEMA_HASH,
        generatorVersion = "g1",
        snapshot = s,
        habits = HabitSnapshot(),
        candidates = emptyList(),
        priorProbs = emptyList(),
        effectiveWeight = 1.0,
        prompted = false,
        origin = ChoiceOrigin.PHONE_LOCAL,
    )

    @Test
    fun streamedSnapshotRoundTripsAllTenCollections() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("backup.db")
            val t0 = 1_800_000_000_000L
            val s = snap("snap-1", t0)
            DesktopPersonalizationStore(dbFile).use { store ->
                store.saveSession("sess-1", t0, "home")
                store.saveSnapshot(s, store.dataGeneration())
                store.savePrediction(prediction("pred-1", t0 + 1), store.dataGeneration())
                store.saveChoice(choice("ch-1", t0 + 2, title = "Песня про зиму"), store.dataGeneration())
                store.appendEvent(
                    AnalyticsEvent(
                        eventId = "ev-1",
                        sessionId = "s1",
                        choiceId = "ch-1",
                        createdUtcMs = t0 + 3,
                        type = "play",
                        label = "метка",
                        payloadJson = "{\"к\":\"значение\"}",
                    ),
                    store.dataGeneration(),
                )
                store.saveTrainingExample(trainingExample("ex-1", "ch-1", t0 + 4, s), store.dataGeneration())
                store.saveCuratedLabel(
                    TrackCuratedLabel(
                        trackId = "trk-1",
                        moodCategoryId = "focus",
                        playlistId = "плейлист-1",
                        theme = ThemeClass.ENERGY,
                        confidence = 0.9,
                        firstSeenUtcMs = t0,
                        lastSeenUtcMs = t0 + 5,
                    ),
                    store.dataGeneration(),
                )
                store.saveAudioFeatures(
                    TrackAudioFeatureRecord(
                        featureId = "af-1",
                        provider = "ytmusic",
                        trackId = "trk-1",
                        contentRevision = "rev-1",
                        extractorVersion = "e1",
                        windowPolicyVersion = "w1",
                        intervalsJson = "[1,2,3]",
                        validDurationMs = 30_000L,
                        representationKind = "dsp48",
                        dimension = 2,
                        quality = 0.75f,
                        features = listOf(0.25f, -0.5f),
                        computedAtUtcMs = t0 + 6,
                    ),
                    store.dataGeneration(),
                )
                store.saveTrackMood(
                    TrackMoodRecord(
                        provider = "ytmusic",
                        trackId = "trk-1",
                        contentRevision = "rev-1",
                        frontendVersion = "f1",
                        backboneVersion = "b1",
                        headVersion = "h1",
                        calibrationVersion = "c1",
                        arousal = 0.6f,
                        valence = 0.4f,
                        computedAtUtcMs = t0 + 7,
                    ),
                    store.dataGeneration(),
                )
                store.saveCorrection(
                    TrackCorrectionRecord(
                        correctionId = "corr-1",
                        provider = "ytmusic",
                        trackId = "trk-1",
                        theme = ThemeClass.CALM,
                        createdAtUtcMs = t0 + 8,
                        supersededId = "corr-0",
                    ),
                    store.dataGeneration(),
                )
                assertTrue(store.recordMoodImpression("sess-1", "focus", 1, t0 + 9))
                assertTrue(store.recordMoodImpression("sess-1", "relax", 2, t0 + 10))

                val now = t0 + 12_345L
                val expected = store.exportSnapshot(now)
                assertTrue(expected.snapshots.isNotEmpty())
                assertTrue(expected.predictions.isNotEmpty())
                assertTrue(expected.choices.isNotEmpty())
                assertTrue(expected.events.isNotEmpty())
                assertTrue(expected.trainingExamples.isNotEmpty())
                assertTrue(expected.curatedLabels.isNotEmpty())
                assertTrue(expected.audioFeatures.isNotEmpty())
                assertTrue(expected.trackMoods.isNotEmpty())
                assertTrue(expected.corrections.isNotEmpty())
                assertTrue(expected.moodImpressions.isNotEmpty())
                assertEquals("Песня про зиму", expected.choices.single().trackTitle)

                val password = "пароль-секрет-2026".toCharArray()
                val blob = store.exportEncrypted(now, password)
                assertEquals("XMBK1", String(blob, 0, 5, Charsets.ISO_8859_1))
                assertTrue(blob.size > 53)
                assertTrue(blob.size <= DesktopBackupCrypto.MAX_BLOB_BYTES)
                val restored = DesktopBackupCrypto.decrypt(blob, password)
                assertEquals(expected, restored, "streamed encrypted backup round-trips all ten collections")
                assertEquals("Песня про зиму", restored.choices.single().trackTitle)
                assertEquals("метка", restored.events.single().label)
                assertEquals("плейлист-1", restored.curatedLabels.single().playlistId)

                // Existing whole-snapshot encrypt path still produces the same decryptable payload.
                val encryptedSnapshot = DesktopBackupCrypto.encrypt(expected, password)
                assertEquals(expected, DesktopBackupCrypto.decrypt(encryptedSnapshot, password))
                assertFailsWith<Throwable> { DesktopBackupCrypto.decrypt(blob, "неверный-пароль".toCharArray()) }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun writeZeros(out: OutputStream, total: Int) {
        val chunk = ByteArray(64 * 1024)
        var remaining = total
        while (remaining > 0) {
            val n = min(chunk.size, remaining)
            out.write(chunk, 0, n)
            remaining -= n
        }
    }

    private fun writePseudoRandom(out: OutputStream, total: Int, chunkSize: Int = 65_536) {
        val chunk = ByteArray(chunkSize)
        var x = 0x123456789abcdefL
        var remaining = total
        while (remaining > 0) {
            val n = min(chunkSize, remaining)
            for (i in 0 until n) {
                x = x xor (x shl 13)
                x = x xor (x ushr 7)
                x = x xor (x shl 17)
                chunk[i] = (x ushr 24).toByte()
            }
            out.write(chunk, 0, n)
            remaining -= n
        }
    }

    private fun gzipSizeForPseudoRandom(n: Int): Int {
        val sink = ByteArrayOutputStream()
        GZIPOutputStream(sink).use { gz -> writePseudoRandom(gz, n) }
        return sink.size()
    }

    private fun findRandomLengthForGzipSize(target: Int): Int {
        var n = target - 10_253 // exact constant overhead for this deterministic incompressible stream
        repeat(8) {
            val size = gzipSizeForPseudoRandom(n)
            if (size == target) return n
            n -= (size - target)
            assertTrue(n > 0 && n < DesktopBackupCrypto.MAX_UNCOMPRESSED_BYTES, "adjusted length stays within plain limit")
        }
        error("could not find payload length for gzip size $target")
    }

    @Test
    fun plainAndCompressedLimitsRejectOnlyOverflow() {
        val password = "limit-secret".toCharArray()
        val maxPlain = DesktopBackupCrypto.MAX_UNCOMPRESSED_BYTES
        val maxBlob = DesktopBackupCrypto.MAX_BLOB_BYTES
        assertEquals(33_554_432, maxPlain)
        assertEquals(33_555_456, maxBlob)
        val maxCompressed = maxBlob - 53

        // Plain counting layer: exact cap succeeds; cap + 1 throws before exceeding.
        val exactPlain = DesktopBackupCrypto.encryptStream(password) { out -> writeZeros(out, maxPlain) }
        assertTrue(exactPlain.size <= maxBlob)
        assertEquals("XMBK1", String(exactPlain, 0, 5, Charsets.ISO_8859_1))
        assertFailsWith<BackupTooLargeException> {
            DesktopBackupCrypto.encryptStream(password) { out ->
                writeZeros(out, maxPlain)
                out.write(0)
            }
        }

        // Compressed counting layer: incompressible payload whose gzip size is exactly the compressed cap succeeds;
        // cap + 1 throws even though plain bytes stay below MAX_UNCOMPRESSED_BYTES.
        val exactN = findRandomLengthForGzipSize(maxCompressed)
        assertTrue(exactN < maxPlain)
        run {
            val exactBlob = DesktopBackupCrypto.encryptStream(password) { out -> writePseudoRandom(out, exactN) }
            assertEquals(maxBlob, exactBlob.size, "compressed exact cap produces MAX_BLOB_BYTES")
            assertEquals("XMBK1", String(exactBlob, 0, 5, Charsets.ISO_8859_1))
        }
        val overN = findRandomLengthForGzipSize(maxCompressed + 1)
        assertTrue(overN < maxPlain)
        assertFailsWith<BackupTooLargeException> {
            DesktopBackupCrypto.encryptStream(password) { out -> writePseudoRandom(out, overN) }
        }
    }

    @Test
    fun oversizedHistoryAbortsWithoutFullSnapshot() {
        val dir = tempDir()
        try {
            val t0 = 1_800_000_000_000L
            val password = "bounds-secret".toCharArray()

            // Many small records whose cumulative UTF-8 JSON exceeds the 32 MiB plain cap.
            val manyFile = dir.resolve("many.db")
            DesktopPersonalizationStore(manyFile).use { }
            runCatching { Class.forName("org.sqlite.JDBC") }
            DriverManager.getConnection("jdbc:sqlite:${manyFile.toAbsolutePath()}").use { c ->
                c.createStatement().use { it.execute("PRAGMA busy_timeout=3000") }
                c.autoCommit = false
                c.prepareStatement(
                    "INSERT INTO events(event_id, choice_id, prediction_id, created_utc_ms, type, json) VALUES(?, NULL, NULL, ?, 'play', ?)",
                ).use { ps ->
                    val payload = "x".repeat(8_000)
                    for (i in 0 until 4_200) {
                        val ev = AnalyticsEvent(
                            eventId = "ev-$i",
                            sessionId = "s1",
                            createdUtcMs = t0 + i,
                            type = "play",
                            payloadJson = payload,
                        )
                        ps.setString(1, ev.eventId)
                        ps.setLong(2, ev.createdUtcMs)
                        ps.setString(3, json.encodeToString(AnalyticsEvent.serializer(), ev))
                        ps.addBatch()
                        if ((i + 1) % 200 == 0) ps.executeBatch()
                    }
                    ps.executeBatch()
                }
                c.commit()
            }
            DesktopPersonalizationStore(manyFile).use { store ->
                assertFailsWith<BackupTooLargeException> {
                    store.exportEncrypted(t0 + 1_000L, password)
                }
                assertTrue(store.usable, "export failure must not poison the store")
                // Local JSONL export remains available after the aborted snapshot export.
                assertEquals(4_200, store.allEvents(10_000).size)
            }

            // A single oversized row aborts before hydration (invalid huge JSON still reports size overflow first).
            val singleFile = dir.resolve("single.db")
            DesktopPersonalizationStore(singleFile).use { }
            DriverManager.getConnection("jdbc:sqlite:${singleFile.toAbsolutePath()}").use { c ->
                c.createStatement().use { st ->
                    st.execute("PRAGMA busy_timeout=3000")
                    st.execute(
                        "INSERT INTO events(event_id, choice_id, prediction_id, created_utc_ms, type, json) " +
                            "VALUES('single-huge', NULL, NULL, $t0, 'play', CAST(zeroblob(${DesktopBackupCrypto.MAX_UNCOMPRESSED_BYTES + 100}) AS TEXT))",
                    )
                }
            }
            DesktopPersonalizationStore(singleFile).use { store ->
                val err = assertFailsWith<BackupTooLargeException> {
                    store.exportEncrypted(t0 + 1_000L, password)
                }
                assertEquals(BackupTooLargeException::class, err::class)
                assertTrue(store.usable)
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
