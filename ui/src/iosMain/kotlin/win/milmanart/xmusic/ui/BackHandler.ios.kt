package win.milmanart.xmusic.ui

import androidx.compose.runtime.Composable

@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit  // iOS uses swipe-to-dismiss (M5)

@Composable
actual fun PlatformSystemBars(dark: Boolean) = Unit  // M5
