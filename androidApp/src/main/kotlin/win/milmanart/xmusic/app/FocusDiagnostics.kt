package win.milmanart.xmusic.app

import java.util.Locale
import kotlin.math.ceil

/** Keeps recent local measurements in RAM until the app process exits. */
internal class FocusDiagnostics(private val blockMs: Long) {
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

    @Synchronized
    fun chunk(backend: String, first: Boolean, stft: Long, inference: Long, istft: Long, total: Long) {
        if (chunks.size == 96) chunks.removeFirst()
        chunks.addLast(Chunk(backend, first, stft, inference, istft, total))
    }

    @Synchronized
    fun event(message: String) {
        if (events.size == 16) events.removeFirst()
        events.addLast(message.lineSequence().first().take(240))
    }

    @Synchronized
    fun report(version: String, device: String, androidApi: Int, source: String?): String = buildString {
        appendLine("xMusic $version | $device | Android API $androidApi")
        appendLine("Focus: ${source ?: "выключен"} | аудио на блок: ${blockMs} мс")
        if (chunks.isEmpty()) appendLine("Локальная обработка ещё не завершила ни одного блока.")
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
            appendLine("Блок p50/p95/max: $median/$p95/${totals.last()} мс · скорость ${speed}×")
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
}
