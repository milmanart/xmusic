package win.milmanart.xmusic.audiomood

import win.milmanart.xmusic.personalization.MoodSource
import win.milmanart.xmusic.personalization.ThemeClass
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.personalization.TrackMoodRecord
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Streaming AudioMood aggregator:
 * - Averages window PREDICTIONS (never embeddings), preserving variance and unique covered duration.
 * - Overlapping windows and repeated intervals after backward seek are NOT double-counted.
 * - User corrections always win over curated labels and acoustic predictions.
 */
class StreamingMoodAggregator(
    private val totalDurationMs: Long,
    private val minCoverage: Float = 0.20f,
) {
    private val intervals = mutableListOf<Pair<Long, Long>>()
    private val arousals = mutableListOf<Float>()
    private val valences = mutableListOf<Float>()

    fun addWindow(startMs: Long, endMs: Long, arousalNorm: Float, valenceNorm: Float? = null) {
        if (endMs <= startMs || !arousalNorm.isFinite()) return
        val clampedStart = startMs.coerceAtLeast(0L)
        val clampedEnd = endMs.coerceAtLeast(clampedStart + 1L)
        // Skip exact duplicate window starts (e.g. re-reading after backward seek).
        if (intervals.any { clampedStart >= it.first && clampedEnd <= it.second }) return
        intervals += clampedStart to clampedEnd
        arousals += arousalNorm.coerceIn(0f, 1f)
        if (valenceNorm != null && valenceNorm.isFinite()) valences += valenceNorm.coerceIn(0f, 1f)
    }

    fun uniqueCoveredMs(): Long {
        if (intervals.isEmpty()) return 0L
        val sorted = intervals.sortedWith(compareBy({ it.first }, { it.second }))
        var curS = sorted[0].first
        var curE = sorted[0].second
        var total = 0L
        for (i in 1 until sorted.size) {
            val (s, e) = sorted[i]
            if (s <= curE) {
                curE = max(curE, e)
            } else {
                total += curE - curS
                curS = s; curE = e
            }
        }
        total += curE - curS
        return total
    }

    fun buildRecord(
        trackId: String,
        frontendVersion: String,
        backboneVersion: String,
        headVersion: String,
        calibrationVersion: String,
        nowUtcMs: Long,
        provider: String = "ytmusic",
    ): TrackMoodRecord {
        val validMs = uniqueCoveredMs()
        val cov = if (totalDurationMs > 0L) (validMs.toFloat() / totalDurationMs.toFloat()).coerceIn(0f, 1f) else 0f
        if (arousals.isEmpty() || cov < minCoverage) {
            return TrackMoodRecord(
                provider = provider,
                trackId = trackId,
                frontendVersion = frontendVersion,
                backboneVersion = backboneVersion,
                headVersion = headVersion,
                calibrationVersion = calibrationVersion,
                arousal = null,
                valence = null,
                arousalStd = 0f,
                coverage = cov,
                validDurationMs = validMs,
                theme = ThemeClass.NEUTRAL,
                bins5 = List(5) { 0f },
                source = MoodSource.UNKNOWN,
                computedAtUtcMs = nowUtcMs,
            )
        }
        val meanA = arousals.sum() / arousals.size
        val meanV = if (valences.isNotEmpty()) valences.sum() / valences.size else null
        var varSum = 0.0
        val bins = DoubleArray(5)
        for (a in arousals) {
            val d = a - meanA
            varSum += d * d
            val b = (a * 5f).toInt().coerceIn(0, 4)
            bins[b] += 1.0
        }
        val stdA = sqrt(varSum / arousals.size).toFloat()
        val binNorm = bins.map { (it / arousals.size).toFloat() }
        val theme = when {
            meanA < 0.38f -> ThemeClass.CALM
            meanA > 0.62f -> ThemeClass.ENERGY
            else -> ThemeClass.NEUTRAL
        }
        return TrackMoodRecord(
            provider = provider,
            trackId = trackId,
            frontendVersion = frontendVersion,
            backboneVersion = backboneVersion,
            headVersion = headVersion,
            calibrationVersion = calibrationVersion,
            arousal = meanA,
            valence = meanV,
            arousalStd = stdA,
            coverage = cov,
            validDurationMs = validMs,
            theme = theme,
            bins5 = binNorm,
            source = MoodSource.AUDIO,
            computedAtUtcMs = nowUtcMs,
        )
    }

    companion object {
        /** Explicit precedence: user correction > curated Moods label > acoustic prediction. */
        fun resolveEffectiveTheme(
            correctionTheme: ThemeClass?,
            curated: List<TrackCuratedLabel>,
            audio: TrackMoodRecord?,
        ): Pair<ThemeClass, MoodSource> = when {
            correctionTheme != null -> correctionTheme to MoodSource.CORRECTION
            curated.isNotEmpty() -> {
                val top = curated.groupBy { it.theme }.maxByOrNull { it.value.size }?.key ?: ThemeClass.NEUTRAL
                top to MoodSource.CURATED
            }
            audio != null && audio.arousal != null && audio.source == MoodSource.AUDIO -> audio.theme to MoodSource.AUDIO
            else -> ThemeClass.NEUTRAL to MoodSource.UNKNOWN
        }
    }
}
