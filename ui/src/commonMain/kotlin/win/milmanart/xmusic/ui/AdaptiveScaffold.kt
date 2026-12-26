package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp

/** Current width class; provided by [AdaptiveWindowLayout]. Defaults to the phone layout. */
val LocalWindowLayout = staticCompositionLocalOf { WindowLayout.COMPACT }

/**
 * Measures the available space, resolves the [WindowLayout] and provides it via [LocalWindowLayout].
 *
 * State that must survive a resize (route, page cache, search query, expanded player flag, queue visibility,
 * settings tab, …) belongs ABOVE this composable. The content lambda is called from the same call site on every
 * recomposition, so the page slot inside [AdaptiveScaffoldLayout] keeps its composition state when the layout class
 * crosses 600 dp or 840 dp.
 */
@Composable
fun AdaptiveWindowLayout(
    modifier: Modifier = Modifier,
    content: @Composable BoxWithConstraintsScope.(WindowLayout) -> Unit,
) {
    BoxWithConstraints(modifier) {
        val layout = resolveWindowLayout(maxWidth.value)
        CompositionLocalProvider(LocalWindowLayout provides layout) {
            content(layout)
        }
    }
}

/**
 * Places the three adaptive regions around one stable [content] slot:
 *
 * - compact: only [content] fills the window (the phone's floating chrome is drawn by the caller on top);
 * - medium: optional [sideRail] on the left, [content] with an optional fixed [bottomBar] underneath;
 * - expanded: [sideRail], [content], and [sidePane] of [sidePaneWidth] on the right.
 *
 * The row/column/box around [content] exists in every layout, so switching layouts changes the siblings of the
 * page slot but never recreates it — pages, scroll positions and typed search text survive a resize.
 */
@Composable
fun AdaptiveScaffoldLayout(
    layout: WindowLayout,
    modifier: Modifier = Modifier,
    sidePaneWidth: Dp = WindowLayoutSpec.defaultSidePaneWidth,
    sideRail: (@Composable () -> Unit)? = null,
    bottomBar: (@Composable () -> Unit)? = null,
    sidePane: (@Composable () -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Row(modifier.fillMaxSize()) {
        if (layout != WindowLayout.COMPACT && sideRail != null) {
            sideRail()
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                content()
            }
            if (layout == WindowLayout.MEDIUM && bottomBar != null) {
                bottomBar()
            }
        }
        if (layout == WindowLayout.EXPANDED && sidePane != null) {
            Box(Modifier.width(sidePaneWidth).fillMaxHeight()) {
                sidePane()
            }
        }
    }
}
