package win.milmanart.xmusic.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.launch
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi

/** The container transform stretches a little on its way (as the desktop's springs do). */
private val MorphBounds = BoundsTransform { _, _ -> spring<Rect>(dampingRatio = .78f, stiffness = 380f) }

/**
 * The floating player: a compact one-row card that hangs over the page and morphs into the full-screen
 * player (shared bounds for the container, a shared element for the cover).
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun SharedTransitionScope.PlayerOverlay(
    ui: PlayerUi,
    player: Player,
    expanded: Boolean,
    bottom: Dp,
    chrome: ChromeState,
    haze: HazeState,
    onExpand: () -> Unit,
    onCollapse: () -> Unit,
    connectUi: ConnectUi = ConnectUi(),
    onOpenDevices: (() -> Unit)? = null,
    onSwitchHere: (() -> Unit)? = null,
) {
    val song = ui.current
    val container = rememberSharedContentState("player")
    val cover = rememberSharedContentState("player-cover")
    AnimatedContent(
        targetState = expanded && song != null,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(220)) },
        label = "player",
    ) { open ->
        if (open) {
            ExpandedPlayer(ui, player, haze, container, cover, this@AnimatedContent, onCollapse,
                connectUi, onOpenDevices, onSwitchHere)
        } else {
            Box(Modifier.fillMaxSize()) {
                AnimatedVisibility(
                    visible = song != null,
                    enter = expandVertically(spring(dampingRatio = .6f, stiffness = 460f)) + fadeIn(tween(120)),
                    exit = shrinkVertically(spring(dampingRatio = .95f, stiffness = 600f)) + fadeOut(tween(140)),
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(start = 12.dp, end = 12.dp, bottom = bottom),
                ) {
                    // Stretched in (scaleY .6 → 1 with a low damping) and squeezed out.
                    val stretch by animateFloatAsState(if (song != null) 1f else .6f,
                        spring(dampingRatio = .6f, stiffness = 420f))
                    Column(
                        Modifier.fillMaxWidth()
                            .graphicsLayer { scaleY = stretch }
                            .onSizeChanged { if (it.height > chrome.playerHeightPx) chrome.playerHeightPx = it.height },
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (ui.remoteDevice != null && onOpenDevices != null) {
                            RemoteBanner(
                                deviceName = ui.remoteDevice,
                                canSwitchHere = onSwitchHere != null && connectUi.ready,
                                onSwitchHere = { onSwitchHere?.invoke() },
                                onOpenDevices = onOpenDevices,
                            )
                        }
                        CompactPlayerBar(ui, player, container, cover, this@AnimatedContent, onExpand,
                            Modifier.fillMaxWidth())
                    }
                }
            }
        }
    }
}

/** `.footer.player`: one row — cover, title + badge / artist line, play, next, a 2 dp progress line inside. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun SharedTransitionScope.CompactPlayerBar(
    ui: PlayerUi,
    player: Player,
    container: SharedTransitionScope.SharedContentState,
    cover: SharedTransitionScope.SharedContentState,
    avs: AnimatedVisibilityScope,
    onExpand: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val song = ui.current
    val p by player.progress.collectAsStateWithLifecycle()
    val frac = if (p.durationMs > 0) (p.positionMs.toFloat() / p.durationMs).coerceIn(0f, 1f) else 0f
    Box(
        modifier.fillMaxWidth()
            .sharedBounds(container, avs, enter = fadeIn(tween(160)), exit = fadeOut(tween(140)), boundsTransform = MorphBounds)
            .pressable(.985f, .97f, onClick = onExpand)
            // Solid on a phone: the list must not show through the bottom card (owner, 30.11.2026).
            .background(x.glassFillStrong, RoundedCornerShape(20.dp))
            .glass(RoundedCornerShape(20.dp), x.glassFillStrong)
            .testTag("player"),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // `.np`
            Box(
                Modifier.size(44.dp).sharedElement(cover, avs, boundsTransform = MorphBounds)
                    .shadow(4.dp, RoundedCornerShape(10.dp), spotColor = Color.Black.copy(alpha = .35f))
                    .clip(RoundedCornerShape(10.dp)).background(x.surfaceContainer),
            ) {
                if (song?.thumb != null) {
                    AsyncImage(model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(song?.title ?: "", style = t(14, FontWeight.SemiBold), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    val badge = ui.badge
                    if (song != null && badge != null) QualityBadge(badge, ui.premium)
                }
                Text(statusLine(ui, song), style = t(13, color = if (ui.load is Load.Error) x.err else x.onSurfaceVariant),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            VocalBtn(ui.vocalOff, size = 48.dp, iconSize = 26.dp) { player.toggleVocal() }
            PlayBtn(ui.wantPlay, size = 52.dp) { player.toggle() }
            IconBtn(XIcons.Next, "Дальше", size = 52.dp, iconSize = 30.dp,
                enabled = ui.index + 1 < ui.queue.size) { player.next() }
        }
        // The played part of the track, along the card's bottom inside.
        Box(
            Modifier.align(Alignment.BottomCenter).padding(start = 14.dp, end = 14.dp, bottom = 6.dp)
                .fillMaxWidth().height(2.dp).clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh),
        ) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(frac).clip(RoundedCornerShape(999.dp)).background(x.primary))
        }
    }
}

/** The full-screen player: the same glass, the blurred grey cover glow, the seek row and the transport. */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun SharedTransitionScope.ExpandedPlayer(
    ui: PlayerUi,
    player: Player,
    haze: HazeState,
    container: SharedTransitionScope.SharedContentState,
    cover: SharedTransitionScope.SharedContentState,
    avs: AnimatedVisibilityScope,
    onCollapse: () -> Unit,
    connectUi: ConnectUi = ConnectUi(),
    onOpenDevices: (() -> Unit)? = null,
    onSwitchHere: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val song = ui.current
    Box(
        Modifier.fillMaxSize()
            .sharedBounds(container, avs, enter = fadeIn(tween(220)), exit = fadeOut(tween(160)), boundsTransform = MorphBounds)
            .hazeEffect(haze, HazeStyle(
                backgroundColor = x.glassFillStrong,
                tints = listOf(HazeTint(x.glassFillStrong)),
                blurRadius = 24.dp,
                noiseFactor = 0f,
            ))
            .background(x.glassFillStrong)
            // The page and the rail behind must not react while the player is open.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent().changes.forEach { it.consume() }
                }
            }
            .testTag("player-full"),
    ) {
        if (song?.thumb != null) {
            AsyncImage(
                model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop,
                colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }),
                modifier = Modifier.matchParentSize().graphicsLayer { scaleX = 1.7f; scaleY = 1.7f; alpha = .18f }.blur(70.dp),
            )
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconBtn(XIcons.Down, "Свернуть", size = 48.dp, iconSize = 28.dp) { onCollapse() }
                Spacer(Modifier.weight(1f))
                if (onOpenDevices != null) {
                    IconBtn(XIcons.Devices, "Устройства", size = 48.dp, iconSize = 26.dp,
                        on = connectUi.ready || ui.remoteDevice != null) { onOpenDevices() }
                }
            }
            if (ui.remoteDevice != null && onOpenDevices != null) {
                RemoteBanner(
                    deviceName = ui.remoteDevice,
                    canSwitchHere = onSwitchHere != null && connectUi.ready,
                    onSwitchHere = { onSwitchHere?.invoke() },
                    onOpenDevices = onOpenDevices,
                    modifier = Modifier.padding(top = 4.dp, bottom = 6.dp),
                )
            }
            Box(
                Modifier.padding(top = 4.dp, bottom = 18.dp).fillMaxWidth()
                    .sharedElement(cover, avs, boundsTransform = MorphBounds)
                    .aspectRatio(1f).shadow(12.dp, RoundedCornerShape(20.dp), spotColor = Color.Black.copy(alpha = .45f))
                    .clip(RoundedCornerShape(20.dp)).background(x.surfaceContainer),
            ) {
                if (song?.thumb != null) {
                    AsyncImage(model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
                Text(song?.title ?: "", style = t(22, FontWeight.SemiBold).copy(lineHeight = TextUnit(27f, TextUnitType.Sp)),
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                val badge = ui.badge
                if (song != null && badge != null) {
                    Spacer(Modifier.width(8.dp))
                    QualityBadge(badge, ui.premium)
                }
                Spacer(Modifier.width(8.dp))
                VocalBtn(ui.vocalOff, size = 52.dp, iconSize = 28.dp) { player.toggleVocal() }
            }
            Text(statusLine(ui, song), style = t(15, color = if (ui.load is Load.Error) x.err else x.onSurfaceVariant),
                maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
            Spacer(Modifier.height(18.dp))
            SeekRow(player)
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconBtn(XIcons.Prev, "Назад", size = 64.dp, iconSize = 34.dp, enabled = song != null) { player.prev() }
                PlayBtn(ui.wantPlay, size = 76.dp) { player.toggle() }
                IconBtn(XIcons.Next, "Дальше", size = 64.dp, iconSize = 34.dp,
                    enabled = ui.index + 1 < ui.queue.size) { player.next() }
            }
            Spacer(Modifier.height(16.dp))
        }
    }
}

/** The artist line doubles as the loading status (as on the PC). */
private fun statusLine(ui: PlayerUi, song: Song?): String {
    if (song == null) return ""
    return when (val l = ui.load) {
        is Load.Error -> "Ошибка: " + l.message
        is Load.Ad -> "Реклама YouTube · ${l.secondsLeft} с"
        is Load.Resolving -> "Получаю поток…"
        is Load.Waiting -> if (ui.wantPlay) "Загрузка…" else song.artistLine
        // Vocal removal on but the instrumental is not ready yet (the desktop's wording).
        else -> if (ui.vocalOff && !ui.vocalReady && ui.playing) "Готовлю минус…" else song.artistLine
    }
}

/** The mic button: plain `Mic` off, `MicOff` in the primary colour on a primary-container circle when on. */
@Composable
private fun VocalBtn(on: Boolean, size: Dp, iconSize: Dp, onClick: () -> Unit) {
    val x = LocalX.current
    if (!on) {
        IconBtn(XIcons.Mic, "Убрать вокал", size = size, iconSize = iconSize, onClick = onClick)
    } else {
        Box(
            Modifier.size(size).clip(CircleShape).pressable(.88f, onClick = onClick)
                .background(x.primary.copy(alpha = .14f)),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.material3.Icon(XIcons.MicOff, "Вернуть вокал", Modifier.size(iconSize), tint = x.primary)
        }
    }
}

/** `.q-badge`: outlined; filled when it is the Premium stream. */
@Composable
private fun QualityBadge(text: String, hi: Boolean) {
    val x = LocalX.current
    Text(
        text,
        style = t(10, FontWeight.SemiBold, if (hi) x.bg else x.onSurfaceVariant, spacing = .03f).copy(lineHeight = TextUnit(16f, TextUnitType.Sp)),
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
fun Rail(active: Page, enabled: Boolean = true, onGo: (Page) -> Unit) {
    val x = LocalX.current
    val items = listOf(
        Page.HOME to (XIcons.Home to "Главная"), Page.SEARCH to (XIcons.Search to "Поиск"),
        Page.LIBRARY to (XIcons.Library to "Библиотека"), Page.QUEUE to (XIcons.Queue to "Очередь"),
        Page.SETTINGS to (XIcons.Settings to "Настройки"),
    )
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            // Opaque on a phone: a blur behind an opaque fill is invisible work (owner, 30.11.2026).
            .glass(RoundedCornerShape(28.dp), x.glassFillStrong)
            .padding(6.dp).testTag("rail"),
    ) {
        val itemW = maxWidth / items.size
        val idx = items.indexOfFirst { it.first == active }.coerceAtLeast(0)
        // `.rail-drop`: the edge on the side of travel runs ahead (a stiff spring), the trailing edge follows (a soft
        // one) — the pill stretches towards the page and settles back to its width when the target arrives.
        val lead = spring<Dp>(dampingRatio = .8f, stiffness = 900f)
        val trail = spring<Dp>(dampingRatio = .75f, stiffness = 260f)
        val left = remember { Animatable(itemW * idx, Dp.VectorConverter) }
        val right = remember { Animatable(itemW * (idx + 1), Dp.VectorConverter) }
        LaunchedEffect(idx, itemW) {
            val l = itemW * idx
            val r = itemW * (idx + 1)
            val rightward = l >= left.value
            launch { left.animateTo(l, if (rightward) trail else lead) }
            launch { right.animateTo(r, if (rightward) lead else trail) }
        }
        Box(
            Modifier.offset(x = left.value).width((right.value - left.value).coerceAtLeast(0.dp)).height(48.dp)
                .clip(RoundedCornerShape(999.dp)).background(x.secondaryContainer),
        )
        Row(Modifier.fillMaxWidth()) {
            for ((page, iconLabel) in items) {
                val (icon, label) = iconLabel
                val on = page == active
                Box(
                    Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(999.dp))
                        .pressable(1.03f, .92f, enabled = enabled) { onGo(page) },
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.material3.Icon(icon, label, Modifier.size(24.dp),
                        tint = if (on) x.onSecondaryContainer else x.onSurfaceVariant)
                }
            }
        }
    }
}
