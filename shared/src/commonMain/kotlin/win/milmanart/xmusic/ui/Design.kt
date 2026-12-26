package win.milmanart.xmusic.ui

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.tr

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

/** [pressable] with a long press: the same press feedback, plus [onLongPress] (null = none). */
@Composable
fun Modifier.pressableLong(sx: Float, sy: Float = sx, onLongPress: (() -> Unit)? = null, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val px by animateFloatAsState(if (pressed) sx else 1f, lively())
    val py by animateFloatAsState(if (pressed) sy else 1f, lively())
    return this
        .graphicsLayer { scaleX = px; scaleY = py }
        .combinedClickable(interactionSource = source, indication = null, onLongClick = onLongPress, onClick = onClick)
}

/** Press feedback of the desktop (`:active { transform: scale(...) }` on --spring-lively). */
@Composable
fun Modifier.pressable(sx: Float, sy: Float = sx, enabled: Boolean = true, onClick: () -> Unit): Modifier {
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val px by animateFloatAsState(if (pressed) sx else 1f, lively())
    val py by animateFloatAsState(if (pressed) sy else 1f, lively())
    return this
        .graphicsLayer { scaleX = px; scaleY = py }
        .clickable(interactionSource = source, indication = null, enabled = enabled, onClick = onClick)
}

internal fun Modifier.copyableText(
    text: String,
    onCopy: ((String) -> Unit)?,
    onTap: (() -> Unit)? = null,
): Modifier {
    if (onCopy == null || text.isBlank()) return if (onTap == null) this else clickable(onClick = onTap)
    return combinedClickable(
        interactionSource = null,
        indication = null,
        onLongClickLabel = tr("Копировать", "Copy"),
        onLongClick = { onCopy(text) },
        onClick = onTap ?: {},
    )
}

// ---- controls ----------------------------------------------------------------------------------------------------

/** `.icon-btn`: 40 dp circle, on-surface-variant icon. */
@Composable
fun IconBtn(icon: ImageVector, desc: String, size: Dp = 40.dp, iconSize: Dp = 24.dp, on: Boolean = false,
            enabled: Boolean = true, onClick: () -> Unit) {
    val x = LocalX.current
    Box(
        Modifier.size(size).clip(CircleShape).pressable(.88f, enabled = enabled, onClick = onClick),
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
        Modifier.size(size).pressable(1.08f, .88f, onClick = onClick)
            .shadow(6.dp, CircleShape, ambientColor = x.primary.copy(alpha = .5f), spotColor = x.primary.copy(alpha = .5f))
            .clip(CircleShape).background(x.primary).testTag("play"),
        contentAlignment = Alignment.Center,
    ) {
        Icon(if (playing) XIcons.Pause else XIcons.Play,
            if (playing) tr("Пауза", "Pause") else tr("Играть", "Play"), Modifier.size(size * 0.5f), tint = x.onPrimary)
    }
}

/** `.btn.primary` / `.btn.tonal`: 40 dp pill, 600 weight. */
@Composable
fun Btn(text: String, icon: ImageVector?, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val x = LocalX.current
    val bg = if (primary) x.primary else x.tonalFill
    val fg = if (primary) x.onPrimary else x.onSecondaryContainer
    Row(
        Modifier.height(40.dp).pressable(1.05f, .9f, enabled = enabled, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else .5f }
            .clip(RoundedCornerShape(999.dp)).background(bg).padding(horizontal = 22.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(20.dp), tint = fg)
        Text(text, style = t(14, FontWeight.SemiBold, fg))
    }
}

/** `.segment`: tonal track with a sliding pill under the selected option. */
@Composable
fun <T> Segment(options: List<Pair<T, String>>, value: T, onChange: (T) -> Unit) {
    val x = LocalX.current
    Row(
        Modifier.clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh).padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(0.dp),
    ) {
        for ((v, label) in options) {
            val sel = v == value
            val bg by androidx.compose.animation.animateColorAsState(if (sel) x.secondaryContainer else Color.Transparent, soft())
            Box(
                Modifier.height(34.dp).pressable(1.05f, .9f) { onChange(v) }
                    .then(if (sel) Modifier.shadow(1.dp, RoundedCornerShape(999.dp)) else Modifier)
                    .clip(RoundedCornerShape(999.dp)).background(bg).padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(label, style = t(13, FontWeight.SemiBold, if (sel) x.onSecondaryContainer else x.onSurfaceVariant), maxLines = 1)
            }
        }
    }
}

// ---- page pieces -------------------------------------------------------------------------------------------------

/** `.page-title`: 26 / 700, tight tracking. */
@Composable
fun PageTitle(text: String) {
    Text(text, style = t(26, FontWeight.Bold, spacing = -.02f), modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 12.dp))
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
internal data class ArtistSpan(val start: Int, val end: Int, val name: String, val id: String)

/** The names of [Song.artistLine] with their places in it; a blank name keeps its place but gets no span. */
internal fun artistSpans(song: Song): List<ArtistSpan> {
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
 * copies the line, a tap beside the names goes to [onTap]. Plain text when there is nowhere to go.
 */
@Composable
internal fun ArtistLine(
    song: Song,
    color: Color,
    onOpenArtist: ((String, String) -> Unit)?,
    onCopy: ((String) -> Unit)? = null,
    onTap: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    size: Int = 13,
) {
    val line = song.artistLine
    val spans = remember(song) { artistSpans(song) }
    if (onOpenArtist == null || spans.isEmpty()) {
        Text(line, style = t(size, color = color), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = modifier.copyableText(line, onCopy, onTap))
        return
    }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val openArtist by rememberUpdatedState(onOpenArtist)
    val copy by rememberUpdatedState(onCopy)
    val tap by rememberUpdatedState(onTap)
    Text(
        line,
        style = t(size, color = color),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layout = it },
        modifier = modifier.pointerInput(song, spans) {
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
}

/** `.trow`: number, 44 dp thumb, title + artists, duration. The current track gets the secondary container. */
@Composable
fun TrackRow(n: Int, song: Song, current: Boolean, onOpenArtist: ((String, String) -> Unit)? = null,
             onLongPress: (() -> Unit)? = null, onClick: () -> Unit) {
    val x = LocalX.current
    val fg = if (current) x.onSecondaryContainer else x.onSurface
    val sub = if (current) x.onSecondaryContainer.copy(alpha = .8f) else x.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(14.dp))
            .background(if (current) x.secondaryContainer else Color.Transparent)
            .combinedClickable(onLongClick = onLongPress, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("$n", style = t(13, color = sub), textAlign = TextAlign.End, modifier = Modifier.width(28.dp))
        Art(song.thumb, Modifier.size(44.dp), 10.dp)
        Column(Modifier.weight(1f)) {
            Text(song.title, style = t(14, FontWeight.SemiBold, fg), maxLines = 1, overflow = TextOverflow.Ellipsis)
            ArtistLine(song, sub, onOpenArtist, onTap = onClick)
        }
        Text(if (song.durationMs > 0) fmtTime(song.durationMs) else "", style = t(13, color = sub), textAlign = TextAlign.End,
            modifier = Modifier.width(50.dp))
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
fun TileCard(tile: Tile, width: Dp = 160.dp, onLongPress: (() -> Unit)? = null, onClick: () -> Unit) {
    val x = LocalX.current
    Column(
        Modifier.width(if (tile.wide && width == 160.dp) 220.dp else width)
            .pressableLong(.985f, .97f, onLongPress, onClick).glass(RoundedCornerShape(18.dp)).padding(10.dp),
    ) {
        Art(tile.thumb, Modifier.fillMaxWidth().aspectRatio(if (tile.wide) 16f / 9f else 1f),
            if (tile.kind in setOf(Tile.Kind.ARTIST, Tile.Kind.PROFILE)) 999.dp else 12.dp)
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
