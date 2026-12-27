package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals

class AndroidVolumeBridgeTest {
    @Test
    fun mapsStreamStepsToAndFromFraction() {
        assertEquals(0f, volumeFraction(0, 0, 15))
        assertEquals(1f, volumeFraction(15, 0, 15))
        assertEquals(0.5f, volumeFraction(5, 0, 10))
        assertEquals(0.25f, volumeFraction(2, 1, 5))
        assertEquals(8, volumeIndex(0.5f, 0, 15))
        assertEquals(15, volumeIndex(1f, 0, 15))
        assertEquals(0, volumeIndex(-1f, 0, 15))
        assertEquals(5, volumeIndex(9f, 0, 5))
        assertEquals(1, volumeIndex(0f, 1, 5))
    }

    @Test
    fun degenerateRangeAndNonFiniteValuesAreSafe() {
        assertEquals(0f, volumeFraction(3, 5, 5))
        assertEquals(5, volumeIndex(0.5f, 5, 5))
        assertEquals(0, volumeIndex(Float.NaN, 0, 15))
    }
}
