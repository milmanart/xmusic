package win.milmanart.xmusic.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import coil3.compose.AsyncImage
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.tr
import kotlin.math.roundToInt

// ---- material ----------------------------------------------------------------------------------------------------

/** `.glass`: matte fill, a light rim at the top, a 1 px edge and a small tight shadow. */
@Composable
fun Modifier.glass(shape: Shape, fill: Color = LocalX.current.glassFill): Modifier {
    val x = LocalX.current
    return this
        .shadow(4.dp, shape, ambientColor = Color.Black.copy(alpha = .06f), spotColor = Color.Black.copy(alpha = .14f))
        .clip(shape)
        .background(fill)
        .background(Brush.verticalGradient(0f to x.glassRim, .55f to Color.Transparent))
        .border(1.dp, x.glassEdge, shape)
}

/**
 * A floating card: the page behind it is blurred for real (Haze, 24 dp) and tinted with the card's glass fill,
 * then the usual glass fill, rim, edge and shadow go on top. Where the platform cannot blur, Haze draws the
 * opaque [XColors.glassFillStrong] scrim instead, so the card stays readable.
 */
@Composable
fun Modifier.glassLive(shape: Shape, haze: HazeState, fill: Color = LocalX.current.glassFill): Modifier {
    val x = LocalX.current
    return this
        .hazeEffect(
            haze,
            HazeStyle(
                tints = listOf(HazeTint(fill.copy(alpha = fill.alpha * .5f))),
                blurRadius = 24.dp,
                noiseFactor = 0f,
                fallbackTint = HazeTint(x.glassFillStrong),
            ),
        )
        .glass(shape, fill)
}

/** Right-click (secondary mouse button) context action without blocking primary clicks or touch gestures. */
fun Modifier.onSecondaryClick(enabled: Boolean = true, onContextMenu: () -> Unit): Modifier {
    if (!enabled) return this
    return pointerInput(onContextMenu) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent()
                if (event.type == PointerEventType.Press && event.buttons.isSecondaryPressed) {
                    event.changes.forEach { it.consume() }
                    onContextMenu()
                }
            }
        }
    }
}

/** [pressable] with a long press and secondary-click (RMB): same press/hover/focus feedback, plus [onLongPress]. */
@Composable
fun Modifier.pressableLong(
    sx: Float,
    sy: Float = sx,
    onLongPress: (() -> Unit)? = null,
    focusShape: Shape = RoundedCornerShape(16.dp),
    hoverHighlight: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    onClick: () -> Unit,
): Modifier {
    val x = LocalX.current
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val px by animateFloatAsState(if (pressed) sx else 1f, lively())
    val py by animateFloatAsState(if (pressed) sy else 1f, lively())
    val hoverTint = x.onSurface.copy(alpha = if (x.dark) 0.06f else 0.045f)
    return this
        .graphicsLayer { scaleX = px; scaleY = py }
        .hoverable(source)
        .pointerHoverIcon(PointerIcon.Hand)
        .then(if (focused) Modifier.border(2.dp, x.primary, focusShape) else Modifier)
        .then(if (hoverHighlight && hovered) Modifier.drawWithContent {
            drawContent()
            drawRect(hoverTint)
        } else Modifier)
        .onSecondaryClick(enabled = onLongPress != null) { onLongPress?.invoke() }
        .combinedClickable(interactionSource = source, indication = null, onLongClick = onLongPress, onClick = onClick)
}

/** Press, hover, hand cursor and keyboard focus-ring feedback (`:active` / `:hover` / `:focus-visible`). */
@Composable
fun Modifier.pressable(
    sx: Float,
    sy: Float = sx,
    enabled: Boolean = true,
    focusShape: Shape = RoundedCornerShape(14.dp),
    hoverHighlight: Boolean = true,
    interactionSource: MutableInteractionSource? = null,
    onClick: () -> Unit,
): Modifier {
    val x = LocalX.current
    val source = interactionSource ?: remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val hovered by source.collectIsHoveredAsState()
    val focused by source.collectIsFocusedAsState()
    val px by animateFloatAsState(if (pressed) sx else 1f, lively())
    val py by animateFloatAsState(if (pressed) sy else 1f, lively())
    val hoverTint = x.onSurface.copy(alpha = if (x.dark) 0.07f else 0.05f)
    return this
        .graphicsLayer { scaleX = px; scaleY = py }
        .hoverable(source, enabled = enabled)
        .then(if (enabled) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier)
        .then(if (enabled && focused) Modifier.border(2.dp, x.primary, focusShape) else Modifier)
        .then(if (enabled && hoverHighlight && hovered) Modifier.drawWithContent {
            drawContent()
            drawRect(hoverTint)
        } else Modifier)
        .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
}

fun Modifier.copyableText(
    text: String,
    onCopy: ((String) -> Unit)?,
    onTap: (() -> Unit)? = null,
): Modifier {
    val canCopy = onCopy != null && text.isNotBlank()
    val cursorMod = if (onTap != null) Modifier.pointerHoverIcon(PointerIcon.Hand) else Modifier
    if (!canCopy) return if (onTap == null) this else this.then(cursorMod).clickable(onClick = onTap)
    return this
        .then(cursorMod)
        .onSecondaryClick(enabled = true) { onCopy?.invoke(text) }
        .combinedClickable(
            interactionSource = null,
            indication = null,
            onLongClickLabel = tr("Копировать", "Copy"),
            onLongClick = { onCopy?.invoke(text) },
            onClick = onTap ?: {},
        )
}

// ---- controls ----------------------------------------------------------------------------------------------------

/** `.icon-btn`: 40 dp circle, on-surface-variant icon. */
@Composable
fun IconBtn(
    icon: ImageVector,
    desc: String,
    size: Dp = 40.dp,
    iconSize: Dp = 24.dp,
    on: Boolean = false,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val x = LocalX.current
    Box(
        modifier.size(size).clip(CircleShape)
            .pressable(.88f, enabled = enabled, focusShape = CircleShape, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(iconSize),
            tint = when { on -> x.primary; enabled -> x.onSurfaceVariant; else -> x.outlineVariant })
    }
}

/** `.play-btn`: 46 dp primary circle with a soft shadow. */
@Composable
fun PlayBtn(playing: Boolean, size: Dp = 46.dp, onClick: () -> Unit) {
    val x = LocalX.current
    Box(
        Modifier.size(size)
            .shadow(6.dp, CircleShape, ambientColor = x.primary.copy(alpha = .5f), spotColor = x.primary.copy(alpha = .5f))
            .clip(CircleShape)
            .background(x.primary)
            .pressable(1.08f, .88f, focusShape = CircleShape, hoverHighlight = false, onClick = onClick)
            .testTag("play"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(if (playing) XIcons.Pause else XIcons.Play,
            if (playing) tr("Пауза", "Pause") else tr("Играть", "Play"), Modifier.size(size * 0.5f), tint = x.onPrimary)
    }
}

/** `.btn.primary` / `.btn.tonal`: 40 dp pill, 600 weight. */
@Composable
fun Btn(
    text: String,
    icon: ImageVector?,
    primary: Boolean,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val x = LocalX.current
    val bg = if (primary) x.primary else x.tonalFill
    val fg = if (primary) x.onPrimary else x.onSecondaryContainer
    val pill = RoundedCornerShape(999.dp)
    Row(
        modifier.height(40.dp)
            .graphicsLayer { alpha = if (enabled) 1f else .5f }
            .clip(pill)
            .background(bg)
            .pressable(1.05f, .9f, enabled = enabled, focusShape = pill, hoverHighlight = !primary, onClick = onClick)
            .padding(horizontal = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = fg)
        Text(text, style = t(14, FontWeight.SemiBold, fg), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** `.segment`: tonal track with a sliding spring pill under the selected option. */
@Composable
fun <T> Segment(options: List<Pair<T, String>>, value: T, onChange: (T) -> Unit) {
    val x = LocalX.current
    val density = LocalDensity.current
    val pillShape = RoundedCornerShape(999.dp)
    val selectedIdx = options.indexOfFirst { it.first == value }.coerceAtLeast(0)
    val bounds = remember(options.size) { mutableStateMapOf<Int, Pair<Float, Float>>() }
    val pillX = remember { Animatable(0f) }
    val pillW = remember { Animatable(0f) }
    var initialized by remember { mutableStateOf(false) }

    val target = bounds[selectedIdx]
    LaunchedEffect(selectedIdx, target, options.size) {
        val b = target ?: return@LaunchedEffect
        if (!initialized || pillW.value <= 0f) {
            pillX.snapTo(b.first)
            pillW.snapTo(b.second)
            initialized = true
        } else {
            launch { pillX.animateTo(b.first, lively()) }
            launch { pillW.animateTo(b.second, lively()) }
        }
    }

    Box(
        Modifier.clip(pillShape).background(x.surfaceContainerHigh).padding(4.dp),
    ) {
        if (initialized && pillW.value > 0f) {
            val widthDp = with(density) { pillW.value.toDp() }
            Box(
                Modifier
                    .offset { IntOffset(pillX.value.roundToInt(), 0) }
                    .width(widthDp)
                    .height(34.dp)
                    .shadow(1.dp, pillShape)
                    .clip(pillShape)
                    .background(x.secondaryContainer),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(0.dp)) {
            options.forEachIndexed { idx, (v, label) ->
                val sel = v == value
                Box(
                    Modifier
                        .height(34.dp)
                        .onGloballyPositioned { coords ->
                            val xPos = coords.positionInParent().x
                            val w = coords.size.width.toFloat()
                            val prev = bounds[idx]
                            if (prev == null || prev.first != xPos || prev.second != w) {
                                bounds[idx] = xPos to w
                            }
                        }
                        .clip(pillShape)
                        .then(if (sel && !initialized) Modifier.background(x.secondaryContainer) else Modifier)
                        .pressable(1.03f, .92f, focusShape = pillShape, hoverHighlight = !sel) { onChange(v) }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        label,
                        style = t(13, FontWeight.SemiBold, if (sel) x.onSecondaryContainer else x.onSurfaceVariant),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

// ---- horizontal shelf wrapper ------------------------------------------------------------------------------------

/**
 * Horizontal [LazyRow] enhanced for desktop mice:
 * - on MEDIUM/EXPANDED shows glass prev/next buttons (`‹` / `›`) when scrolling is possible,
 * - supports Shift+Wheel and horizontal mouse wheel scrolling,
 * - shows a subtle monochrome [PlatformHorizontalScrollbar] on desktop.
 * On COMPACT (< 600 dp) renders a plain touch [LazyRow] without extra chrome.
 */
@Composable
fun HorizontalShelfRow(
    modifier: Modifier = Modifier,
    state: LazyListState = rememberLazyListState(),
    contentPadding: PaddingValues = PaddingValues(0.dp),
    horizontalArrangement: Arrangement.Horizontal = Arrangement.spacedBy(12.dp),
    content: LazyListScope.() -> Unit,
) {
    val layout = LocalWindowLayout.current
    if (layout == WindowLayout.COMPACT) {
        LazyRow(
            modifier = modifier,
            state = state,
            contentPadding = contentPadding,
            horizontalArrangement = horizontalArrangement,
            content = content,
        )
        return
    }
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    var viewportWidthPx by remember { mutableIntStateOf(0) }
    val scrollStepPx = (viewportWidthPx * 0.72f).coerceAtLeast(280f)

    Box(
        modifier
            .fillMaxWidth()
            .onSizeChanged { viewportWidthPx = it.width }
            .pointerInput(state) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Scroll) {
                            val change = event.changes.firstOrNull() ?: continue
                            val delta = change.scrollDelta
                            val horizontalPx = when {
                                delta.x != 0f -> delta.x * 64f
                                event.keyboardModifiers.isShiftPressed && delta.y != 0f -> delta.y * 64f
                                else -> 0f
                            }
                            if (horizontalPx != 0f) {
                                change.consume()
                                scope.launch { state.scrollBy(horizontalPx) }
                            }
                        }
                    }
                }
            },
    ) {
        LazyRow(
            modifier = Modifier.fillMaxWidth(),
            state = state,
            contentPadding = contentPadding,
            horizontalArrangement = horizontalArrangement,
            content = content,
        )
        AnimatedVisibility(
            visible = state.canScrollBackward,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier.align(Alignment.CenterStart).padding(start = 6.dp),
        ) {
            ShelfNavButton(
                icon = XIcons.ChevronLeft,
                desc = tr("Прокрутить влево", "Scroll left"),
                tag = "shelf-prev",
            ) {
                scope.launch { state.animateScrollBy(-scrollStepPx, soft()) }
            }
        }
        AnimatedVisibility(
            visible = state.canScrollForward,
            enter = fadeIn(tween(150)),
            exit = fadeOut(tween(150)),
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = 6.dp),
        ) {
            ShelfNavButton(
                icon = XIcons.ChevronRight,
                desc = tr("Прокрутить вправо", "Scroll right"),
                tag = "shelf-next",
            ) {
                scope.launch { state.animateScrollBy(scrollStepPx, soft()) }
            }
        }
        PlatformHorizontalScrollbar(
            state = state,
            modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun ShelfNavButton(icon: ImageVector, desc: String, tag: String, onClick: () -> Unit) {
    val x = LocalX.current
    Box(
        Modifier.size(36.dp)
            .glass(CircleShape, x.glassFillStrong)
            .pressable(.9f, focusShape = CircleShape, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, Modifier.size(22.dp), tint = x.onSurface)
    }
}

// ---- page pieces -------------------------------------------------------------------------------------------------

/** `.page-title`: 26 / 700, tight tracking. */
@Composable
fun PageTitle(text: String, trailing: (@Composable () -> Unit)? = null) {
    if (trailing == null) {
        Text(text, style = t(26, FontWeight.Bold, spacing = -.02f), modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 12.dp))
    } else {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(text, style = t(26, FontWeight.Bold, spacing = -.02f), modifier = Modifier.weight(1f))
            trailing()
        }
    }
}

/** `.section-title`: 18 / 600. */
@Composable
fun SectionTitle(text: String) {
    Text(text, style = t(18, FontWeight.SemiBold), modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 12.dp))
}

/** `.empty.glass.card`: centred big line, muted line, optional button. */
@Composable
fun EmptyCard(big: String, muted: String? = null, button: (@Composable () -> Unit)? = null) {
    val x = LocalX.current
    Column(
        Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)).padding(horizontal = 24.dp, vertical = 56.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(big, style = t(20, FontWeight.SemiBold), textAlign = TextAlign.Center)
        if (muted != null) Text(muted, style = t(14, color = x.onSurfaceVariant), textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 6.dp))
        if (button != null) {
            Spacer(Modifier.height(18.dp))
            button()
        }
    }
}

@Composable
fun ErrorCard(message: String) = EmptyCard(tr("Не получилось", "Something went wrong"), message)

/** `.skeleton` rows inside a `.tracks.glass` card while a page loads. */
@Composable
fun SkeletonRows(n: Int) {
    val x = LocalX.current
    val transition = rememberInfiniteTransition()
    val shift by transition.animateFloat(0f, 1f, infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart))
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)).padding(6.dp)) {
        repeat(n) {
            Box(
                Modifier.padding(6.dp).fillMaxWidth().height(52.dp).clip(RoundedCornerShape(14.dp)).background(
                    Brush.linearGradient(
                        listOf(x.surfaceContainer, x.surfaceContainerHigh, x.surfaceContainer),
                        start = androidx.compose.ui.geometry.Offset(-600f + 1200f * shift, 0f),
                        end = androidx.compose.ui.geometry.Offset(600f + 1200f * shift, 0f),
                    ),
                ),
            )
        }
    }
}

/** A square cover with the `.art` placeholder fill. */
@Composable
fun Art(url: String?, modifier: Modifier, radius: Dp) {
    val x = LocalX.current
    Box(modifier.clip(RoundedCornerShape(radius)).background(x.surfaceContainer)) {
        if (url != null) AsyncImage(model = url, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
    }
}

/** One name of `Song.artistLine`: where it starts and ends in that line, and where it opens. */
data class ArtistSpan(val start: Int, val end: Int, val name: String, val id: String)

/** The names of [Song.artistLine] with their places in it; a blank name keeps its place but gets no span. */
fun artistSpans(song: Song): List<ArtistSpan> {
    var offset = 0
    return buildList {
        song.artists.forEachIndexed { index, name ->
            if (index > 0) offset += 2  // the ", " that artistLine puts between the names
            if (name.isNotBlank()) add(ArtistSpan(offset, offset + name.length, name, song.artistIds.getOrNull(index).orEmpty()))
            offset += name.length
        }
    }
}

/**
 * The artist line as one line of names (the desktop's `.artist-link`s): a tap on a name opens that artist, a long press
 * or right-click copies the line, hover underlines the pointed artist name, a tap beside the names goes to [onTap].
 */
@Composable
fun ArtistLine(
    song: Song,
    color: Color,
    onOpenArtist: ((String, String) -> Unit)?,
    onCopy: ((String) -> Unit)? = null,
    onTap: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    size: Int = 13,
    previewEnabled: Boolean = true,
) {
    val line = song.artistLine
    val spans = remember(song) { artistSpans(song) }
    if (onOpenArtist == null || spans.isEmpty()) {
        Text(line, style = t(size, color = color), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = modifier.copyableText(line, onCopy, onTap))
        return
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var lineHeightPx by remember(song) { mutableIntStateOf(0) }
    var hoveredIdx by remember(song) { mutableIntStateOf(-1) }
    var previewIdx by remember(song) { mutableIntStateOf(-1) }
    val previewInteraction = remember { MutableInteractionSource() }
    val previewHovered by previewInteraction.collectIsHoveredAsState()
    val openArtist by rememberUpdatedState(onOpenArtist)
    val copy by rememberUpdatedState(onCopy)
    val tap by rememberUpdatedState(onTap)
    val previewHost = LocalDesktopPlaybackUi.current
    val previewLoader = previewHost?.bindings?.previewArtist
    val previewLoaderState = rememberUpdatedState(previewLoader)
    val previewHasLoader = previewLoader != null
    val previewSession = previewHost?.bindings?.account?.sessionGeneration ?: 0L
    val previewLanguage = Lang.current
    val canPreview = isDesktopPlatform && previewEnabled
    LaunchedEffect(hoveredIdx, spans, previewHovered, canPreview) {
        if (!canPreview) {
            previewIdx = -1
        } else if (hoveredIdx in spans.indices) {
            if (previewIdx != hoveredIdx) previewIdx = -1
            delay(TRACK_HOVER_WARM_DELAY_MS)
            previewIdx = hoveredIdx
        } else if (previewIdx >= 0 && !previewHovered) {
            // Short grace period lets the pointer travel from the underlined name to the preview action.
            delay(ARTIST_PREVIEW_GRACE_MS)
            if (hoveredIdx !in spans.indices && !previewHovered) previewIdx = -1
        }
    }
    val annotated = remember(line, spans, hoveredIdx) {
        buildAnnotatedString {
            append(line)
            if (hoveredIdx in spans.indices) {
                val s = spans[hoveredIdx]
                addStyle(SpanStyle(textDecoration = TextDecoration.Underline), s.start, s.end)
            }
        }
    }
    Column {
        Text(
            annotated,
            style = t(size, color = color),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            onTextLayout = { layout = it },
            modifier = modifier
                .onSizeChanged { lineHeightPx = it.height }
                .pointerHoverIcon(if (hoveredIdx >= 0) PointerIcon.Hand else PointerIcon.Default)
                .onSecondaryClick(enabled = onCopy != null && line.isNotBlank()) { copy?.invoke(line) }
                .pointerInput(song, spans) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent()
                            when (event.type) {
                                PointerEventType.Move, PointerEventType.Enter -> {
                                    val pos = event.changes.firstOrNull()?.position
                                    val offset = if (pos != null) layout?.getOffsetForPosition(pos) ?: -1 else -1
                                    hoveredIdx = spans.indexOfFirst { offset >= it.start && offset < it.end }
                                }
                                PointerEventType.Exit -> hoveredIdx = -1
                                else -> Unit
                            }
                        }
                    }
                }
                .pointerInput(song, spans) {
                    detectTapGestures(
                        onLongPress = { copy?.invoke(line) },
                        onTap = { position ->
                            val offset = layout?.getOffsetForPosition(position) ?: -1
                            val span = spans.firstOrNull { offset >= it.start && offset < it.end }
                            if (span != null) openArtist(span.id, span.name) else tap?.invoke()
                        },
                    )
                },
        )
        // Keep the pill reachable while the pointer travels from the underlined name to the action:
        // leaving the text sets hoveredIdx = -1, so only require a known preview span during the grace period.
        // The pill lives in a Popup so it never changes the height of TrackRow / MiniPlayerBar.
        if (canPreview && previewIdx in spans.indices && (hoveredIdx < 0 || previewIdx == hoveredIdx)) {
            val span = spans[previewIdx]
            val x = LocalX.current
            val pill = RoundedCornerShape(999.dp)
            val gap = with(LocalDensity.current) { 3.dp.roundToPx() }
            val loadKey = ArtistPreviewKey(span.id, previewSession, previewLanguage)
            var previewArtistData by remember(loadKey) { mutableStateOf<TrackArtist?>(null) }
            LaunchedEffect(loadKey, previewHasLoader) {
                previewArtistData = null
                if (span.id.isBlank() || !previewHasLoader) return@LaunchedEffect
                val loader = previewLoaderState.value ?: return@LaunchedEffect
                val result = try {
                    loader(span.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }
                previewArtistData = result
            }
            val closePreview: () -> Unit = {
                previewIdx = -1
                hoveredIdx = -1
            }
            val openFromPreview: () -> Unit = {
                closePreview()
                openArtist?.invoke(span.id, span.name)
            }
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, lineHeightPx + gap),
                properties = PopupProperties(focusable = true),
            ) {
                val loadedArtist = previewArtistData
                if (loadedArtist != null) {
                    ArtistPreviewCard(
                        name = span.name,
                        artist = loadedArtist,
                        previewInteraction = previewInteraction,
                        onOpen = openFromPreview,
                        onDismiss = closePreview,
                    )
                } else {
                    Row(
                        Modifier.clip(pill)
                            .glass(pill, x.glassFillStrong)
                            .hoverable(previewInteraction)
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag("artist-preview"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            span.name,
                            style = t(12, FontWeight.SemiBold),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text("·", style = t(12, color = x.onSurfaceVariant), maxLines = 1)
                        ArtistPreviewAction(onOpen = openFromPreview, onDismiss = closePreview)
                    }
                }
            }
        }
    }
}

/**
 * `.trow`: number, 44 dp thumb, title + artists, duration. The current track gets the secondary container.
 * When [compact] is true (e.g. inside NowPlayingPane queue or compact home shelves), number and duration are hidden
 * and spacing/thumb shrink so the title keeps >= 120–150 dp even in narrow side panes.
 */
@Composable
fun TrackRow(
    n: Int,
    song: Song,
    current: Boolean,
    onOpenArtist: ((String, String) -> Unit)? = null,
    onLongPress: (() -> Unit)? = null,
    compact: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    warmEnabled: Boolean = true,
    offline: Boolean = false,
    previewEnabled: Boolean = true,
    onClick: () -> Unit,
) {
    val x = LocalX.current
    val fg = if (current) x.onSecondaryContainer else x.onSurface
    val sub = if (current) x.onSecondaryContainer.copy(alpha = .8f) else x.onSurfaceVariant
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val interactions = LocalTrackInteractions.current
    val likeState = interactions?.likeState(song.videoId)
    val likeRevealed = interactions != null &&
        (hovered || focused || likeState?.liked == true || likeState?.pending == true)
    LaunchedEffect(interactions, song.videoId, hovered, warmEnabled, current, offline) {
        if (interactions != null && warmEnabled && !offline && hovered && !current && song.videoId.isNotBlank()) {
            delay(TRACK_HOVER_WARM_DELAY_MS)
            interactions.warmTrack(song.videoId)
        }
    }
    LaunchedEffect(interactions, song.videoId, hovered, focused, warmEnabled, offline) {
        if (interactions != null && interactions.signedIn && !offline && (hovered || focused) &&
            likeState?.liked == null
        ) {
            interactions.requestLike(song.videoId)
        }
    }
    val shape = RoundedCornerShape(14.dp)
    val bg = when {
        current -> x.secondaryContainer
        hovered -> x.surfaceContainer
        else -> Color.Transparent
    }
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = if (compact) 48.dp else 56.dp)
            .clip(shape)
            .background(bg)
            .then(if (focused) Modifier.border(2.dp, x.primary, shape) else Modifier)
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .onSecondaryClick(enabled = onLongPress != null) { onLongPress?.invoke() }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onLongClick = onLongPress,
                onClick = onClick,
            )
            .padding(horizontal = if (compact) 8.dp else 10.dp, vertical = if (compact) 4.dp else 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 10.dp else 12.dp),
    ) {
        if (!compact) {
            Text("$n", style = t(13, color = sub), textAlign = TextAlign.End, modifier = Modifier.width(28.dp))
        }
        Art(song.thumb, Modifier.size(if (compact) 40.dp else 44.dp), if (compact) 8.dp else 10.dp)
        Column(Modifier.weight(1f)) {
            Text(
                song.title,
                style = t(14, FontWeight.SemiBold, fg),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("track-title"),
            )
            ArtistLine(song, sub, onOpenArtist, onTap = onClick, previewEnabled = previewEnabled)
        }
        if (!compact) {
            Text(
                if (song.durationMs > 0) fmtTime(song.durationMs) else "",
                style = t(13, color = sub),
                textAlign = TextAlign.End,
                modifier = Modifier.width(50.dp),
            )
        }
        if (likeRevealed && interactions != null) {
            TrackRowLikeButton(interactions, song.videoId, compact)
        }
        trailing?.invoke()
    }
}

/** `.tracks.glass`: the card that holds the rows. */
@Composable
fun TrackList(songs: List<Song>, currentId: String?, onOpenArtist: ((String, String) -> Unit)? = null,
              onLongPress: ((Song) -> Unit)? = null, onPlay: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)).padding(6.dp).testTag("tracks")) {
        songs.forEachIndexed { i, s ->
            TrackRow(i + 1, s, s.videoId == currentId, onOpenArtist, onLongPress?.let { { it(s) } }) { onPlay(i) }
        }
    }
}

/** `.tile.glass.lift`: 172 px card, 12 px-rounded square art, title 600, subtitle 12. */
@Composable
fun TileCard(
    tile: Tile,
    width: Dp = 160.dp,
    onLongPress: (() -> Unit)? = null,
    warmEnabled: Boolean = true,
    onClick: () -> Unit,
) {
    val x = LocalX.current
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val interactions = LocalTrackInteractions.current
    LaunchedEffect(interactions, tile.kind, tile.id, hovered, warmEnabled) {
        if (interactions != null && warmEnabled && hovered &&
            tile.kind == Tile.Kind.SONG && tile.id.isNotBlank()
        ) {
            delay(TRACK_HOVER_WARM_DELAY_MS)
            interactions.warmTrack(tile.id)
        }
    }
    val liftY by animateDpAsState(if (hovered) (-3).dp else 0.dp, soft())
    val overlayAlpha by animateFloatAsState(if (hovered) 1f else 0f, soft())
    val overlayScale by animateFloatAsState(if (hovered) 1f else 0.85f, lively())
    val cardShape = RoundedCornerShape(18.dp)
    val sizeMod = if (width == Dp.Unspecified) {
        Modifier.fillMaxWidth()
    } else {
        Modifier.width(if (tile.wide && width == 160.dp) 220.dp else width)
    }
    val playable = tile.kind in setOf(Tile.Kind.SONG, Tile.Kind.ALBUM, Tile.Kind.PLAYLIST)
    val artRadius = if (tile.kind in setOf(Tile.Kind.ARTIST, Tile.Kind.PROFILE)) 999.dp else 12.dp
    Column(
        sizeMod
            .graphicsLayer { translationY = liftY.toPx() }
            .glass(cardShape)
            .pressableLong(
                .985f, .97f,
                onLongPress = onLongPress,
                focusShape = cardShape,
                interactionSource = interaction,
                onClick = onClick,
            )
            .padding(10.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(if (tile.wide) 16f / 9f else 1f)) {
            Art(tile.thumb, Modifier.fillMaxSize(), artRadius)
            if (playable && overlayAlpha > 0.01f) {
                Box(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(38.dp)
                        .graphicsLayer {
                            alpha = overlayAlpha
                            scaleX = overlayScale
                            scaleY = overlayScale
                        }
                        .shadow(6.dp, CircleShape, ambientColor = Color.Black.copy(alpha = .4f), spotColor = Color.Black.copy(alpha = .4f))
                        .clip(CircleShape)
                        .background(x.primary),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(XIcons.Play, null, Modifier.size(19.dp), tint = x.onPrimary)
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text(tile.title, style = t(14, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(tile.subtitle, style = t(12, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

fun fmtTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "$h:${m.toString().padStart(2, '0')}:${sec.toString().padStart(2, '0')}"
    else "$m:${sec.toString().padStart(2, '0')}"
}

fun greeting(hour: Int): String = when {
    hour < 5 -> tr("Доброй ночи", "Good night")
    hour < 12 -> tr("Доброе утро", "Good morning")
    hour < 18 -> tr("Добрый день", "Good afternoon")
    else -> tr("Добрый вечер", "Good evening")
}
