package win.milmanart.xmusic.ui

import androidx.compose.runtime.Composable

/** Desktop has no system back gesture yet: navigation stays inside the app. */
@Composable
actual fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit) = Unit

/** Desktop windows have no system status/navigation bars to tint. */
@Composable
actual fun PlatformSystemBars(dark: Boolean) = Unit
