package win.milmanart.xmusic.innertube

import kotlin.test.Test
import kotlin.test.assertEquals

class AudioQualityPolicyTest {
    @Test
    fun autoUsesDeliverySpeedAndHighIgnoresIt() {
        val meter = AudioNetworkSpeed { 0 }
        assertEquals(AudioTier.HIGH, meter.tier(Quality.AUTO))
        meter.record(meter.generation, 200_000, 5_000)
        assertEquals(AudioTier.LOW, meter.tier(Quality.AUTO))
        assertEquals(AudioTier.HIGH, meter.tier(Quality.HIGH))
        meter.reset()
        meter.record(meter.generation, 100_000, 1_000)
        assertEquals(AudioTier.NORMAL, meter.tier(Quality.AUTO))
        meter.record(meter.generation, 800_000, 1_000)
        assertEquals(AudioTier.HIGH, meter.tier(Quality.AUTO))
        assertEquals(AudioTier.LOW, meter.tier(Quality.LOW))
    }

    @Test
    fun staleDownloadsCannotOverwriteTheNewNetworkAndStallsExpire() {
        var now = 0L
        val meter = AudioNetworkSpeed { now }
        val old = meter.generation
        meter.reset()
        meter.record(old, 200_000, 5_000)
        meter.stall(old)
        assertEquals(AudioTier.HIGH, meter.tier(Quality.AUTO))
        meter.stall(meter.generation)
        assertEquals(AudioTier.NORMAL, meter.tier(Quality.AUTO))
        assertEquals(AudioTier.HIGH, meter.tier(Quality.HIGH))
        now += 600_000
        assertEquals(AudioTier.HIGH, meter.tier(Quality.AUTO))
    }
}
