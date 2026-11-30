package win.milmanart.xmusic.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi

/** `footer.player.glass`: the desktop player bar, laid out in two rows for a phone. */
@Composable
fun PlayerBar(ui: PlayerUi, player: Player) {
    val x = LocalX.current
    val song = ui.current
    val shape = RoundedCornerShape(20.dp)
    Box(Modifier.fillMaxWidth().glass(shape).testTag("player")) {
        // `.player-glow`: the cover, blurred and grey, at 16 % behind the bar.
        if (song?.thumb != null) {
            AsyncImage(
                model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop,
                colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }),
                modifier = Modifier.matchParentSize().graphicsLayer { scaleX = 1.8f; scaleY = 1.8f; alpha = .16f }.blur(60.dp),
            )
        }
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // .np
                Box(
                    Modifier.size(56.dp).shadow(4.dp, RoundedCornerShape(12.dp), spotColor = Color.Black.copy(alpha = .35f))
                        .clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer),
                ) {
                    if (song?.thumb != null) {
                        AsyncImage(model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(song?.title ?: "Ничего не играет", style = t(14, FontWeight.SemiBold), maxLines = 1,
                            overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                        val badge = ui.badge
                        if (song != null && badge != null) QualityBadge(badge, ui.premium)
                    }
                    // The artist line doubles as the loading status (as on the PC).
                    val line = if (song == null) "Найдите песню в поиске" else when (val l = ui.load) {
                        is Load.Error -> "Ошибка: " + l.message
                        is Load.Ad -> "Реклама YouTube · ${l.secondsLeft} с"
                        is Load.Resolving -> "Получаю поток…"
                        is Load.Waiting -> if (ui.wantPlay) "Загрузка…" else song.artistLine
                        else -> song.artistLine
                    }
                    Text(line, style = t(13, color = if (ui.load is Load.Error) x.err else x.onSurfaceVariant), maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                }
            }
            Spacer(Modifier.height(4.dp))
            SeekRow(player)
            // .buttons — finger-sized on a phone: 52 dp side buttons, 64 dp play.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(28.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically) {
                IconBtn(XIcons.Prev, "Назад", size = 52.dp, iconSize = 30.dp, enabled = song != null) { player.prev() }
                PlayBtn(ui.wantPlay, size = 64.dp) { player.toggle() }
                IconBtn(XIcons.Next, "Дальше", size = 52.dp, iconSize = 30.dp, enabled = ui.index + 1 < ui.queue.size) { player.next() }
            }
        }
    }
}

/** `.q-badge`: outlined; filled when it is the Premium stream. */
@Composable
private fun QualityBadge(text: String, hi: Boolean) {
    val x = LocalX.current
    Text(
        text,
        style = t(10, FontWeight.SemiBold, if (hi) x.bg else x.onSurfaceVariant, spacing = .03f).copy(lineHeight = androidx.compose.ui.unit.TextUnit(16f, androidx.compose.ui.unit.TextUnitType.Sp)),
        maxLines = 1,
        modifier = Modifier.clip(RoundedCornerShape(8.dp))
            .then(if (hi) Modifier.background(x.onSurface) else Modifier.border(1.dp, x.outlineVariant, RoundedCornerShape(8.dp)))
            .padding(horizontal = 6.dp),
    )
}

/** `.seek-row`: time | track (loaded, played, thumb on drag) | time. */
@Composable
private fun SeekRow(player: Player) {
    val x = LocalX.current
    val p by player.progress.collectAsStateWithLifecycle()  // stops while the app is not visible
    var drag by remember { mutableStateOf<Float?>(null) }
    val dur = p.durationMs
    val frac = drag ?: if (dur > 0) (p.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f
    val pos = if (drag != null) (drag!! * dur).toLong() else p.positionMs
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(fmtTime(pos), style = t(12, color = x.onSurfaceVariant), textAlign = TextAlign.Center, modifier = Modifier.width(40.dp))
        val trackH by animateDpAsState(if (drag != null) 8.dp else 6.dp, lively())
        val thumb by animateFloatAsState(if (drag != null) 1f else 0f, lively())
        BoxWithConstraints(
            Modifier.weight(1f).height(36.dp).testTag("seek")
                .pointerInput(dur) {
                    if (dur <= 0) return@pointerInput
                    detectTapGestures(
                        onPress = { o ->
                            drag = (o.x / size.width).coerceIn(0f, 1f)
                            if (tryAwaitRelease()) {
                                drag?.let { player.seekTo((it * dur).toLong()) }
                            }
                            drag = null
                        },
                    )
                }
                .pointerInput(dur) {
                    if (dur <= 0) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { o -> drag = (o.x / size.width).coerceIn(0f, 1f) },
                        onHorizontalDrag = { c, _ -> drag = (c.position.x / size.width).coerceIn(0f, 1f) },
                        onDragEnd = {
                            drag?.let { player.seekTo((it * dur).toLong()) }
                            drag = null
                        },
                        onDragCancel = { drag = null },
                    )
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            val w = maxWidth
            Box(Modifier.fillMaxWidth().height(trackH).clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(p.loaded).background(x.outlineVariant.copy(alpha = .7f)))
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac).clip(RoundedCornerShape(999.dp)).background(x.primary))
            }
            Box(
                Modifier.offset(x = w * frac - 7.dp).size(14.dp).graphicsLayer { scaleX = thumb; scaleY = thumb }
                    .shadow(2.dp, CircleShape).clip(CircleShape).background(x.primary),
            )
        }
        Text(fmtTime(dur), style = t(12, color = x.onSurfaceVariant), textAlign = TextAlign.Center, modifier = Modifier.width(40.dp))
    }
}

/** `nav.rail.glass.soft` at the bottom: the five desktop pages, icons only (the desktop's narrow layout). */
@Composable
fun Rail(active: Page, onGo: (Page) -> Unit) {
    val x = LocalX.current
    val items = listOf(
        Page.HOME to (XIcons.Home to "Главная"), Page.SEARCH to (XIcons.Search to "Поиск"),
        Page.LIBRARY to (XIcons.Library to "Библиотека"), Page.QUEUE to (XIcons.Queue to "Очередь"),
        Page.SETTINGS to (XIcons.Settings to "Настройки"),
    )
    BoxWithConstraints(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(28.dp), x.glassFillSoft).padding(6.dp).testTag("rail"),
    ) {
        val itemW = maxWidth / items.size
        val idx = items.indexOfFirst { it.first == active }.coerceAtLeast(0)
        val dropX by animateDpAsState(itemW * idx, lively())
        // `.rail-drop`: the pill that springs to the active page.
        Box(Modifier.offset(x = dropX).width(itemW).height(48.dp).clip(RoundedCornerShape(999.dp)).background(x.secondaryContainer))
        Row(Modifier.fillMaxWidth()) {
            for ((page, iconLabel) in items) {
                val (icon, label) = iconLabel
                val on = page == active
                Box(
                    Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(999.dp)).pressable(1.03f, .92f) { onGo(page) },
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.material3.Icon(icon, label, Modifier.size(24.dp),
                        tint = if (on) x.onSecondaryContainer else x.onSurfaceVariant)
                }
            }
        }
    }
}
