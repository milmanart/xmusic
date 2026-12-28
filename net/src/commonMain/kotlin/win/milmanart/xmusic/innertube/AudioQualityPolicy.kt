package win.milmanart.xmusic.innertube

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import win.milmanart.xmusic.Platform

enum class AudioTier(val itags: List<Int>) {
    HIGH(listOf(774, 251, 250, 249)),
    NORMAL(listOf(251, 250, 249, 774)),
    LOW(listOf(250, 249, 251, 774)),
}

/**
 * Desktop-capable audio order for a request: the WebM/Opus column followed by the MP4/AAC column,
 * filtering AAC profiles the host has not proven. Explicit LOW stays within the economy formats.
 */
fun AudioTier.audioOrder(quality: Quality, support: StreamSupport): List<Int> {
    val (opus, aac) = when {
        quality == Quality.LOW -> listOf(250, 249, 251) to listOf(139, 140)
        quality == Quality.HIGH || this == AudioTier.HIGH -> listOf(774, 251, 250, 249) to listOf(141, 140, 139)
        this == AudioTier.NORMAL -> listOf(251, 250, 249, 774) to listOf(140, 139, 141)
        else -> listOf(250, 249, 251, 774) to listOf(139, 140, 141)
    }
    val supportedAac = aac.filter { itag ->
        when (itag) {
            141, 140 -> support.aacLc
            139 -> support.heAac
            else -> false
        }
    }
    return opus + supportedAac
}

/** Audio CDN throughput, shared between the current track and its preload. */
class AudioNetworkSpeed(private val nowMs: () -> Long = Platform::monoMs) {
    private data class Estimate(val generation: Long = 0, val bps: Double? = null, val stallAtMs: Long? = null)

    private val estimate = MutableStateFlow(Estimate())
    val generation: Long get() = estimate.value.generation

    fun record(generation: Long, bytes: Long, elapsedMs: Long) {
        if (elapsedMs < 300 || bytes < 64_000) return
        val bps = bytes * 8_000.0 / elapsedMs
        estimate.update { current ->
            if (current.generation != generation) current
            else current.copy(bps = current.bps?.let { 0.6 * it + 0.4 * bps } ?: bps)
        }
    }

    fun stall(generation: Long) {
        val now = nowMs()
        estimate.update { current ->
            if (current.generation != generation) current
            else current.copy(bps = current.bps?.times(0.5), stallAtMs = now)
        }
    }

    fun reset() {
        estimate.update { Estimate(generation = it.generation + 1) }
    }

    fun tier(quality: Quality): AudioTier {
        if (quality == Quality.HIGH) return AudioTier.HIGH
        if (quality == Quality.LOW) return AudioTier.LOW
        val current = estimate.value
        val recentStall = current.stallAtMs?.let { nowMs() - it < 600_000 } ?: false
        val bps = current.bps
        return when {
            bps == null -> if (recentStall) AudioTier.NORMAL else AudioTier.HIGH
            bps >= 1_200_000 && !recentStall -> AudioTier.HIGH
            bps >= 450_000 -> AudioTier.NORMAL
            else -> AudioTier.LOW
        }
    }
}
