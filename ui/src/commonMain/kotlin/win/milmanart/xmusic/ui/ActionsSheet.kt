package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.tr

private data class ActionEntry(
    val label: String,
    val icon: ImageVector?,
    val primary: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/** Long-press / right-click actions of a song: compact glass menu on desktop, bottom sheet on compact phones. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SongActionsSheet(
    song: Song,
    onPlayNext: () -> Unit,
    onEnqueue: () -> Unit,
    onCopy: (() -> Unit)? = null,
    onOpenArtist: (() -> Unit)? = null,
    onOpenAlbum: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    onClose: () -> Unit,
    playbackEnabled: Boolean = true,
) {
    val entries = buildList {
        add(ActionEntry(tr("Добавить в плейлист", "Add to playlist"), XIcons.Next, primary = true, enabled = playbackEnabled) {
            if (playbackEnabled) { onPlayNext(); onClose() }
        })
        add(ActionEntry(tr("В конец очереди", "Add to queue"), XIcons.Queue, enabled = playbackEnabled) {
            if (playbackEnabled) { onEnqueue(); onClose() }
        })
        if (onDownload != null) add(ActionEntry(tr("Скачать трек", "Download track"), XIcons.Download) { onDownload(); onClose() })
        if (onCopy != null) add(ActionEntry(tr("Копировать название", "Copy title"), XIcons.Copy) { onCopy(); onClose() })
        if (onOpenArtist != null) add(ActionEntry(tr("Открыть исполнителя", "Open artist"), XIcons.User) { onOpenArtist(); onClose() })
        if (onOpenAlbum != null) add(ActionEntry(tr("Открыть альбом", "Open album"), XIcons.Library) { onOpenAlbum(); onClose() })
    }
    AdaptiveActionsMenu(
        title = song.title,
        subtitle = song.artistLine,
        entries = entries,
        onClose = onClose,
    )
}

/** Long-press / right-click actions of a card: compact glass menu on desktop, bottom sheet on compact phones. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TileActionsSheet(
    tile: Tile,
    onOpen: () -> Unit,
    onPlayNext: (() -> Unit)? = null,
    onEnqueue: (() -> Unit)? = null,
    onDownload: (() -> Unit)? = null,
    onCopy: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val entries = buildList {
        add(ActionEntry(tr("Открыть", "Open"), XIcons.Play, primary = onPlayNext == null) { onOpen(); onClose() })
        if (onPlayNext != null) add(ActionEntry(tr("Добавить в плейлист", "Add to playlist"), XIcons.Next, primary = true) { onPlayNext(); onClose() })
        if (onEnqueue != null) add(ActionEntry(tr("В конец очереди", "Add to queue"), XIcons.Queue) { onEnqueue(); onClose() })
        if (onDownload != null) add(ActionEntry(tr("Скачать трек", "Download track"), XIcons.Download) { onDownload(); onClose() })
        if (onCopy != null) add(ActionEntry(tr("Копировать название", "Copy title"), XIcons.Copy) { onCopy(); onClose() })
    }
    AdaptiveActionsMenu(
        title = tile.title,
        subtitle = tile.subtitle,
        entries = entries,
        onClose = onClose,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdaptiveActionsMenu(
    title: String,
    subtitle: String,
    entries: List<ActionEntry>,
    onClose: () -> Unit,
) {
    val x = LocalX.current
    val compact = LocalWindowLayout.current == WindowLayout.COMPACT
    if (compact) {
        ModalBottomSheet(onDismissRequest = onClose, containerColor = x.surface) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                Text(title, style = t(16, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (subtitle.isNotBlank()) {
                    Text(subtitle, style = t(13, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(12.dp))
                entries.forEachIndexed { idx, entry ->
                    if (idx > 0) Spacer(Modifier.height(8.dp))
                    Btn(entry.label, entry.icon, primary = entry.primary, enabled = entry.enabled, onClick = entry.onClick)
                }
            }
        }
    } else {
        Dialog(onDismissRequest = onClose) {
            Column(
                Modifier.widthIn(max = 320.dp).fillMaxWidth()
                    .glass(RoundedCornerShape(18.dp), x.glassFillStrong)
                    .padding(10.dp)
                    .testTag("actions-dialog"),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(title, style = t(15, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (subtitle.isNotBlank()) {
                            Text(subtitle, style = t(12, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 32.dp, iconSize = 17.dp, onClick = onClose)
                }
                Spacer(Modifier.height(6.dp))
                for (entry in entries) {
                    val rowShape = RoundedCornerShape(12.dp)
                    val rowTint = if (entry.enabled) {
                        if (entry.primary) x.primary else x.onSurfaceVariant
                    } else x.outlineVariant
                    Row(
                        Modifier.fillMaxWidth()
                            .clip(rowShape)
                            .then(if (!entry.enabled) Modifier.semantics { disabled() } else Modifier)
                            .pressable(.985f, enabled = entry.enabled, focusShape = rowShape, onClick = entry.onClick)
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (entry.icon != null) {
                            Icon(entry.icon, null, Modifier.size(18.dp), tint = rowTint)
                        }
                        Text(
                            entry.label,
                            style = t(
                                14,
                                if (entry.primary) FontWeight.SemiBold else FontWeight.Medium,
                                if (entry.enabled) x.onSurface else x.outlineVariant,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
