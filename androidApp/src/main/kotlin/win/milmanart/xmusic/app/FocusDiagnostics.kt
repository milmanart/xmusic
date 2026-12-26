package win.milmanart.xmusic.app

import java.util.Locale
import kotlin.math.ceil
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.innertube.Prefs

@Serializable
internal data class FocusDiagSummary(
    val backend: String,
    val steadyBlocks: Int,
    val p50Ms: Long,
    val p95Ms: Long,
    val maxMs: Long,
    val lateCount: Int,
    val thermalStatus: Int = -1,
    val batterySaver: Boolean = false,
    val updatedAtMs: Long = 0L,
)

/** Keeps recent local measurements in RAM and persists the latest summary (with thermal/battery context) to Prefs. */
internal class FocusDiagnostics(
    private val blockMs: Long,
    private val prefs: Prefs? = null,
    private val contextProvider: () -> Pair<Int, Boolean> = { -1 to false },
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    private data class Chunk(
        val backend: String,
        val first: Boolean,
        val stftMs: Long,
        val inferenceMs: Long,
        val istftMs: Long,
        val totalMs: Long,
    )

    private val chunks = ArrayDeque<Chunk>()
    private val events = ArrayDeque<String>()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Synchronized
    fun chunk(backend: String, first: Boolean, stft: Long, inference: Long, istft: Long, total: Long) {
        if (chunks.size == 96) chunks.removeFirst()
        chunks.addLast(Chunk(backend, first, stft, inference, istft, total))
        if (!first) persistSummaryLocked(backend)
    }

    private fun persistSummaryLocked(backend: String) {
        val p = prefs ?: return
        val steady = chunks.filter { it.backend == backend && !it.first }
        if (steady.isEmpty()) return
        val totals = steady.map { it.totalMs }.sorted()
        val (thermal, saver) = runCatching(contextProvider).getOrDefault(-1 to false)
        val summary = FocusDiagSummary(
            backend = backend,
            steadyBlocks = steady.size,
            p50Ms = percentile(totals, .5),
            p95Ms = percentile(totals, .95),
            maxMs = totals.last(),
            lateCount = totals.count { it > blockMs },
            thermalStatus = thermal,
            batterySaver = saver,
            updatedAtMs = nowMs(),
        )
        runCatching { p.put(SUMMARY_KEY, json.encodeToString(FocusDiagSummary.serializer(), summary)) }
    }

    fun lastPersistedSummary(): FocusDiagSummary? = prefs?.get(SUMMARY_KEY)?.let { raw ->
        runCatching { json.decodeFromString(FocusDiagSummary.serializer(), raw) }.getOrNull()
    }

    @Synchronized
    fun event(message: String) {
        if (events.size == 64) events.removeFirst()
        events.addLast(message.lineSequence().joinToString(" ").trim().take(512))
    }

    @Synchronized
    fun report(version: String, device: String, androidApi: Int, source: String?): String = buildString {
        appendLine("xMusic $version | $device | Android API $androidApi")
        appendLine("Focus: ${source ?: "выключен"} | аудио на блок: ${blockMs} мс")
        if (chunks.isEmpty()) {
            appendLine("Локальная обработка ещё не завершила ни одного блока.")
            lastPersistedSummary()?.let { s ->
                appendLine("Прошлая сводка: ${s.backend} · ${s.steadyBlocks} блоков · p50/p95/max=${s.p50Ms}/${s.p95Ms}/${s.maxMs} мс · late=${s.lateCount} · thermal=${s.thermalStatus} · saver=${s.batterySaver}")
            }
        }
        for ((backend, samples) in chunks.groupBy { it.backend }) {
            val steady = samples.filterNot { it.first }
            appendLine()
            appendLine("$backend · ${steady.size} блоков после прогрева")
            val first = samples.filter { it.first }.map { it.totalMs }
            if (first.isNotEmpty()) appendLine("Первые блоки: ${first.joinToString()} мс")
            if (steady.isEmpty()) continue
            val totals = steady.map { it.totalMs }.sorted()
            val median = percentile(totals, .5)
            val p95 = percentile(totals, .95)
            val speed = String.format(Locale.ROOT, "%.2f", blockMs.toDouble() / median.coerceAtLeast(1))
            val (thermal, saver) = runCatching(contextProvider).getOrDefault(-1 to false)
            appendLine("Блок p50/p95/max: $median/$p95/${totals.last()} мс · скорость ${speed}× · thermal=$thermal · saver=$saver")
            appendLine("Позже дедлайна: ${totals.count { it > blockMs }}/${totals.size}")
            appendLine("Медианы: STFT ${medianOf(steady.map { it.stftMs })} мс, " +
                "модель ${medianOf(steady.map { it.inferenceMs })} мс, iSTFT ${medianOf(steady.map { it.istftMs })} мс")
        }
        if (events.isNotEmpty()) {
            appendLine()
            appendLine("Последние события:")
            for (event in events) appendLine(event)
        }
    }

    private fun medianOf(values: List<Long>): Long = percentile(values.sorted(), .5)

    private fun percentile(sorted: List<Long>, fraction: Double): Long =
        sorted[(ceil(sorted.size * fraction).toInt() - 1).coerceIn(sorted.indices)]

    companion object {
        const val SUMMARY_KEY = "focus.diag.summary"
    }
}
