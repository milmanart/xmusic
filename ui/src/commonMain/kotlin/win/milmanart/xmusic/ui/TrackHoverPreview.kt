package win.milmanart.xmusic.ui

import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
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
