package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.player.Progress
import win.milmanart.xmusic.tr

/** Grace period letting the pointer travel from the underlined artist name into the preview card. */
internal const val ARTIST_PREVIEW_GRACE_MS: Long = 800L

/** Exact load identity of the hover preview: artist id + account session + UI language. */
internal data class ArtistPreviewKey(val id: String, val session: Long, val language: String)

/** Keyboard-focusable preview action (Enter/Space open, Escape dismisses the preview). */
@Composable
internal fun ArtistPreviewAction(onOpen: () -> Unit, onDismiss: () -> Unit) {
    val x = LocalX.current
    val pill = RoundedCornerShape(999.dp)
    Text(
        tr("Открыть исполнителя", "Open artist"),
        style = t(12, FontWeight.SemiBold, x.primary),
        maxLines = 1,
        modifier = Modifier
            .onPreviewKeyEvent { event ->
                when {
                    event.type == KeyEventType.KeyDown &&
                        (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar) -> {
                        onOpen()
                        true
                    }
                    event.type == KeyEventType.KeyUp &&
                        (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar) -> true
                    event.type == KeyEventType.KeyDown && event.key == Key.Escape -> {
                        onDismiss()
                        true
                    }
                    else -> false
                }
            }
            .clip(pill)
            .pressable(.96f, focusShape = pill, onClick = onOpen)
            .semantics { role = Role.Button }
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .testTag("artist-preview-action"),
    )
}

/** Bounded artist summary: portrait, name, audience, description and up to three tracks/albums. */
@Composable
internal fun ArtistPreviewCard(
    name: String,
    artist: TrackArtist,
    previewInteraction: MutableInteractionSource,
    onOpen: () -> Unit,
    onDismiss: () -> Unit,
) {
    val x = LocalX.current
    val card = RoundedCornerShape(16.dp)
    val displayName = artist.name?.trim()?.takeIf { it.isNotEmpty() } ?: name
    Column(
        Modifier
            .widthIn(max = 300.dp)
            .heightIn(max = 360.dp)
            .clip(card)
            .glass(card, x.glassFillStrong)
            .verticalScroll(rememberScrollState())
            .hoverable(previewInteraction)
            .padding(12.dp)
            .testTag("artist-preview"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            artist.portrait?.trim()?.takeIf { it.isNotEmpty() }?.let { url ->
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(48.dp).clip(CircleShape).testTag("artist-preview-portrait"),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(displayName, style = t(14, FontWeight.SemiBold), maxLines = 2, overflow = TextOverflow.Ellipsis)
                artist.audience?.trim()?.takeIf { it.isNotEmpty() }?.let { audience ->
                    Text(
                        audience.take(120),
                        style = t(11, color = x.onSurfaceVariant),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("artist-preview-audience"),
                    )
                }
            }
        }
        ArtistPreviewAction(onOpen = onOpen, onDismiss = onDismiss)
        artist.description?.trim()?.takeIf { it.isNotEmpty() }?.let { text ->
            Text(
                text.take(360),
                style = t(12, color = x.onSurfaceVariant),
                maxLines = 5,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("artist-preview-description"),
            )
        }
        val topSongs = artist.songs.filter { it.title.isNotBlank() }.take(3)
        if (topSongs.isNotEmpty()) {
            Text(tr("Популярные треки", "Popular tracks"), style = t(11, FontWeight.SemiBold, x.onSurfaceVariant))
            topSongs.forEachIndexed { index, song ->
                Text(
                    song.title,
                    style = t(12, color = x.onSurface),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("artist-preview-track-$index"),
                )
            }
        }
        val albums = artist.shelves.flatMap { it.tiles }
            .filter { it.kind == Tile.Kind.ALBUM && it.title.isNotBlank() }
            .distinctBy { it.id }
            .take(3)
        if (albums.isNotEmpty()) {
            Text(tr("Альбомы", "Albums"), style = t(11, FontWeight.SemiBold, x.onSurfaceVariant))
            albums.forEachIndexed { index, album ->
                Text(
                    album.title,
                    style = t(12, color = x.onSurface),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("artist-preview-album-$index"),
                )
            }
        }
    }
}

/** Legacy #npHover delays: clip resolution waits 190 ms after hover/song change, hide grace is 220 ms. */
internal const val NOW_PLAYING_HOVER_DELAY_MS: Long = 190L
internal const val NOW_PLAYING_HOVER_HIDE_MS: Long = 220L
internal const val NOW_PLAYING_HOVER_WIDTH_DP: Int = 280

/** Hover/focus targets for the now-playing card (cover and title); both keep the card open. */
internal class NowPlayingHoverTargets(val primary: Modifier, val secondary: Modifier)

@Composable
internal fun NowPlayingHoverCard(
    song: Song,
    progress: StateFlow<Progress>,
    playing: Boolean,
    clip: TrackClip?,
    clipFailed: Boolean,
    videoAvailable: Boolean,
    videoSlot: (@Composable (TrackClip, () -> Unit) -> Unit)?,
    interaction: MutableInteractionSource,
    onOpen: () -> Unit,
    onVideoUnavailable: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val card = RoundedCornerShape(16.dp)
    Box(
        modifier
            .width(NOW_PLAYING_HOVER_WIDTH_DP.dp)
            .aspectRatio(16f / 9f)
            .testTag("now-playing-hover")
            .clip(card)
            .background(x.surfaceContainer)
            .glass(card, x.glassFillStrong)
            .pressable(sx = .98f, focusShape = card, interactionSource = interaction, onClick = onOpen),
    ) {
        if (song.thumb != null) {
            AsyncImage(
                model = song.thumb,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag("now-playing-hover-art"),
            )
        }
        if (clip != null && videoAvailable && !clipFailed) {
            Box(Modifier.fillMaxSize().testTag("now-playing-hover-video-slot")) {
                if (videoSlot != null) {
                    videoSlot(clip, onVideoUnavailable)
                } else {
                    TrackVideo(
                        clip = clip,
                        progress = progress,
                        playing = playing,
                        modifier = Modifier.fillMaxSize(),
                        onUnavailable = onVideoUnavailable,
                    )
                }
            }
        }
        if (videoAvailable && !clipFailed) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(8.dp)
                    .size(26.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = .45f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(XIcons.Video, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
            }
        }
    }
}

/**
 * Legacy #npHover lifecycle over the compact player: hover/focus opens the card, the muted clip loads after a
 * bounded 190 ms delay, pointer travel into the card is covered by the 220 ms hide grace, Escape/click dismisses,
 * song changes reset the clip, and leaving composition tears the card/clip down (no second player or audio).
 */
@Composable
internal fun NowPlayingHoverHost(
    song: Song?,
    progress: StateFlow<Progress>,
    playing: Boolean,
    clipLoader: (suspend (Song) -> TrackClip?)?,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    videoAvailable: Boolean = trackVideoAvailable,
    videoSlot: (@Composable (TrackClip, () -> Unit) -> Unit)? = null,
    content: @Composable (NowPlayingHoverTargets) -> Unit,
) {
    val coverInteraction = remember { MutableInteractionSource() }
    val titleInteraction = remember { MutableInteractionSource() }
    val coverHovered by coverInteraction.collectIsHoveredAsState()
    val titleHovered by titleInteraction.collectIsHoveredAsState()
    val cardInteraction = remember { MutableInteractionSource() }
    val cardHovered by cardInteraction.collectIsHoveredAsState()
    var coverFocused by remember { mutableStateOf(false) }
    var titleFocused by remember { mutableStateOf(false) }
    var open by remember { mutableStateOf(false) }
    var clip by remember { mutableStateOf<TrackClip?>(null) }
    var clipFailed by remember { mutableStateOf(false) }
    val latestOnOpen by rememberUpdatedState(onOpen)
    val latestClipLoader by rememberUpdatedState(clipLoader)

    val triggerHovered = coverHovered || titleHovered
    val triggerFocused = coverFocused || titleFocused
    val canHover = isDesktopPlatform && song != null
    val active = canHover && open

    fun dismiss() {
        open = false
        clip = null
        clipFailed = false
    }

    LaunchedEffect(canHover, triggerHovered, triggerFocused) {
        if (!canHover) {
            dismiss()
        } else if (triggerHovered || triggerFocused) {
            open = true
        }
    }

    LaunchedEffect(active, triggerHovered, cardHovered, triggerFocused) {
        if (active && !triggerHovered && !cardHovered && !triggerFocused) {
            delay(NOW_PLAYING_HOVER_HIDE_MS)
            if (!triggerHovered && !cardHovered && !triggerFocused) {
                open = false
                clip = null
                clipFailed = false
            }
        }
    }

    LaunchedEffect(active, song?.videoId, videoAvailable) {
        clip = null
        clipFailed = false
        val current = song
        if (!active || current == null || !videoAvailable) return@LaunchedEffect
        val loader = latestClipLoader ?: return@LaunchedEffect
        delay(NOW_PLAYING_HOVER_DELAY_MS)
        val loaded = try {
            loader(current)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (active) clip = loaded
    }

    val targets = if (isDesktopPlatform) {
        NowPlayingHoverTargets(
            primary = Modifier
                .hoverable(coverInteraction)
                .onFocusChanged { coverFocused = it.isFocused }
                .focusable(),
            secondary = Modifier
                .hoverable(titleInteraction)
                .onFocusChanged { titleFocused = it.isFocused },
        )
    } else {
        // Keep mobile/other platforms unchanged: no extra hover/focus targets or popup.
        NowPlayingHoverTargets(Modifier, Modifier)
    }
    val popupOffset = -with(LocalDensity.current) { 190.dp.roundToPx() }

    Box(
        modifier.onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && active) {
                dismiss()
                true
            } else {
                false
            }
        },
    ) {
        content(targets)
        val current = song
        if (active && current != null) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, popupOffset),
                properties = PopupProperties(focusable = false),
            ) {
                NowPlayingHoverCard(
                    song = current,
                    progress = progress,
                    playing = playing,
                    clip = clip,
                    clipFailed = clipFailed,
                    videoAvailable = videoAvailable,
                    videoSlot = videoSlot,
                    interaction = cardInteraction,
                    onOpen = {
                        dismiss()
                        latestOnOpen()
                    },
                    onVideoUnavailable = { clipFailed = true },
                )
            }
        }
    }
}
