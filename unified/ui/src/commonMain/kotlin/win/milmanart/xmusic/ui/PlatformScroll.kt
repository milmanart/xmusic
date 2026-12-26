package win.milmanart.xmusic.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/** True on desktop JVM targets where mouse scrollbars and in-app local volume controls are expected. */
expect val isDesktopPlatform: Boolean

/** Optional platform vertical scrollbar for a [LazyListState] (rendered on desktop, no-op on mobile). */
@Composable
expect fun PlatformVerticalScrollbar(state: LazyListState, modifier: Modifier = Modifier)

/** Optional platform horizontal scrollbar for a [LazyListState] (rendered on desktop, no-op on mobile). */
@Composable
expect fun PlatformHorizontalScrollbar(state: LazyListState, modifier: Modifier = Modifier)
