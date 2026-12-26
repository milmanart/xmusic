package win.milmanart.xmusic.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Width class of the app window.
 *
 * - [COMPACT] (< 600 dp): the phone layout — floating bottom rail, floating compact player, full-screen player
 *   overlay, queue as a bottom sheet, swipe/tuck gestures.
 * - [MEDIUM] (600..839 dp): left navigation rail, one page, fixed mini player at the bottom, queue as a sheet.
 * - [EXPANDED] (>= 840 dp): left navigation rail, the page, and the right now-playing/queue pane.
 */
@Immutable
enum class WindowLayout { COMPACT, MEDIUM, EXPANDED }

/** Pure breakpoints and sizing rules for [WindowLayout]; no Compose state, safe to unit test. */
object WindowLayoutSpec {
    /** Below this width the phone layout is used. */
    const val COMPACT_BREAKPOINT_DP = 600f

    /** From this width the window gets the right side pane. */
    const val EXPANDED_BREAKPOINT_DP = 840f

    /** Left navigation rail width (medium and expanded layouts). */
    const val SIDE_RAIL_WIDTH_DP = 88f

    /** Right side pane width bounds in the expanded layout. */
    const val SIDE_PANE_MIN_WIDTH_DP = 300f
    const val SIDE_PANE_MAX_WIDTH_DP = 380f

    /** The side pane starts at 30% of the space next to the rail and is clamped to the bounds above. */
    const val SIDE_PANE_FRACTION = 0.30f

    /** Pane width used when the constraints are not known (tests, previews). */
    val defaultSidePaneWidth: Dp = 340.dp

    /** Expanded layout falls back to medium when less than this is left for the page. */
    const val MIN_MAIN_CONTENT_WIDTH_DP = 420f

    /** Below this window height the expanded pane uses the compact artwork (no large cover). */
    const val SHORT_WINDOW_HEIGHT_DP = 600f

    /** Bottom breathing room for pages in the medium/expanded layouts (the mini player is not floating over them). */
    val SIDE_LAYOUT_PAGE_BOTTOM_INSET: Dp = 20.dp

    val sideRailWidth: Dp get() = SIDE_RAIL_WIDTH_DP.dp
    val expandedMinWidth: Dp get() = EXPANDED_BREAKPOINT_DP.dp
}

/** Layout class for a window width in dp: COMPACT < 600 <= MEDIUM < 840 <= EXPANDED. */
fun layoutForWidth(widthDp: Float): WindowLayout = when {
    widthDp < WindowLayoutSpec.COMPACT_BREAKPOINT_DP -> WindowLayout.COMPACT
    widthDp < WindowLayoutSpec.EXPANDED_BREAKPOINT_DP -> WindowLayout.MEDIUM
    else -> WindowLayout.EXPANDED
}

fun layoutForWidth(width: Dp): WindowLayout = layoutForWidth(width.value)

/** Width of the right side pane for a window width; always within 300..380 dp once the window is expanded. */
fun sidePaneWidthFor(widthDp: Float): Dp {
    val raw = (widthDp - WindowLayoutSpec.SIDE_RAIL_WIDTH_DP) * WindowLayoutSpec.SIDE_PANE_FRACTION
    return raw.coerceIn(WindowLayoutSpec.SIDE_PANE_MIN_WIDTH_DP, WindowLayoutSpec.SIDE_PANE_MAX_WIDTH_DP).dp
}

/** Width left for the page content in the given layout. */
fun mainContentWidthFor(widthDp: Float, layout: WindowLayout = layoutForWidth(widthDp)): Dp = when (layout) {
    WindowLayout.COMPACT -> widthDp.dp
    WindowLayout.MEDIUM -> (widthDp - WindowLayoutSpec.SIDE_RAIL_WIDTH_DP).coerceAtLeast(0f).dp
    WindowLayout.EXPANDED ->
        (widthDp - WindowLayoutSpec.SIDE_RAIL_WIDTH_DP - sidePaneWidthFor(widthDp).value).coerceAtLeast(0f).dp
}

/**
 * Resolves the effective layout: the width thresholds above, plus a guard that collapses an expanded window to
 * [WindowLayout.MEDIUM] when the side rail and pane would leave too little room for the page.
 */
fun resolveWindowLayout(widthDp: Float): WindowLayout {
    val base = layoutForWidth(widthDp)
    if (base != WindowLayout.EXPANDED) return base
    val main = mainContentWidthFor(widthDp, base).value
    return if (main >= WindowLayoutSpec.MIN_MAIN_CONTENT_WIDTH_DP) WindowLayout.EXPANDED else WindowLayout.MEDIUM
}

fun resolveWindowLayout(width: Dp): WindowLayout = resolveWindowLayout(width.value)

/** True when the window is too short for the large cover in the expanded pane. */
fun useCompactArtwork(heightDp: Float): Boolean = heightDp < WindowLayoutSpec.SHORT_WINDOW_HEIGHT_DP

fun useCompactArtwork(height: Dp): Boolean = useCompactArtwork(height.value)
