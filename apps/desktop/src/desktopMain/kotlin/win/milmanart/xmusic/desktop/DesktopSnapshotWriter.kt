package win.milmanart.xmusic.desktop

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.FeatureSchemaV2
import win.milmanart.xmusic.personalization.MoodImpressionRecord
import win.milmanart.xmusic.personalization.PredictionRecord
import win.milmanart.xmusic.personalization.ThemeClass
import win.milmanart.xmusic.personalization.TrackAudioFeatureRecord
import win.milmanart.xmusic.personalization.TrackCorrectionRecord
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.personalization.TrackMoodRecord
import win.milmanart.xmusic.personalization.TrainingExample
import java.io.OutputStream
import java.nio.file.Path
import java.sql.Connection

/**
 * Bounded streaming snapshot export for `store.exportEncrypted`.
 *
 * Uses the same dedicated read-only JDBC snapshot as `exportEventsJsonl` (separate connection, `query_only=ON`,
 * `busy_timeout=3000`, explicit read transaction). Emits the v1 JSON header and all ten arrays in
 * [win.milmanart.xmusic.personalization.AnalyticsSnapshot] field order, one row at a time. Raw JSON field byte
 * lengths are checked against the remaining plain budget before hydration; malformed rows throw instead of being
 * silently omitted. No `exportSnapshot` or whole-JSON string is built on this production path.
 */
internal object DesktopSnapshotWriter {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun exportEncrypted(dbFile: Path, nowUtcMs: Long, password: CharArray): ByteArray =
        DesktopReadSnapshot.withReadOnly(dbFile) { conn ->
            DesktopBackupCrypto.encryptStream(password) { out ->
                streamSnapshot(conn, nowUtcMs, out)
            }
        }

    private fun streamSnapshot(conn: Connection, nowUtcMs: Long, out: OutputStream) {
        val w = BudgetedJsonWriter(out)
        val generation = readDataGeneration(conn)
        w.utf8("{\"formatVersion\":1,\"exportedAtUtcMs\":")
        w.utf8(nowUtcMs.toString())
        w.utf8(",\"schemaHash\":")
        w.utf8(json.encodeToString(String.serializer(), FeatureSchemaV2.SCHEMA_HASH))
        w.utf8(",\"dataGeneration\":")
        w.utf8(generation.toString())
        w.utf8(",")
        writeJsonArray(w, conn, "snapshots", "SELECT length(CAST(json AS BLOB)), json FROM snapshots", ContextSnapshot.serializer())
        w.utf8(",")
        writeJsonArray(w, conn, "predictions", "SELECT length(CAST(json AS BLOB)), json FROM predictions", PredictionRecord.serializer())
        w.utf8(",")
        writeJsonArray(w, conn, "choices", "SELECT length(CAST(json AS BLOB)), json FROM choices", ChoiceRecord.serializer())
        w.utf8(",")
        writeJsonArray(w, conn, "events", "SELECT length(CAST(json AS BLOB)), json FROM events", AnalyticsEvent.serializer())
        w.utf8(",")
        writeJsonArray(w, conn, "trainingExamples", "SELECT length(CAST(json AS BLOB)), json FROM training_examples", TrainingExample.serializer())
        w.utf8(",")
        writeCuratedLabels(w, conn)
        w.utf8(",")
        writeJsonArray(w, conn, "audioFeatures", "SELECT length(CAST(json AS BLOB)), json FROM track_audio_features", TrackAudioFeatureRecord.serializer())
        w.utf8(",")
        writeJsonArray(w, conn, "trackMoods", "SELECT length(CAST(json AS BLOB)), json FROM track_mood", TrackMoodRecord.serializer())
        w.utf8(",")
        writeCorrections(w, conn)
        w.utf8(",")
        writeMoodImpressions(w, conn)
        w.utf8("}")
    }

    private fun readDataGeneration(conn: Connection): Long =
        conn.prepareStatement("SELECT value FROM meta WHERE key = 'data_generation'").use { ps ->
            ps.executeQuery().use { rs ->
                if (rs.next()) rs.getString(1)?.toLongOrNull() ?: 1L else 1L
            }
        }

    private fun <T> writeJsonArray(
        w: BudgetedJsonWriter,
        conn: Connection,
        name: String,
        sql: String,
        serializer: KSerializer<T>,
    ) {
        w.utf8("\"$name\":[")
        var first = true
        conn.prepareStatement(sql).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    if (!first) w.utf8(",")
                    first = false
                    val rawBytes = rs.getLong(1)
                    if (rawBytes > w.remaining()) throw BackupTooLargeException("snapshot exceeds size limit")
                    val raw = rs.getString(2)
                    // Malformed JSON throws instead of being silently omitted.
                    val value = json.decodeFromString(serializer, raw)
                    val encoded = json.encodeToString(serializer, value)
                    w.utf8(encoded)
                }
            }
        }
        w.utf8("]")
    }

    private fun writeCuratedLabels(w: BudgetedJsonWriter, conn: Connection) {
        w.utf8("\"curatedLabels\":[")
        var first = true
        conn.prepareStatement(
            "SELECT provider, track_id, mood_category_id, playlist_id, taxonomy_version, theme, confidence, first_seen, last_seen, " +
                "length(CAST(provider AS BLOB)) + length(CAST(track_id AS BLOB)) + length(CAST(mood_category_id AS BLOB)) + " +
                "length(CAST(playlist_id AS BLOB)) + length(CAST(taxonomy_version AS BLOB)) + length(CAST(theme AS BLOB)) AS raw_len " +
                "FROM track_curated",
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    if (!first) w.utf8(",")
                    first = false
                    if (rs.getLong(10) > w.remaining()) throw BackupTooLargeException("snapshot exceeds size limit")
                    val value = TrackCuratedLabel(
                        rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5),
                        runCatching { ThemeClass.valueOf(rs.getString(6)) }.getOrDefault(ThemeClass.NEUTRAL),
                        rs.getDouble(7), rs.getLong(8), rs.getLong(9),
                    )
                    w.utf8(json.encodeToString(TrackCuratedLabel.serializer(), value))
                }
            }
        }
        w.utf8("]")
    }

    private fun writeCorrections(w: BudgetedJsonWriter, conn: Connection) {
        w.utf8("\"corrections\":[")
        var first = true
        conn.prepareStatement(
            "SELECT correction_id, provider, track_id, theme, created_utc_ms, superseded_id, " +
                "length(CAST(correction_id AS BLOB)) + length(CAST(provider AS BLOB)) + length(CAST(track_id AS BLOB)) + " +
                "length(CAST(theme AS BLOB)) + length(CAST(COALESCE(superseded_id, '') AS BLOB)) AS raw_len " +
                "FROM track_corrections",
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    if (!first) w.utf8(",")
                    first = false
                    if (rs.getLong(7) > w.remaining()) throw BackupTooLargeException("snapshot exceeds size limit")
                    val value = TrackCorrectionRecord(
                        rs.getString(1), rs.getString(2), rs.getString(3),
                        runCatching { ThemeClass.valueOf(rs.getString(4)) }.getOrDefault(ThemeClass.NEUTRAL),
                        rs.getLong(5), rs.getString(6),
                    )
                    w.utf8(json.encodeToString(TrackCorrectionRecord.serializer(), value))
                }
            }
        }
        w.utf8("]")
    }

    private fun writeMoodImpressions(w: BudgetedJsonWriter, conn: Connection) {
        w.utf8("\"moodImpressions\":[")
        var first = true
        conn.prepareStatement(
            "SELECT imp_id, category_id, weight, ts_utc_ms, " +
                "length(CAST(imp_id AS BLOB)) + length(CAST(category_id AS BLOB)) AS raw_len " +
                "FROM mood_impressions",
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    if (!first) w.utf8(",")
                    first = false
                    if (rs.getLong(5) > w.remaining()) throw BackupTooLargeException("snapshot exceeds size limit")
                    val value = MoodImpressionRecord(rs.getString(1), rs.getString(2), rs.getDouble(3), rs.getLong(4))
                    w.utf8(json.encodeToString(MoodImpressionRecord.serializer(), value))
                }
            }
        }
        w.utf8("]")
    }

    /** Counts UTF-8 bytes before they reach the crypto plain limiter and aborts before exceeding the plain limit. */
    private class BudgetedJsonWriter(private val out: OutputStream) {
        private var written = 0L

        fun remaining(): Long = DesktopBackupCrypto.MAX_UNCOMPRESSED_BYTES - written

        fun utf8(text: String) {
            val bytes = text.toByteArray(Charsets.UTF_8)
            if (written + bytes.size > DesktopBackupCrypto.MAX_UNCOMPRESSED_BYTES) {
                throw BackupTooLargeException("snapshot exceeds size limit")
            }
            out.write(bytes)
            written += bytes.size
        }
    }
}
