package win.milmanart.xmusic.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.player.Progress

internal expect val trackVideoAvailable: Boolean

@Composable
internal expect fun TrackVideo(
    clip: TrackClip,
    progress: StateFlow<Progress>,
    playing: Boolean,
    modifier: Modifier,
    onUnavailable: () -> Unit,
)
