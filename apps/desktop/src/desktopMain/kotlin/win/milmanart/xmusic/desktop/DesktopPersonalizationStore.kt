package win.milmanart.xmusic.desktop

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.AnalyticsSnapshot
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.DevicePreferenceBucket
import win.milmanart.xmusic.personalization.FeatureSchemaV2
import win.milmanart.xmusic.personalization.HabitSnapshot
import win.milmanart.xmusic.personalization.HomeFilterRanker
import win.milmanart.xmusic.personalization.ImportResult
import win.milmanart.xmusic.personalization.MoodImpressionRecord
import win.milmanart.xmusic.personalization.MoodPriorV2
import win.milmanart.xmusic.personalization.PersonalizationStore
import win.milmanart.xmusic.personalization.PredictionRecord
import win.milmanart.xmusic.personalization.QualificationStatus
import win.milmanart.xmusic.personalization.ThemeClass
import win.milmanart.xmusic.personalization.TrackAudioFeatureRecord
import win.milmanart.xmusic.personalization.TrackCorrectionRecord
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.personalization.TrackMoodRecord
import win.milmanart.xmusic.personalization.TrainingExample
import win.milmanart.xmusic.personalization.candidateHistoryKey
import win.milmanart.xmusic.personalization.cellBucketOf
import win.milmanart.xmusic.personalization.localCalendarOf
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Types
import kotlin.math.exp
import kotlin.math.ln

/**
 * Durable local personalization store for the desktop client (`<profile>/personalization.db`, SQLite via
 * `sqlite-jdbc`). Schema, tables and semantics are identical to the Android host's `SqlitePersonalizationStore` so a
 * backup exported on one device restores on the other. WAL mode, one connection guarded by [lock] (every public
 * method is serialized, so audio/UI threads never race the database). Every write enforces `history_enabled` and
 * `data_generation` so late workers cannot resurrect erased data.
 */
class DesktopPersonalizationStore internal constructor(
    val dbFile: Path,
    private val open: (Path) -> Connection,
) : PersonalizationStore, AutoCloseable {
    constructor(dbFile: Path) : this(dbFile, { path ->
        runCatching { Class.forName("org.sqlite.JDBC") }
        DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
    })

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val lock = Any()
    private val conn: Connection
    @Volatile private var usableState = true
    @Volatile private var closed = false
    private var connClosed = false
    private var notifyPending = false

    /** W3 callback invoked outside [lock] after this store is poisoned and closed. */
    @Volatile internal var onUnusable: (() -> Unit)? = null

    /** W3 live ownership check; must be a nonblocking lock-free read and must never call SQL. */
    @Volatile var eligibleScope: () -> String? = { null }

    /** False before disposal/poisoning; subsequent access is rejected with IllegalStateException. */
    val usable: Boolean get() = usableState

    init {
        val parent = dbFile.toAbsolutePath().parent
        if (parent != null) Files.createDirectories(parent)
        conn = open(dbFile)
        try {
            synchronized(lock) {
                setupConnectionLocked()
                migrateLocked()
            }
        } catch (t: Throwable) {
            synchronized(lock) {
                usableState = false
                closed = true
                notifyPending = false
                if (!connClosed) {
                    connClosed = true
                    try {
                        conn.close()
                    } catch (c: Throwable) {
                        t.addSuppressed(c)
                    }
                }
            }
            throw t
        }
    }

    private fun setupConnectionLocked() {
        conn.createStatement().use { st ->
            st.execute("PRAGMA busy_timeout=3000")
            val mode = st.executeQuery("PRAGMA journal_mode=WAL").use { rs -> if (rs.next()) rs.getString(1) else null }
            if (!"wal".equals(mode, ignoreCase = true)) throw IllegalStateException("WAL journal mode unavailable")
            st.execute("PRAGMA synchronous=FULL")
            val sync = st.executeQuery("PRAGMA synchronous").use { rs -> if (rs.next()) rs.getInt(1) else -1 }
            if (sync != 2) throw IllegalStateException("FULL synchronous mode unavailable")
            st.execute("PRAGMA foreign_keys=OFF")
        }
    }

    private fun migrateLocked() {
        inTxLocked {
            val version = queryLongLocked("PRAGMA user_version", emptyList()) ?: 0L
            if (version < 0L || version > DB_VERSION) throw IllegalStateException("unsupported personalization schema version")
            when (version) {
                0L -> createV2SchemaLocked()
                1L -> addV1ToV2Locked()
                else -> {}
            }
            validateMetaLocked()
            if (version < DB_VERSION) {
                if (version == 1L || version == 2L) migrateLegacyMetaLocked()
                updateLocked("INSERT OR IGNORE INTO meta(key, value) VALUES('desktop.scope.v1', '')")
                updateLocked("INSERT OR IGNORE INTO meta(key, value) VALUES('desktop.cleanup_gen', '0')")
                createDesktopSchemaLocked()
                conn.createStatement().use { it.execute("PRAGMA user_version=3") }
            }
        }
    }

    private fun createV2SchemaLocked() {
        conn.createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            st.execute("INSERT OR IGNORE INTO meta(key, value) VALUES('history_enabled', '1')")
            st.execute("INSERT OR IGNORE INTO meta(key, value) VALUES('data_generation', '1')")
            st.execute("CREATE TABLE IF NOT EXISTS sessions (session_id TEXT PRIMARY KEY, started_utc_ms INTEGER NOT NULL, entry_source TEXT NOT NULL)")
            st.execute("CREATE TABLE IF NOT EXISTS snapshots (snapshot_id TEXT PRIMARY KEY, captured_utc_ms INTEGER NOT NULL, cell_key TEXT NOT NULL, json TEXT NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_snapshots_ts ON snapshots(captured_utc_ms)")
            st.execute("CREATE TABLE IF NOT EXISTS predictions (prediction_id TEXT PRIMARY KEY, created_utc_ms INTEGER NOT NULL, impression_logged INTEGER NOT NULL DEFAULT 0, dismissed INTEGER NOT NULL DEFAULT 0, json TEXT NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_predictions_ts ON predictions(created_utc_ms)")
            st.execute("CREATE TABLE IF NOT EXISTS choices (choice_id TEXT PRIMARY KEY, created_utc_ms INTEGER NOT NULL, status TEXT NOT NULL, effective_weight REAL NOT NULL, resolved_theme TEXT NOT NULL, snapshot_id TEXT, session_id TEXT NOT NULL, candidate_id TEXT, json TEXT NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_choices_ts ON choices(created_utc_ms)")
            st.execute("CREATE TABLE IF NOT EXISTS events (event_id TEXT PRIMARY KEY, choice_id TEXT, prediction_id TEXT, created_utc_ms INTEGER NOT NULL, type TEXT NOT NULL, json TEXT NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_events_ts ON events(created_utc_ms)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_events_choice ON events(choice_id)")
            st.execute("CREATE TABLE IF NOT EXISTS training_examples (example_id TEXT PRIMARY KEY, choice_id TEXT NOT NULL, created_utc_ms INTEGER NOT NULL, json TEXT NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_examples_ts ON training_examples(created_utc_ms)")
            st.execute(
                "CREATE TABLE IF NOT EXISTS track_curated (provider TEXT NOT NULL, track_id TEXT NOT NULL, mood_category_id TEXT NOT NULL, playlist_id TEXT NOT NULL, taxonomy_version TEXT NOT NULL, theme TEXT NOT NULL, confidence REAL NOT NULL, first_seen INTEGER NOT NULL, last_seen INTEGER NOT NULL, " +
                    "PRIMARY KEY(provider, track_id, mood_category_id, playlist_id, taxonomy_version))",
            )
            st.execute("CREATE TABLE IF NOT EXISTS track_audio_features (feature_id TEXT PRIMARY KEY, provider TEXT NOT NULL, track_id TEXT NOT NULL, json TEXT NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_audio_feat_track ON track_audio_features(provider, track_id)")
            st.execute("CREATE TABLE IF NOT EXISTS track_mood (provider TEXT NOT NULL, track_id TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(provider, track_id))")
            st.execute("CREATE TABLE IF NOT EXISTS track_corrections (correction_id TEXT PRIMARY KEY, provider TEXT NOT NULL, track_id TEXT NOT NULL, created_utc_ms INTEGER NOT NULL, theme TEXT NOT NULL, superseded_id TEXT)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_corr_track ON track_corrections(provider, track_id, created_utc_ms)")
            st.execute("CREATE TABLE IF NOT EXISTS mood_impressions (imp_id TEXT PRIMARY KEY, category_id TEXT NOT NULL, weight REAL NOT NULL, ts_utc_ms INTEGER NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_mood_imp_ts ON mood_impressions(ts_utc_ms)")
        }
    }

    private fun addV1ToV2Locked() {
        conn.createStatement().use { st ->
            st.execute("CREATE TABLE IF NOT EXISTS mood_impressions (imp_id TEXT PRIMARY KEY, category_id TEXT NOT NULL, weight REAL NOT NULL, ts_utc_ms INTEGER NOT NULL)")
            st.execute("CREATE INDEX IF NOT EXISTS idx_mood_imp_ts ON mood_impressions(ts_utc_ms)")
        }
    }

    private fun validateMetaLocked() {
        val history = queryStringsLocked("SELECT value FROM meta WHERE key = 'history_enabled'", emptyList()).firstOrNull()
        if (history != "0" && history != "1") throw IllegalStateException("invalid history_enabled")
        val dgRaw = queryStringsLocked("SELECT value FROM meta WHERE key = 'data_generation'", emptyList()).firstOrNull()
        val dg = dgRaw?.toLongOrNull()
        if (dg == null || dg <= 0L) throw IllegalStateException("invalid data_generation")
    }

    private fun migrateLegacyMetaLocked() {
        val oldPending = queryStringsLocked("SELECT value FROM meta WHERE key = 'prefs_pending_clear_epoch'", emptyList())
            .firstOrNull()?.toLongOrNull() ?: 0L
        if (oldPending > 0L) setMetaLocked("desktop.legacy_pending_epoch", oldPending.toString())
        setMetaLocked("prefs_remote_state", "{}")
        setMetaLocked("prefs_state_rev", "0")
        setMetaLocked("prefs_erase_epoch", "0")
        setMetaLocked("prefs_pending_clear_epoch", "0")
    }

    private fun createDesktopSchemaLocked() {
        conn.createStatement().use { st ->
            st.execute("CREATE TABLE desktop_outbox(seq INTEGER PRIMARY KEY AUTOINCREMENT, scope TEXT NOT NULL, event_id TEXT NOT NULL UNIQUE, quarantine TEXT)")
            st.execute("CREATE INDEX desktop_outbox_pending ON desktop_outbox(scope,seq) WHERE quarantine IS NULL")
            st.execute("CREATE TABLE desktop_bucket_source(scope TEXT NOT NULL, kind TEXT NOT NULL, id TEXT NOT NULL, PRIMARY KEY(scope,kind,id))")
            st.execute("CREATE TABLE desktop_clear(scope TEXT PRIMARY KEY, prefs_target INTEGER NOT NULL, analytics_pending INTEGER NOT NULL, erase_gen INTEGER NOT NULL)")
        }
    }

    // ---- low-level helpers (callers hold [lock]) -------------------------------------------------------------

    private fun setArg(ps: PreparedStatement, index: Int, value: Any?) {
        when (value) {
            null -> ps.setNull(index, Types.NULL)
            is String -> ps.setString(index, value)
            is Long -> ps.setLong(index, value)
            is Int -> ps.setInt(index, value)
            is Double -> ps.setDouble(index, value)
            is Boolean -> ps.setInt(index, if (value) 1 else 0)
            else -> ps.setString(index, value.toString())
        }
    }

    private fun updateLocked(sql: String, vararg args: Any?): Int {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> setArg(ps, i + 1, v) }
            return ps.executeUpdate()
        }
    }

    private fun queryLongLocked(sql: String, args: List<Any?>): Long? {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> setArg(ps, i + 1, v) }
            ps.executeQuery().use { rs -> return if (rs.next()) rs.getLong(1) else null }
        }
    }

    private fun queryStringsLocked(sql: String, args: List<Any?>, column: Int = 1): List<String> {
        val out = ArrayList<String>()
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> setArg(ps, i + 1, v) }
            ps.executeQuery().use { rs ->
                while (rs.next()) rs.getString(column)?.let(out::add)
            }
        }
        return out
    }

    private fun checkAvailableLocked() {
        if (closed) throw IllegalStateException("personalization store is closed")
        if (!usableState) throw IllegalStateException("personalization store is unavailable")
    }

    private fun poisonLocked(primary: Throwable) {
        // Set usable=false before disposing the connection.
        usableState = false
        closed = true
        notifyPending = true
        if (!connClosed) {
            connClosed = true
            try {
                conn.close()
            } catch (c: Throwable) {
                primary.addSuppressed(c)
            }
        }
    }

    private fun <T> inTxLocked(block: () -> T): T {
        checkAvailableLocked()
        val previous: Boolean = try {
            conn.autoCommit
        } catch (t: Throwable) {
            poisonLocked(t)
            throw t
        }
        if (!previous) {
            val t = IllegalStateException("nested transaction")
            poisonLocked(t)
            throw t
        }
        try {
            conn.autoCommit = false
        } catch (t: Throwable) {
            poisonLocked(t)
            throw t
        }
        val result: T = try {
            block()
        } catch (t: Throwable) {
            var rollbackOk = false
            try {
                conn.rollback()
                rollbackOk = true
            } catch (r: Throwable) {
                t.addSuppressed(r)
            }
            if (!rollbackOk) {
                // Never toggle autoCommit back to true after a failed rollback.
                poisonLocked(t)
                throw t
            }
            try {
                conn.autoCommit = true
            } catch (restore: Throwable) {
                t.addSuppressed(restore)
                poisonLocked(t)
                throw t
            }
            throw t
        }
        try {
            conn.commit()
        } catch (t: Throwable) {
            try {
                conn.rollback()
            } catch (r: Throwable) {
                t.addSuppressed(r)
            }
            poisonLocked(t)
            throw t
        }
        try {
            conn.autoCommit = true
        } catch (t: Throwable) {
            poisonLocked(t)
            throw t
        }
        return result
    }

    private inline fun <T> locked(block: () -> T): T {
        try {
            return synchronized(lock) {
                checkAvailableLocked()
                block()
            }
        } finally {
            notifyUnusableOutsideLock()
        }
    }

    private fun notifyUnusableOutsideLock() {
        var callback: (() -> Unit)? = null
        synchronized(lock) {
            if (notifyPending) {
                notifyPending = false
                callback = onUnusable
            }
        }
        val cb = callback
        if (cb != null) {
            // Notify W3 outside the monitor; never replace the primary failure with a callback failure.
            runCatching { cb.invoke() }
        }
    }

    private fun getMetaLocked(key: String, default: String): String =
        queryStringsLocked("SELECT value FROM meta WHERE key = ?", listOf(key)).firstOrNull() ?: default

    private fun metaLongLocked(key: String, default: Long): Long = getMetaLocked(key, default.toString()).toLongOrNull() ?: default

    private fun setMetaLocked(key: String, value: String) {
        updateLocked("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)", key, value)
    }

    private fun deleteMetaLocked(key: String) {
        updateLocked("DELETE FROM meta WHERE key = ?", key)
    }

    private fun dataGenerationLocked(): Long = getMetaLocked("data_generation", "1").toLongOrNull() ?: 1L

    private fun activeScopeLocked(): String = getMetaLocked("desktop.scope.v1", "")

    private fun cursorKey(scope: String): String = "desktop.cursor.v1.$scope"

    private fun cursorLocked(scope: String): Long {
        val raw = getMetaLocked(cursorKey(scope), "0")
        val value = raw.toLongOrNull() ?: return 0L
        return if (value >= 0L) value else 0L
    }

    private fun canWriteLocked(expectedGen: Long?): Boolean {
        if (getMetaLocked("history_enabled", "1") != "1") return false
        if (expectedGen != null && expectedGen != dataGenerationLocked()) return false
        return true
    }

    private fun eligibleForActiveScopeLocked(scope: String): Boolean =
        scope.isNotEmpty() && eligibleScope() == scope

    private val dataTables = listOf(
        "sessions", "snapshots", "predictions", "choices", "events",
        "training_examples", "track_curated", "track_audio_features", "track_mood", "track_corrections",
        "mood_impressions",
    )

    /** Transaction-body helper wiping all eleven local data tables plus outbox rows and ownership markers. */
    private fun wipeLocalDataLocked() {
        for (table in dataTables) updateLocked("DELETE FROM $table")
        updateLocked("DELETE FROM desktop_outbox")
        updateLocked("DELETE FROM desktop_bucket_source")
    }

    private fun getClearLocked(scope: String): PendingClear? {
        conn.prepareStatement("SELECT prefs_target, analytics_pending, erase_gen FROM desktop_clear WHERE scope = ?").use { ps ->
            setArg(ps, 1, scope)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                return PendingClear(scope, rs.getLong(1), rs.getInt(2) != 0, rs.getLong(3))
            }
        }
    }

    private fun confirmPrefsRowLocked(scope: String, eraseGen: Long, target: Long): Boolean {
        val updated = updateLocked(
            "UPDATE desktop_clear SET prefs_target = 0 WHERE scope = ? AND erase_gen = ? AND prefs_target = ?",
            scope, eraseGen, target,
        )
        if (updated != 1) return false
        updateLocked("DELETE FROM desktop_clear WHERE scope = ? AND prefs_target = 0 AND analytics_pending = 0", scope)
        return true
    }

    private fun confirmAnalyticsRowLocked(scope: String, eraseGen: Long): Boolean {
        val updated = updateLocked(
            "UPDATE desktop_clear SET analytics_pending = 0 WHERE scope = ? AND erase_gen = ? AND analytics_pending = 1",
            scope, eraseGen,
        )
        if (updated != 1) return false
        updateLocked("DELETE FROM desktop_clear WHERE scope = ? AND prefs_target = 0 AND analytics_pending = 0", scope)
        return true
    }

    /** Higher server epoch wipe shared by remote state apply and clear confirmations; never schedules a clear. */
    private fun remoteWipeDataLocked(scope: String): Long {
        val nextGen = dataGenerationLocked() + 1L
        wipeLocalDataLocked()
        if (scope.isNotEmpty()) deleteMetaLocked(cursorKey(scope))
        setMetaLocked("data_generation", nextGen.toString())
        setMetaLocked("prefs_seq", "0")
        setMetaLocked("desktop.cleanup_gen", nextGen.toString())
        setMetaLocked("prefs_remote_state", "{}")
        return nextGen
    }

    private fun <T> readAllJsonLocked(table: String, ser: KSerializer<T>): List<T> =
        queryStringsLocked("SELECT json FROM $table", emptyList()).mapNotNull { raw ->
            runCatching { json.decodeFromString(ser, raw) }.getOrNull()
        }

    private fun readAllCuratedLocked(): List<TrackCuratedLabel> {
        val out = ArrayList<TrackCuratedLabel>()
        conn.prepareStatement(
            "SELECT provider, track_id, mood_category_id, playlist_id, taxonomy_version, theme, confidence, first_seen, last_seen FROM track_curated",
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out += TrackCuratedLabel(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        runCatching { ThemeClass.valueOf(rs.getString(6)) }.getOrDefault(ThemeClass.NEUTRAL),
                        rs.getDouble(7), rs.getLong(8), rs.getLong(9),
                    )
                }
            }
        }
        return out
    }

    private fun readAllCorrectionsLocked(): List<TrackCorrectionRecord> {
        val out = ArrayList<TrackCorrectionRecord>()
        conn.prepareStatement(
            "SELECT correction_id, provider, track_id, theme, created_utc_ms, superseded_id FROM track_corrections",
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out += TrackCorrectionRecord(
                        rs.getString(1), rs.getString(2), rs.getString(3),
                        runCatching { ThemeClass.valueOf(rs.getString(4)) }.getOrDefault(ThemeClass.NEUTRAL),
                        rs.getLong(5), rs.getString(6),
                    )
                }
            }
        }
        return out
    }

    private fun readAllMoodImpressionsLocked(): List<MoodImpressionRecord> {
        val out = ArrayList<MoodImpressionRecord>()
        conn.prepareStatement("SELECT imp_id, category_id, weight, ts_utc_ms FROM mood_impressions").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) out += MoodImpressionRecord(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getLong(4))
            }
        }
        return out
    }

    // ---- PersonalizationStore ----------------------------------------------------------------------------------

    override fun historyEnabled(): Boolean = locked { getMetaLocked("history_enabled", "1") == "1" }

    override fun setHistoryEnabled(enabled: Boolean) {
        locked { setMetaLocked("history_enabled", if (enabled) "1" else "0") }
    }

    override fun dataGeneration(): Long = locked { dataGenerationLocked() }

    override fun eraseAll(): Long = locked {
        val scope = activeScopeLocked()
        val next = dataGenerationLocked() + 1L
        val nextEpoch = metaLongLocked("prefs_erase_epoch", 0L) + 1L
        inTxLocked {
            wipeLocalDataLocked()
            setMetaLocked("data_generation", next.toString())
            setMetaLocked("prefs_seq", "0")
            setMetaLocked("prefs_erase_epoch", nextEpoch.toString())
            setMetaLocked("prefs_pending_clear_epoch", nextEpoch.toString())
            setMetaLocked("prefs_state_rev", "0")
            setMetaLocked("prefs_remote_state", "{}")
            setMetaLocked("desktop.cleanup_gen", next.toString())
            if (scope.isNotEmpty()) {
                deleteMetaLocked(cursorKey(scope))
                updateLocked(
                    "INSERT INTO desktop_clear(scope, prefs_target, analytics_pending, erase_gen) VALUES(?, ?, 1, ?) " +
                        "ON CONFLICT(scope) DO UPDATE SET prefs_target = excluded.prefs_target, " +
                        "analytics_pending = excluded.analytics_pending, erase_gen = excluded.erase_gen",
                    scope, nextEpoch, next,
                )
            }
        }
        next
    }

    override fun saveSession(sessionId: String, startedUtcMs: Long, entrySource: String, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            updateLocked(
                "INSERT OR REPLACE INTO sessions(session_id, started_utc_ms, entry_source) VALUES(?, ?, ?)",
                sessionId, startedUtcMs, entrySource,
            )
        }
    }

    override fun saveSnapshot(snapshot: ContextSnapshot, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            updateLocked(
                "INSERT OR REPLACE INTO snapshots(snapshot_id, captured_utc_ms, cell_key, json) VALUES(?, ?, ?, ?)",
                snapshot.snapshotId, snapshot.capturedUtcMs, snapshot.cellKey,
                json.encodeToString(ContextSnapshot.serializer(), snapshot),
            )
        }
    }

    override fun getSnapshot(snapshotId: String): ContextSnapshot? = locked {
        queryStringsLocked("SELECT json FROM snapshots WHERE snapshot_id = ?", listOf(snapshotId)).firstOrNull()
            ?.let { raw -> runCatching { json.decodeFromString(ContextSnapshot.serializer(), raw) }.getOrNull() }
    }

    override fun savePrediction(prediction: PredictionRecord, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            val w = prediction.copy(dataGeneration = dataGenerationLocked())
            updateLocked(
                "INSERT OR REPLACE INTO predictions(prediction_id, created_utc_ms, impression_logged, dismissed, json) VALUES(?, ?, ?, ?, ?)",
                w.predictionId, w.createdUtcMs, if (w.impressionLogged) 1 else 0, if (w.dismissed) 1 else 0,
                json.encodeToString(PredictionRecord.serializer(), w),
            )
        }
    }

    private fun getPredictionLocked(predictionId: String): PredictionRecord? =
        queryStringsLocked("SELECT json FROM predictions WHERE prediction_id = ?", listOf(predictionId)).firstOrNull()
            ?.let { raw -> runCatching { json.decodeFromString(PredictionRecord.serializer(), raw) }.getOrNull() }

    override fun updatePredictionFlags(
        predictionId: String,
        impressionLogged: Boolean?,
        dismissed: Boolean?,
        expectedGeneration: Long?,
    ) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            val cur = getPredictionLocked(predictionId) ?: return
            val updated = cur.copy(
                impressionLogged = impressionLogged ?: cur.impressionLogged,
                dismissed = dismissed ?: cur.dismissed,
            )
            updateLocked(
                "UPDATE predictions SET impression_logged = ?, dismissed = ?, json = ? WHERE prediction_id = ?",
                if (updated.impressionLogged) 1 else 0, if (updated.dismissed) 1 else 0,
                json.encodeToString(PredictionRecord.serializer(), updated), predictionId,
            )
        }
    }

    override fun getPrediction(predictionId: String): PredictionRecord? = locked { getPredictionLocked(predictionId) }

    override fun recentPredictions(limit: Int): List<PredictionRecord> = locked {
        queryStringsLocked(
            "SELECT json FROM predictions ORDER BY created_utc_ms DESC LIMIT ?",
            listOf(limit.coerceIn(1, 5000)),
        ).mapNotNull { raw -> runCatching { json.decodeFromString(PredictionRecord.serializer(), raw) }.getOrNull() }
    }

    override fun saveChoice(choice: ChoiceRecord, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return@locked
            val w = choice.copy(dataGeneration = dataGenerationLocked())
            inTxLocked {
                val existed = (queryLongLocked("SELECT COUNT(*) FROM choices WHERE choice_id = ?", listOf(w.choiceId)) ?: 0L) > 0L
                val scope = activeScopeLocked()
                val wasOwned = scope.isNotEmpty() && (queryLongLocked(
                    "SELECT COUNT(*) FROM desktop_bucket_source WHERE scope = ? AND kind = 'choice' AND id = ?",
                    listOf(scope, w.choiceId),
                ) ?: 0L) > 0L
                updateLocked(
                    "INSERT OR REPLACE INTO choices(choice_id, created_utc_ms, status, effective_weight, resolved_theme, snapshot_id, session_id, candidate_id, json) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    w.choiceId, w.createdUtcMs, w.qualificationStatus.name, w.effectiveWeight, w.resolvedTheme.name,
                    w.snapshotId, w.sessionId, w.candidateId, json.encodeToString(ChoiceRecord.serializer(), w),
                )
                if (w.qualificationStatus == QualificationStatus.QUALIFIED &&
                    w.effectiveWeight > 0.0 &&
                    w.origin != ChoiceOrigin.PC_REMOTE &&
                    !w.moodCategoryId.isNullOrBlank()
                ) {
                    val curSeq = getMetaLocked("prefs_seq", "0").toLongOrNull() ?: 0L
                    setMetaLocked("prefs_seq", (curSeq + 1L).toString())
                }
                val eligible = eligibleForActiveScopeLocked(scope)
                if (eligible) {
                    // A replacement must not promote a previously unowned choice (imported/unlinked/legacy).
                    if (!existed || wasOwned) {
                        updateLocked(
                            "INSERT OR IGNORE INTO desktop_bucket_source(scope, kind, id) VALUES(?, 'choice', ?)",
                            scope, w.choiceId,
                        )
                    }
                } else {
                    updateLocked("DELETE FROM desktop_bucket_source WHERE kind = 'choice' AND id = ?", w.choiceId)
                }
            }
        }
    }

    override fun getChoice(choiceId: String): ChoiceRecord? = locked {
        queryStringsLocked("SELECT json FROM choices WHERE choice_id = ?", listOf(choiceId)).firstOrNull()
            ?.let { raw -> runCatching { json.decodeFromString(ChoiceRecord.serializer(), raw) }.getOrNull() }
    }

    override fun recentChoices(limit: Int): List<ChoiceRecord> = locked {
        queryStringsLocked(
            "SELECT json FROM choices ORDER BY created_utc_ms DESC LIMIT ?",
            listOf(limit.coerceIn(1, 5000)),
        ).mapNotNull { raw -> runCatching { json.decodeFromString(ChoiceRecord.serializer(), raw) }.getOrNull() }
    }

    override fun appendEvent(event: AnalyticsEvent, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return@locked
            val w = event.copy(dataGeneration = dataGenerationLocked())
            inTxLocked {
                val inserted = updateLocked(
                    "INSERT OR IGNORE INTO events(event_id, choice_id, prediction_id, created_utc_ms, type, json) VALUES(?, ?, ?, ?, ?, ?)",
                    w.eventId, w.choiceId, w.predictionId, w.createdUtcMs, w.type,
                    json.encodeToString(AnalyticsEvent.serializer(), w),
                ) > 0
                if (inserted) {
                    val scope = activeScopeLocked()
                    if (eligibleForActiveScopeLocked(scope)) {
                        updateLocked(
                            "INSERT INTO desktop_outbox(scope, event_id, quarantine) VALUES(?, ?, NULL)",
                            scope, w.eventId,
                        )
                    }
                }
            }
        }
    }

    override fun eventsForChoice(choiceId: String): List<AnalyticsEvent> = locked {
        queryStringsLocked(
            "SELECT json FROM events WHERE choice_id = ? ORDER BY created_utc_ms ASC, rowid ASC",
            listOf(choiceId),
        ).mapNotNull { raw -> runCatching { json.decodeFromString(AnalyticsEvent.serializer(), raw) }.getOrNull() }
    }

    override fun allEvents(limit: Int): List<AnalyticsEvent> = locked {
        if (limit <= 0) return emptyList()
        queryStringsLocked(
            "SELECT json FROM events ORDER BY created_utc_ms DESC, rowid DESC LIMIT ?",
            listOf(limit),
        ).mapNotNull { raw -> runCatching { json.decodeFromString(AnalyticsEvent.serializer(), raw) }.getOrNull() }
            .asReversed()
    }

    /** Uses the same order as the upload cursor so a backlog or tied timestamps cannot skip rows. */
    fun eventsAfter(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> = locked {
        queryStringsLocked(
            "SELECT json FROM events WHERE created_utc_ms >= ? AND (created_utc_ms > ? OR event_id > ?) ORDER BY created_utc_ms, event_id LIMIT ?",
            listOf(ts, ts, eventId, limit),
        ).mapNotNull { raw -> runCatching { json.decodeFromString(AnalyticsEvent.serializer(), raw) }.getOrNull() }
    }

    /**
     * Streams every stored event as one JSON object per line from a dedicated read-only connection with an explicit
     * read transaction. No main monitor, writer queue or write transaction is held around sink calls, including flush.
     * The caller's stream is never closed.
     */
    fun exportEventsJsonl(out: OutputStream): Int {
        synchronized(lock) { checkAvailableLocked() }
        return DesktopReadSnapshot.withReadOnly(dbFile) { readConn ->
            var count = 0
            readConn.prepareStatement("SELECT json FROM events ORDER BY created_utc_ms ASC, rowid ASC").use { ps ->
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val raw = rs.getString(1) ?: continue
                        out.write(raw.toByteArray(Charsets.UTF_8))
                        out.write('\n'.code)
                        count++
                    }
                }
            }
            out.flush()
            count
        }
    }

    /**
     * Streams the encrypted XMBK1 backup from a dedicated read-only snapshot (no exportSnapshot/all-JSON string).
     * See [DesktopSnapshotWriter].
     */
    fun exportEncrypted(nowUtcMs: Long, password: CharArray): ByteArray {
        synchronized(lock) { checkAvailableLocked() }
        return DesktopSnapshotWriter.exportEncrypted(dbFile, nowUtcMs, password)
    }

    override fun saveTrainingExample(example: TrainingExample, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            val w = example.copy(dataGeneration = dataGenerationLocked())
            updateLocked(
                "INSERT OR REPLACE INTO training_examples(example_id, choice_id, created_utc_ms, json) VALUES(?, ?, ?, ?)",
                w.exampleId, w.choiceId, w.createdUtcMs, json.encodeToString(TrainingExample.serializer(), w),
            )
        }
    }

    override fun allTrainingExamples(limit: Int): List<TrainingExample> = locked {
        queryStringsLocked(
            "SELECT json FROM training_examples ORDER BY created_utc_ms ASC LIMIT ?",
            listOf(limit.coerceIn(1, 50_000)),
        ).mapNotNull { raw -> runCatching { json.decodeFromString(TrainingExample.serializer(), raw) }.getOrNull() }
    }

    override fun saveCuratedLabel(label: TrackCuratedLabel, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            updateLocked(
                "INSERT OR REPLACE INTO track_curated(provider, track_id, mood_category_id, playlist_id, taxonomy_version, theme, confidence, first_seen, last_seen) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                label.provider, label.trackId, label.moodCategoryId, label.playlistId, label.taxonomyVersion,
                label.theme.name, label.confidence, label.firstSeenUtcMs, label.lastSeenUtcMs,
            )
        }
    }

    override fun curatedLabelsForTrack(trackId: String, provider: String): List<TrackCuratedLabel> = locked {
        val out = ArrayList<TrackCuratedLabel>()
        conn.prepareStatement(
            "SELECT provider, track_id, mood_category_id, playlist_id, taxonomy_version, theme, confidence, first_seen, last_seen FROM track_curated WHERE provider = ? AND track_id = ?",
        ).use { ps ->
            setArg(ps, 1, provider)
            setArg(ps, 2, trackId)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    out += TrackCuratedLabel(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        runCatching { ThemeClass.valueOf(rs.getString(6)) }.getOrDefault(ThemeClass.NEUTRAL),
                        rs.getDouble(7), rs.getLong(8), rs.getLong(9),
                    )
                }
            }
        }
        out
    }

    override fun saveAudioFeatures(record: TrackAudioFeatureRecord, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            updateLocked(
                "INSERT OR REPLACE INTO track_audio_features(feature_id, provider, track_id, json) VALUES(?, ?, ?, ?)",
                record.featureId, record.provider, record.trackId,
                json.encodeToString(TrackAudioFeatureRecord.serializer(), record),
            )
        }
    }

    override fun saveTrackMood(record: TrackMoodRecord, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            updateLocked(
                "INSERT OR REPLACE INTO track_mood(provider, track_id, json) VALUES(?, ?, ?)",
                record.provider, record.trackId, json.encodeToString(TrackMoodRecord.serializer(), record),
            )
        }
    }

    override fun getTrackMood(trackId: String, provider: String): TrackMoodRecord? = locked {
        queryStringsLocked(
            "SELECT json FROM track_mood WHERE provider = ? AND track_id = ?",
            listOf(provider, trackId),
        ).firstOrNull()?.let { raw -> runCatching { json.decodeFromString(TrackMoodRecord.serializer(), raw) }.getOrNull() }
    }

    override fun saveCorrection(record: TrackCorrectionRecord, expectedGeneration: Long?) {
        locked {
            if (!canWriteLocked(expectedGeneration)) return
            updateLocked(
                "INSERT OR REPLACE INTO track_corrections(correction_id, provider, track_id, created_utc_ms, theme, superseded_id) VALUES(?, ?, ?, ?, ?, ?)",
                record.correctionId, record.provider, record.trackId, record.createdAtUtcMs, record.theme.name, record.supersededId,
            )
        }
    }

    override fun latestCorrection(trackId: String, provider: String): TrackCorrectionRecord? = locked {
        conn.prepareStatement(
            "SELECT correction_id, provider, track_id, theme, created_utc_ms, superseded_id FROM track_corrections WHERE provider = ? AND track_id = ? ORDER BY created_utc_ms DESC LIMIT 1",
        ).use { ps ->
            setArg(ps, 1, provider)
            setArg(ps, 2, trackId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return@locked null
                TrackCorrectionRecord(
                    rs.getString(1), rs.getString(2), rs.getString(3),
                    runCatching { ThemeClass.valueOf(rs.getString(4)) }.getOrDefault(ThemeClass.NEUTRAL),
                    rs.getLong(5), rs.getString(6),
                )
            }
        }
    }

    override fun habitSnapshotBefore(beforeUtcMs: Long, cellKey: String, halfLifeDays: Double): HabitSnapshot = locked {
        val global = linkedMapOf(
            ThemeClass.CALM.name to 1.0,
            ThemeClass.ENERGY.name to 1.0,
            ThemeClass.NEUTRAL.name to 1.0,
        )
        val cell = linkedMapOf(
            ThemeClass.CALM.name to 0.0,
            ThemeClass.ENERGY.name to 0.0,
            ThemeClass.NEUTRAL.name to 0.0,
        )
        val candCounts = linkedMapOf<String, Double>()
        val candCellCounts = linkedMapOf<String, Double>()
        val candCellTotals = linkedMapOf<String, Double>()
        val candLastAge = linkedMapOf<String, Int>()
        val candObs = linkedMapOf<String, Int>()
        val moodCounts = linkedMapOf<String, Double>()
        val moodCellCounts = linkedMapOf<String, Double>()
        var candTotal = 0.0
        val ln2 = ln(2.0)
        var lastTheme: ThemeClass? = null
        var lastTs = -1L
        val sessionThemeSeen = mutableSetOf<Pair<String, String>>()
        val sessionMoodSeen = mutableSetOf<Pair<String, String>>()
        val targetBucket = cellBucketOf(cellKey)

        val rows = ArrayList<Pair<ChoiceRecord, String?>>()
        conn.prepareStatement(
            "SELECT c.json, s.cell_key FROM choices c LEFT JOIN snapshots s ON c.snapshot_id = s.snapshot_id " +
                "WHERE c.created_utc_ms < ? AND c.status = 'QUALIFIED' AND c.effective_weight > 0 ORDER BY c.created_utc_ms ASC",
        ).use { ps ->
            setArg(ps, 1, beforeUtcMs)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val choice = runCatching { json.decodeFromString(ChoiceRecord.serializer(), rs.getString(1)) }
                        .getOrNull() ?: continue
                    if (choice.createdUtcMs >= beforeUtcMs) continue
                    if ((choice.qualifiedUtcMs ?: choice.createdUtcMs) >= beforeUtcMs) continue
                    rows += choice to rs.getString(2)
                }
            }
        }
        rows.sortedBy { it.first.qualifiedUtcMs ?: it.first.createdUtcMs }.forEach { (choice, sCell) ->
            val ts = choice.createdUtcMs
            val tName = choice.resolvedTheme.name
            val sid = choice.sessionId
            val ageDays = ((beforeUtcMs - ts).coerceAtLeast(0L)).toDouble() / 86_400_000.0
            val decay = exp(-ln2 * ageDays / halfLifeDays.coerceAtLeast(1.0))
            val w = choice.effectiveWeight * decay
            global[tName] = (global[tName] ?: 0.0) + w
            if (sCell == cellKey && sessionThemeSeen.add(sid to tName)) {
                cell[tName] = (cell[tName] ?: 0.0) + w
            }
            val cid = candidateHistoryKey(choice.playlistId, choice.candidateId)
            if (cid != null) {
                candCounts[cid] = (candCounts[cid] ?: 0.0) + w
                candTotal += w
                candObs[cid] = (candObs[cid] ?: 0) + 1
                candLastAge[cid] = ((beforeUtcMs - ts).coerceAtLeast(0L) / 60_000L).toInt()
                if (sCell != null && cellBucketOf(sCell) == targetBucket) {
                    val cellKeyCid = "$sCell|$cid"
                    candCellCounts[cellKeyCid] = (candCellCounts[cellKeyCid] ?: 0.0) + w
                    candCellTotals[sCell] = (candCellTotals[sCell] ?: 0.0) + w
                }
            }
            val moodKey = choice.moodCategoryId?.let(HomeFilterRanker::canonicalMoodKey)?.takeIf { it != "podcasts" }
            if (moodKey != null) {
                moodCounts[moodKey] = (moodCounts[moodKey] ?: 0.0) + w
                if (sCell == cellKey && sessionMoodSeen.add(sid to moodKey)) {
                    moodCellCounts[moodKey] = (moodCellCounts[moodKey] ?: 0.0) + w
                }
            }
            lastTheme = choice.resolvedTheme
            lastTs = ts
        }
        val gSum = global.values.sum().coerceAtLeast(1e-9)
        HabitSnapshot(
            globalThemeShares = global.mapValues { it.value / gSum },
            cellThemeCounts = cell,
            cellTotalWeight = cell.values.sum(),
            lastTheme = lastTheme,
            lastChoiceAgeMin = if (lastTs >= 0L) ((beforeUtcMs - lastTs).coerceAtLeast(0L) / 60_000L).toInt() else null,
            candidateCounts = candCounts,
            candidateCellCounts = candCellCounts,
            candidateCellTotals = candCellTotals,
            candidateLastChoiceAgeMin = candLastAge,
            candidateObservationCounts = candObs,
            candidateTotalWeight = candTotal,
            moodCategoryCounts = moodCounts,
            moodCategoryCellCounts = moodCellCounts,
        )
    }

    override fun pruneExpired(nowUtcMs: Long, rawEventDays: Int, exampleMonths: Int) {
        locked {
            val rawCut = nowUtcMs - rawEventDays.toLong() * 86_400_000L
            val exCut = nowUtcMs - exampleMonths.toLong() * 30L * 86_400_000L
            inTxLocked {
                updateLocked(
                    "DELETE FROM desktop_outbox WHERE event_id IN (SELECT event_id FROM events WHERE created_utc_ms < ?)",
                    rawCut,
                )
                updateLocked("DELETE FROM events WHERE created_utc_ms < ?", rawCut)
                updateLocked(
                    "DELETE FROM desktop_outbox WHERE NOT EXISTS (SELECT 1 FROM events e WHERE e.event_id = desktop_outbox.event_id)",
                )
                updateLocked("DELETE FROM training_examples WHERE created_utc_ms < ?", exCut)
            }
        }
    }

    override fun exportSnapshot(nowUtcMs: Long): AnalyticsSnapshot = locked {
        inTxLocked {
            AnalyticsSnapshot(
                formatVersion = 1,
                exportedAtUtcMs = nowUtcMs,
                schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                dataGeneration = dataGenerationLocked(),
                snapshots = readAllJsonLocked("snapshots", ContextSnapshot.serializer()),
                predictions = readAllJsonLocked("predictions", PredictionRecord.serializer()),
                choices = readAllJsonLocked("choices", ChoiceRecord.serializer()),
                events = readAllJsonLocked("events", AnalyticsEvent.serializer()),
                trainingExamples = readAllJsonLocked("training_examples", TrainingExample.serializer()),
                curatedLabels = readAllCuratedLocked(),
                audioFeatures = readAllJsonLocked("track_audio_features", TrackAudioFeatureRecord.serializer()),
                trackMoods = readAllJsonLocked("track_mood", TrackMoodRecord.serializer()),
                corrections = readAllCorrectionsLocked(),
                moodImpressions = readAllMoodImpressionsLocked(),
            )
        }
    }

    override fun importSnapshot(snapshot: AnalyticsSnapshot): ImportResult = locked {
        val gen = dataGenerationLocked()
        var added = 0
        var skipped = 0
        inTxLocked {
            fun insertIgnore(sql: String, vararg args: Any?) {
                if (updateLocked(sql, *args) > 0) added++ else skipped++
            }
            for (s in snapshot.snapshots) {
                insertIgnore(
                    "INSERT OR IGNORE INTO snapshots(snapshot_id, captured_utc_ms, cell_key, json) VALUES(?, ?, ?, ?)",
                    s.snapshotId, s.capturedUtcMs, s.cellKey, json.encodeToString(ContextSnapshot.serializer(), s),
                )
            }
            for (p in snapshot.predictions) {
                val w = p.copy(dataGeneration = gen)
                insertIgnore(
                    "INSERT OR IGNORE INTO predictions(prediction_id, created_utc_ms, impression_logged, dismissed, json) VALUES(?, ?, ?, ?, ?)",
                    w.predictionId, w.createdUtcMs, if (w.impressionLogged) 1 else 0, if (w.dismissed) 1 else 0,
                    json.encodeToString(PredictionRecord.serializer(), w),
                )
            }
            for (c in snapshot.choices) {
                val w = c.copy(dataGeneration = gen)
                insertIgnore(
                    "INSERT OR IGNORE INTO choices(choice_id, created_utc_ms, status, effective_weight, resolved_theme, snapshot_id, session_id, candidate_id, json) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    w.choiceId, w.createdUtcMs, w.qualificationStatus.name, w.effectiveWeight, w.resolvedTheme.name,
                    w.snapshotId, w.sessionId, w.candidateId, json.encodeToString(ChoiceRecord.serializer(), w),
                )
            }
            for (e in snapshot.events) {
                val w = e.copy(dataGeneration = gen)
                insertIgnore(
                    "INSERT OR IGNORE INTO events(event_id, choice_id, prediction_id, created_utc_ms, type, json) VALUES(?, ?, ?, ?, ?, ?)",
                    w.eventId, w.choiceId, w.predictionId, w.createdUtcMs, w.type,
                    json.encodeToString(AnalyticsEvent.serializer(), w),
                )
            }
            for (ex in snapshot.trainingExamples) {
                val w = ex.copy(dataGeneration = gen)
                insertIgnore(
                    "INSERT OR IGNORE INTO training_examples(example_id, choice_id, created_utc_ms, json) VALUES(?, ?, ?, ?)",
                    w.exampleId, w.choiceId, w.createdUtcMs, json.encodeToString(TrainingExample.serializer(), w),
                )
            }
            for (cl in snapshot.curatedLabels) {
                insertIgnore(
                    "INSERT OR IGNORE INTO track_curated(provider, track_id, mood_category_id, playlist_id, taxonomy_version, theme, confidence, first_seen, last_seen) VALUES(?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    cl.provider, cl.trackId, cl.moodCategoryId, cl.playlistId, cl.taxonomyVersion, cl.theme.name,
                    cl.confidence, cl.firstSeenUtcMs, cl.lastSeenUtcMs,
                )
            }
            for (af in snapshot.audioFeatures) {
                insertIgnore(
                    "INSERT OR IGNORE INTO track_audio_features(feature_id, provider, track_id, json) VALUES(?, ?, ?, ?)",
                    af.featureId, af.provider, af.trackId, json.encodeToString(TrackAudioFeatureRecord.serializer(), af),
                )
            }
            for (tm in snapshot.trackMoods) {
                insertIgnore(
                    "INSERT OR IGNORE INTO track_mood(provider, track_id, json) VALUES(?, ?, ?)",
                    tm.provider, tm.trackId, json.encodeToString(TrackMoodRecord.serializer(), tm),
                )
            }
            for (tc in snapshot.corrections) {
                insertIgnore(
                    "INSERT OR IGNORE INTO track_corrections(correction_id, provider, track_id, created_utc_ms, theme, superseded_id) VALUES(?, ?, ?, ?, ?, ?)",
                    tc.correctionId, tc.provider, tc.trackId, tc.createdAtUtcMs, tc.theme.name, tc.supersededId,
                )
            }
            for (imp in snapshot.moodImpressions) {
                insertIgnore(
                    "INSERT OR IGNORE INTO mood_impressions(imp_id, category_id, weight, ts_utc_ms) VALUES(?, ?, ?, ?)",
                    imp.impId, imp.categoryId, imp.weight, imp.tsUtcMs,
                )
            }
            if (added > 0) {
                val curSeq = getMetaLocked("prefs_seq", "0").toLongOrNull() ?: 0L
                setMetaLocked("prefs_seq", (curSeq + 1L).toString())
            }
        }
        ImportResult(added, skipped)
    }

    override fun recordMoodImpression(sessionId: String, canonicalKey: String, rank: Int, tsUtcMs: Long): Boolean = locked {
        if (!canWriteLocked(null) || canonicalKey == "podcasts" || canonicalKey !in MoodPriorV2.MOOD_KEYS) return@locked false
        val impId = "${sessionId.take(80)}|$canonicalKey"
        var inserted = false
        inTxLocked {
            inserted = updateLocked(
                "INSERT OR IGNORE INTO mood_impressions(imp_id, category_id, weight, ts_utc_ms) VALUES(?, ?, ?, ?)",
                impId, canonicalKey, 1.0, tsUtcMs,
            ) > 0
            if (inserted) {
                val curSeq = getMetaLocked("prefs_seq", "0").toLongOrNull() ?: 0L
                setMetaLocked("prefs_seq", (curSeq + 1L).toString())
                val scope = activeScopeLocked()
                if (eligibleForActiveScopeLocked(scope)) {
                    updateLocked(
                        "INSERT OR IGNORE INTO desktop_bucket_source(scope, kind, id) VALUES(?, 'impression', ?)",
                        scope, impId,
                    )
                }
            }
        }
        inserted
    }

    override fun prefsEraseEpoch(): Long = locked { getMetaLocked("prefs_erase_epoch", "0").toLongOrNull() ?: 0L }
    override fun prefsSeq(): Long = locked { getMetaLocked("prefs_seq", "0").toLongOrNull() ?: 0L }
    override fun pendingClearEpoch(): Long = locked { getMetaLocked("prefs_pending_clear_epoch", "0").toLongOrNull() ?: 0L }

    // ---- v3 durable ownership, deletion intents and ordered outbox -------------------------------------------------

    internal fun activeScope(): String = locked { activeScopeLocked() }

    /**
     * Binds the store to a verified nonempty scope. Returns true only when the generation changed.
     * First bind preserves local-only rows; a legacy account mismatch or replacing a different nonempty scope purges
     * local data/markers/outbox/old cursor exactly once. Never schedules a server-account deletion.
     */
    internal fun bindScope(scope: String): Boolean = locked {
        require(DesktopScope.isValid(scope)) { "invalid desktop scope" }
        val prev = activeScopeLocked()
        if (prev == scope) return@locked false
        val decodedAccount = DesktopScope.accountId(scope)!!
        val legacyAccount = getMetaLocked("prefs_account_id", "")
        val legacyMismatch = prev.isEmpty() && legacyAccount.isNotEmpty() && legacyAccount != decodedAccount
        val replacing = prev.isNotEmpty() && prev != scope
        val purge = replacing || legacyMismatch
        val nextGen = dataGenerationLocked() + 1L
        inTxLocked {
            if (purge) {
                wipeLocalDataLocked()
                if (prev.isNotEmpty()) deleteMetaLocked(cursorKey(prev))
                setMetaLocked("prefs_seq", "0")
            }
            setMetaLocked("prefs_remote_state", "{}")
            setMetaLocked("prefs_state_rev", "0")
            setMetaLocked("data_generation", nextGen.toString())
            setMetaLocked("desktop.scope.v1", scope)
            val clear = getClearLocked(scope)
            val target = clear?.prefsTarget?.takeIf { it > 0L } ?: 0L
            setMetaLocked("prefs_pending_clear_epoch", target.toString())
            setMetaLocked("prefs_erase_epoch", target.toString())
            setMetaLocked("desktop.cleanup_gen", nextGen.toString())
        }
        true
    }

    internal fun cleanupGeneration(): Long = locked { metaLongLocked("desktop.cleanup_gen", 0L).coerceAtLeast(0L) }

    /** Compare-and-clear: clears the cleanup marker only if it still equals [gen]. */
    internal fun finishCleanup(gen: Long): Boolean = locked {
        if (gen <= 0L) return@locked false
        updateLocked("DELETE FROM meta WHERE key = 'desktop.cleanup_gen' AND value = ?", gen.toString()) > 0
    }

    internal fun pending(scope: String): PendingClear? = locked { if (scope.isEmpty()) null else getClearLocked(scope) }

    internal fun hasPendingElsewhere(scope: String): Boolean = locked {
        if (metaLongLocked("desktop.legacy_pending_epoch", 0L) > 0L) return@locked true
        val count = queryLongLocked("SELECT COUNT(*) FROM desktop_clear WHERE scope <> ?", listOf(scope)) ?: 0L
        count > 0L
    }

    internal fun confirmAnalytics(p: PendingClear): Boolean = locked {
        if (!p.analyticsPending || p.eraseGen <= 0L) return@locked false
        val row = getClearLocked(p.scope) ?: return@locked false
        if (row.eraseGen != p.eraseGen || !row.analyticsPending) return@locked false
        var confirmed = false
        inTxLocked {
            confirmed = confirmAnalyticsRowLocked(p.scope, p.eraseGen)
        }
        confirmed
    }

    internal fun confirmPrefs(p: PendingClear, epoch: Long, rev: Long): Boolean = locked {
        confirmPrefsSharedLocked(p, epoch, rev)
    }

    internal fun cursor(scope: String): Long = locked { cursorLocked(scope) }

    internal fun pendingRows(scope: String, limit: Int): List<OutboxRow> = locked {
        if (limit <= 0) return@locked emptyList()
        val out = ArrayList<OutboxRow>(minOf(limit, 960))
        val currentCursor = cursorLocked(scope)
        var scanSeq = currentCursor
        while (out.size < limit) {
            val remaining = limit - out.size
            val quarantined = ArrayList<Pair<Long, String>>()
            conn.prepareStatement(
                "SELECT o.seq, o.event_id, length(CAST(e.json AS BLOB)) AS json_len, " +
                    "CASE WHEN length(CAST(e.json AS BLOB)) <= $MAX_OUTBOX_EVENT_JSON_BYTES THEN e.json ELSE NULL END AS json " +
                    "FROM desktop_outbox o JOIN events e ON e.event_id = o.event_id " +
                    "WHERE o.scope = ? AND o.seq > ? AND o.quarantine IS NULL ORDER BY o.seq LIMIT ?",
            ).use { ps ->
                setArg(ps, 1, scope)
                setArg(ps, 2, scanSeq)
                setArg(ps, 3, remaining)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val seq = rs.getLong(1)
                        scanSeq = maxOf(scanSeq, seq)
                        val eventId = rs.getString(2)
                        val jsonBytes = rs.getLong(3)
                        if (jsonBytes > MAX_OUTBOX_EVENT_JSON_BYTES) {
                            quarantined.add(seq to "oversize")
                            continue
                        }
                        val raw = rs.getString(4)
                        val valid = raw != null && runCatching {
                            val parsed = json.decodeFromString(AnalyticsEvent.serializer(), raw)
                            parsed.eventId.isNotEmpty() && parsed.type.isNotEmpty() && parsed.eventId == eventId
                        }.getOrDefault(false)
                        if (!valid) {
                            quarantined.add(seq to "invalid")
                            continue
                        }
                        out.add(OutboxRow(seq, eventId, raw))
                        if (out.size >= limit) break
                    }
                }
            }
            if (quarantined.isEmpty()) break
            inTxLocked {
                for ((seq, reason) in quarantined) {
                    updateLocked(
                        "UPDATE desktop_outbox SET quarantine = ? WHERE scope = ? AND seq = ? AND quarantine IS NULL",
                        reason, scope, seq,
                    )
                }
            }
        }
        out
    }

    internal fun ackThrough(scope: String, gen: Long, seq: Long): Boolean = locked {
        if (scope.isEmpty() || seq <= 0L) return@locked false
        if (metaLongLocked("prefs_pending_clear_epoch", 0L) > 0L) return@locked false
        var acked = false
        inTxLocked {
            if (activeScopeLocked() != scope) return@inTxLocked
            if (dataGenerationLocked() != gen) return@inTxLocked
            if (getMetaLocked("history_enabled", "1") != "1") return@inTxLocked
            if (getClearLocked(scope) != null) return@inTxLocked
            val currentCursor = cursorLocked(scope)
            if (seq <= currentCursor) return@inTxLocked
            val matching = queryLongLocked(
                "SELECT COUNT(*) FROM desktop_outbox WHERE scope = ? AND seq = ? AND quarantine IS NULL",
                listOf(scope, seq),
            ) ?: 0L
            if (matching != 1L) return@inTxLocked
            val nextCursor = maxOf(currentCursor, seq)
            setMetaLocked(cursorKey(scope), nextCursor.toString())
            updateLocked(
                "DELETE FROM desktop_outbox WHERE scope = ? AND seq <= ? AND quarantine IS NULL",
                scope, seq,
            )
            acked = true
        }
        acked
    }

    internal fun quarantine(scope: String, gen: Long, seq: Long, reason: String): Boolean = locked {
        if (scope.isEmpty() || seq <= 0L || reason.isBlank()) return@locked false
        if (metaLongLocked("prefs_pending_clear_epoch", 0L) > 0L) return@locked false
        var done = false
        inTxLocked {
            if (activeScopeLocked() != scope) return@inTxLocked
            if (dataGenerationLocked() != gen) return@inTxLocked
            if (getMetaLocked("history_enabled", "1") != "1") return@inTxLocked
            if (getClearLocked(scope) != null) return@inTxLocked
            val currentCursor = cursorLocked(scope)
            val matching = queryLongLocked(
                "SELECT COUNT(*) FROM desktop_outbox WHERE scope = ? AND seq = ? AND quarantine IS NULL AND seq > ?",
                listOf(scope, seq, currentCursor),
            ) ?: 0L
            if (matching != 1L) return@inTxLocked
            done = updateLocked(
                "UPDATE desktop_outbox SET quarantine = ? WHERE scope = ? AND seq = ? AND quarantine IS NULL",
                reason, scope, seq,
            ) == 1
        }
        done
    }

    private fun confirmPrefsSharedLocked(p: PendingClear, epoch: Long, rev: Long): Boolean {
        if (p.prefsTarget <= 0L || epoch < 0L || rev < 0L) return false
        if (epoch < p.prefsTarget) return false // older epoch than target
        val row = getClearLocked(p.scope) ?: return false
        if (row.eraseGen != p.eraseGen || row.prefsTarget != p.prefsTarget || row.prefsTarget <= 0L) return false
        val active = activeScopeLocked()
        val isActive = active.isNotEmpty() && active == p.scope
        val localEpoch = metaLongLocked("prefs_erase_epoch", 0L)
        val localRev = metaLongLocked("prefs_state_rev", 0L)
        if (isActive) {
            if (epoch < localEpoch) return false
            if (epoch == localEpoch && rev > 0L && rev < localRev) return false
        }
        var confirmed = false
        inTxLocked {
            if (isActive) {
                if (epoch > localEpoch) {
                    remoteWipeDataLocked(active)
                    setMetaLocked("prefs_erase_epoch", epoch.toString())
                    setMetaLocked("prefs_state_rev", if (rev > 0L) rev.toString() else "0")
                } else if (rev > 0L) {
                    setMetaLocked("prefs_state_rev", rev.toString())
                }
                confirmed = confirmPrefsRowLocked(p.scope, p.eraseGen, p.prefsTarget)
                if (confirmed) setMetaLocked("prefs_pending_clear_epoch", "0")
            } else {
                confirmed = confirmPrefsRowLocked(p.scope, p.eraseGen, p.prefsTarget)
            }
        }
        return confirmed
    }

    private fun confirmPrefsMetaLocked(serverEpoch: Long, serverRev: Long) {
        val pending = metaLongLocked("prefs_pending_clear_epoch", 0L)
        val localEpoch = metaLongLocked("prefs_erase_epoch", 0L)
        val localRev = metaLongLocked("prefs_state_rev", 0L)
        if (pending > 0L && serverEpoch < pending) return
        if (serverEpoch < localEpoch) return
        if (serverEpoch == localEpoch && serverRev > 0L && serverRev < localRev) return
        val active = activeScopeLocked()
        inTxLocked {
            if (serverEpoch > localEpoch) {
                remoteWipeDataLocked(active)
                setMetaLocked("prefs_erase_epoch", serverEpoch.toString())
                setMetaLocked("prefs_state_rev", if (serverRev > 0L) serverRev.toString() else "0")
            } else if (serverRev > 0L) {
                setMetaLocked("prefs_state_rev", serverRev.toString())
            }
            if (pending > 0L && serverEpoch >= pending) setMetaLocked("prefs_pending_clear_epoch", "0")
        }
    }

    override fun confirmPrefsClear(serverEpoch: Long, serverRev: Long) {
        if (serverEpoch < 0L || serverRev < 0L) return
        locked {
            val active = activeScopeLocked()
            val row = if (active.isNotEmpty()) getClearLocked(active) else null
            if (row != null && row.prefsTarget > 0L) {
                confirmPrefsSharedLocked(row, serverEpoch, serverRev)
                return@locked
            }
            confirmPrefsMetaLocked(serverEpoch, serverRev)
        }
    }

    override fun setAccountId(accountId: String?): Boolean = locked {
        // Compatibility only: never used to authorize sync. Active ownership is the persisted scope.
        val aid = accountId?.trim().orEmpty()
        val prev = getMetaLocked("prefs_account_id", "")
        if (prev == aid) return@locked false
        val switched = prev.isNotEmpty() && aid.isNotEmpty() && prev != aid
        inTxLocked {
            if (prev.isNotEmpty() && aid != prev) {
                setMetaLocked("prefs_remote_state", "{}")
                setMetaLocked("prefs_state_rev", "0")
                setMetaLocked("prefs_erase_epoch", "0")
                setMetaLocked("prefs_pending_clear_epoch", "0")
            }
            if (switched) {
                val nextGen = dataGenerationLocked() + 1L
                wipeLocalDataLocked()
                val scope = activeScopeLocked()
                if (scope.isNotEmpty()) deleteMetaLocked(cursorKey(scope))
                setMetaLocked("data_generation", nextGen.toString())
                setMetaLocked("prefs_seq", "0")
                setMetaLocked("desktop.cleanup_gen", nextGen.toString())
            }
            setMetaLocked("prefs_account_id", aid)
        }
        switched
    }

    override fun buildLocalPreferenceBucket(nowUtcMs: Long, deviceId: String): DevicePreferenceBucket =
        locked { buildBucketLocked(nowUtcMs, deviceId, null) }

    internal fun buildUploadBucket(nowUtcMs: Long, deviceId: String, scope: String): DevicePreferenceBucket =
        locked { buildBucketLocked(nowUtcMs, deviceId, scope) }

    private fun buildBucketLocked(nowUtcMs: Long, deviceId: String, scopeFilter: String?): DevicePreferenceBucket {
        val gMap = LinkedHashMap<String, Double>()
        val hMap = LinkedHashMap<String, MutableMap<String, Double>>()
        val mMap = LinkedHashMap<String, MutableMap<String, Double>>()
        val iMap = LinkedHashMap<String, Double>()
        val cutoff = nowUtcMs - (MoodPriorV2.MAX_BUCKET_AGE_DAYS * MoodPriorV2.MS_PER_DAY).toLong()
        val snapMap = HashMap<String, ContextSnapshot>()
        conn.prepareStatement("SELECT snapshot_id, json FROM snapshots WHERE captured_utc_ms >= ?").use { ps ->
            setArg(ps, 1, cutoff)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    runCatching { json.decodeFromString(ContextSnapshot.serializer(), rs.getString(2)) }.getOrNull()?.let {
                        snapMap[rs.getString(1)] = it
                    }
                }
            }
        }
        val choiceFilter = if (scopeFilter == null) "" else
            " AND EXISTS(SELECT 1 FROM desktop_bucket_source s WHERE s.scope = ? AND s.kind = 'choice' AND s.id = choices.choice_id)"
        conn.prepareStatement(
            "SELECT json FROM choices WHERE status = 'QUALIFIED' AND effective_weight > 0 AND created_utc_ms >= ?$choiceFilter",
        ).use { ps ->
            setArg(ps, 1, cutoff)
            if (scopeFilter != null) setArg(ps, 2, scopeFilter)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val ch = runCatching { json.decodeFromString(ChoiceRecord.serializer(), rs.getString(1)) }.getOrNull() ?: continue
                    if (ch.origin == ChoiceOrigin.PC_REMOTE) continue
                    val key = ch.moodCategoryId?.let(HomeFilterRanker::canonicalMoodKey) ?: continue
                    if (key !in MoodPriorV2.MOOD_KEYS) continue
                    val age = (nowUtcMs - ch.createdUtcMs).coerceAtLeast(0L).toDouble()
                    gMap[key] = (gMap[key] ?: 0.0) + ch.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_GLOBAL_DAYS)
                    val snap = ch.snapshotId?.let { snapMap[it] }
                    val cal = if (snap != null) null else localCalendarOf(ch.createdUtcMs, 0)
                    val hour = snap?.localHour ?: cal!!.localHour
                    val isWe = snap?.isWeekend ?: cal!!.isWeekend
                    val month = snap?.month ?: cal!!.month
                    val hKey = "${if (isWe) "we" else "wd"}:$hour"
                    val hSub = hMap.getOrPut(hKey) { LinkedHashMap() }
                    hSub[key] = (hSub[key] ?: 0.0) + ch.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_HOUR_DAYS)
                    val mSub = mMap.getOrPut(month.toString()) { LinkedHashMap() }
                    mSub[key] = (mSub[key] ?: 0.0) + ch.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_MONTH_DAYS)
                }
            }
        }
        val impressionFilter = if (scopeFilter == null) "" else
            " AND EXISTS(SELECT 1 FROM desktop_bucket_source s WHERE s.scope = ? AND s.kind = 'impression' AND s.id = mood_impressions.imp_id)"
        conn.prepareStatement(
            "SELECT category_id, weight, ts_utc_ms FROM mood_impressions WHERE ts_utc_ms >= ?$impressionFilter",
        ).use { ps ->
            setArg(ps, 1, cutoff)
            if (scopeFilter != null) setArg(ps, 2, scopeFilter)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = rs.getString(1) ?: continue
                    if (key !in MoodPriorV2.MOOD_KEYS) continue
                    val w = rs.getDouble(2)
                    val ts = rs.getLong(3)
                    if (!w.isFinite() || w <= 0.0) continue
                    val age = (nowUtcMs - ts).coerceAtLeast(0L).toDouble()
                    iMap[key] = (iMap[key] ?: 0.0) + w * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_IMPRESSION_DAYS)
                }
            }
        }
        return DevicePreferenceBucket(
            schemaVersion = 1,
            seq = getMetaLocked("prefs_seq", "0").toLongOrNull() ?: 0L,
            eraseEpoch = getMetaLocked("prefs_erase_epoch", "0").toLongOrNull() ?: 0L,
            deviceKind = "desktop",
            refUtcMs = maxOf(1L, nowUtcMs),
            global = gMap,
            hours = hMap,
            months = mMap,
            impressions = iMap,
        )
    }

    override fun applyRemotePreferenceState(state: AccountPreferenceState): Boolean = locked {
        if (state.eraseEpoch < 0L || state.stateRev < 0L) return@locked false
        val active = activeScopeLocked()
        val row = if (active.isNotEmpty()) getClearLocked(active) else null
        val pendingMeta = metaLongLocked("prefs_pending_clear_epoch", 0L)
        val pendingTarget = when {
            row != null -> row.prefsTarget.coerceAtLeast(0L)
            active.isEmpty() -> pendingMeta
            else -> 0L
        }
        val localEpoch = metaLongLocked("prefs_erase_epoch", 0L)
        val localRev = metaLongLocked("prefs_state_rev", 0L)
        if (pendingTarget > 0L && state.eraseEpoch < pendingTarget) return@locked false
        if (state.eraseEpoch < localEpoch) return@locked false
        if (state.eraseEpoch == localEpoch && state.stateRev > 0L && state.stateRev < localRev) return@locked false
        val ser = MapSerializer(String.serializer(), DevicePreferenceBucket.serializer())
        var wiped = false
        inTxLocked {
            if (state.eraseEpoch > localEpoch) {
                remoteWipeDataLocked(active)
                setMetaLocked("prefs_erase_epoch", state.eraseEpoch.toString())
                setMetaLocked("prefs_state_rev", if (state.stateRev > 0L) state.stateRev.toString() else "0")
                wiped = true
                if (pendingTarget > 0L && state.eraseEpoch >= pendingTarget) {
                    if (row != null) confirmPrefsRowLocked(active, row.eraseGen, row.prefsTarget)
                    setMetaLocked("prefs_pending_clear_epoch", "0")
                }
            } else {
                if (pendingTarget > 0L && state.eraseEpoch >= pendingTarget) {
                    if (row != null) confirmPrefsRowLocked(active, row.eraseGen, row.prefsTarget)
                    setMetaLocked("prefs_pending_clear_epoch", "0")
                }
                if (state.stateRev > 0L) setMetaLocked("prefs_state_rev", state.stateRev.toString())
            }
            setMetaLocked("prefs_remote_state", json.encodeToString(ser, state.devices))
        }
        wiped
    }

    override fun mergedPreferenceBuckets(nowUtcMs: Long, ownDeviceId: String): Map<String, DevicePreferenceBucket> = locked {
        val localEpoch = getMetaLocked("prefs_erase_epoch", "0").toLongOrNull() ?: 0L
        val ser = MapSerializer(String.serializer(), DevicePreferenceBucket.serializer())
        val remote = runCatching {
            json.decodeFromString(ser, getMetaLocked("prefs_remote_state", "{}"))
        }.getOrDefault(emptyMap())
        val out = LinkedHashMap<String, DevicePreferenceBucket>()
        for ((did, b) in remote) {
            if (did == ownDeviceId || b.eraseEpoch < localEpoch) continue
            out[did] = b
        }
        val local = buildBucketLocked(nowUtcMs, ownDeviceId, null)
        if (local.global.isNotEmpty() || local.impressions.isNotEmpty()) {
            out[ownDeviceId] = local
        }
        out
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            usableState = false
            if (connClosed) return
            connClosed = true
            runCatching { conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") } }
            runCatching { conn.close() }
        }
    }

    companion object {
        const val DB_NAME = "personalization.db"
        const val DB_VERSION = 3
    }
}
