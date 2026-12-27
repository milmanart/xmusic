package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Spec B4-5: the `host_available`/`host_load` caps the broker sees. */
class FocusHostCapsTest {
    @Test
    fun roundLoadIsRoundedToFivePercent() {
        assertEquals(0.0, FocusHostCaps.roundLoad(0.0))
        assertEquals(0.05, FocusHostCaps.roundLoad(0.03))
        assertEquals(0.05, FocusHostCaps.roundLoad(0.07))
        assertEquals(0.1, FocusHostCaps.roundLoad(0.08))
        assertEquals(0.95, FocusHostCaps.roundLoad(0.96))
        assertEquals(1.0, FocusHostCaps.roundLoad(1.0))
        // Out-of-range inputs never exceed the broker's 0..1.
        assertEquals(0.0, FocusHostCaps.roundLoad(-1.0))
        assertEquals(1.0, FocusHostCaps.roundLoad(3.0))
    }

    @Test
    fun availableNeedsEnabledModelOrMockAndHeadroom() {
        assertFalse(FocusHostCaps.available(enabled = false, modelReady = true, mock = false, load = 0.0))
        assertFalse(FocusHostCaps.available(enabled = true, modelReady = false, mock = false, load = 0.0))
        assertFalse(FocusHostCaps.available(enabled = true, modelReady = true, mock = false, load = 0.9))
        assertTrue(FocusHostCaps.available(enabled = true, modelReady = true, mock = false, load = 0.85))
        // The QA mock has no model but must still advertise availability.
        assertTrue(FocusHostCaps.available(enabled = true, modelReady = false, mock = true, load = 0.0))
    }
}
