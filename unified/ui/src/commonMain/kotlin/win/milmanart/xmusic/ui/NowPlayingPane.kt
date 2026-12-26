package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.tr

/**
 * Right side pane of the expanded layout: now playing on top and the shared queue content below.
 *
 * It has its own single set of transport controls acting on the app's one [Player] instance — the compact floating
 * card, the medium mini bar and the full-screen overlay are not composed in this layout, so nothing is duplicated
 * and playback state (position, buffering, queue) comes from the same flows. In a short window the large cover is
 * replaced by a compact text block ([compactArtwork]).
 */
@Composable
fun NowPlayingPane(
    ui: PlayerUi,
    player: Player,
    onOpenArtist: (String, String) -> Unit,
    onCopyText: ((String) -> Unit)?,
    onSongLongPress: (Song) -> Unit,
    onOpenDevices: (() -> Unit)? = null,
    focusAvailable: Boolean = true,
    downloadsAvailable: Boolean = true,
    compactArtwork: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val song = ui.current
    Box(modifier.padding(top = 12.dp, end = 12.dp, bottom = 12.dp).testTag("side-pane")) {
        Column(Modifier.fillMaxSize().glass(RoundedCornerShape(24.dp)).padding(14.dp)) {
            SectionTitle(tr("Сейчас играет", "Now playing"))
            if (song == null) {
                Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    Text(tr("Ничего не играет", "Nothing is playing"), style = t(14, color = x.onSurfaceVariant))
                }
            } else {
                Column(
                    Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                ) {
                    if (!compactArtwork) {
                        BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                            val side = minOf(maxWidth, 260.dp)
                            Box(
                                Modifier.size(side)
                                    .shadow(10.dp, RoundedCornerShape(20.dp), spotColor = Color.Black.copy(alpha = .4f))
                                    .clip(RoundedCornerShape(20.dp)).background(x.surfaceContainer),
                            ) {
                                if (song.thumb != null) {
                                    AsyncImage(song.thumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                song.title, style = t(18, FontWeight.SemiBold), maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.copyableText(song.title, onCopyText),
                            )
                            ArtistLinks(song, onCopyText, onOpenArtist)
                        }
                        if (downloadsAvailable) {
                            player.downloads?.let { library ->
                                val offline by library.state.collectAsStateWithLifecycle()
                                val saved = offline.saved.any { it.song.videoId == song.videoId && it.manual }
                                IconBtn(
                                    XIcons.Download,
                                    if (saved) tr("Скачано", "Downloaded") else tr("Скачать трек", "Download track"),
                                    on = saved,
                                    enabled = !saved && offline.progress == null,
                                ) { library.save(listOf(song)) }
                            }
                        }
                    }
                    val focus = ui.focusBadge?.takeIf { ui.vocalOff }
                    if (ui.badge != null || focus != null) {
                        FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            ui.badge?.let { QualityBadge(it, ui.premium) }
                            focus?.let { QualityBadge(it, ui.vocalReady) }
                        }
                    }
                    val status = statusLine(ui, song)
                    if (ui.load is Load.Error || (ui.load != Load.Idle && status != song.artistLine)) {
                        Text(
                            status,
                            style = t(12, color = if (ui.load is Load.Error) x.err else x.onSurfaceVariant),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    SeekRow(player)
                    Spacer(Modifier.height(2.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (focusAvailable) VocalBtn(ui.vocalOff, size = 42.dp, iconSize = 23.dp) { player.toggleVocal() }
                        IconBtn(XIcons.Prev, tr("Предыдущий трек", "Previous track"), size = 44.dp, iconSize = 27.dp) { player.prev() }
                        PlayBtn(ui.wantPlay, size = 54.dp) { player.toggle() }
                        IconBtn(XIcons.Next, tr("Следующий трек", "Next track"), size = 44.dp, iconSize = 27.dp,
                            enabled = ui.index + 1 < ui.queue.size) { player.next() }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconBtn(XIcons.Shuffle, tr("Перемешать", "Shuffle"), size = 40.dp, iconSize = 20.dp,
                            on = ui.shuffle) { player.setShuffle(!ui.shuffle) }
                        val nextRep = when (ui.repeat) {
                            "off" -> "all"
                            "all" -> "one"
                            else -> "off"
                        }
                        IconBtn(if (ui.repeat == "one") XIcons.RepeatOne else XIcons.Repeat, tr("Повтор", "Repeat"),
                            size = 40.dp, iconSize = 20.dp, on = ui.repeat != "off") { player.setRepeat(nextRep) }
                        if (onOpenDevices != null) {
                            IconBtn(XIcons.Devices, tr("Устройства", "Devices"), size = 40.dp, iconSize = 22.dp,
                                on = ui.remoteDevice != null, onClick = onOpenDevices)
                        }
                    }
                    VolumeRow(player)
                }
            }
            Spacer(Modifier.height(8.dp))
            QueueContent(
                ui = ui,
                player = player,
                onOpenArtist = onOpenArtist,
                onSongLongPress = onSongLongPress,
                modifier = Modifier.fillMaxWidth().weight(1f),
                listModifier = Modifier.fillMaxWidth().weight(1f),
            )
        }
    }
}
