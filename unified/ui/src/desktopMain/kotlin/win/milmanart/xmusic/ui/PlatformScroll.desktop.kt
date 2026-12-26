package win.milmanart.xmusic.ui

import androidx.compose.foundation.HorizontalScrollbar
import androidx.compose.foundation.ScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

actual val isDesktopPlatform: Boolean = true

@Composable
private fun xScrollbarStyle(): ScrollbarStyle {
    val x = LocalX.current
    return ScrollbarStyle(
        minimalHeight = 28.dp,
        thickness = 6.dp,
        shape = RoundedCornerShape(999.dp),
        hoverDurationMillis = 180,
        unhoverColor = x.outlineVariant.copy(alpha = if (x.dark) 0.55f else 0.72f),
        hoverColor = x.outline,
    )
}

@Composable
actual fun PlatformVerticalScrollbar(state: LazyListState, modifier: Modifier) {
    if (!state.canScrollForward && !state.canScrollBackward) return
    VerticalScrollbar(
        adapter = rememberScrollbarAdapter(state),
        modifier = modifier,
        style = xScrollbarStyle(),
    )
}

@Composable
actual fun PlatformHorizontalScrollbar(state: LazyListState, modifier: Modifier) {
    if (!state.canScrollForward && !state.canScrollBackward) return
    HorizontalScrollbar(
        adapter = rememberScrollbarAdapter(state),
        modifier = modifier,
        style = xScrollbarStyle(),
    )
}
