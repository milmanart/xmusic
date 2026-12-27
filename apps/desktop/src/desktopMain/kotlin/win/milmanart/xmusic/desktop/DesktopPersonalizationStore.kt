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
class DesktopPersonalizationStore(
    val dbFile: Path,
) : PersonalizationStore, AutoCloseable {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val lock = Any()
    private val conn: Connection
    @Volatile private var closed = false

    init {
        val parent = dbFile.toAbsolutePath().parent
        if (parent != null) Files.createDirectories(parent)
        runCatching { Class.forName("org.sqlite.JDBC") }
        conn = DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}")
        synchronized(lock) {
            conn.createStatement().use { st ->
                st.execute("PRAGMA journal_mode=WAL")
                st.execute("PRAGMA synchronous=NORMAL")
                st.execute("PRAGMA busy_timeout=3000")
                st.execute("PRAGMA foreign_keys=OFF")
            }
            migrateLocked()
        }
    }

    private fun migrateLocked() {
        val version = queryLongLocked("PRAGMA user_version", emptyList()) ?: 0L
        if (version == 0L) {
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
                st.execute("PRAGMA user_version=2")
            }
        } else if (version < 2L) {
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE IF NOT EXISTS mood_impressions (imp_id TEXT PRIMARY KEY, category_id TEXT NOT NULL, weight REAL NOT NULL, ts_utc_ms INTEGER NOT NULL)")
                st.execute("CREATE INDEX IF NOT EXISTS idx_mood_imp_ts ON mood_impressions(ts_utc_ms)")
                st.execute("PRAGMA user_version=2")
            }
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

    private fun <T> inTxLocked(block: () -> T): T {
        val previous = conn.autoCommit
        conn.autoCommit = false
        try {
            val result = block()
            conn.commit()
            return result
        } catch (t: Throwable) {
            runCatching { conn.rollback() }
            throw t
        } finally {
            runCatching { conn.autoCommit = previous }
        }
    }

    private inline fun <T> locked(block: () -> T): T = synchronized(lock) {
        check(!closed) { "personalization store is closed" }
        block()
    }

    private fun getMetaLocked(key: String, default: String): String =
        queryStringsLocked("SELECT value FROM meta WHERE key = ?", listOf(key)).firstOrNull() ?: default

    private fun setMetaLocked(key: String, value: String) {
        updateLocked("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)", key, value)
    }

    private fun dataGenerationLocked(): Long = getMetaLocked("data_generation", "1").toLongOrNull() ?: 1L

    private fun canWriteLocked(expectedGen: Long?): Boolean {
        if (getMetaLocked("history_enabled", "1") != "1") return false
        if (expectedGen != null && expectedGen != dataGenerationLocked()) return false
        return true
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
        val next = dataGenerationLocked() + 1L
        val nextEpoch = (getMetaLocked("prefs_erase_epoch", "0").toLongOrNull() ?: 0L) + 1L
        inTxLocked {
            for (table in listOf(
                "sessions", "snapshots", "predictions", "choices", "events",
                "training_examples", "track_curated", "track_audio_features", "track_mood", "track_corrections",
                "mood_impressions",
            )) {
                updateLocked("DELETE FROM $table")
            }
            setMetaLocked("data_generation", next.toString())
            setMetaLocked("prefs_seq", "0")
            setMetaLocked("prefs_erase_epoch", nextEpoch.toString())
            setMetaLocked("prefs_pending_clear_epoch", nextEpoch.toString())
            setMetaLocked("prefs_state_rev", "0")
            setMetaLocked("prefs_remote_state", "{}")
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
            if (!canWriteLocked(expectedGeneration)) return
            val w = choice.copy(dataGeneration = dataGenerationLocked())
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
            if (!canWriteLocked(expectedGeneration)) return
            val w = event.copy(dataGeneration = dataGenerationLocked())
            updateLocked(
                "INSERT OR IGNORE INTO events(event_id, choice_id, prediction_id, created_utc_ms, type, json) VALUES(?, ?, ?, ?, ?, ?)",
                w.eventId, w.choiceId, w.predictionId, w.createdUtcMs, w.type,
                json.encodeToString(AnalyticsEvent.serializer(), w),
            )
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

    /** Streams every stored event as one JSON object per line without loading the whole table into memory. */
    fun exportEventsJsonl(out: OutputStream): Int = locked {
        var count = 0
        conn.prepareStatement("SELECT json FROM events ORDER BY created_utc_ms ASC, rowid ASC").use { ps ->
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
            updateLocked("DELETE FROM events WHERE created_utc_ms < ?", rawCut)
            updateLocked("DELETE FROM training_examples WHERE created_utc_ms < ?", exCut)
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
        if (!canWriteLocked(null) || canonicalKey == "podcasts" || canonicalKey !in MoodPriorV2.MOOD_KEYS) return false
        val inserted = updateLocked(
            "INSERT OR IGNORE INTO mood_impressions(imp_id, category_id, weight, ts_utc_ms) VALUES(?, ?, ?, ?)",
            "${sessionId.take(80)}|$canonicalKey", canonicalKey, 1.0, tsUtcMs,
        ) > 0
        if (inserted) {
            val curSeq = getMetaLocked("prefs_seq", "0").toLongOrNull() ?: 0L
            setMetaLocked("prefs_seq", (curSeq + 1L).toString())
        }
        inserted
    }

    override fun prefsEraseEpoch(): Long = locked { getMetaLocked("prefs_erase_epoch", "0").toLongOrNull() ?: 0L }
    override fun prefsSeq(): Long = locked { getMetaLocked("prefs_seq", "0").toLongOrNull() ?: 0L }
    override fun pendingClearEpoch(): Long = locked { getMetaLocked("prefs_pending_clear_epoch", "0").toLongOrNull() ?: 0L }

    override fun confirmPrefsClear(serverEpoch: Long, serverRev: Long) {
        locked {
            val pending = getMetaLocked("prefs_pending_clear_epoch", "0").toLongOrNull() ?: 0L
            val localEpoch = getMetaLocked("prefs_erase_epoch", "0").toLongOrNull() ?: 0L
            if (serverEpoch >= pending && pending > 0L) setMetaLocked("prefs_pending_clear_epoch", "0")
            if (serverEpoch > localEpoch) setMetaLocked("prefs_erase_epoch", serverEpoch.toString())
            if (serverRev > 0L && serverEpoch >= localEpoch) setMetaLocked("prefs_state_rev", serverRev.toString())
        }
    }

    override fun setAccountId(accountId: String?): Boolean = locked {
        val aid = accountId?.trim().orEmpty()
        val prev = getMetaLocked("prefs_account_id", "")
        if (prev == aid) return false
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
                for (table in listOf("sessions", "snapshots", "predictions", "choices", "events", "training_examples", "mood_impressions")) {
                    updateLocked("DELETE FROM $table")
                }
                setMetaLocked("data_generation", nextGen.toString())
                setMetaLocked("prefs_seq", "0")
            }
            setMetaLocked("prefs_account_id", aid)
        }
        switched
    }

    override fun buildLocalPreferenceBucket(nowUtcMs: Long, deviceId: String): DevicePreferenceBucket = locked {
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
        conn.prepareStatement("SELECT json FROM choices WHERE status = 'QUALIFIED' AND effective_weight > 0 AND created_utc_ms >= ?").use { ps ->
            setArg(ps, 1, cutoff)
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
        conn.prepareStatement("SELECT category_id, weight, ts_utc_ms FROM mood_impressions WHERE ts_utc_ms >= ?").use { ps ->
            setArg(ps, 1, cutoff)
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
        DevicePreferenceBucket(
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
        val pendingClear = getMetaLocked("prefs_pending_clear_epoch", "0").toLongOrNull() ?: 0L
        if (pendingClear > 0L && state.eraseEpoch < pendingClear) return false
        val localEpoch = getMetaLocked("prefs_erase_epoch", "0").toLongOrNull() ?: 0L
        val localRev = getMetaLocked("prefs_state_rev", "0").toLongOrNull() ?: 0L
        if (state.eraseEpoch < localEpoch) return false
        if (state.eraseEpoch == localEpoch && state.stateRev > 0L && state.stateRev < localRev) return false
        var wiped = false
        inTxLocked {
            if (state.eraseEpoch > localEpoch) {
                val nextGen = dataGenerationLocked() + 1L
                for (table in listOf("sessions", "snapshots", "predictions", "choices", "events", "training_examples", "mood_impressions")) {
                    updateLocked("DELETE FROM $table")
                }
                setMetaLocked("data_generation", nextGen.toString())
                setMetaLocked("prefs_seq", "0")
                setMetaLocked("prefs_erase_epoch", state.eraseEpoch.toString())
                if (state.eraseEpoch >= pendingClear) setMetaLocked("prefs_pending_clear_epoch", "0")
                wiped = true
            }
            val ser = MapSerializer(String.serializer(), DevicePreferenceBucket.serializer())
            setMetaLocked("prefs_remote_state", json.encodeToString(ser, state.devices))
            if (state.stateRev > 0L) setMetaLocked("prefs_state_rev", state.stateRev.toString())
            else if (wiped) setMetaLocked("prefs_state_rev", "0")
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
        val local = buildLocalPreferenceBucket(nowUtcMs, ownDeviceId)
        if (local.global.isNotEmpty() || local.impressions.isNotEmpty()) {
            out[ownDeviceId] = local
        }
        out
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { conn.createStatement().use { it.execute("PRAGMA wal_checkpoint(TRUNCATE)") } }
            runCatching { conn.close() }
        }
    }

    companion object {
        const val DB_NAME = "personalization.db"
        const val DB_VERSION = 2
    }
}
