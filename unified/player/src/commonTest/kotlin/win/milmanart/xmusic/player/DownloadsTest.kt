package win.milmanart.xmusic.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import win.milmanart.xmusic.innertube.Song

class DownloadsTest {
    @Test fun countOnlyHeardAudioOnce() {
        val meter = ListenMeter()
        assertFalse(meter.sample(1, 0, 0, 8000, true))
        assertFalse(meter.sample(1, 1000, 6000, 8000, true))
        assertFalse(meter.sample(1, 2000, 0, 8000, false))
        assertFalse(meter.sample(1, 3000, 0, 8000, true))
        for (i in 1L..5L) {
            assertEquals(i == 4L, meter.sample(1, 3000 + i * 1000, i * 1000, 8000, true))
        }
        assertFalse(meter.sample(2, 9000, 5000, 8000, true))
    }

    @Test fun rankRecentRepeatListensExcludingManual() {
        val now = MONTH_MS + 100
        val plays = mapOf(
            "old" to listOf(1L, 2L, 3L, 4L),
            "three" to listOf(20L, 21L, 22L).map { it + 100L },
            "manual" to listOf(20L, 21L, 22L, 23L).map { it + 100L },
            "keptSmart" to listOf(24L + 100L),
            "staleSmart" to listOf(5L),
            "a" to listOf(14L, 15L, 16L, 17L).map { it + 100L },
            "b" to listOf(13L, 14L, 15L, 18L).map { it + 100L },
            "c" to listOf(11L, 12L, 13L, 14L, 15L).map { it + 100L },
        ).mapValues { (id, times) -> Plays(Song(id, id), times) }
        assertEquals(
            listOf("c", "b", "a", "keptSmart"),
            rankedDownloads(
                plays = plays,
                pinned = setOf("manual"),
                now = now,
                existingSmart = setOf("keptSmart", "staleSmart"),
            ).map { it.videoId },
        )
    }

    @Test fun longSongNeedsThirtySeconds() {
        val meter = ListenMeter()
        for (i in 0L..31L) {
            assertEquals(i == 30L, meter.sample(1, i * 1000, i * 1000, 120000, true))
        }
    }

    @Test fun storageBudgetUsesOneGbStepsOfAvailableSpace() {
        // Low space (< 1 GB) still exposes a safe minimum 1 GB max without dividing by zero.
        assertEquals(1, downloadMaxGb(400L * 1024 * 1024))
        assertEquals(1, downloadMaxGb(0L))
        assertEquals(BYTES_PER_GB, clampDownloadBudgetBytes(500L * 1024 * 1024, 400L * 1024 * 1024))

        // 10 GB free + 256 MB headroom -> 10 GB selectable max.
        val avail10 = 10L * BYTES_PER_GB + DOWNLOAD_HEADROOM_BYTES
        assertEquals(10, downloadMaxGb(avail10))
        assertEquals(BYTES_PER_GB, clampDownloadBudgetBytes(500L * 1024 * 1024, avail10)) // old 500 MB upgrades to 1 GB
        assertEquals(3L * BYTES_PER_GB, clampDownloadBudgetBytes((2.6 * BYTES_PER_GB).toLong(), avail10))
        assertEquals(10L * BYTES_PER_GB, clampDownloadBudgetBytes(50L * BYTES_PER_GB, avail10))
        assertEquals(50, downloadBudgetPercent(5, 10))
        assertEquals(100, downloadBudgetPercent(10, 10))

        // Large 256 GB phone storage scales naturally.
        val avail256 = 256L * BYTES_PER_GB + DOWNLOAD_HEADROOM_BYTES
        assertEquals(256, downloadMaxGb(avail256))
        assertEquals(128L * BYTES_PER_GB, clampDownloadBudgetBytes(128L * BYTES_PER_GB, avail256))
        assertEquals(50, downloadBudgetPercent(128, 256))
    }
}
