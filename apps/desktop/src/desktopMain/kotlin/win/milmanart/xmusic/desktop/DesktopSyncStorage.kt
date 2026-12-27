package win.milmanart.xmusic.desktop

import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.Base64

/**
 * W2 cross-package contracts for durable desktop ownership, ordered outbox and bounded readers.
 *
 * Scope string format (ownership decisions): `v1.<b64(endpointId)>.<b64(accountId)>.<b64(deviceId)>` where each id
 * is UTF-8 URL-safe Base64 without padding. IDs are exact and nonblank; no trimming or case folding is applied.
 * An empty scope means local only.
 */
internal data class DesktopScopeParts(
    val endpointId: String,
    val accountId: String,
    val deviceId: String,
)

internal object DesktopScope {
    const val PREFIX = "v1"
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    private val decoder = Base64.getUrlDecoder()

    private fun encodePart(value: String): String =
        encoder.encodeToString(value.toByteArray(Charsets.UTF_8))

    /** Returns null unless all three exact identifiers are nonblank. Never trims or normalizes. */
    fun encode(endpointId: String?, accountId: String?, deviceId: String?): String? {
        if (endpointId == null || accountId == null || deviceId == null) return null
        if (endpointId.isBlank() || accountId.isBlank() || deviceId.isBlank()) return null
        return "$PREFIX.${encodePart(endpointId)}.${encodePart(accountId)}.${encodePart(deviceId)}"
    }

    fun decode(scope: String?): DesktopScopeParts? {
        if (scope == null) return null
        val parts = scope.split('.')
        if (parts.size != 4 || parts[0] != PREFIX) return null
        val decoded = ArrayList<String>(3)
        for (i in 1..3) {
            val segment = parts[i]
            if (segment.isEmpty()) return null
            val text = try {
                String(decoder.decode(segment), Charsets.UTF_8)
            } catch (_: Throwable) {
                return null
            }
            if (text.isBlank()) return null
            // Reject non-canonical Base64 (padding, standard alphabet, invalid UTF-8 replacement bytes and so on).
            if (encodePart(text) != segment) return null
            decoded.add(text)
        }
        return DesktopScopeParts(decoded[0], decoded[1], decoded[2])
    }

    fun isValid(scope: String?): Boolean = decode(scope) != null

    fun accountId(scope: String?): String? = decode(scope)?.accountId
}

internal fun desktopScope(endpointId: String?, accountId: String?, deviceId: String?): String? =
    DesktopScope.encode(endpointId, accountId, deviceId)

internal fun decodeDesktopScope(scope: String?): DesktopScopeParts? = DesktopScope.decode(scope)

internal fun isValidDesktopScope(scope: String?): Boolean = DesktopScope.isValid(scope)

/** One ordered analytics outbox entry; [json] is the original serializer JSON retained for upload. */
internal data class OutboxRow(
    val seq: Long,
    val eventId: String,
    val json: String,
)

/** Durable per-scope deletion intent. A row exists only while [prefsTarget] > 0 or [analyticsPending] is true. */
internal data class PendingClear(
    val scope: String,
    val prefsTarget: Long,
    val analyticsPending: Boolean,
    val eraseGen: Long,
)

internal const val MAX_OUTBOX_EVENT_JSON_BYTES = 149_999

/**
 * Opens a dedicated read-only JDBC connection to the store file with `PRAGMA query_only=ON`, `busy_timeout=3000`
 * and an explicit read transaction (JDBC auto-commit disabled, committed on success, rolled back on failure).
 * The connection is always closed before returning/throwing. Caller holds no store monitor around sink calls.
 */
internal object DesktopReadSnapshot {
    fun <T> withReadOnly(dbFile: Path, block: (Connection) -> T): T {
        runCatching { Class.forName("org.sqlite.JDBC") }
        var conn: Connection? = null
        var primary: Throwable? = null
        try {
            val c = DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}")
            conn = c
            c.createStatement().use { st ->
                st.execute("PRAGMA query_only=ON")
                st.execute("PRAGMA busy_timeout=3000")
            }
            c.autoCommit = false
            val result = block(c)
            c.commit()
            return result
        } catch (t: Throwable) {
            primary = t
            throw t
        } finally {
            val c = conn
            if (c != null) {
                if (primary != null) {
                    runCatching { if (!c.autoCommit) c.rollback() }.onFailure { primary.addSuppressed(it) }
                    runCatching { c.close() }.onFailure { primary.addSuppressed(it) }
                } else {
                    runCatching { c.close() }.getOrElse { throw it }
                }
            }
        }
    }
}
