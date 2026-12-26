package win.milmanart.xmusic.ui

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

actual val isDesktopPlatform: Boolean = false

@Composable
actual fun PlatformVerticalScrollbar(state: LazyListState, modifier: Modifier) = Unit

@Composable
actual fun PlatformHorizontalScrollbar(state: LazyListState, modifier: Modifier) = Unit
