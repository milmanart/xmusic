package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.tr

/** Long-press actions of a song: play next (after the ones already added that way), queue, copy, artist, album. */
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
) {
    val x = LocalX.current
    ModalBottomSheet(onDismissRequest = onClose, containerColor = x.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            Text(song.title, style = t(16, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(song.artistLine, style = t(13, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(12.dp))
            Btn(tr("Добавить в плейлист", "Add to playlist"), XIcons.Next, primary = true) { onPlayNext(); onClose() }
            Spacer(Modifier.height(8.dp))
            Btn(tr("В конец очереди", "Add to queue"), XIcons.Queue, primary = false) { onEnqueue(); onClose() }
            if (onDownload != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("Скачать трек", "Download track"), XIcons.Download, false) { onDownload(); onClose() }
            }
            if (onCopy != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("Копировать название", "Copy title"), null, primary = false) { onCopy(); onClose() }
            }
            if (onOpenArtist != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("Открыть исполнителя", "Open artist"), XIcons.User, primary = false) { onOpenArtist(); onClose() }
            }
            if (onOpenAlbum != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("Открыть альбом", "Open album"), XIcons.Library, primary = false) { onOpenAlbum(); onClose() }
            }
        }
    }
}

/** Long-press actions of a card: open it, and for a song card the same queue actions as a song row. */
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
    val x = LocalX.current
    ModalBottomSheet(onDismissRequest = onClose, containerColor = x.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            Text(tile.title, style = t(16, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (tile.subtitle.isNotBlank()) {
                Text(tile.subtitle, style = t(13, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.height(12.dp))
            Btn(tr("Открыть", "Open"), null, primary = onPlayNext == null) { onOpen(); onClose() }
            if (onPlayNext != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("Добавить в плейлист", "Add to playlist"), XIcons.Next, primary = true) { onPlayNext(); onClose() }
            }
            if (onEnqueue != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("В конец очереди", "Add to queue"), XIcons.Queue, primary = false) { onEnqueue(); onClose() }
            }
            if (onDownload != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("Скачать трек", "Download track"), XIcons.Download, false) { onDownload(); onClose() }
            }
            if (onCopy != null) {
                Spacer(Modifier.height(8.dp))
                Btn(tr("Копировать название", "Copy title"), null, primary = false) { onCopy(); onClose() }
            }
        }
    }
}
