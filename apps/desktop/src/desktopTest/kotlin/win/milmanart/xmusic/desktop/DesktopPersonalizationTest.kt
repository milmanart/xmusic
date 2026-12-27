package win.milmanart.xmusic.desktop

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.FeatureSchemaV2
import win.milmanart.xmusic.personalization.HabitSnapshot
import win.milmanart.xmusic.personalization.ModelArtifact
import win.milmanart.xmusic.personalization.MoodSource
import win.milmanart.xmusic.personalization.PredictionRecord
import win.milmanart.xmusic.personalization.QualificationStatus
import win.milmanart.xmusic.personalization.Season
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.ThemeClass
import win.milmanart.xmusic.personalization.TrackCorrectionRecord
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.personalization.TrackMoodRecord
import win.milmanart.xmusic.personalization.TrainingExample
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopPersonalizationTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-personalization-test-")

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

    private fun choice(
        id: String,
        ts: Long,
        mood: String? = "focus",
        theme: ThemeClass = ThemeClass.ENERGY,
        weight: Double = 1.0,
        status: QualificationStatus = QualificationStatus.QUALIFIED,
        origin: ChoiceOrigin = ChoiceOrigin.PHONE_LOCAL,
        snapshotId: String? = null,
    ) = ChoiceRecord(
        choiceId = id,
        sessionId = "s-$id",
        playbackSessionId = "p-$id",
        playbackEpoch = 1L,
        snapshotId = snapshotId,
        createdUtcMs = ts,
        origin = origin,
        source = ChoiceSource.HOME_CHIP,
        trackId = "t-$id",
        playlistId = "pl-1",
        candidateId = "cand-$id",
        moodCategoryId = mood,
        qualificationStatus = status,
        qualifiedUtcMs = ts,
        effectiveWeight = weight,
        resolvedTheme = theme,
        moodSource = MoodSource.CURATED,
    )

    private fun event(id: String, ts: Long, choiceId: String? = null) = AnalyticsEvent(
        eventId = id,
        sessionId = "s1",
        choiceId = choiceId,
        createdUtcMs = ts,
        type = "play",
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

    private fun artifact(version: String, kind: String = "residual_linear", gen: Long = 1L, hash: String = FeatureSchemaV2.SCHEMA_HASH) =
        ModelArtifact(
            version = version,
            kind = kind,
            schemaVersion = FeatureSchemaV2.VERSION,
            schemaHash = hash,
            generatorVersion = "g1",
            createdUtcMs = 1_000L,
            trainingCutoffUtcMs = 1_000L,
            dataGeneration = gen,
            weights = listOf(0.1, 0.2),
        )

    @Test
    fun sqliteStorePersistsAcrossRestartAndStreamsEvents() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve(DesktopPersonalizationStore.DB_NAME)
            val t0 = 1_800_000_000_000L
            val s = snap("snap-1", t0)
            DesktopPersonalizationStore(dbFile).use { store ->
                store.saveSession("sess-1", t0, "home")
                store.saveSnapshot(s, store.dataGeneration())
                store.savePrediction(prediction("pred-1", t0 + 10), store.dataGeneration())
                store.saveChoice(choice("ch-1", t0 + 20, snapshotId = "snap-1"), store.dataGeneration())
                store.saveChoice(choice("ch-2", t0 + 30, mood = "relax", theme = ThemeClass.CALM), store.dataGeneration())
                store.appendEvent(event("ev-1", t0 + 100, "ch-1"), store.dataGeneration())
                store.appendEvent(event("ev-2", t0 + 100, "ch-1"), store.dataGeneration()) // tied ts, ordered by id
                store.appendEvent(event("ev-3", t0 + 200, "ch-2"), store.dataGeneration())
                store.appendEvent(event("ev-3", t0 + 200, "ch-2")) // duplicate id ignored
                store.saveTrainingExample(trainingExample("ex-1", "ch-1", t0 + 20, s), store.dataGeneration())
                store.saveCuratedLabel(
                    TrackCuratedLabel(
                        trackId = "trk-1", moodCategoryId = "focus", playlistId = "pl-1",
                        theme = ThemeClass.ENERGY, firstSeenUtcMs = t0, lastSeenUtcMs = t0 + 5,
                    ),
                    store.dataGeneration(),
                )
                store.saveTrackMood(
                    TrackMoodRecord(
                        provider = "ytmusic", trackId = "trk-1", frontendVersion = "f1", backboneVersion = "b1",
                        headVersion = "h1", calibrationVersion = "c1", arousal = 0.6f, valence = 0.4f, computedAtUtcMs = t0,
                    ),
                    store.dataGeneration(),
                )
                store.saveCorrection(
                    TrackCorrectionRecord(correctionId = "corr-1", trackId = "trk-1", theme = ThemeClass.CALM, createdAtUtcMs = t0),
                    store.dataGeneration(),
                )
                assertTrue(store.recordMoodImpression("sess-1", "focus", 1, t0))
                assertFalse(store.recordMoodImpression("sess-1", "focus", 1, t0), "duplicate impression is ignored")
                assertFalse(store.recordMoodImpression("sess-1", "podcasts", 1, t0))
                assertEquals(3L, store.prefsSeq(), "two qualified mood choices + one new mood impression")
            }
            // Reopen: everything comes back from disk.
            DesktopPersonalizationStore(dbFile).use { store ->
                assertTrue(store.historyEnabled())
                assertEquals(1L, store.dataGeneration())
                assertEquals(s, store.getSnapshot("snap-1"))
                assertEquals("pred-1", store.getPrediction("pred-1")?.predictionId)
                assertEquals(listOf("ch-2", "ch-1"), store.recentChoices(10).map { it.choiceId })
                assertEquals(listOf("ev-1", "ev-2", "ev-3"), store.allEvents(10).map { it.eventId })
                assertEquals(listOf("ev-1", "ev-2"), store.eventsForChoice("ch-1").map { it.eventId })
                assertEquals(listOf("ev-1", "ev-2"), store.eventsAfter(Long.MIN_VALUE, "", 2).map { it.eventId })
                assertEquals(listOf("ev-3"), store.eventsAfter(t0 + 100, "ev-2", 10).map { it.eventId })
                val out = ByteArrayOutputStream()
                assertEquals(3, store.exportEventsJsonl(out))
                val lines = out.toString(Charsets.UTF_8.name()).trim().lines()
                assertEquals(3, lines.size)
                assertTrue(lines[0].contains("\"ev-1\""))
                assertEquals(1, store.allTrainingExamples(10).size)
                assertEquals("ex-1", store.allTrainingExamples(10).first().exampleId)
                val curated = store.curatedLabelsForTrack("trk-1")
                assertEquals(1, curated.size)
                assertEquals(ThemeClass.ENERGY, curated.first().theme)
                assertEquals(0.6f, store.getTrackMood("trk-1")?.arousal)
                assertEquals("corr-1", store.latestCorrection("trk-1")?.correctionId)
                val habits = store.habitSnapshotBefore(t0 + 1_000, s.cellKey)
                assertTrue(habits.candidateCounts.isNotEmpty(), "habit snapshot reads the persisted qualified choices")
                // Data generation guard rejects a stale writer.
                store.saveChoice(choice("stale", t0 + 500), expectedGeneration = 0L)
                assertNull(store.getChoice("stale"))
                // Export snapshot includes every table.
                val exported = store.exportSnapshot(t0 + 10_000)
                assertEquals(1, exported.snapshots.size)
                assertEquals(1, exported.predictions.size)
                assertEquals(2, exported.choices.size)
                assertEquals(3, exported.events.size)
                assertEquals(1, exported.trainingExamples.size)
                assertEquals(1, exported.curatedLabels.size)
                assertEquals(1, exported.trackMoods.size)
                assertEquals(1, exported.corrections.size)
                assertEquals(1, exported.moodImpressions.size)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun eraseAllGenerationAndHistoryToggleBlockLateWrites() {
        val dir = tempDir()
        try {
            DesktopPersonalizationStore(dir.resolve(DesktopPersonalizationStore.DB_NAME)).use { store ->
                val t0 = 1_800_000_000_000L
                store.saveSnapshot(snap("snap-1", t0), store.dataGeneration())
                store.saveChoice(choice("ch-1", t0, snapshotId = "snap-1"), store.dataGeneration())
                store.appendEvent(event("ev-1", t0, "ch-1"), store.dataGeneration())
                assertEquals(1L, store.dataGeneration())
                val newGen = store.eraseAll()
                assertEquals(2L, newGen, "eraseAll bumps the data generation")
                assertEquals(2L, store.dataGeneration())
                assertEquals(1L, store.pendingClearEpoch())
                assertEquals(1L, store.prefsEraseEpoch())
                assertEquals(0L, store.prefsSeq())
                assertTrue(store.allEvents().isEmpty())
                assertTrue(store.recentChoices().isEmpty())
                assertNull(store.getSnapshot("snap-1"))
                // A late worker carrying the old generation cannot resurrect erased data.
                store.appendEvent(event("late", t0 + 5, "ch-1"), expectedGeneration = 1L)
                assertTrue(store.allEvents().isEmpty(), "stale generation write must be dropped")
                // History switch off blocks all writes (even without an explicit generation).
                store.setHistoryEnabled(false)
                assertFalse(store.historyEnabled())
                store.appendEvent(event("off", t0 + 6))
                store.savePrediction(prediction("pred-off", t0 + 6))
                assertTrue(store.allEvents().isEmpty())
                assertNull(store.getPrediction("pred-off"))
                assertFalse(store.recordMoodImpression("s", "focus", 1, t0))
                store.setHistoryEnabled(true)
                store.appendEvent(event("on", t0 + 7))
                assertEquals(listOf("on"), store.allEvents().map { it.eventId })
                store.confirmPrefsClear(serverEpoch = 1L, serverRev = 4L)
                assertEquals(0L, store.pendingClearEpoch())
                assertEquals(1L, store.prefsEraseEpoch())
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun exportEncryptImportRoundTripBetweenStores() {
        val dir = tempDir()
        try {
            val t0 = 1_800_000_000_000L
            val s = snap("snap-1", t0)
            val source = DesktopPersonalizationStore(dir.resolve("a.db"))
            source.use { a ->
                a.saveSnapshot(s, a.dataGeneration())
                a.savePrediction(prediction("pred-1", t0), a.dataGeneration())
                a.saveChoice(choice("ch-1", t0, snapshotId = "snap-1"), a.dataGeneration())
                a.appendEvent(event("ev-1", t0, "ch-1"), a.dataGeneration())
                a.saveTrainingExample(trainingExample("ex-1", "ch-1", t0, s), a.dataGeneration())
                assertTrue(a.recordMoodImpression("sess", "focus", 1, t0))
                val snapshot = a.exportSnapshot(t0 + 50)
                val pw = "correct horse".toCharArray()
                val encrypted = DesktopBackupCrypto.encrypt(snapshot, pw)
                assertTrue(String(encrypted, Charsets.ISO_8859_1).startsWith("XMBK1"), "header magic")
                assertFailsWith<Throwable> { DesktopBackupCrypto.decrypt(encrypted, "wrong password".toCharArray()) }
                val tampered = encrypted.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 0x01).toByte() }
                assertFailsWith<Throwable> { DesktopBackupCrypto.decrypt(tampered, pw) }
                assertFailsWith<Throwable> { DesktopBackupCrypto.decrypt(ByteArray(8), pw) }
                assertFailsWith<Throwable> { DesktopBackupCrypto.decrypt(encrypted, "abc".toCharArray()) }

                val restored = DesktopBackupCrypto.decrypt(encrypted, pw)
                assertEquals(snapshot, restored, "decrypted snapshot must equal the exported one")
                assertTrue(restored.events.single().payloadJson == null)

                // Restore into a fresh store (as on another desktop or a phone): all rows added, duplicates skipped.
                DesktopPersonalizationStore(dir.resolve("b.db")).use { b ->
                    val first = b.importSnapshot(restored)
                    assertEquals(restored.snapshots.size + restored.predictions.size + restored.choices.size +
                        restored.events.size + restored.trainingExamples.size + restored.moodImpressions.size, first.added)
                    assertEquals(0, first.skippedDuplicates)
                    assertEquals(1L, b.prefsSeq(), "import bumps the local prefs sequence")
                    val second = b.importSnapshot(restored)
                    assertEquals(0, second.added)
                    assertEquals(first.added, second.skippedDuplicates)
                    assertEquals(s, b.getSnapshot("snap-1"))
                    assertEquals(1, b.allEvents().size)
                    assertEquals("ch-1", b.recentChoices().single().choiceId)
                    val reExport = b.exportSnapshot(t0 + 999)
                    assertEquals(snapshot.snapshots, reExport.snapshots)
                    assertEquals(snapshot.choices.map { it.choiceId }, reExport.choices.map { it.choiceId })
                }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun migrationFromVersionOneAddsMoodImpressionsWithoutLosingData() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("legacy.db")
            DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                conn.createStatement().use { st ->
                    st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                    st.execute("INSERT INTO meta(key, value) VALUES('history_enabled', '1')")
                    st.execute("INSERT INTO meta(key, value) VALUES('data_generation', '7')")
                    st.execute("CREATE TABLE sessions (session_id TEXT PRIMARY KEY, started_utc_ms INTEGER NOT NULL, entry_source TEXT NOT NULL)")
                    st.execute("CREATE TABLE snapshots (snapshot_id TEXT PRIMARY KEY, captured_utc_ms INTEGER NOT NULL, cell_key TEXT NOT NULL, json TEXT NOT NULL)")
                    st.execute("CREATE TABLE predictions (prediction_id TEXT PRIMARY KEY, created_utc_ms INTEGER NOT NULL, impression_logged INTEGER NOT NULL DEFAULT 0, dismissed INTEGER NOT NULL DEFAULT 0, json TEXT NOT NULL)")
                    st.execute("CREATE TABLE choices (choice_id TEXT PRIMARY KEY, created_utc_ms INTEGER NOT NULL, status TEXT NOT NULL, effective_weight REAL NOT NULL, resolved_theme TEXT NOT NULL, snapshot_id TEXT, session_id TEXT NOT NULL, candidate_id TEXT, json TEXT NOT NULL)")
                    st.execute("CREATE TABLE events (event_id TEXT PRIMARY KEY, choice_id TEXT, prediction_id TEXT, created_utc_ms INTEGER NOT NULL, type TEXT NOT NULL, json TEXT NOT NULL)")
                    st.execute("CREATE TABLE training_examples (example_id TEXT PRIMARY KEY, choice_id TEXT NOT NULL, created_utc_ms INTEGER NOT NULL, json TEXT NOT NULL)")
                    st.execute("CREATE TABLE track_curated (provider TEXT NOT NULL, track_id TEXT NOT NULL, mood_category_id TEXT NOT NULL, playlist_id TEXT NOT NULL, taxonomy_version TEXT NOT NULL, theme TEXT NOT NULL, confidence REAL NOT NULL, first_seen INTEGER NOT NULL, last_seen INTEGER NOT NULL, PRIMARY KEY(provider, track_id, mood_category_id, playlist_id, taxonomy_version))")
                    st.execute("CREATE TABLE track_audio_features (feature_id TEXT PRIMARY KEY, provider TEXT NOT NULL, track_id TEXT NOT NULL, json TEXT NOT NULL)")
                    st.execute("CREATE TABLE track_mood (provider TEXT NOT NULL, track_id TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(provider, track_id))")
                    st.execute("CREATE TABLE track_corrections (correction_id TEXT PRIMARY KEY, provider TEXT NOT NULL, track_id TEXT NOT NULL, created_utc_ms INTEGER NOT NULL, theme TEXT NOT NULL, superseded_id TEXT)")
                    st.execute("PRAGMA user_version=1")
                }
            }
            DesktopPersonalizationStore(dbFile).use { store ->
                assertEquals(7L, store.dataGeneration(), "existing meta survives the migration")
                assertTrue(store.recordMoodImpression("sess-m", "relax", 1, 1_800_000_000_000L), "mood_impressions table added by migration")
                assertEquals(1L, store.prefsSeq())
            }
            DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                conn.createStatement().use { st ->
                    st.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(DesktopPersonalizationStore.DB_VERSION, rs.getInt(1))
                        assertEquals(3, rs.getInt(1))
                    }
                }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun concurrentWritesAndReadsStayConsistent() {
        val dir = tempDir()
        try {
            DesktopPersonalizationStore(dir.resolve(DesktopPersonalizationStore.DB_NAME)).use { store ->
                val t0 = 1_800_000_000_000L
                val threads = 4
                val perThread = 40
                val start = CountDownLatch(1)
                val failures = AtomicInteger()
                val workers = (0 until threads).map { w ->
                    Thread({
                        try {
                            start.await()
                            for (i in 0 until perThread) {
                                val id = "w$w-$i"
                                store.appendEvent(event("ev-$id", t0 + w * 1000L + i, "ch-$id"))
                                store.saveChoice(choice("ch-$id", t0 + w * 1000L + i, mood = "focus"), null)
                                store.recentChoices(10)
                                store.allEvents(20)
                            }
                        } catch (_: Throwable) {
                            failures.incrementAndGet()
                        }
                    }, "persist-worker-$w").apply { isDaemon = true; start() }
                }
                start.countDown()
                for (t in workers) t.join(15_000)
                assertEquals(0, failures.get(), "concurrent writes/reads must not throw")
                val total = threads * perThread
                assertEquals(total, store.allEvents(1_000).size, "no event lost under concurrency")
                assertEquals(total, store.recentChoices(1_000).size, "no choice lost under concurrency")
                assertEquals(total.toLong(), store.prefsSeq(), "each qualified mood choice bumps prefs_seq exactly once")
                val exported = store.exportSnapshot(t0 + 99_999)
                assertEquals(total, exported.events.size)
                assertEquals(total, exported.choices.size)
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun modelRegistryKeepsThreeVersionsRollsBackAndRejectsStaleArtifacts() {
        val dir = tempDir()
        try {
            val registry = DesktopModelRegistry(dir)
            assertFalse(registry.saveAndActivate(artifact("v1", gen = 2L), currentDataGeneration = 1L), "stale generation rejected")
            assertFalse(registry.saveAndActivate(artifact("v1", hash = "deadbeef"), currentDataGeneration = 1L), "unknown schema rejected")
            assertTrue(registry.saveAndActivate(artifact("v1"), 1L))
            assertTrue(registry.saveAndActivate(artifact("v2"), 1L))
            assertTrue(registry.saveAndActivate(artifact("v3"), 1L))
            assertTrue(registry.saveAndActivate(artifact("v4"), 1L))
            assertEquals(listOf("v4", "v3", "v2"), registry.history("residual_linear").map { it.version }, "latest 3 kept")
            assertEquals("v4", registry.active("residual_linear")?.version)
            assertNull(registry.rollback("residual_mlp"), "no history for another kind")
            assertEquals("v3", registry.rollback("residual_linear")?.version)
            assertEquals(listOf("v3", "v2"), registry.history("residual_linear").map { it.version })

            // A fresh instance reads the same files from disk.
            val reopened = DesktopModelRegistry(dir)
            assertEquals("v3", reopened.active("residual_linear")?.version)
            assertEquals(listOf("v3", "v2"), reopened.history("residual_linear").map { it.version })
            assertTrue(Files.isRegularFile(dir.resolve("models/personalization/residual_linear.json")))
            reopened.clearAll()
            assertNull(DesktopModelRegistry(dir).active("residual_linear"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun personalizationSyncStateCoversAllStates() {
        val disabled = assertIs<FeatureState.Unavailable>(personalizationSyncState(false, null))
        assertEquals(ReasonCode.DISABLED_BY_USER, disabled.reasonCode)
        val signIn = assertIs<FeatureState.Unavailable>(personalizationSyncState(true, null))
        assertEquals(ReasonCode.SIGN_IN_REQUIRED, signIn.reasonCode)
        assertTrue(signIn.message.isNotBlank())
        val notLinked = assertIs<FeatureState.Unavailable>(personalizationSyncState(true, ConnectUi(linked = false)))
        assertEquals(ReasonCode.SIGN_IN_REQUIRED, notLinked.reasonCode)
        val linkedNotReady = assertIs<FeatureState.Unavailable>(
            personalizationSyncState(true, ConnectUi(linked = true, ready = false)),
        )
        assertEquals(ReasonCode.SERVICE_UNAVAILABLE, linkedNotReady.reasonCode)
        val ready = assertIs<FeatureState.Ready>(personalizationSyncState(true, ConnectUi(linked = true, ready = true)))
        assertEquals("Connect CRDT", ready.detail)
        // History off wins even while Connect is ready.
        val offReady = assertIs<FeatureState.Unavailable>(personalizationSyncState(false, ConnectUi(linked = true, ready = true)))
        assertEquals(ReasonCode.DISABLED_BY_USER, offReady.reasonCode)
    }

    @Test
    fun serviceWiresTelemetryPersistsHistoryAndBacksUp() {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val service = DesktopPersonalizationService(dir, prefs) { null }
            try {
                assertTrue(service.isPersistent)
                service.start()
                Telemetry.log("test_event", source = "TEST")
                service.flushTelemetry(3_000L)
                val events = service.store.allEvents(50)
                assertTrue(events.any { it.type == "test_event" }, "Telemetry writer must persist into SQLite: ${events.map { it.type }}")
                val gen = service.dataGeneration()
                val bytes = service.exportBackup("secretpw".toCharArray()).getOrThrow()
                assertTrue(bytes.isNotEmpty())
                service.setHistoryEnabled(false)
                assertFalse(service.historyEnabled())
                assertFalse(service.recordMoodImpressionForTest("focus"))
                service.setHistoryEnabled(true)
                assertTrue(service.recordMoodImpressionForTest("focus"))
                assertEquals(gen, service.dataGeneration())
                val imported = service.importBackup(bytes, "secretpw".toCharArray()).getOrThrow()
                assertTrue(imported.skippedDuplicates >= 1, "re-importing the same backup skips duplicates")
            } finally {
                service.close()
            }
            // After close the telemetry writer is uninstalled and the SQLite data is still on disk.
            Telemetry.log("after_close", source = "TEST")
            DesktopPersonalizationStore(dir.resolve(DesktopPersonalizationStore.DB_NAME)).use { reopened ->
                assertTrue(reopened.allEvents(100).any { it.type == "test_event" })
                assertFalse(reopened.allEvents(100).any { it.type == "after_close" }, "closed service must not persist more events")
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun DesktopPersonalizationService.recordMoodImpressionForTest(key: String): Boolean =
        store.recordMoodImpression("sess-test", key, 1, Platform.nowMs())

    @Test
    fun connectPrefsSyncUploadsAnalyticsAndClearsThroughLoopbackBroker() = runBlocking<Unit> {
        val dir = tempDir()
        DesktopTestBroker().use { broker ->
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            // Obsolete pre-FilePrefs cursor must be removed only after a healthy open.
            prefs.put(DesktopPersonalizationService.PREF_ANALYTICS_CURSOR, "1|legacy")
            val url = broker.url()
            val config = DesktopConnectConfig.Configured(url, DpapiSecretStore.endpointId(url))
            val session = createDesktopConnectSession(
                config = config,
                profileDir = dir,
                prefs = prefs,
                version = "test",
                capsProvider = { desktopDeviceCaps(false) },
                attach = {},
                secretsFactory = { _, _ -> InMemorySecretStore() },
            )
            val svc = DesktopPersonalizationService(dir, prefs) { session.client }
            try {
                svc.configureEndpoint(config.endpointId)
                svc.attachSession(session.client)
                svc.start()
                assertNull(prefs.get(DesktopPersonalizationService.PREF_ANALYTICS_CURSOR), "legacy cursor removed on healthy open")
                val initial = assertIs<FeatureState.Unavailable>(
                    personalizationSyncState(svc.historyEnabled(), session.client.ui.value),
                )
                assertEquals(ReasonCode.SIGN_IN_REQUIRED, initial.reasonCode)

                val client = session.client
                assertTrue(client.pair("123456").isSuccess, "pair must succeed against the loopback broker")
                val ticket = assertNotNull(
                    run {
                        assertTrue(awaitTrue(5_000) { client.syncSession.value != null && svc.status.value.bound }, "bind must commit")
                        client.syncSession.value
                    },
                )
                assertTrue(svc.status.value.bound)
                val scope = assertNotNull(desktopScope(config.endpointId, ticket.accountId, ticket.deviceId))
                assertEquals(scope, svc.sqliteStore!!.activeScope(), "store committed to the verified scope")
                assertEquals(0L, svc.sqliteStore!!.cursor(scope))

                val now = Platform.nowMs()
                val gen = svc.dataGeneration()
                val s = snap("snap-1", now, hour = 10)
                svc.store.saveSnapshot(s, gen)
                svc.store.saveChoice(choice("ch-1", now - 60_000, mood = "focus", snapshotId = "snap-1"), gen)
                svc.store.appendEvent(event("ev-sync-1", now + 5_000_000L), gen)
                svc.flushTelemetry(2_000L)

                // Pull + push: local seq > fetched self seq (0) uploads one merged desktop self bucket.
                svc.syncPrefsOnce()
                assertTrue(broker.prefsGetCount.get() >= 1, "sync must call prefs.get first")
                assertTrue(broker.prefsPutCount.get() >= 1, "sync must call prefs.put when local seq is newer")
                val bucket = assertNotNull(broker.lastPutBucket)
                assertEquals("desktop", bucket["device_kind"]?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content })
                assertTrue(bucket.toString().contains("focus"), "uploaded bucket must contain the focus mood weight: $bucket")
                // The broker replies prefs.ack (no devices) on success; local self bucket is still merged locally.
                val merged = svc.store.mergedPreferenceBuckets(now, ticket.deviceId)
                assertTrue(merged.containsKey(ticket.deviceId), "local self bucket must be merged under the authenticated device: ${merged.keys}")
                assertTrue(merged[ticket.deviceId]!!.global.getOrElse("focus") { 0.0 } > 0.0)

                // Second sync must not re-push the same seq (fetched self seq == local seq).
                val putsBefore = broker.prefsPutCount.get()
                svc.syncPrefsOnce()
                assertEquals(putsBefore, broker.prefsPutCount.get(), "unchanged bucket must not be re-uploaded")

                // A distinct peer push is applied (no self echo), keeps the local self bucket and never echoes a put.
                val peerBucket = buildJsonObject {
                    put("schema_version", 1)
                    put("seq", 1)
                    put("erase_epoch", 0)
                    put("device_kind", "mobile")
                    put("ref_utc_ms", now)
                    put("global", buildJsonObject { put("relax", 0.8) })
                    put("hours", buildJsonObject {})
                    put("months", buildJsonObject {})
                    put("impressions", buildJsonObject {})
                }
                val putsBeforePush = broker.prefsPutCount.get()
                broker.peerPut(ticket.accountId, "peer-1", peerBucket)
                assertTrue(
                    awaitTrue(4_000) { svc.store.mergedPreferenceBuckets(now, ticket.deviceId).containsKey("peer-1") },
                    "peer push must be applied: ${svc.store.mergedPreferenceBuckets(now, ticket.deviceId).keys}",
                )
                val mergedWithPeer = svc.store.mergedPreferenceBuckets(now, ticket.deviceId)
                assertEquals(setOf(ticket.deviceId, "peer-1"), mergedWithPeer.keys)
                assertTrue(mergedWithPeer["peer-1"]!!.global.getOrElse("relax") { 0.0 } > 0.0)
                svc.awaitIdle()
                assertEquals(putsBeforePush, broker.prefsPutCount.get(), "peer push must not trigger an outgoing put")

                // Analytics upload sends only new outbox rows and advances the per-scope W2 cursor.
                svc.uploadAnalyticsOnce()
                assertEquals(1, broker.analyticsBatches.get(), "one analytics batch reaches the broker")
                assertTrue(broker.receivedIds(ticket.accountId, ticket.deviceId).contains("ev-sync-1"))
                val cursor = svc.sqliteStore!!.cursor(scope)
                assertTrue(cursor > 0L, "W2 outbox cursor advances: $cursor")
                assertTrue(svc.sqliteStore!!.pendingRows(scope, 100).isEmpty(), "acked rows leave the pending outbox")
                val batchesAfterFirst = broker.analyticsBatches.get()
                svc.uploadAnalyticsOnce()
                assertEquals(batchesAfterFirst, broker.analyticsBatches.get(), "cursor prevents duplicate uploads")

                // Owner erase: local history wiped, server analytics/prefs cleared, pending clear confirmed.
                val oldGen = svc.dataGeneration()
                val newGen = svc.eraseHistoryAndServer()
                assertTrue(newGen > oldGen, "erase bumps the generation")
                assertTrue(broker.analyticsClears.get() >= 1, "analytics.clear must reach the broker")
                assertTrue(broker.prefsClearCount.get() >= 1, "prefs.clear must reach the broker")
                assertNull(svc.sqliteStore!!.pending(scope), "server confirmation clears the pending row")
                assertFalse(svc.status.value.pending)
                assertTrue(svc.store.allEvents().isEmpty(), "local events are erased")
                assertTrue(svc.store.recentChoices().isEmpty(), "local choices are erased")
                assertEquals(newGen, svc.confirmedErase.value)
                assertTrue(svc.closeAndDrain(), "clean shutdown/drain")
            } finally {
                runCatching { svc.closeAndDrain() }
                session.close()
                deleteRecursively(dir)
            }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            delay(20)
        }
        return runCatching { condition() }.getOrDefault(false)
    }

    private class PersonalizationFakeEngine : AudioEngine {
        override val version: String = "fake-xcore"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }
}
