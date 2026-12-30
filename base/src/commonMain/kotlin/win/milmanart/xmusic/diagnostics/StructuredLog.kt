package win.milmanart.xmusic.diagnostics

import kotlinx.serialization.Serializable
import win.milmanart.xmusic.platformLocked
import kotlin.random.Random

@Serializable
enum class DiagCode {
    PLAY_RESOLVE_FAIL,
    PLAY_STREAM_ERR,
    FOCUS_FALLBACK,
    FOCUS_TIMEOUT,
    FOCUS_PIN_INVALIDATED,
    CONNECT_FLAP,
    OFFLOAD_FAIL,
    UNCAUGHT_COROUTINE,
    UNCAUGHT_EXCEPTION,
    APP_EXIT_INFO,
    PERSONALIZATION_ERR,
    BACKUP_ERR,
    AUDIOMOOD_ERR,
}

@Serializable
enum class DiagSeverity { INFO, WARN, ERROR, FATAL }

@Serializable
data class DiagEvent(
    val monoMs: Long,
    val utcMs: Long,
    val sessionId: String,
    val code: DiagCode,
    val severity: DiagSeverity,
    val params: Map<String, String> = emptyMap(),
)

/**
 * Typed, allowlisted, redacted ring buffer for local diagnostics (zero ML, zero network auto-send).
 * Never stores track titles, raw URLs, cookies, auth headers, emails, or user paths.
 */
object StructuredLog {
    private const val MAX_EVENTS = 128
    private val ALLOWLIST = setOf(
        "area", "cls", "frame", "reason", "backend", "stage", "status",
        "http", "ms", "count", "pin", "old_pin", "exit_reason", "thermal",
        "battery_saver", "schema", "gen",
    )
    private val SECRET_RE = Regex(
        """(?i)(client_secret|secret|cookie|authorization|sapisid|bearer|token|sig|key|password|nonce)[=:\s]+[^\s,;]+""",
    )
    private val URL_QUERY_RE = Regex("""(https?://[^\s?#]+)\?[^\s#]+""")
    private val EMAIL_RE = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val PATH_RE = Regex("""(/data/user/\d+/[^\s]+|/Users/[^\s]+|[A-Za-z]:\\Users\\[^\s]+)""")

    val sessionId: String = "ds_${Random.nextLong(100_000_000L, 999_999_999L).toString(36)}"
    private val lock = Any()
    private fun <T> locked(block: () -> T): T = platformLocked(lock, block)
    private val ring = ArrayDeque<DiagEvent>()
    var persistHook: ((DiagEvent) -> Unit)? = null
        get() = locked { field }
        set(value) {
            locked { field = value }
        }

    fun redact(raw: String): String = raw
        .lineSequence().joinToString(" ")
        .replace(URL_QUERY_RE, "$1?[redacted]")
        .replace(SECRET_RE, "$1=[redacted]")
        .replace(EMAIL_RE, "[email]")
        .replace(PATH_RE, "[path]")
        .trim()
        .take(240)

    fun record(
        code: DiagCode,
        severity: DiagSeverity = DiagSeverity.WARN,
        params: Map<String, String> = emptyMap(),
        monoMs: Long = 0L,
        utcMs: Long = 0L,
    ): DiagEvent {
        val clean = LinkedHashMap<String, String>()
        for ((k, v) in params) {
            if (k in ALLOWLIST) clean[k] = redact(v)
        }
        val ev = DiagEvent(monoMs, utcMs, sessionId, code, severity, clean)
        val hook = locked {
            addToRingLocked(ev)
            persistHook
        }
        runCatching { hook?.invoke(ev) }
        return ev
    }

    // Callers must hold [lock].
    private fun addToRingLocked(ev: DiagEvent) {
        if (ring.size >= MAX_EVENTS) ring.removeFirst()
        ring.addLast(ev)
    }

    fun recent(limit: Int = 64): List<DiagEvent> = locked {
        ring.takeLast(limit.coerceIn(1, MAX_EVENTS))
    }

    fun clear() = locked {
        ring.clear()
    }

    fun buildManualReport(version: String, device: String, androidApi: Int, extraSection: String = ""): String {
        val (size, events) = locked { ring.size to ring.takeLast(64) }
        return buildString {
            appendLine("xMusic $version | $device | Android API $androidApi")
            appendLine("session=$sessionId | events=$size")
            for (ev in events) {
                val ps = if (ev.params.isEmpty()) "" else " " + ev.params.entries.joinToString(" ") { "${it.key}=${it.value}" }
                appendLine("${ev.utcMs} [${ev.severity}] ${ev.code}$ps")
            }
            if (extraSection.isNotBlank()) {
                appendLine()
                appendLine(redact(extraSection))
            }
        }
    }
}
