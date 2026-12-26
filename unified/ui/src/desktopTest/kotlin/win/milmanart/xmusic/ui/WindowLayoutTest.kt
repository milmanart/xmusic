package win.milmanart.xmusic.ui

import androidx.compose.ui.unit.dp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowLayoutTest {
    @Test
    fun compact_below_600dp() {
        assertEquals(WindowLayout.COMPACT, layoutForWidth(0f))
        assertEquals(WindowLayout.COMPACT, layoutForWidth(320f))
        assertEquals(WindowLayout.COMPACT, layoutForWidth(599f))
        assertEquals(WindowLayout.COMPACT, layoutForWidth(599.9f))
        assertEquals(WindowLayout.COMPACT, layoutForWidth(599.dp))
        assertEquals(WindowLayout.COMPACT, resolveWindowLayout(599f))
    }

    @Test
    fun medium_from_600_to_839dp() {
        assertEquals(WindowLayout.MEDIUM, layoutForWidth(600f))
        assertEquals(WindowLayout.MEDIUM, layoutForWidth(600.dp))
        assertEquals(WindowLayout.MEDIUM, layoutForWidth(720f))
        assertEquals(WindowLayout.MEDIUM, layoutForWidth(839f))
        assertEquals(WindowLayout.MEDIUM, layoutForWidth(839.9f))
        assertEquals(WindowLayout.MEDIUM, layoutForWidth(839.dp))
        assertEquals(WindowLayout.MEDIUM, resolveWindowLayout(600f))
        assertEquals(WindowLayout.MEDIUM, resolveWindowLayout(839f))
    }

    @Test
    fun expanded_from_840dp() {
        assertEquals(WindowLayout.EXPANDED, layoutForWidth(840f))
        assertEquals(WindowLayout.EXPANDED, layoutForWidth(840.dp))
        assertEquals(WindowLayout.EXPANDED, layoutForWidth(1100f))
        assertEquals(WindowLayout.EXPANDED, layoutForWidth(2560f))
        assertEquals(WindowLayout.EXPANDED, resolveWindowLayout(840f))
        assertEquals(WindowLayout.EXPANDED, resolveWindowLayout(1100.dp))
    }

    @Test
    fun side_pane_width_stays_within_300_380() {
        for (w in listOf(840f, 900f, 1000f, 1100f, 1300f, 1600f, 2000f, 4000f)) {
            val pane = sidePaneWidthFor(w)
            assertTrue(pane >= 300.dp && pane <= 380.dp, "pane $pane at $w")
        }
        assertEquals(300.dp, sidePaneWidthFor(840f))
        assertEquals(380.dp, sidePaneWidthFor(4000f))
        // Even the narrowest expanded window keeps enough room for the page (the guard collapses otherwise).
        val main = mainContentWidthFor(840f)
        assertTrue(main >= WindowLayoutSpec.MIN_MAIN_CONTENT_WIDTH_DP.dp, "main $main at 840")
    }

    @Test
    fun main_content_width_accounts_for_rail_and_pane() {
        assertEquals(600.dp - WindowLayoutSpec.sideRailWidth, mainContentWidthFor(600f, WindowLayout.MEDIUM))
        assertEquals(1100.dp, mainContentWidthFor(1100f, WindowLayout.COMPACT))
        val expected = 1100.dp - WindowLayoutSpec.sideRailWidth - sidePaneWidthFor(1100f)
        assertEquals(expected, mainContentWidthFor(1100f, WindowLayout.EXPANDED))
    }

    @Test
    fun short_windows_use_compact_artwork() {
        assertTrue(useCompactArtwork(500f))
        assertTrue(useCompactArtwork(599.9f))
        assertFalse(useCompactArtwork(600f))
        assertFalse(useCompactArtwork(900.dp))
        assertFalse(useCompactArtwork(600.dp))
        assertTrue(useCompactArtwork(599.dp))
    }
}
