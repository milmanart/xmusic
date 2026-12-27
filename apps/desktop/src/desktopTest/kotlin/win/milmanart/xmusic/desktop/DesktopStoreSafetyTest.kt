package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.AnalyticsSnapshot
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.DevicePreferenceBucket
import win.milmanart.xmusic.personalization.FeatureSchemaV2
import win.milmanart.xmusic.personalization.HabitSnapshot
import win.milmanart.xmusic.personalization.MoodImpressionRecord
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
import java.io.IOException
import java.io.OutputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class DesktopStoreSafetyTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-store-safety-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private fun rawConn(dbFile: Path): Connection {
        runCatching { Class.forName("org.sqlite.JDBC") }
        val c = DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}")
        c.createStatement().use { it.execute("PRAGMA busy_timeout=3000") }
        return c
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

    private fun event(id: String, ts: Long, choiceId: String? = null, payload: String? = null) = AnalyticsEvent(
        eventId = id,
        sessionId = "s1",
        choiceId = choiceId,
        createdUtcMs = ts,
        type = "play",
        payloadJson = payload,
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

    private fun scope(account: String, device: String = "dev-1", endpoint: String = "ep-1"): String =
        assertNotNull(DesktopScope.encode(endpoint, account, device))

    // ---- JDBC fault-injection proxy -------------------------------------------------------------------------------

    private class ProxyFault {
        @Volatile var enabled = false
        @Volatile var failSqlContains: String? = null
        @Volatile var sqlFailure: Throwable? = null
        @Volatile var setAutoCommitFailure: ((Boolean) -> Throwable?)? = null
        @Volatile var rollbackFailure: (() -> Throwable?)? = null
        @Volatile var commitFailure: (() -> Throwable?)? = null
        @Volatile var closeFailure: (() -> Throwable?)? = null
        @Volatile var onClose: (() -> Unit)? = null
        val autoCommitArgs = Collections.synchronizedList(mutableListOf<Boolean>())
        val commitCalls = AtomicInteger()
        val rollbackCalls = AtomicInteger()
        val closeCalls = AtomicInteger()
    }

    private fun invokeUnwrapped(target: Any, method: Method, args: Array<Any?>?): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray<Any?>()))
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }

    private fun wrapStatement(delegate: Statement, fault: ProxyFault): Statement =
        Proxy.newProxyInstance(Statement::class.java.classLoader, arrayOf(Statement::class.java)) { _, method, args ->
            if (method.name == "execute" || method.name == "executeUpdate" || method.name == "executeQuery" || method.name == "executeLargeUpdate") {
                val sql = args?.firstOrNull() as? String
                val needle = fault.failSqlContains
                if (fault.enabled && sql != null && needle != null && sql.contains(needle)) {
                    throw (fault.sqlFailure ?: SQLException("sql_injected"))
                }
            }
            invokeUnwrapped(delegate, method, args)
        } as Statement

    private fun wrapConnection(delegate: Connection, fault: ProxyFault): Connection =
        Proxy.newProxyInstance(Connection::class.java.classLoader, arrayOf(Connection::class.java)) { _, method, args ->
            when (method.name) {
                "close" -> {
                    if (fault.enabled) {
                        fault.closeCalls.incrementAndGet()
                        fault.onClose?.invoke()
                        val failure = fault.closeFailure?.invoke()
                        runCatching { invokeUnwrapped(delegate, method, args) }
                        if (failure != null) throw failure
                        null
                    } else {
                        invokeUnwrapped(delegate, method, args)
                    }
                }
                "setAutoCommit" -> {
                    val value = args!![0] as Boolean
                    if (fault.enabled) {
                        fault.autoCommitArgs.add(value)
                        val failure = fault.setAutoCommitFailure?.invoke(value)
                        if (failure != null) throw failure
                    }
                    invokeUnwrapped(delegate, method, args)
                }
                "rollback" -> {
                    if (fault.enabled) fault.rollbackCalls.incrementAndGet()
                    val failure = if (fault.enabled) fault.rollbackFailure?.invoke() else null
                    if (failure != null) throw failure
                    invokeUnwrapped(delegate, method, args)
                }
                "commit" -> {
                    if (fault.enabled) fault.commitCalls.incrementAndGet()
                    val failure = if (fault.enabled) fault.commitFailure?.invoke() else null
                    if (failure != null) throw failure
                    invokeUnwrapped(delegate, method, args)
                }
                "createStatement" -> {
                    val st = invokeUnwrapped(delegate, method, args)
                    if (st is Statement) wrapStatement(st, fault) else st
                }
                else -> invokeUnwrapped(delegate, method, args)
            }
        } as Connection

    private fun proxiedOpen(fault: ProxyFault): (Path) -> Connection = { path ->
        runCatching { Class.forName("org.sqlite.JDBC") }
        wrapConnection(DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}"), fault)
    }

    // ---- tests ----------------------------------------------------------------------------------------------------

    @Test
    fun migrationFailureClosesConnectionAndPreservesVersion() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("legacy-v2.db")
            rawConn(dbFile).use { c ->
                c.createStatement().use { st ->
                    st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                    st.execute("INSERT INTO meta(key, value) VALUES('history_enabled', '0')")
                    st.execute("INSERT INTO meta(key, value) VALUES('data_generation', '5')")
                    st.execute("INSERT INTO meta(key, value) VALUES('prefs_pending_clear_epoch', '3')")
                    st.execute("INSERT INTO meta(key, value) VALUES('prefs_erase_epoch', '2')")
                    st.execute("INSERT INTO meta(key, value) VALUES('prefs_state_rev', '9')")
                    st.execute("INSERT INTO meta(key, value) VALUES('prefs_remote_state', '{\"old\":{}}')")
                    st.execute("CREATE TABLE sessions (session_id TEXT PRIMARY KEY, started_utc_ms INTEGER NOT NULL, entry_source TEXT NOT NULL)")
                    st.execute("INSERT INTO sessions(session_id, started_utc_ms, entry_source) VALUES('keep-me', 1, 'home')")
                    st.execute("PRAGMA user_version=2")
                }
            }
            val fault = ProxyFault().apply {
                enabled = true
                failSqlContains = "desktop_outbox"
                sqlFailure = SQLException("ddl_injected")
            }
            val failed = runCatching {
                DesktopPersonalizationStore(dbFile, proxiedOpen(fault)).use { }
            }.exceptionOrNull()
            assertNotNull(failed, "migration DDL failure must fail construction")
            assertTrue(fault.closeCalls.get() >= 1, "newly opened connection must be closed on initialization failure")

            rawConn(dbFile).use { c ->
                c.createStatement().use { st ->
                    st.executeQuery("PRAGMA user_version").use { rs ->
                        assertTrue(rs.next())
                        assertEquals(2, rs.getInt(1), "failed migration must preserve previous version")
                    }
                    assertEquals("0", scalar(c, "SELECT value FROM meta WHERE key='history_enabled'"), "no default opt-in")
                    assertEquals("5", scalar(c, "SELECT value FROM meta WHERE key='data_generation'"))
                    assertEquals("3", scalar(c, "SELECT value FROM meta WHERE key='prefs_pending_clear_epoch'"), "legacy pending untouched on rollback")
                    assertEquals("2", scalar(c, "SELECT value FROM meta WHERE key='prefs_erase_epoch'"))
                    assertEquals("9", scalar(c, "SELECT value FROM meta WHERE key='prefs_state_rev'"))
                    assertEquals("{\"old\":{}}", scalar(c, "SELECT value FROM meta WHERE key='prefs_remote_state'"))
                    assertEquals("keep-me", scalar(c, "SELECT session_id FROM sessions"))
                    assertNull(scalar(c, "SELECT name FROM sqlite_master WHERE type='table' AND name='desktop_outbox'"))
                }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    private fun scalar(c: Connection, sql: String): String? =
        c.createStatement().use { st -> st.executeQuery(sql).use { rs -> if (rs.next()) rs.getString(1) else null } }

    @Test
    fun invalidConsentAndFutureSchemaFailClosed() {
        val dir = tempDir()
        try {
            fun makeMetaDb(name: String, version: Int, meta: List<Pair<String, String>>, withSentinel: Boolean = false): Path {
                val f = dir.resolve(name)
                rawConn(f).use { c ->
                    c.createStatement().use { st ->
                        if (withSentinel) {
                            st.execute("CREATE TABLE sentinel (id TEXT PRIMARY KEY, value TEXT NOT NULL)")
                            st.execute("INSERT INTO sentinel(id, value) VALUES('s1', 'untouched')")
                        }
                        st.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
                        for ((k, v) in meta) st.execute("INSERT INTO meta(key, value) VALUES('$k', '$v')")
                        st.execute("PRAGMA user_version=$version")
                    }
                }
                return f
            }

            // Invalid history_enabled value: must fail, stay at v2, and never default opt-in to '1'.
            val badConsent = makeMetaDb("bad-consent.db", 2, listOf("history_enabled" to "true", "data_generation" to "1"))
            var fault = ProxyFault().apply { enabled = true }
            assertNotNull(runCatching { DesktopPersonalizationStore(badConsent, proxiedOpen(fault)).use { } }.exceptionOrNull())
            assertTrue(fault.closeCalls.get() >= 1)
            rawConn(badConsent).use { c ->
                assertEquals(2L, c.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) } })
                assertEquals("true", scalar(c, "SELECT value FROM meta WHERE key='history_enabled'"))
                assertNull(scalar(c, "SELECT name FROM sqlite_master WHERE type='table' AND name='desktop_clear'"))
            }

            // Missing history_enabled: rejected, no default inserted.
            val missingConsent = makeMetaDb("missing-consent.db", 2, listOf("data_generation" to "1"))
            fault = ProxyFault().apply { enabled = true }
            assertNotNull(runCatching { DesktopPersonalizationStore(missingConsent, proxiedOpen(fault)).use { } }.exceptionOrNull())
            assertTrue(fault.closeCalls.get() >= 1)
            rawConn(missingConsent).use { c ->
                assertNull(scalar(c, "SELECT value FROM meta WHERE key='history_enabled'"), "must not insert default opt-in on invalid DB")
                assertEquals(2L, c.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) } })
            }

            // Invalid data_generation (non-positive or non-numeric): rejected.
            for ((idx, value) in listOf("0", "-4", "abc").withIndex()) {
                val f = makeMetaDb("bad-gen-$idx.db", 2, listOf("history_enabled" to "1", "data_generation" to value))
                fault = ProxyFault().apply { enabled = true }
                assertNotNull(runCatching { DesktopPersonalizationStore(f, proxiedOpen(fault)).use { } }.exceptionOrNull(), "invalid generation '$value' must fail")
                assertTrue(fault.closeCalls.get() >= 1)
                rawConn(f).use { c ->
                    assertEquals(value, scalar(c, "SELECT value FROM meta WHERE key='data_generation'"))
                    assertEquals(2L, c.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) } })
                }
            }

            // Future schema version: rejected without replacing or touching the database.
            val future = makeMetaDb("future.db", 4, listOf("history_enabled" to "1", "data_generation" to "1"), withSentinel = true)
            fault = ProxyFault().apply { enabled = true }
            assertNotNull(runCatching { DesktopPersonalizationStore(future, proxiedOpen(fault)).use { } }.exceptionOrNull())
            assertTrue(fault.closeCalls.get() >= 1)
            rawConn(future).use { c ->
                assertEquals(4L, c.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) } })
                assertEquals("untouched", scalar(c, "SELECT value FROM sentinel WHERE id='s1'"))
                assertNull(scalar(c, "SELECT name FROM sqlite_master WHERE type='table' AND name='desktop_outbox'"))
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun importRollbackSurvivesReopenAndNextCommit() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("rollback.db")
            val t0 = 1_800_000_000_000L
            val store = DesktopPersonalizationStore(dbFile)
            try {
                rawConn(dbFile).use { c ->
                    c.createStatement().use { st ->
                        st.execute(
                            "CREATE TRIGGER fail_bad_snap BEFORE INSERT ON snapshots WHEN NEW.snapshot_id = 'bad' " +
                                "BEGIN SELECT RAISE(ABORT, 'injected_import_failure'); END",
                        )
                    }
                }
                val snapshot = AnalyticsSnapshot(
                    exportedAtUtcMs = t0,
                    schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                    dataGeneration = 1L,
                    snapshots = listOf(snap("good", t0), snap("bad", t0 + 1)),
                    events = listOf(event("ev-import", t0)),
                )
                val err = runCatching { store.importSnapshot(snapshot) }.exceptionOrNull()
                assertNotNull(err, "trigger abort must fail import")
                assertTrue(store.usable, "ordinary body failure with successful rollback/restore permits reuse")
                assertNull(store.getSnapshot("good"), "no partial first row")
                assertNull(store.getSnapshot("bad"))
                assertTrue(store.allEvents().isEmpty(), "no partial event")
                assertEquals(0L, store.prefsSeq(), "local sequence unchanged on rollback")
                assertEquals(1L, store.dataGeneration())

                store.saveSnapshot(snap("after", t0 + 2), store.dataGeneration())
                store.appendEvent(event("ev-after", t0 + 3), store.dataGeneration())
                assertEquals(0L, store.prefsSeq())
            } finally {
                store.close()
            }
            DesktopPersonalizationStore(dbFile).use { reopened ->
                assertTrue(reopened.usable)
                assertEquals(1L, reopened.dataGeneration())
                assertNotNull(reopened.getSnapshot("after"), "next independent write persisted")
                assertEquals(listOf("ev-after"), reopened.allEvents().map { it.eventId })
                assertNull(reopened.getSnapshot("good"))
                assertTrue(reopened.allEvents().none { it.eventId == "ev-import" })
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun rollbackAndRestoreFailuresPoisonConnection() {
        val dir = tempDir()
        try {
            val t0 = 1_800_000_000_000L
            fun prepareDb(name: String): Path {
                val f = dir.resolve(name)
                DesktopPersonalizationStore(f).use { s -> s.saveSession("base", t0, "home") }
                rawConn(f).use { c ->
                    c.createStatement().use { st ->
                        st.execute(
                            "CREATE TRIGGER fail_bad_snap BEFORE INSERT ON snapshots WHEN NEW.snapshot_id = 'bad' " +
                                "BEGIN SELECT RAISE(ABORT, 'body_abort'); END",
                        )
                    }
                }
                return f
            }
            fun snapshotWithBad(): AnalyticsSnapshot = AnalyticsSnapshot(
                exportedAtUtcMs = t0,
                schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                dataGeneration = 1L,
                snapshots = listOf(snap("good", t0), snap("bad", t0 + 1)),
            )

            // A: body failure, rollback fails and close fails; must not toggle autoCommit back to true.
            run {
                val db = prepareDb("rollback-fail.db")
                val body = SQLException("body_failure")
                val rollbackEx = SQLException("rollback_injected")
                val closeEx = SQLException("close_injected")
                val fault = ProxyFault()
                val storeRef = AtomicReference<DesktopPersonalizationStore?>()
                var usableFalseOnClose = false
                val store = DesktopPersonalizationStore(db, proxiedOpen(fault))
                storeRef.set(store)
                fault.onClose = { if (storeRef.get()?.usable == false) usableFalseOnClose = true }
                fault.rollbackFailure = { rollbackEx }
                fault.closeFailure = { closeEx }
                fault.autoCommitArgs.clear()
                fault.enabled = true
                val notified = AtomicInteger()
                store.onUnusable = { notified.incrementAndGet() }
                // Trigger abort surfaces as SQLException from SQLite; primary must be that body exception.
                val thrown = runCatching { store.importSnapshot(snapshotWithBad()) }.exceptionOrNull()
                assertNotNull(thrown)
                assertTrue(thrown is SQLException)
                assertFalse(store.usable)
                usableFalseOnClose.let { assertTrue(it, "usable must be false before connection disposal") }
                assertEquals(1, notified.get(), "onUnusable notified once")
                assertTrue(thrown.suppressed.any { it === rollbackEx }, "rollback failure attached as suppressed")
                assertTrue(thrown.suppressed.any { it === closeEx }, "close failure attached as suppressed")
                assertEquals(listOf(false), fault.autoCommitArgs.toList(), "autoCommit must not be restored to true after failed rollback")
                assertEquals(1, fault.rollbackCalls.get())
                assertEquals(0, fault.commitCalls.get())
                assertEquals(1, fault.closeCalls.get())
                val commitsBefore = fault.commitCalls.get()
                val rollbacksBefore = fault.rollbackCalls.get()
                assertTrue(runCatching { store.historyEnabled() }.isFailure, "poisoned store rejects subsequent access")
                assertEquals(commitsBefore, fault.commitCalls.get(), "no reuse of poisoned connection")
                assertEquals(rollbacksBefore, fault.rollbackCalls.get())
                store.close()
                assertEquals(1, fault.closeCalls.get(), "idempotent close after poison")
                rawConn(db).use { c -> assertNull(scalar(c, "SELECT snapshot_id FROM snapshots WHERE snapshot_id IN ('good','bad')")) }
            }

            // B: body failure, rollback succeeds, restoring autoCommit fails; poison and close.
            run {
                val db = prepareDb("restore-fail.db")
                val restoreEx = SQLException("restore_injected")
                val closeEx = SQLException("close_injected_restore")
                val fault = ProxyFault()
                val store = DesktopPersonalizationStore(db, proxiedOpen(fault))
                fault.setAutoCommitFailure = { value -> if (value) restoreEx else null }
                fault.closeFailure = { closeEx }
                fault.autoCommitArgs.clear()
                fault.enabled = true
                val thrown = runCatching { store.importSnapshot(snapshotWithBad()) }.exceptionOrNull()
                assertNotNull(thrown)
                assertTrue(thrown is SQLException)
                assertFalse(store.usable)
                assertTrue(thrown.suppressed.any { it === restoreEx }, "restore failure attached as suppressed")
                assertTrue(thrown.suppressed.any { it === closeEx }, "close failure attached as suppressed")
                assertEquals(listOf(false, true), fault.autoCommitArgs.toList())
                assertEquals(1, fault.rollbackCalls.get())
                assertEquals(1, fault.closeCalls.get())
                assertTrue(runCatching { store.getSnapshot("good") }.isFailure)
            }

            // C: commit failure (uncertain commit) with successful rollback attempt; poison without reuse.
            run {
                val db = prepareDb("commit-fail.db")
                val commitEx = SQLException("commit_injected")
                val fault = ProxyFault()
                val store = DesktopPersonalizationStore(db, proxiedOpen(fault))
                fault.commitFailure = { commitEx }
                fault.autoCommitArgs.clear()
                fault.enabled = true
                val snapshot = AnalyticsSnapshot(
                    exportedAtUtcMs = t0,
                    schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                    dataGeneration = 1L,
                    snapshots = listOf(snap("good", t0)),
                )
                val thrown = runCatching { store.importSnapshot(snapshot) }.exceptionOrNull()
                assertTrue(thrown === commitEx, "commit failure is primary")
                assertFalse(store.usable)
                assertEquals(1, fault.commitCalls.get())
                assertEquals(1, fault.rollbackCalls.get())
                assertEquals(1, fault.closeCalls.get())
                assertTrue(runCatching { store.allEvents() }.isFailure)
                rawConn(db).use { c -> assertNull(scalar(c, "SELECT snapshot_id FROM snapshots WHERE snapshot_id='good'"), "no accidental commit") }
            }

            // D: transaction setup failure (autoCommit=false throws); poison and close.
            run {
                val db = prepareDb("setup-fail.db")
                val setupEx = SQLException("setup_injected")
                val closeEx = SQLException("close_injected_setup")
                val fault = ProxyFault()
                val store = DesktopPersonalizationStore(db, proxiedOpen(fault))
                fault.setAutoCommitFailure = { value -> if (!value) setupEx else null }
                fault.closeFailure = { closeEx }
                fault.autoCommitArgs.clear()
                fault.enabled = true
                val thrown = runCatching { store.importSnapshot(snapshotWithBad()) }.exceptionOrNull()
                assertTrue(thrown === setupEx)
                assertFalse(store.usable)
                assertTrue(thrown.suppressed.any { it === closeEx }, "close failure attached on setup failure")
                assertEquals(listOf(false), fault.autoCommitArgs.toList())
                assertEquals(0, fault.rollbackCalls.get())
                assertEquals(0, fault.commitCalls.get())
                assertEquals(1, fault.closeCalls.get())
                assertTrue(runCatching { store.historyEnabled() }.isFailure)
            }

            // E: commit succeeds, restore autoCommit fails; poison/close, data was committed.
            run {
                val db = prepareDb("restore-after-commit.db")
                val restoreEx = SQLException("restore_after_commit")
                val closeEx = SQLException("close_after_commit")
                val fault = ProxyFault()
                val store = DesktopPersonalizationStore(db, proxiedOpen(fault))
                fault.setAutoCommitFailure = { value -> if (value) restoreEx else null }
                fault.closeFailure = { closeEx }
                fault.autoCommitArgs.clear()
                fault.enabled = true
                val snapshot = AnalyticsSnapshot(
                    exportedAtUtcMs = t0,
                    schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                    dataGeneration = 1L,
                    snapshots = listOf(snap("good", t0)),
                )
                val thrown = runCatching { store.importSnapshot(snapshot) }.exceptionOrNull()
                assertTrue(thrown === restoreEx)
                assertFalse(store.usable)
                assertTrue(thrown.suppressed.any { it === closeEx })
                assertEquals(1, fault.commitCalls.get())
                assertEquals(1, fault.closeCalls.get())
                assertTrue(runCatching { store.getSnapshot("good") }.isFailure)
                rawConn(db).use { c -> assertEquals("good", scalar(c, "SELECT snapshot_id FROM snapshots WHERE snapshot_id='good'")) }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun outboxDoesNotReuseRowidAfterAckPruneOrReopen() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("outbox.db")
            val t0 = 1_800_000_000_000L
            val sc = scope("acct-outbox")
            var gen: Long
            val store = DesktopPersonalizationStore(dbFile)
            try {
                store.eligibleScope = { sc }
                assertTrue(store.bindScope(sc))
                gen = store.dataGeneration()
                assertEquals(2L, gen)
                store.appendEvent(event("e1", t0), gen)
                store.appendEvent(event("e2", t0 - 50_000), gen) // older timestamp inserted later
                store.appendEvent(event("e3", t0 + 1_000), gen)
                store.appendEvent(event("e-big", t0 + 2_000, payload = "x".repeat(150_000)), gen)
                val rows = store.pendingRows(sc, 10)
                assertEquals(listOf("e1", "e2", "e3"), rows.map { it.eventId })
                assertEquals(listOf(1L, 2L, 3L), rows.map { it.seq })
                assertTrue(rows[0].json.contains("\"e1\""))
                assertTrue(rows[0].json.contains("\"eventId\""), "JSON is original serializer output")
                // Oversize head/row quarantined without advancing cursor; event retained locally.
                assertEquals(0L, store.cursor(sc))
                rawConn(dbFile).use { c ->
                    assertEquals("oversize", scalar(c, "SELECT quarantine FROM desktop_outbox WHERE event_id='e-big'"))
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM events WHERE event_id='e-big'"), "original event retained for local export")
                }
                // Malformed JSON row is quarantined as invalid; original row retained.
                rawConn(dbFile).use { c ->
                    c.createStatement().use { st ->
                        st.execute("INSERT INTO events(event_id, choice_id, prediction_id, created_utc_ms, type, json) VALUES('bad-json', NULL, NULL, ${t0 + 3000}, 'play', '{broken')")
                    }
                    c.prepareStatement("INSERT INTO desktop_outbox(scope, event_id, quarantine) VALUES(?, 'bad-json', NULL)").use { ps ->
                        ps.setString(1, sc)
                        ps.executeUpdate()
                    }
                }
                assertEquals(listOf("e1", "e2", "e3"), store.pendingRows(sc, 10).map { it.eventId })
                rawConn(dbFile).use { c ->
                    assertEquals("invalid", scalar(c, "SELECT quarantine FROM desktop_outbox WHERE event_id='bad-json'"))
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM events WHERE event_id='bad-json'"))
                }

                // Ack prefix exactly; cursor advances; only acknowledged non-quarantined rows are deleted.
                assertTrue(store.ackThrough(sc, gen, 2))
                assertEquals(2L, store.cursor(sc))
                rawConn(dbFile).use { c ->
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_outbox WHERE seq IN (1,2)"))
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM desktop_outbox WHERE seq=3 AND quarantine IS NULL"))
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM desktop_outbox WHERE event_id='e-big' AND quarantine='oversize'"))
                }
                assertFalse(store.ackThrough(sc, gen, 1), "older ack rejected")
                assertFalse(store.ackThrough(sc, gen, 999), "non-pending seq rejected")
                assertEquals(listOf("e3"), store.pendingRows(sc, 10).map { it.eventId })

                // Pruning removes matching outbox entries in the same transaction; sequence is never reset.
                store.appendEvent(event("e-old", t0 - 2L * 86_400_000L), gen) // seq 6
                store.pruneExpired(nowUtcMs = t0, rawEventDays = 1, exampleMonths = 24)
                rawConn(dbFile).use { c ->
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_outbox WHERE event_id='e-old'"))
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM events WHERE event_id='e-old'"))
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM desktop_outbox WHERE event_id='e3'"))
                }
                // Clock rollback / older timestamp inserted later still gets a greater seq after existing rows.
                store.appendEvent(event("e4", t0 - 10_000_000L), gen) // seq 7
                assertEquals(listOf("e3", "e4"), store.pendingRows(sc, 10).map { it.eventId })
                assertEquals(listOf(3L, 7L), store.pendingRows(sc, 10).map { it.seq })
                store.setHistoryEnabled(false)
                assertFalse(store.ackThrough(sc, gen, 7), "history off rejects ack")
                store.setHistoryEnabled(true)
                assertTrue(store.ackThrough(sc, gen, 7))
                assertEquals(7L, store.cursor(sc))
                assertTrue(store.pendingRows(sc, 10).isEmpty())
                assertFalse(store.ackThrough(sc, gen + 1, 8), "stale generation rejected")
                assertFalse(store.quarantine(sc, gen + 1, 8, "invalid"), "stale generation rejected")
            } finally {
                store.close()
            }
            // Reopen: cursor persists, same scope bind is a no-op, deleting all rows never reused rowids.
            val reopened = DesktopPersonalizationStore(dbFile)
            try {
                assertEquals(sc, reopened.activeScope())
                reopened.eligibleScope = { sc }
                assertFalse(reopened.bindScope(sc))
                assertEquals(gen, reopened.dataGeneration())
                assertEquals(7L, reopened.cursor(sc))
                reopened.appendEvent(event("e5", t0 - 999_999L), gen)
                val rows = reopened.pendingRows(sc, 10)
                assertEquals(listOf("e5"), rows.map { it.eventId })
                assertTrue(rows.single().seq > 7L, "AUTOINCREMENT never reuses deleted rowids after reopen")
                rawConn(dbFile).use { c ->
                    val maxSeq = scalar(c, "SELECT MAX(seq) FROM sqlite_sequence WHERE name='desktop_outbox'")?.toLongOrNull()
                    assertNotNull(maxSeq)
                    assertTrue(maxSeq >= rows.single().seq)
                }
                assertTrue(reopened.ackThrough(sc, gen, rows.single().seq))
                assertEquals(rows.single().seq, reopened.cursor(sc))
            } finally {
                reopened.close()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun unownedAndImportedRowsStayLocal() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("ownership.db")
            val t0 = 1_800_000_000_000L
            val sc = scope("acct-live")
            val store = DesktopPersonalizationStore(dbFile)
            try {
                store.eligibleScope = { sc }
                assertTrue(store.bindScope(sc))
                val gen = store.dataGeneration()
                fun markerCount(kind: String, id: String): Long =
                    rawConn(dbFile).use { c ->
                        c.prepareStatement("SELECT COUNT(*) FROM desktop_bucket_source WHERE kind=? AND id=?").use { ps ->
                            ps.setString(1, kind); ps.setString(2, id)
                            ps.executeQuery().use { rs -> rs.next(); rs.getLong(1) }
                        }
                    }
                fun outboxCount(): Long = rawConn(dbFile).use { c -> scalar(c, "SELECT COUNT(*) FROM desktop_outbox")!!.toLong() }

                // Unlinked writes stay purely local: no markers, no outbox.
                store.eligibleScope = { null }
                store.saveChoice(choice("c-unlinked", t0, mood = "relax"), gen)
                assertTrue(store.recordMoodImpression("s-unlinked", "relax", 1, t0))
                store.appendEvent(event("ev-unlinked", t0), gen)
                assertEquals(0L, markerCount("choice", "c-unlinked"))
                assertEquals(0L, markerCount("impression", "s-unlinked|relax"))
                assertEquals(0L, outboxCount())
                assertTrue(store.pendingRows(sc, 10).isEmpty())

                // Linked live writes get ownership markers/outbox.
                store.eligibleScope = { sc }
                store.saveChoice(choice("c-live", t0 + 10, mood = "focus"), gen)
                assertTrue(store.recordMoodImpression("s-live", "focus", 1, t0 + 10))
                store.appendEvent(event("ev-live", t0 + 10), gen)
                assertEquals(1L, markerCount("choice", "c-live"))
                assertEquals(1L, markerCount("impression", "s-live|focus"))
                assertEquals(listOf("ev-live"), store.pendingRows(sc, 10).map { it.eventId })
                assertEquals(1L, outboxCount())

                // Replacement of a previously unowned choice must not promote it.
                store.saveChoice(choice("c-unlinked", t0 + 11, mood = "relax", weight = 2.0), gen)
                assertEquals(0L, markerCount("choice", "c-unlinked"))

                // Owned choice: eligible replacement keeps marker; ineligible replacement removes it;
                // a later eligible replacement must not promote the previously unowned row again.
                store.saveChoice(choice("c-owned", t0 + 12, mood = "workout", weight = 1.0), gen)
                assertEquals(1L, markerCount("choice", "c-owned"))
                store.saveChoice(choice("c-owned", t0 + 13, mood = "workout", weight = 1.5), gen)
                assertEquals(1L, markerCount("choice", "c-owned"))
                store.eligibleScope = { null }
                store.saveChoice(choice("c-owned", t0 + 14, mood = "workout", weight = 1.5), gen)
                assertEquals(0L, markerCount("choice", "c-owned"))
                store.eligibleScope = { sc }
                store.saveChoice(choice("c-owned", t0 + 15, mood = "workout", weight = 1.5), gen)
                assertEquals(0L, markerCount("choice", "c-owned"), "replacement must not promote previously unowned choice")

                // Imported rows deduplicate and bump local sequence, but create no markers/outbox rows.
                val seqBeforeImport = store.prefsSeq()
                val imported = AnalyticsSnapshot(
                    exportedAtUtcMs = t0,
                    schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                    dataGeneration = 1L,
                    snapshots = listOf(snap("snap-import", t0 + 20)),
                    choices = listOf(choice("c-import", t0 + 20, mood = "focus", weight = 5.0)),
                    events = listOf(event("ev-import", t0 + 20)),
                    moodImpressions = listOf(MoodImpressionRecord("s-import|commute", "commute", 1.0, t0 + 20)),
                )
                val res1 = store.importSnapshot(imported)
                assertEquals(4, res1.added)
                assertEquals(seqBeforeImport + 1L, store.prefsSeq(), "import bumps local prefs sequence")
                assertEquals(0L, markerCount("choice", "c-import"))
                assertEquals(0L, markerCount("impression", "s-import|commute"))
                assertEquals(1L, outboxCount(), "import creates no outbox rows")
                assertFalse(store.recordMoodImpression("s-import", "commute", 1, t0 + 21), "duplicate imported impression ignored")
                assertEquals(0L, markerCount("impression", "s-import|commute"), "duplicate does not promote imported impression")
                val res2 = store.importSnapshot(imported)
                assertEquals(0, res2.added)
                assertEquals(res1.added, res2.skippedDuplicates)
                assertEquals(seqBeforeImport + 1L, store.prefsSeq(), "duplicate import does not bump sequence")
                store.saveChoice(choice("c-import", t0 + 21, mood = "focus", weight = 5.0), gen)
                assertEquals(0L, markerCount("choice", "c-import"), "replacement does not promote imported choice")

                // Mixed local/upload mood buckets: upload bucket requires matching source membership.
                assertTrue(store.recordMoodImpression("s-live2", "sleep", 1, t0 + 30))
                store.saveChoice(choice("c-live2", t0 + 30, mood = "party", weight = 1.0), gen)
                val localBucket = store.buildLocalPreferenceBucket(t0 + 100, "dev")
                val uploadBucket = store.buildUploadBucket(t0 + 100, "dev", sc)
                assertEquals(setOf("focus", "relax", "workout", "party"), localBucket.global.keys)
                assertEquals(setOf("focus", "party"), uploadBucket.global.keys)
                assertEquals(setOf("relax", "focus", "commute", "sleep"), localBucket.impressions.keys)
                assertEquals(setOf("focus", "sleep"), uploadBucket.impressions.keys, "imported/unlinked impressions stay local")
                assertTrue("commute" !in uploadBucket.impressions)
                assertTrue(uploadBucket.global["focus"]!! > 0.0)
                assertEquals(localBucket.seq, uploadBucket.seq)
                assertEquals(localBucket.eraseEpoch, uploadBucket.eraseEpoch)
                assertEquals("desktop", uploadBucket.deviceKind)
                assertTrue(uploadBucket.hours.isNotEmpty() && uploadBucket.months.isNotEmpty())
                assertTrue(uploadBucket.hours.values.all { sub -> sub.keys.all { it in setOf("focus", "party") } })
                assertTrue(uploadBucket.months.values.all { sub -> sub.keys.all { it in setOf("focus", "party") } })
            } finally {
                store.close()
            }

            // Legacy v2 upgrade: preserve history/consent, clear active remote fields, move pending epoch to warning,
            // never seed outbox/markers/cursor, and keep legacy rows local only.
            val legacyFile = dir.resolve("legacy-upgrade.db")
            val legacyT0 = t0
            DesktopPersonalizationStore(legacyFile).use { s ->
                s.saveSnapshot(snap("legacy-snap", legacyT0), s.dataGeneration())
                s.saveChoice(choice("legacy-choice", legacyT0, mood = "relax"), s.dataGeneration())
                s.appendEvent(event("legacy-event", legacyT0), s.dataGeneration())
                s.recordMoodImpression("legacy-sess", "relax", 1, legacyT0)
            }
            rawConn(legacyFile).use { c ->
                c.createStatement().use { st ->
                    st.execute("DROP INDEX desktop_outbox_pending")
                    st.execute("DROP TABLE desktop_outbox")
                    st.execute("DROP TABLE desktop_bucket_source")
                    st.execute("DROP TABLE desktop_clear")
                    st.execute("DELETE FROM meta WHERE key LIKE 'desktop.%'")
                    st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('prefs_pending_clear_epoch', '4')")
                    st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('prefs_erase_epoch', '3')")
                    st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('prefs_state_rev', '7')")
                    st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('prefs_remote_state', '{\"old\":{}}')")
                    st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('prefs_account_id', 'legacy-acct')")
                    st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('prefs_seq', '5')")
                    st.execute("INSERT OR REPLACE INTO meta(key, value) VALUES('data_generation', '9')")
                    st.execute("PRAGMA user_version=2")
                }
            }
            DesktopPersonalizationStore(legacyFile).use { migrated ->
                assertTrue(migrated.historyEnabled(), "local consent preserved")
                assertEquals(9L, migrated.dataGeneration())
                assertEquals(5L, migrated.prefsSeq())
                assertEquals("", migrated.activeScope())
                assertEquals(0L, migrated.pendingClearEpoch(), "active pending cleared on migration")
                assertEquals(0L, migrated.prefsEraseEpoch())
                assertNotNull(migrated.getChoice("legacy-choice"))
                assertEquals(1, migrated.allEvents().size)
                assertTrue(migrated.allEvents().none { it.eventId == "legacy-event" && false })
                assertEquals(1, migrated.buildLocalPreferenceBucket(legacyT0 + 1_000, "dev").global.size)
                assertEquals(0L, migrated.cursor(""))
                assertTrue(migrated.hasPendingElsewhere(""), "legacy pending flagged for manual reconciliation")
                assertNull(migrated.pending(""))
                rawConn(legacyFile).use { c ->
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_outbox"), "no seeding of legacy rows into outbox")
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_bucket_source"), "no seeded markers")
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_clear"))
                    assertEquals("4", scalar(c, "SELECT value FROM meta WHERE key='desktop.legacy_pending_epoch'"))
                    assertEquals("0", scalar(c, "SELECT value FROM meta WHERE key='prefs_pending_clear_epoch'"))
                    assertEquals("0", scalar(c, "SELECT value FROM meta WHERE key='prefs_erase_epoch'"))
                    assertEquals("0", scalar(c, "SELECT value FROM meta WHERE key='prefs_state_rev'"))
                    assertEquals("{}", scalar(c, "SELECT value FROM meta WHERE key='prefs_remote_state'"))
                    assertEquals("legacy-acct", scalar(c, "SELECT value FROM meta WHERE key='prefs_account_id'"))
                    assertEquals(3L, c.createStatement().use { st -> st.executeQuery("PRAGMA user_version").use { rs -> rs.next(); rs.getLong(1) } })
                }
                // Binding the same legacy account preserves migrated rows and does not seed outbox/markers.
                val legacyScope = scope("legacy-acct", "dev-legacy")
                migrated.eligibleScope = { legacyScope }
                assertTrue(migrated.bindScope(legacyScope))
                assertNotNull(migrated.getChoice("legacy-choice"))
                assertTrue(migrated.pendingRows(legacyScope, 10).isEmpty())
                assertTrue(migrated.buildUploadBucket(legacyT0 + 1_000, "dev", legacyScope).global.isEmpty())
                assertTrue(migrated.hasPendingElsewhere(legacyScope), "legacy warning remains visible next to active scope")
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun eraseAndRetryFlagsCommitTogetherAcrossOwnerSwitch() {
        val dir = tempDir()
        try {
            val t0 = 1_800_000_000_000L
            val scA = scope("acct-A", "dev-1")
            val scB = scope("acct-B", "dev-1")
            val dbFile = dir.resolve("erase.db")
            var genAfterErase = 0L
            val targetAfterErase = 1L
            val store = DesktopPersonalizationStore(dbFile)
            try {
                store.eligibleScope = { scA }
                store.bindScope(scA)
                val gen0 = store.dataGeneration()
                store.saveSnapshot(snap("s1", t0), gen0)
                store.saveChoice(choice("c1", t0, mood = "focus", snapshotId = "s1"), gen0)
                store.saveCuratedLabel(
                    TrackCuratedLabel(
                        trackId = "trk-1", moodCategoryId = "focus", playlistId = "pl-1",
                        theme = ThemeClass.ENERGY, firstSeenUtcMs = t0, lastSeenUtcMs = t0 + 1,
                    ),
                    gen0,
                )
                store.saveAudioFeatures(
                    TrackAudioFeatureRecord(
                        featureId = "af-1", provider = "ytmusic", trackId = "trk-1", contentRevision = "r1",
                        extractorVersion = "e1", windowPolicyVersion = "w1", intervalsJson = "[]",
                        validDurationMs = 1000L, representationKind = "dsp48", dimension = 1, quality = 0.5f,
                        features = listOf(0.1f), computedAtUtcMs = t0,
                    ),
                    gen0,
                )
                store.saveCorrection(
                    TrackCorrectionRecord(correctionId = "corr-1", trackId = "trk-1", theme = ThemeClass.CALM, createdAtUtcMs = t0),
                    gen0,
                )
                assertTrue(store.recordMoodImpression("s1", "focus", 1, t0))
                store.appendEvent(event("ev1", t0), gen0)
                store.appendEvent(event("ev2", t0 + 10), gen0)
                assertTrue(store.ackThrough(scA, gen0, 1))
                assertEquals(1L, store.cursor(scA))
                assertEquals(2L, rawConn(dbFile).use { c -> scalar(c, "SELECT MAX(seq) FROM desktop_outbox WHERE quarantine IS NULL")?.toLong() })

                // Abort before the desktop_clear upsert: the whole wipe and meta changes roll back together.
                rawConn(dbFile).use { c ->
                    c.createStatement().use { st ->
                        st.execute("CREATE TRIGGER fail_clear BEFORE INSERT ON desktop_clear BEGIN SELECT RAISE(ABORT, 'clear_injected'); END")
                    }
                }
                val failed = runCatching { store.eraseAll() }.exceptionOrNull()
                assertNotNull(failed)
                assertTrue(store.usable, "abort with successful rollback keeps store usable")
                assertEquals(gen0, store.dataGeneration())
                assertNotNull(store.getSnapshot("s1"))
                assertNotNull(store.getChoice("c1"))
                assertTrue(store.allEvents().size == 2)
                assertEquals(1, store.curatedLabelsForTrack("trk-1").size)
                assertNotNull(store.latestCorrection("trk-1"))
                assertEquals(1L, store.cursor(scA))
                assertNull(store.pending(scA))
                assertEquals(0L, store.pendingClearEpoch())
                assertEquals(0L, store.prefsEraseEpoch())
                rawConn(dbFile).use { c ->
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM desktop_outbox WHERE event_id='ev2'"))
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM desktop_bucket_source WHERE id='c1'"))
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_clear"))
                }
                rawConn(dbFile).use { c -> c.createStatement().use { it.execute("DROP TRIGGER fail_clear") } }

                // Successful bound erase: wipe + retry flags commit atomically.
                genAfterErase = store.eraseAll()
                assertEquals(gen0 + 1L, genAfterErase)
                assertEquals(PendingClear(scA, targetAfterErase, true, genAfterErase), store.pending(scA))
                assertEquals(targetAfterErase, store.pendingClearEpoch())
                assertEquals(targetAfterErase, store.prefsEraseEpoch())
                assertEquals(0L, store.prefsSeq())
                assertEquals(genAfterErase, store.cleanupGeneration())
                assertEquals(0L, store.cursor(scA), "active cursor dropped")
                assertNull(store.getSnapshot("s1"))
                assertNull(store.getChoice("c1"))
                assertTrue(store.allEvents().isEmpty())
                assertTrue(store.curatedLabelsForTrack("trk-1").isEmpty())
                assertNull(store.latestCorrection("trk-1"))
                assertEquals(0, rawConn(dbFile).use { c -> scalar(c, "SELECT COUNT(*) FROM mood_impressions")!!.toInt() })
                rawConn(dbFile).use { c ->
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_outbox"))
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_bucket_source"))
                    assertEquals("1", scalar(c, "SELECT COUNT(*) FROM desktop_clear WHERE scope='$scA' AND prefs_target=1 AND analytics_pending=1 AND erase_gen=$genAfterErase"))
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM meta WHERE key='desktop.cursor.v1.$scA'"))
                }
                assertFalse(store.hasPendingElsewhere(scA))
            } finally {
                store.close()
            }

            // Reopen A, switch A -> B -> A: A's intent survives even after leaving/returning; switching does not
            // create a server-account clear for B and never deletes A's clear row.
            val reopened = DesktopPersonalizationStore(dbFile)
            try {
                assertEquals(scA, reopened.activeScope())
                reopened.eligibleScope = { scA }
                assertFalse(reopened.bindScope(scA), "same scope bind is a no-op")
                assertEquals(genAfterErase, reopened.dataGeneration())
                assertEquals(PendingClear(scA, targetAfterErase, true, genAfterErase), reopened.pending(scA))
                assertEquals(targetAfterErase, reopened.pendingClearEpoch())
                assertEquals(targetAfterErase, reopened.prefsEraseEpoch())
                assertEquals(genAfterErase, reopened.cleanupGeneration())

                assertTrue(reopened.bindScope(scB))
                val genB = reopened.dataGeneration()
                assertTrue(genB > genAfterErase)
                assertEquals(scB, reopened.activeScope())
                assertEquals(PendingClear(scA, targetAfterErase, true, genAfterErase), reopened.pending(scA), "inactive scope intent preserved")
                assertNull(reopened.pending(scB))
                assertEquals(0L, reopened.pendingClearEpoch())
                assertEquals(0L, reopened.prefsEraseEpoch())
                assertEquals(genB, reopened.cleanupGeneration())
                assertTrue(reopened.hasPendingElsewhere(scB))
                assertFalse(reopened.hasPendingElsewhere(scA))

                // Local data for B (no server clear scheduled for B).
                reopened.eligibleScope = { scB }
                reopened.saveChoice(choice("b-choice", t0 + 100, mood = "focus"), genB)
                reopened.appendEvent(event("b-event", t0 + 100), genB)
                assertNotNull(reopened.getChoice("b-choice"))
                assertTrue(reopened.pendingRows(scB, 10).any { it.eventId == "b-event" })
                assertEquals(0, rawConn(dbFile).use { c -> scalar(c, "SELECT COUNT(*) FROM desktop_clear WHERE scope='$scB'")!!.toInt() })

                // Return to A: restore pending target as active pending and minimum local epoch, purge B, keep A's row.
                assertTrue(reopened.bindScope(scA))
                val genA2 = reopened.dataGeneration()
                assertTrue(genA2 > genB)
                assertEquals(scA, reopened.activeScope())
                assertEquals(PendingClear(scA, targetAfterErase, true, genAfterErase), reopened.pending(scA), "A erase_gen survives switch away/back")
                assertEquals(targetAfterErase, reopened.pendingClearEpoch())
                assertEquals(targetAfterErase, reopened.prefsEraseEpoch())
                assertEquals(genA2, reopened.cleanupGeneration())
                assertNull(reopened.getChoice("b-choice"), "switching purges B local rows")
                assertTrue(reopened.allEvents().isEmpty())
                assertNull(reopened.pending(scB))
                assertTrue(reopened.hasPendingElsewhere(scB))
                assertEquals(0, rawConn(dbFile).use { c -> scalar(c, "SELECT COUNT(*) FROM desktop_clear WHERE scope='$scB'")!!.toInt() })

                // Obsolete confirmation cannot clear a later erase (new target and new erase_gen).
                val oldP = PendingClear(scA, targetAfterErase, true, genAfterErase)
                val genNewErase = reopened.eraseAll()
                assertEquals(genA2 + 1L, genNewErase)
                val newP = assertNotNull(reopened.pending(scA))
                assertEquals(PendingClear(scA, targetAfterErase + 1L, true, genNewErase), newP)
                assertFalse(reopened.confirmAnalytics(oldP), "obsolete analytics confirmation rejected")
                assertFalse(reopened.confirmPrefs(oldP, targetAfterErase, 10L), "obsolete prefs confirmation rejected")
                assertEquals(newP, reopened.pending(scA), "new intent intact after obsolete confirmations")
                assertFalse(reopened.confirmPrefs(newP, targetAfterErase, 1L), "older epoch rejected")
                assertTrue(reopened.confirmPrefs(newP, newP.prefsTarget, 5L))
                assertEquals(PendingClear(scA, 0L, true, genNewErase), reopened.pending(scA), "zero only confirmed field")
                assertEquals(0L, reopened.pendingClearEpoch())
                assertEquals(newP.prefsTarget, reopened.prefsEraseEpoch())
                assertFalse(reopened.confirmAnalytics(oldP), "old eraseGen still rejected")
                assertTrue(reopened.confirmAnalytics(newP))
                assertNull(reopened.pending(scA), "row deleted only when both fields zero")
                assertFalse(reopened.hasPendingElsewhere(scA))

                // cleanupGeneration compare-and-clear: older generation cannot clear a newer marker.
                val cleanupGen = reopened.cleanupGeneration()
                assertEquals(genNewErase, cleanupGen)
                val gen3 = reopened.eraseAll()
                assertFalse(reopened.finishCleanup(cleanupGen), "stale cleanup generation rejected")
                assertEquals(gen3, reopened.cleanupGeneration())
                assertTrue(reopened.finishCleanup(gen3))
                assertEquals(0L, reopened.cleanupGeneration())
                assertFalse(reopened.finishCleanup(gen3))
            } finally {
                reopened.close()
            }

            // Legacy account mismatch on first bind purges all 11 tables, outbox, markers and old cursor once,
            // without creating a server account deletion record.
            val mismatchFile = dir.resolve("mismatch.db")
            DesktopPersonalizationStore(mismatchFile).use { s ->
                s.setAccountId("legacy-owner")
                assertTrue(s.setAccountId("legacy-owner").not())
                s.saveSnapshot(snap("m-snap", t0), s.dataGeneration())
                s.saveChoice(choice("m-choice", t0, mood = "focus"), s.dataGeneration())
                s.appendEvent(event("m-event", t0), s.dataGeneration())
                s.saveCuratedLabel(
                    TrackCuratedLabel(trackId = "m-trk", moodCategoryId = "focus", playlistId = "pl", theme = ThemeClass.ENERGY, firstSeenUtcMs = t0, lastSeenUtcMs = t0),
                    s.dataGeneration(),
                )
                s.saveAudioFeatures(
                    TrackAudioFeatureRecord(
                        featureId = "m-af", provider = "ytmusic", trackId = "m-trk", contentRevision = "r1",
                        extractorVersion = "e1", windowPolicyVersion = "w1", intervalsJson = "[]",
                        validDurationMs = 1L, representationKind = "dsp48", dimension = 1, quality = 0.1f,
                        features = listOf(0.1f), computedAtUtcMs = t0,
                    ),
                    s.dataGeneration(),
                )
                s.saveCorrection(
                    TrackCorrectionRecord(correctionId = "m-corr", trackId = "m-trk", theme = ThemeClass.CALM, createdAtUtcMs = t0),
                    s.dataGeneration(),
                )
                assertTrue(s.recordMoodImpression("m-sess", "focus", 1, t0))
                val genBefore = s.dataGeneration()
                val newSc = scope("different-owner", "dev-9")
                s.eligibleScope = { newSc }
                assertTrue(s.bindScope(newSc))
                assertEquals(genBefore + 1L, s.dataGeneration(), "generation incremented exactly once on purge")
                assertNull(s.getSnapshot("m-snap"))
                assertNull(s.getChoice("m-choice"))
                assertTrue(s.allEvents().isEmpty())
                assertTrue(s.curatedLabelsForTrack("m-trk").isEmpty())
                assertNull(s.getTrackMood("m-trk"))
                assertNull(s.latestCorrection("m-trk"))
                assertTrue(s.buildLocalPreferenceBucket(t0 + 1000, "dev").global.isEmpty())
                assertEquals(newSc, s.activeScope())
                assertNull(s.pending(newSc), "owner change is not a server account deletion")
                assertEquals(0L, s.pendingClearEpoch())
                assertEquals(0L, s.pending(newSc)?.prefsTarget ?: 0L)
                assertTrue(s.pendingRows(newSc, 10).isEmpty())
                rawConn(mismatchFile).use { c ->
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_clear"))
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_outbox"))
                    assertEquals("0", scalar(c, "SELECT COUNT(*) FROM desktop_bucket_source"))
                    assertEquals("legacy-owner", scalar(c, "SELECT value FROM meta WHERE key='prefs_account_id'"), "legacy evidence retained")
                }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun equalEpochConfirmsWithoutWipingNewRows() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("equal-epoch.db")
            val t0 = 1_800_000_000_000L
            val sc = scope("acct-equal")
            DesktopPersonalizationStore(dbFile).use { store ->
                store.eligibleScope = { sc }
                assertTrue(store.bindScope(sc))
                store.saveChoice(choice("old-choice", t0, mood = "focus"), store.dataGeneration())
                store.appendEvent(event("old-event", t0), store.dataGeneration())
                val eraseGen = store.eraseAll()
                assertEquals(PendingClear(sc, 1L, true, eraseGen), store.pending(sc))
                val newGen = store.dataGeneration()
                assertEquals(eraseGen, newGen)

                // Fresh local rows after erase while the server clear is pending.
                store.saveChoice(choice("fresh-choice", t0 + 100, mood = "focus"), newGen)
                assertTrue(store.recordMoodImpression("fresh", "focus", 1, t0 + 100))
                store.appendEvent(event("fresh-event", t0 + 100), newGen)
                assertEquals(listOf("fresh-event"), store.pendingRows(sc, 10).map { it.eventId })
                assertFalse(store.ackThrough(sc, newGen, 1), "no uploads while clear pending")

                val peerBucket = DevicePreferenceBucket(
                    schemaVersion = 1,
                    seq = 7L,
                    eraseEpoch = 1L,
                    deviceKind = "mobile",
                    refUtcMs = t0 + 100,
                    global = mapOf("relax" to 2.5),
                    hours = mapOf("wd:10" to mapOf("relax" to 2.5)),
                    months = mapOf("12" to mapOf("relax" to 2.5)),
                    impressions = mapOf("relax" to 1.0),
                )
                val state = AccountPreferenceState(
                    schemaVersion = 1,
                    eraseEpoch = 1L,
                    stateRev = 3L,
                    devices = mapOf("peer" to peerBucket),
                )
                assertFalse(store.applyRemotePreferenceState(state), "equal epoch confirms without wiping")
                assertEquals(newGen, store.dataGeneration())
                assertNotNull(store.getChoice("fresh-choice"))
                assertTrue(store.allEvents().any { it.eventId == "fresh-event" })
                assertEquals(listOf("fresh-event"), store.pendingRows(sc, 10).map { it.eventId })
                assertEquals(0L, store.pendingClearEpoch(), "prefs target confirmed")
                assertEquals(1L, store.prefsEraseEpoch())
                assertEquals(PendingClear(sc, 0L, true, eraseGen), store.pending(sc), "analytics deletion preserved")
                assertEquals(eraseGen, store.cleanupGeneration())

                // Peer bucket applied alongside equality confirmation; older revision for equal epoch is rejected.
                val merged = store.mergedPreferenceBuckets(nowUtcMs = t0 + 1000, ownDeviceId = "own")
                assertEquals(2.5, merged["peer"]?.global?.get("relax"))
                assertTrue(merged.containsKey("own"))
                val stale = state.copy(stateRev = 2L, devices = emptyMap())
                assertFalse(store.applyRemotePreferenceState(stale), "older revision rejected")
                assertTrue(store.mergedPreferenceBuckets(t0 + 1000, "own").containsKey("peer"), "stale state did not overwrite devices")
                assertNotNull(store.getChoice("fresh-choice"))

                val p = assertNotNull(store.pending(sc))
                assertTrue(store.confirmAnalytics(p))
                assertNull(store.pending(sc))
                assertNotNull(store.getChoice("fresh-choice"), "fresh local rows preserved after analytics confirmation")
                assertTrue(store.allEvents().any { it.eventId == "fresh-event" })
                assertEquals(0L, store.cursor(sc), "cursor stays dropped after equality confirmation")
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun blockedJsonlSinkDoesNotHoldWriterAndSeesOneSnapshot() {
        val dir = tempDir()
        try {
            val dbFile = dir.resolve("jsonl.db")
            val t0 = 1_800_000_000_000L
            DesktopPersonalizationStore(dbFile).use { store ->
                store.appendEvent(event("ev1", t0))
                store.appendEvent(event("ev2", t0 + 10))

                val writeEntered = CountDownLatch(1)
                val releaseWrite = CountDownLatch(1)
                val flushEntered = CountDownLatch(1)
                val releaseFlush = CountDownLatch(1)
                val sinkBytes = ByteArrayOutputStream()
                var writes = 0
                val closedByExport = AtomicBoolean(false)
                val sink = object : OutputStream() {
                    override fun write(b: Int) {
                        if (writes++ == 0) {
                            writeEntered.countDown()
                            assertTrue(releaseWrite.await(10, TimeUnit.SECONDS), "write release")
                        }
                        sinkBytes.write(b)
                    }

                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (writes++ == 0) {
                            writeEntered.countDown()
                            assertTrue(releaseWrite.await(10, TimeUnit.SECONDS), "write release")
                        }
                        sinkBytes.write(b, off, len)
                    }

                    override fun flush() {
                        flushEntered.countDown()
                        assertTrue(releaseFlush.await(10, TimeUnit.SECONDS), "flush release")
                    }

                    override fun close() {
                        closedByExport.set(true)
                    }
                }
                val result = AtomicInteger(-1)
                val failure = AtomicReference<Throwable?>()
                val exportThread = Thread {
                    try {
                        result.set(store.exportEventsJsonl(sink))
                    } catch (t: Throwable) {
                        failure.set(t)
                    }
                }
                exportThread.start()
                assertTrue(writeEntered.await(5, TimeUnit.SECONDS), "export must reach first write")

                // Writer (and by extension player pause) completes while the sink blocks in write.
                val writerError = AtomicReference<Throwable?>()
                val writer = Thread {
                    try {
                        store.appendEvent(event("ev3", t0 + 20))
                        store.saveChoice(choice("ch3", t0 + 20, mood = "focus"))
                    } catch (t: Throwable) {
                        writerError.set(t)
                    }
                }
                writer.start()
                writer.join(3_000)
                assertFalse(writer.isAlive, "store writer blocked behind JSONL sink write")
                assertNull(writerError.get())

                releaseWrite.countDown()
                assertTrue(flushEntered.await(5, TimeUnit.SECONDS), "export must reach flush")
                val writer2Error = AtomicReference<Throwable?>()
                val writer2 = Thread {
                    try {
                        store.appendEvent(event("ev4", t0 + 30))
                    } catch (t: Throwable) {
                        writer2Error.set(t)
                    }
                }
                writer2.start()
                writer2.join(3_000)
                assertFalse(writer2.isAlive, "store writer blocked behind JSONL sink flush")
                assertNull(writer2Error.get())

                releaseFlush.countDown()
                exportThread.join(5_000)
                assertFalse(exportThread.isAlive, "export thread finished")
                assertNull(failure.get())
                assertEquals(2, result.get(), "first export sees one snapshot excluding concurrent append")
                val lines = sinkBytes.toString(Charsets.UTF_8.name()).trim().lines()
                assertEquals(2, lines.size)
                assertTrue(lines[0].contains("\"ev1\""))
                assertTrue(lines[1].contains("\"ev2\""))
                assertFalse(sinkBytes.toString(Charsets.UTF_8.name()).contains("ev3"))
                assertFalse(sinkBytes.toString(Charsets.UTF_8.name()).contains("ev4"))
                assertFalse(closedByExport.get(), "export must not close caller stream")

                val next = ByteArrayOutputStream()
                assertEquals(4, store.exportEventsJsonl(next))
                val nextText = next.toString(Charsets.UTF_8.name())
                assertTrue(nextText.contains("ev3") && nextText.contains("ev4"))

                // Throwing write and flush sinks release the reader connection for later work.
                val throwingWrite = object : OutputStream() {
                    override fun write(b: Int) {
                        throw IOException("sink_write_failed")
                    }
                }
                assertTrue(runCatching { store.exportEventsJsonl(throwingWrite) }.isFailure)
                assertTrue(store.usable)
                store.appendEvent(event("ev5", t0 + 40))
                val throwingFlush = object : OutputStream() {
                    val inner = ByteArrayOutputStream()
                    override fun write(b: Int) { inner.write(b) }
                    override fun write(b: ByteArray, off: Int, len: Int) { inner.write(b, off, len) }
                    override fun flush() { throw IOException("sink_flush_failed") }
                }
                assertTrue(runCatching { store.exportEventsJsonl(throwingFlush) }.isFailure)
                assertTrue(store.usable)
                val afterThrow = ByteArrayOutputStream()
                assertEquals(5, store.exportEventsJsonl(afterThrow))
                assertTrue(afterThrow.toString(Charsets.UTF_8.name()).contains("ev5"))
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
