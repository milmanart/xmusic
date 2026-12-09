package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals

/** The notification cover stays small (item 32): the sampler is a power of two that keeps both sides within 512 px. */
class PlaybackArtTest {
    @Test
    fun keepsBothSidesInsideTheLimitWithAPowerOfTwo() {
        assertEquals(1, artSampleSize(512, 512))
        assertEquals(1, artSampleSize(300, 200))
        assertEquals(2, artSampleSize(1024, 512))
        assertEquals(4, artSampleSize(2000, 1500))
        assertEquals(8, artSampleSize(4096, 40))
    }

    @Test
    fun neverDividesAfailedBoundsRead() {
        assertEquals(1, artSampleSize(0, 100))
        assertEquals(1, artSampleSize(-5, -5))
    }
}
