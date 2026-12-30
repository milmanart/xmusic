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
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnitType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.CaptionCue
import win.milmanart.xmusic.innertube.CaptionLanguage
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackCaptions
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.innertube.TrackLyrics
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.res.Res
import win.milmanart.xmusic.res.google_translate_attribution
import win.milmanart.xmusic.tr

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
    onOpenArtist: (String, String) -> Unit,
    // From the compact card: «Назад» returns to the page behind it, the player stays collapsed.
    onOpenArtistFromBar: (String, String) -> Unit = onOpenArtist,
    onOpenAlbum: (String, String) -> Unit,
    onCopyText: ((String) -> Unit)?,
    signedIn: Boolean,
    onSignIn: (() -> Unit)?,
    onLikeChanged: () -> Unit,
    onOpenQueue: () -> Unit,
    connectUi: ConnectUi = ConnectUi(),
    onOpenDevices: (() -> Unit)? = null,
    focusAvailable: Boolean = true,
    downloadsAvailable: Boolean = true,
    capabilities: CapabilitySnapshot? = null,
    showVolumeControl: Boolean = isDesktopPlatform,
    onSongContextMenu: ((Song) -> Unit)? = null,
    onAccountSettings: (() -> Unit)? = null,
) {
    val song = ui.current?.let { if (ui.queueContext == "downloads") it.copy(thumb = null) else it }
    val container = rememberSharedContentState("player")
    val cover = rememberSharedContentState("player-cover")
    AnimatedContent(
        targetState = expanded && song != null,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(220)) },
        label = "player",
    ) { open ->
        if (open) {
            ExpandedPlayer(
                ui, player, haze, container, cover, this@AnimatedContent, onCollapse,
                onOpenArtist, onOpenAlbum, onCopyText, signedIn, onSignIn, onLikeChanged, onOpenQueue,
                connectUi, onOpenDevices, focusAvailable, downloadsAvailable, capabilities,
                showVolumeControl, onSongContextMenu, onAccountSettings,
            )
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
                            .onSizeChanged { if (it.height > 0) chrome.playerHeightPx = it.height },
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CompactPlayerBar(ui, player, container, cover, this@AnimatedContent, onExpand, onCopyText,
                            onOpenArtistFromBar, onOpenDevices, focusAvailable, onSongContextMenu, Modifier.fillMaxWidth())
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
    onCopyText: ((String) -> Unit)?,
    onOpenArtist: (String, String) -> Unit,
    onOpenDevices: (() -> Unit)?,
    focusAvailable: Boolean,
    onSongContextMenu: ((Song) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val song = ui.current?.let { if (ui.queueContext == "downloads") it.copy(thumb = null) else it }
    val p by player.progress.collectAsStateWithLifecycle()
    val frac = if (p.durationMs > 0) (p.positionMs.toFloat() / p.durationMs).coerceIn(0f, 1f) else 0f
    val barShape = RoundedCornerShape(20.dp)
    val hoverClipLoader: suspend (Song) -> TrackClip? = { target ->
        if (ui.queueContext == "downloads") {
            null
        } else {
            try {
                val clipId = player.trackMedia(target.videoId)?.clipId
                if (clipId != null) player.trackClip(clipId) else null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        }
    }
    Box(
        modifier.fillMaxWidth()
            .sharedBounds(container, avs, enter = fadeIn(tween(160)), exit = fadeOut(tween(140)), boundsTransform = MorphBounds)
            // Solid on a phone: the list must not show through the bottom card (owner, 30.11.2026).
            .background(x.glassFillStrong, barShape)
            .glass(barShape, x.glassFillStrong)
            .onSecondaryClick(enabled = song != null && onSongContextMenu != null) {
                song?.let { onSongContextMenu?.invoke(it) }
            }
            .pressable(.985f, .97f, focusShape = barShape, onClick = onExpand)
            .testTag("player"),
    ) {
        NowPlayingHoverHost(
            song = song,
            progress = player.progress,
            playing = ui.playing && ui.load == Load.Idle,
            clipLoader = hoverClipLoader,
            onOpen = onExpand,
            modifier = Modifier.fillMaxWidth(),
        ) { hoverTargets ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // `.np`
                Box(
                    Modifier.size(44.dp).sharedElement(cover, avs, boundsTransform = MorphBounds)
                        .shadow(4.dp, RoundedCornerShape(10.dp), spotColor = Color.Black.copy(alpha = .35f))
                        .clip(RoundedCornerShape(10.dp)).background(x.surfaceContainer)
                        .then(hoverTargets.primary),
                ) {
                    if (song?.thumb != null) {
                        AsyncImage(model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    }
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val title = song?.title.orEmpty()
                        Text(title, style = t(14, FontWeight.SemiBold), maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false).copyableText(title, onCopyText, onExpand)
                                .then(hoverTargets.secondary))
                        if (song != null) PlaybackQualityBadge(ui, "compact")
                        val focusBadge = ui.focusBadge
                        if (song != null && ui.vocalOff && focusBadge != null) QualityBadge(focusBadge, ui.vocalReady)
                    }
                    val status = statusLine(ui, song)
                    val lineColor = if (ui.load is Load.Error) x.err else x.onSurfaceVariant
                    // The artist names, not a loading line: each one opens its page (as on the PC).
                    if (song != null && status == song.artistLine) {
                        ArtistLine(song, lineColor, onOpenArtist, onCopyText, onExpand)
                    } else {
                        Text(status, style = t(13, color = lineColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    val remoteDevice = ui.remoteDevice
                    if (remoteDevice != null && onOpenDevices != null) {
                        RemotePlaybackLabel(remoteDevice, onOpenDevices)
                    }
                }
                if (focusAvailable) VocalBtn(ui.vocalOff, size = 48.dp, iconSize = 26.dp) { player.toggleVocal() }
                PlayBtn(ui.wantPlay, size = 52.dp) { player.toggle() }
                IconBtn(XIcons.Next, tr("Дальше", "Next"), size = 52.dp, iconSize = 30.dp,
                    enabled = canGoNext(ui)) { player.next() }
            }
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
    onOpenArtist: (String, String) -> Unit,
    onOpenAlbum: (String, String) -> Unit,
    onCopyText: ((String) -> Unit)?,
    signedIn: Boolean,
    onSignIn: (() -> Unit)?,
    onLikeChanged: () -> Unit,
    onOpenQueue: () -> Unit,
    connectUi: ConnectUi = ConnectUi(),
    onOpenDevices: (() -> Unit)? = null,
    focusAvailable: Boolean = true,
    downloadsAvailable: Boolean = true,
    capabilities: CapabilitySnapshot? = null,
    showVolumeControl: Boolean = isDesktopPlatform,
    onSongContextMenu: ((Song) -> Unit)? = null,
    onAccountSettings: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val song = ui.current?.let { if (ui.queueContext == "downloads") it.copy(thumb = null) else it } ?: return
    val isCompact = LocalWindowLayout.current == WindowLayout.COMPACT
    // Real platform support (trackVideoAvailable / SubtitleTranslator.languages) stays the base condition; a
    // supplied capability snapshot can only hide a feature that the registry reports as not usable.
    val videoEnabled = trackVideoAvailable && capabilityIsUsable(capabilities, FeatureKey.TRACK_VIDEO)
    val translationEnabled = capabilityIsUsable(capabilities, FeatureKey.SUBTITLE_TRANSLATION)
    val localOnly = ui.queueContext == "downloads"
    val artistId = song.artistIds.firstOrNull { it.isNotBlank() }
    val desktopPlayback = LocalDesktopPlaybackUi.current
    val previewLoader = desktopPlayback?.bindings?.previewArtist
    val previewLoaderState = rememberUpdatedState(previewLoader)
    val sessionGeneration = desktopPlayback?.bindings?.account?.sessionGeneration ?: 0L
    val interactions = LocalTrackInteractions.current
    val legacyLoadedMedia by produceState<TrackMedia?>(null, song.videoId, signedIn, interactions == null, localOnly) {
        value = null
        if (interactions == null && !localOnly) {
            value = optionalTrackData { player.trackMedia(song.videoId) } ?: TrackMedia()
        }
    }
    if (interactions != null && !localOnly) {
        LaunchedEffect(song.videoId, interactions, signedIn) { interactions.requestMedia(song.videoId) }
    }
    val loadedMedia: TrackMedia? = if (interactions != null) interactions.media(song.videoId) else legacyLoadedMedia
    val media = loadedMedia ?: TrackMedia()
    val language = Lang.current
    val artist by produceState<TrackArtist?>(null, artistId, sessionGeneration, language, localOnly, previewLoader != null) {
        value = null
        if (artistId == null || localOnly) return@produceState
        val loader = previewLoaderState.value
        value = if (loader != null) {
            try {
                loader(artistId)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
        } else {
            optionalTrackData { player.trackArtist(artistId) }
        }
    }
    var preferVideo by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var likeOverride by remember(song.videoId, signedIn) { mutableStateOf<Boolean?>(null) }
    var likeBusy by remember(song.videoId, signedIn) { mutableStateOf(false) }
    var message by remember(song.videoId) { mutableStateOf<String?>(null) }
    val liked = if (interactions != null) interactions.likeState(song.videoId).liked == true else likeOverride ?: media.liked
    val scope = rememberCoroutineScope()
    var failedClip by remember(song.videoId) { mutableStateOf(false) }
    val clipId = media.clipId.takeIf { videoEnabled && preferVideo && !failedClip }
    val clip by produceState<TrackClip?>(null, clipId, localOnly) {
        value = null
        if (clipId != null && !localOnly) {
            value = optionalTrackData { player.trackClip(clipId) }
            if (value == null) failedClip = true
        }
    }
    val scroll = rememberLazyListState()
    val mediaReady = loadedMedia != null
    val subtitles by produceState<TrackSubtitles?>(null, song.videoId, mediaReady, media.clipId, media.lyricsId, localOnly) {
        value = null
        if (localOnly) {
            value = TrackSubtitles(null, null)
            return@produceState
        }
        if (!mediaReady) return@produceState
        snapshotFlow { scroll.canScrollBackward }.first { it }
        value = retryCatalogRequest {
            val lyrics = media.lyricsId?.let { player.trackLyrics(it) }
            val track = if (lyrics == null) player.trackCaptions(song.videoId, media.clipId) else null
            TrackSubtitles(track, lyrics)
        }
    }
    val captionTrack = subtitles?.track
    val originalCues = subtitles?.lyrics?.cues ?: captionTrack?.cues.orEmpty()
    val originalLines = remember(subtitles) {
        if (originalCues.isNotEmpty()) originalCues.map { it.text } else subtitles?.lyrics?.text?.lines().orEmpty()
    }
    var translation by remember(song.videoId, subtitles) { mutableStateOf<CaptionLanguage?>(null) }
    LaunchedEffect(translationEnabled) { if (!translationEnabled) translation = null }
    val translated by key(subtitles, translation) {
        produceState<List<String>?>(null) {
            val target = translation
            if (target != null) {
                value = optionalTrackData { SubtitleTranslator.translate(originalLines, captionTrack?.language, target.code) }
                    .orEmpty()
            }
        }
    }
    val translationLines = translated?.takeIf { it.size == originalLines.size && it.isNotEmpty() }
    val cues = remember(originalCues, translationLines) {
        if (translationLines == null) originalCues
        else originalCues.mapIndexed { index, cue -> cue.copy(text = translationLines[index]) }
    }
    val progress = player.progress.collectAsStateWithLifecycle()
    val activeCue by remember(cues, progress) {
        derivedStateOf {
            val position = progress.value.positionMs
            cues.indexOfLast { it.startMs <= position && position < it.endMs }
        }
    }
    Box(
        Modifier.fillMaxSize()
            .sharedBounds(container, avs, enter = fadeIn(tween(220)), exit = fadeOut(tween(160)), boundsTransform = MorphBounds)
            .then(
                if (isCompact) Modifier.hazeEffect(haze, HazeStyle(
                    backgroundColor = x.glassFillStrong,
                    tints = listOf(HazeTint(x.glassFillStrong)),
                    blurRadius = 24.dp,
                    noiseFactor = 0f,
                )) else Modifier
            )
            .background(x.glassFillStrong)
            .testTag("player-full"),
    ) {
        Box(Modifier.matchParentSize().pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) awaitPointerEvent().changes.forEach { it.consume() }
            }
        })
        if (song.thumb != null) {
            AsyncImage(
                model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop,
                colorFilter = ColorFilter.colorMatrix(ColorMatrix().apply { setToSaturation(0f) }),
                modifier = Modifier.matchParentSize().graphicsLayer { scaleX = 1.7f; scaleY = 1.7f; alpha = .18f }.blur(70.dp),
            )
        }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            LazyColumn(
                state = scroll,
                modifier = Modifier.fillMaxHeight().widthIn(max = 640.dp).fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp),
            ) {
                item(key = "now-playing") {
                    Column(Modifier.fillParentMaxHeight().fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth()
                                .onSecondaryClick(enabled = onSongContextMenu != null) { onSongContextMenu?.invoke(song) },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconBtn(XIcons.Down, tr("Свернуть", "Collapse"), size = 44.dp, iconSize = 26.dp, onClick = onCollapse)
                            Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                                Text(song.title, style = t(23, FontWeight.SemiBold).copy(lineHeight = TextUnit(27f, TextUnitType.Sp)),
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.copyableText(song.title, onCopyText))
                                ArtistLinks(song, onCopyText, onOpenArtist)
                            }
                            if (downloadsAvailable) {
                                player.downloads?.let { library ->
                                    val offline by library.state.collectAsStateWithLifecycle()
                                    val saved = offline.saved.any { it.song.videoId == song.videoId && it.manual }
                                    IconBtn(XIcons.Download, if (saved) tr("Скачано", "Downloaded") else tr("Скачать трек", "Download track"),
                                        on = saved, enabled = !saved && offline.progress == null) { library.save(listOf(song)) }
                                }
                            }
                        }
                        val remoteDevice = ui.remoteDevice
                        if (remoteDevice != null && onOpenDevices != null) {
                            RemotePlaybackLabel(remoteDevice, onOpenDevices, Modifier.padding(start = 4.dp))
                        }
                        val focus = ui.focusBadge?.takeIf { ui.vocalOff }
                        if (ui.badge != null || ui.details != null || focus != null) {
                            FlowRow(Modifier.padding(start = 4.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlaybackQualityBadge(ui, "expanded")
                                focus?.let { QualityBadge(it, ui.vocalReady) }
                            }
                        }
                        val status = statusLine(ui, song)
                        if (status != song.artistLine) {
                            Text(status, style = t(12, color = if (ui.load is Load.Error) x.err else x.onSurfaceVariant),
                                modifier = Modifier.padding(start = 4.dp))
                        }
                        if (ui.load == Load.YouTubeSignInRequired) {
                            if (onAccountSettings != null) {
                                // Desktop routes the guest prompt to the real sign-in settings instead of a dead link.
                                Btn(tr("Настроить вход", "Set up sign-in"), null, primary = false) { onAccountSettings() }
                            } else {
                                val uri = LocalUriHandler.current
                                val label = tr("Открыть в YouTube Music", "Open in YouTube Music")
                                catalogWatchUrl(song.videoId)?.let { watchUrl ->
                                    Btn(label, null, primary = false) { uri.openUri(watchUrl) }
                                }
                            }
                        }
                        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().padding(vertical = 8.dp), contentAlignment = Alignment.Center) {
                            val ratio = if (clipId != null) 16f / 9f else 1f
                            val width = minOf(maxWidth, maxHeight * ratio)
                            if (width > 0.dp) {
                                Box(
                                    Modifier.sharedElement(cover, avs, boundsTransform = MorphBounds).size(width, width / ratio)
                                        .shadow(12.dp, RoundedCornerShape(20.dp), spotColor = Color.Black.copy(alpha = .45f))
                                        .clip(RoundedCornerShape(20.dp)).background(x.surfaceContainer),
                                ) {
                                    if (song.thumb != null) {
                                        AsyncImage(song.thumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                    }
                                    clip?.takeIf { clipId != null }?.let {
                                        TrackVideo(it, player.progress, ui.playing && ui.load == Load.Idle, Modifier.matchParentSize()) {
                                            failedClip = true
                                        }
                                    }
                                }
                            }
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                                val label = tr("О треке", "Track info")
                                val pill = RoundedCornerShape(999.dp)
                                Row(
                                    Modifier.height(40.dp).clip(pill)
                                        .pressable(.98f, focusShape = pill, onClick = { showInfo = true })
                                        .semantics { role = Role.Button }.padding(horizontal = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    androidx.compose.material3.Icon(XIcons.Info, null, Modifier.size(18.dp), tint = x.onSurface)
                                    Text(label, style = t(12, FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (videoEnabled && media.clipId != null) {
                                Row(
                                    Modifier.clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh).padding(2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    MediaModeButton(XIcons.Cover, tr("Обложка", "Cover"), clipId == null) { preferVideo = false }
                                    MediaModeButton(XIcons.Video, tr("Видео", "Video"), clipId != null) {
                                        preferVideo = true
                                        failedClip = false
                                    }
                                }
                            }
                            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.End) {
                                IconBtn(XIcons.Shuffle, tr("Перемешать", "Shuffle"), size = 40.dp, iconSize = 20.dp,
                                    on = ui.shuffle) { player.setShuffle(!ui.shuffle) }
                                val nextRep = when (ui.repeat) {
                                    "off" -> "all"
                                    "all" -> "one"
                                    else -> "off"
                                }
                                IconBtn(if (ui.repeat == "one") XIcons.RepeatOne else XIcons.Repeat, tr("Повтор", "Repeat"),
                                    size = 40.dp, iconSize = 20.dp, on = ui.repeat != "off") { player.setRepeat(nextRep) }
                                IconBtn(XIcons.Queue, tr("Очередь", "Queue"),
                                    size = 40.dp, iconSize = 22.dp, onClick = onOpenQueue)
                                if (onOpenDevices != null) {
                                    IconBtn(XIcons.Devices, tr("Устройства", "Devices"), size = 40.dp, iconSize = 22.dp,
                                        on = connectUi.ready || ui.remoteDevice != null, onClick = onOpenDevices)
                                }
                            }
                        }
                        if (failedClip) Text(tr("Клип недоступен", "Clip unavailable"), style = t(12, color = x.onSurfaceVariant))
                        message?.let { Text(it, style = t(12, color = x.onSurfaceVariant), modifier = Modifier.padding(start = 4.dp)) }
                        AudioDeviceErrorLine(ui, onRetry = { player.retryAudioDevice() }, Modifier.padding(start = 4.dp))
                        SeekRow(player)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (interactions != null) {
                                TrackLikeButton(
                                    videoId = song.videoId,
                                    signedIn = signedIn,
                                    size = 44.dp,
                                    iconSize = 24.dp,
                                    modifier = Modifier.testTag("track-like"),
                                    onSignIn = onAccountSettings ?: onSignIn,
                                )
                            } else {
                                val likeDesc = when {
                                    liked -> tr("Убрать из понравившихся", "Remove from liked")
                                    !signedIn && onSignIn == null -> tr("Нравится (вход недоступен)", "Like (sign-in unavailable)")
                                    else -> tr("Нравится", "Like")
                                }
                                IconBtn(if (liked) XIcons.Heart else XIcons.HeartOutline,
                                    likeDesc,
                                    size = 44.dp, iconSize = 24.dp,
                                    on = liked,
                                    enabled = !likeBusy && (if (signedIn) loadedMedia != null else onSignIn != null)) {
                                    if (!signedIn) {
                                        onSignIn?.invoke()
                                    } else {
                                        likeBusy = true
                                        message = null
                                        scope.launch {
                                            val updated = player.setLike(song.videoId, !liked)
                                            likeBusy = false
                                            if (updated) {
                                                likeOverride = !liked
                                                onLikeChanged()
                                            } else message = tr("Не удалось изменить отметку", "Couldn't update the like")
                                        }
                                    }
                                }
                            }
                            IconBtn(XIcons.Prev, tr("Предыдущий трек", "Previous track"), size = 48.dp, iconSize = 29.dp) { player.prev() }
                            PlayBtn(ui.wantPlay, size = 62.dp) { player.toggle() }
                            IconBtn(XIcons.Next, tr("Следующий трек", "Next track"), size = 48.dp, iconSize = 29.dp,
                                enabled = canGoNext(ui)) { player.next() }
                            if (focusAvailable) VocalBtn(ui.vocalOff, size = 44.dp, iconSize = 25.dp) { player.toggleVocal() }
                        }
                        if (showVolumeControl) {
                            VolumeRow(player)
                        }
                        Row(
                            Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val hintPill = RoundedCornerShape(999.dp)
                            Row(
                                Modifier.clip(hintPill)
                                    .pressable(.96f, focusShape = hintPill) {
                                        scope.launch { scroll.animateScrollToItem(1) }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                                    .testTag("lyrics-scroll-hint"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(tr("Текст песни", "Lyrics"), style = t(12, FontWeight.Medium, x.onSurfaceVariant))
                                androidx.compose.material3.Icon(XIcons.Down, null, Modifier.size(16.dp), tint = x.onSurfaceVariant)
                            }
                        }
                    }
                }
                item(key = "subtitles-header") {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 4.dp, top = 24.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        val heading = if (subtitles?.track != null) tr("Субтитры YouTube", "YouTube subtitles")
                            else tr("Текст песни", "Lyrics")
                        Text(heading, style = t(24, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                        val languages = SubtitleTranslator.languages
                        if (translationEnabled && originalLines.isNotEmpty() && languages.isNotEmpty()) {
                            TranslationMenu(languages, translation) { translation = it }
                        }
                    }
                    if (translation != null) {
                        if (translated == null) SubtitleStatus(tr("Загружаю перевод…", "Loading translation…"))
                        else if (translationLines == null) SubtitleStatus(tr("Перевод недоступен", "Translation unavailable"))
                        else Image(
                            painterResource(Res.drawable.google_translate_attribution),
                            contentDescription = "Powered by Google Translate",
                            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
                                .background(Color.White, RoundedCornerShape(4.dp)).padding(4.dp).height(18.dp),
                        )
                    }
                }
                val transcript = subtitles
                when {
                    transcript == null -> item { SubtitleStatus(tr("Загружаю текст песни…", "Loading lyrics…")) }
                    cues.isNotEmpty() -> itemsIndexed(cues) { index, cue ->
                        SubtitleLine(cue, activeCue == index) { player.seekTo(cue.startMs) }
                    }
                    transcript.lyrics != null -> item {
                        Text(translationLines?.joinToString("\n") ?: transcript.lyrics.text, style = t(19, color = x.onSurface),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp))
                    }
                    else -> item { SubtitleStatus(tr("Текст песни недоступен", "Lyrics unavailable")) }
                }
                transcript?.lyrics?.source?.let { source ->
                    item(key = "lyrics-source") {
                        Text(source, style = t(12, color = x.onSurfaceVariant),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp))
                    }
                }
                item(key = "subtitles-end") { Spacer(Modifier.height(20.dp)) }
            }
        }
        if (showInfo) {
            val openVideo: (() -> Unit)? = if (videoEnabled && media.clipId != null) ({
                failedClip = false
                preferVideo = true
                showInfo = false
            }) else null
            TrackInfoDialog(song, ui, media, artist, player, onOpenArtist, onOpenAlbum, openVideo, localOnly) { showInfo = false }
        }
    }
}

@Composable
private fun MediaModeButton(icon: ImageVector, label: String, selected: Boolean, onClick: () -> Unit) {
    val x = LocalX.current
    Box(
        Modifier.size(width = 46.dp, height = 36.dp).semantics {
            contentDescription = label
            role = Role.Tab
            this.selected = selected
        }.clip(CircleShape)
            .background(if (selected) x.secondaryContainer else Color.Transparent)
            .pressable(.9f, focusShape = CircleShape, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(icon, null, Modifier.size(19.dp),
            tint = if (selected) x.onSecondaryContainer else x.onSurfaceVariant)
    }
}

@Composable
internal fun ArtistLinks(song: Song, onCopyText: ((String) -> Unit)? = null, onOpenArtist: (String, String) -> Unit) {
    val x = LocalX.current
    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
        song.artists.forEachIndexed { index, name ->
            if (name.isNotBlank()) {
                val interaction = remember { MutableInteractionSource() }
                val hovered by interaction.collectIsHoveredAsState()
                Text(
                    name,
                    style = t(14, FontWeight.Medium, x.onSurfaceVariant).copy(
                        textDecoration = if (hovered) TextDecoration.Underline else null,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .hoverable(interaction)
                        .copyableText(name, onCopyText) { onOpenArtist(song.artistIds.getOrNull(index).orEmpty(), name) }
                        .padding(vertical = 3.dp),
                )
            }
        }
    }
}

@Composable
internal fun TrackInfoContent(
    song: Song,
    ui: PlayerUi,
    media: TrackMedia,
    artist: TrackArtist?,
    player: Player,
    onOpenArtist: (String, String) -> Unit,
    onOpenAlbum: ((String, String) -> Unit)?,
    onOpenVideo: (() -> Unit)? = null,
    onAfterNavigate: (() -> Unit)? = null,
    localOnly: Boolean = false,
) {
    val x = LocalX.current
    val progress by player.progress.collectAsStateWithLifecycle()
    song.album?.let { album ->
        val albumId = song.albumId?.takeIf { it.isNotBlank() }
        val open: (() -> Unit)? = if (albumId == null || onOpenAlbum == null) null else {
            { onAfterNavigate?.invoke(); onOpenAlbum(albumId, album) }
        }
        TrackFact(tr("Альбом", "Album"), album, open)
    }
    if (progress.durationMs > 0) TrackFact(tr("Длительность", "Duration"), fmtTime(progress.durationMs))
    media.year?.let { TrackFact(tr("Год", "Year"), it) }
    ui.badge?.let { TrackFact(tr("Качество звука", "Audio quality"), it) }
    ui.focusBadge?.takeIf { ui.vocalOff }?.let { TrackFact(tr("Фокус", "Focus"), it) }
    if (onOpenVideo != null) {
        Spacer(Modifier.height(8.dp))
        Btn(tr("Смотреть видео", "Watch video"), XIcons.Video, primary = false, onClick = onOpenVideo)
    }
    if (song.artistLine.isNotBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(tr("Об исполнителе", "About the artist"), style = t(16, FontWeight.SemiBold))
        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
            if (!localOnly) {
                artist?.portrait?.let { AsyncImage(it, null, Modifier.size(32.dp).clip(CircleShape), contentScale = ContentScale.Crop) }
            }
            ArtistLinks(song) { id, name ->
                onAfterNavigate?.invoke()
                onOpenArtist(id, name)
            }
        }
        artist?.description?.let { Text(it.take(600), style = t(13, color = x.onSurfaceVariant), modifier = Modifier.padding(top = 6.dp)) }
        if (artist != null) {
            val topSongs = artist.songs.take(3)
            if (topSongs.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(tr("Популярные треки", "Popular tracks"), style = t(14, FontWeight.SemiBold))
                Spacer(Modifier.height(4.dp))
                val meta = SelectionMeta(
                    source = ChoiceSource.ARTIST,
                    playlistTitle = artist.name?.takeIf { it.isNotBlank() } ?: song.artistLine,
                )
                topSongs.forEachIndexed { index, top ->
                    TrackRow(
                        n = index + 1,
                        song = top,
                        current = ui.current?.videoId == top.videoId,
                        onOpenArtist = { id, name ->
                            onAfterNavigate?.invoke()
                            onOpenArtist(id, name)
                        },
                        compact = true,
                        warmEnabled = !localOnly,
                        offline = localOnly,
                        previewEnabled = !localOnly,
                    ) {
                        onAfterNavigate?.invoke()
                        player.playQueue(artist.songs, index, meta)
                    }
                }
            }
            val albums = artist.shelves.flatMap { it.tiles }
                .filter { it.kind == Tile.Kind.ALBUM }
                .distinctBy { it.id }
                .take(3)
            if (albums.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(tr("Альбомы", "Albums"), style = t(14, FontWeight.SemiBold))
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    albums.forEach { album ->
                        Box(Modifier.weight(1f)) {
                            TileCard(
                                tile = album,
                                width = Dp.Unspecified,
                                onClick = {
                                    onAfterNavigate?.invoke()
                                    onOpenAlbum?.invoke(album.id, album.title)
                                },
                            )
                        }
                    }
                    repeat(3 - albums.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
internal fun TrackLyricsPane(
    song: Song,
    player: Player,
    media: TrackMedia,
    mediaReady: Boolean,
    translationEnabled: Boolean,
    modifier: Modifier = Modifier,
    localOnly: Boolean = false,
) {
    val x = LocalX.current
    val subtitles by produceState<TrackSubtitles?>(null, song.videoId, mediaReady, media.clipId, media.lyricsId, localOnly) {
        value = null
        if (localOnly) {
            value = TrackSubtitles(null, null)
            return@produceState
        }
        if (!mediaReady) return@produceState
        val lyrics = optionalTrackData { media.lyricsId?.let { player.trackLyrics(it) } }
        val track = if (lyrics == null) optionalTrackData { player.trackCaptions(song.videoId, media.clipId) } else null
        value = TrackSubtitles(track, lyrics)
    }
    val captionTrack = subtitles?.track
    val originalCues = subtitles?.lyrics?.cues ?: captionTrack?.cues.orEmpty()
    val originalLines = remember(subtitles) {
        if (originalCues.isNotEmpty()) originalCues.map { it.text } else subtitles?.lyrics?.text?.lines().orEmpty()
    }
    var translation by remember(song.videoId, subtitles) { mutableStateOf<CaptionLanguage?>(null) }
    LaunchedEffect(translationEnabled) { if (!translationEnabled) translation = null }
    val translated by key(subtitles, translation) {
        produceState<List<String>?>(null) {
            val target = translation
            if (target != null) {
                value = optionalTrackData { SubtitleTranslator.translate(originalLines, captionTrack?.language, target.code) }
                    .orEmpty()
            }
        }
    }
    val translationLines = translated?.takeIf { it.size == originalLines.size && it.isNotEmpty() }
    val cues = remember(originalCues, translationLines) {
        if (translationLines == null) originalCues
        else originalCues.mapIndexed { index, cue -> cue.copy(text = translationLines[index]) }
    }
    val progress = player.progress.collectAsStateWithLifecycle()
    val activeCue by remember(cues, progress) {
        derivedStateOf {
            val position = progress.value.positionMs
            cues.indexOfLast { it.startMs <= position && position < it.endMs }
        }
    }
    val listState = rememberLazyListState()
    Box(modifier.fillMaxSize()) {
        LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
            val languages = SubtitleTranslator.languages
            if (translationEnabled && originalLines.isNotEmpty() && languages.isNotEmpty()) {
                item(key = "translate") {
                    Box(Modifier.padding(bottom = 8.dp)) {
                        TranslationMenu(languages, translation) { translation = it }
                    }
                    if (translation != null) {
                        if (translated == null) SubtitleStatus(tr("Загружаю перевод…", "Loading translation…"))
                        else if (translationLines == null) SubtitleStatus(tr("Перевод недоступен", "Translation unavailable"))
                        else Image(
                            painterResource(Res.drawable.google_translate_attribution),
                            contentDescription = "Powered by Google Translate",
                            modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
                                .background(Color.White, RoundedCornerShape(4.dp)).padding(4.dp).height(18.dp),
                        )
                    }
                }
            }
            val transcript = subtitles
            when {
                transcript == null -> item(key = "loading") { SubtitleStatus(tr("Загружаю текст песни…", "Loading lyrics…")) }
                cues.isNotEmpty() -> itemsIndexed(cues) { index, cue ->
                    SubtitleLine(cue, activeCue == index) { player.seekTo(cue.startMs) }
                }
                transcript.lyrics != null -> item(key = "plain") {
                    Text(
                        translationLines?.joinToString("\n") ?: transcript.lyrics.text,
                        style = t(15, color = x.onSurface),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
                    )
                }
                else -> item(key = "unavailable") { SubtitleStatus(tr("Текст песни недоступен", "Lyrics unavailable")) }
            }
            transcript?.lyrics?.source?.let { source ->
                item(key = "source") {
                    Text(source, style = t(12, color = x.onSurfaceVariant),
                        modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))
                }
            }
        }
        PlatformVerticalScrollbar(listState, Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 2.dp))
    }
}

@Composable
private fun TrackInfoDialog(
    song: Song,
    ui: PlayerUi,
    media: TrackMedia,
    artist: TrackArtist?,
    player: Player,
    onOpenArtist: (String, String) -> Unit,
    onOpenAlbum: (String, String) -> Unit,
    onOpenVideo: (() -> Unit)?,
    localOnly: Boolean,
    onClose: () -> Unit,
) {
    val x = LocalX.current
    Dialog(onDismissRequest = onClose) {
        Column(Modifier.fillMaxWidth().widthIn(max = 460.dp).heightIn(max = 440.dp)
            .glass(RoundedCornerShape(22.dp), x.glassFillStrong).verticalScroll(rememberScrollState()).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(tr("О треке", "Track details"), style = t(18, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 36.dp, iconSize = 18.dp, onClick = onClose)
            }
            TrackInfoContent(
                song = song,
                ui = ui,
                media = media,
                artist = artist,
                player = player,
                onOpenArtist = onOpenArtist,
                onOpenAlbum = onOpenAlbum,
                onOpenVideo = onOpenVideo,
                onAfterNavigate = onClose,
                localOnly = localOnly,
            )
        }
    }
}

internal data class TrackSubtitles(val track: TrackCaptions?, val lyrics: TrackLyrics?)

@Composable
private fun TranslationMenu(
    languages: List<CaptionLanguage>,
    selected: CaptionLanguage?,
    onSelect: (CaptionLanguage?) -> Unit,
) {
    val x = LocalX.current
    var open by remember { mutableStateOf(false) }
    Box {
        val label = tr("Перевод с Google", "Translate with Google")
        Btn(selected?.name ?: label, null, primary = false) { open = true }
        DropdownMenu(
            expanded = open,
            onDismissRequest = { open = false },
            containerColor = x.glassFillStrong,
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.heightIn(max = 360.dp),
        ) {
            DropdownMenuItem(text = { Text(tr("Оригинал", "Original"), style = t(14)) }, onClick = { open = false; onSelect(null) })
            for (language in languages) {
                DropdownMenuItem(text = { Text(language.name, style = t(14)) }, onClick = { open = false; onSelect(language) })
            }
        }
    }
}

@Composable
private fun SubtitleStatus(text: String) {
    val x = LocalX.current
    Text(text, style = t(14, color = x.onSurfaceVariant), modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp))
}

@Composable
private fun SubtitleLine(cue: CaptionCue, active: Boolean, onSeek: () -> Unit) {
    val x = LocalX.current
    Text(
        cue.text, style = t(16, FontWeight.SemiBold, if (active) x.onSurface else x.onSurfaceVariant),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (active) x.surfaceContainerHigh else Color.Transparent)
            .pressable(.98f, onClick = onSeek)
            .padding(horizontal = 8.dp, vertical = 8.dp)
            .semantics { selected = active },
    )
}

@Composable
private fun TrackFact(label: String, value: String, onClick: (() -> Unit)? = null) {
    val x = LocalX.current
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label, style = t(13, color = x.onSurfaceVariant))
        // A fact that opens a page presses like the desktop's `.btn.text`.
        Text(value, style = t(13, FontWeight.Medium), textAlign = TextAlign.End,
            modifier = Modifier.weight(1f).clip(RoundedCornerShape(5.dp))
                .pressable(.98f, enabled = onClick != null) { onClick?.invoke() })
    }
}

suspend fun <T> optionalTrackData(load: suspend () -> T): T? = try {
    load()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}

/** The artist line doubles as the loading status (as on the PC). */
/** Visible audio-output failure reason with a retry action (engine refused to open/start the device). */
@Composable
internal fun AudioDeviceErrorLine(ui: PlayerUi, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val code = ui.audioDeviceError ?: return
    val x = LocalX.current
    val message = if (code != 0) {
        tr("Ошибка аудиоустройства (код $code)", "Audio output device error (code $code)")
    } else {
        tr("Ошибка аудиоустройства", "Audio output device error")
    }
    Row(
        modifier.fillMaxWidth().padding(top = 4.dp).testTag("audio-device-error"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(message, style = t(12, FontWeight.Medium, x.err), modifier = Modifier.weight(1f))
        val pill = RoundedCornerShape(999.dp)
        Box(
            Modifier.clip(pill).pressable(.95f, focusShape = pill, onClick = onRetry)
                .testTag("audio-device-retry").padding(horizontal = 10.dp, vertical = 6.dp),
        ) {
            Text(tr("Повторить", "Retry"), style = t(12, FontWeight.SemiBold, x.onSurface))
        }
    }
}

/**
 * Whether the Next button can move to another track: repeat-all wraps on the last track and shuffle can pick another
 * track; repeat-one does not keep Next alive on its own (matching Player.nextNow, which only advances when a next track exists).
 */
fun canGoNext(ui: PlayerUi): Boolean {
    if (ui.queue.isEmpty()) return false
    if (ui.repeat == "all") return true
    if (ui.shuffle && ui.queue.size > 1) return true
    return ui.index + 1 < ui.queue.size
}

internal fun statusLine(ui: PlayerUi, song: Song?): String {
    if (song == null) return ""
    return when (val l = ui.load) {
        is Load.Error -> tr("Ошибка: ", "Error: ") + l.message
        Load.YouTubeSignInRequired -> tr("YouTube требует вход", "YouTube requires sign-in")
        is Load.Ad -> tr("Реклама YouTube · ${l.secondsLeft} с", "YouTube ad · ${l.secondsLeft}s")
        is Load.Resolving -> tr("Получаю поток…", "Getting the stream…")
        is Load.Waiting -> if (ui.wantPlay) tr("Загрузка…", "Loading…") else song.artistLine
        // Focus mode on while the instrumental stream is still preparing.
        else -> when {
            ui.remoteDevice != null -> song.artistLine
            ui.vocalOff && ui.vocalDownloadPct != null ->
                tr("Скачиваю модель · ${ui.vocalDownloadPct} %", "Downloading the model · ${ui.vocalDownloadPct} %")
            ui.vocalOff && ui.vocalPreparing ->
                tr("Подготавливаю Focus…", "Preparing Focus…")
            else -> song.artistLine
        }
    }
}

/** The Focus toggle: concentric ring + dot off, bold core in the primary colour on a tinted circle when on. */
@Composable
internal fun VocalBtn(on: Boolean, size: Dp, iconSize: Dp, onClick: () -> Unit) {
    val x = LocalX.current
    if (!on) {
        IconBtn(XIcons.Focus, tr("Режим фокуса", "Focus mode"), size = size, iconSize = iconSize, onClick = onClick)
    } else {
        Box(
            Modifier.size(size).clip(CircleShape).background(x.primary.copy(alpha = .14f))
                .pressable(.88f, focusShape = CircleShape, onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.material3.Icon(XIcons.FocusOn, tr("Выключить фокус", "Turn off Focus"), Modifier.size(iconSize), tint = x.primary)
        }
    }
}

/** `.q-badge`: outlined; filled when it is the Premium stream. */
@Composable
internal fun QualityBadge(text: String, hi: Boolean) {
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

/** `.seek-row`: time | track (loaded, played, thumb on hover/drag) | time. */
@Composable
internal fun SeekRow(player: Player) {
    val x = LocalX.current
    val p by player.progress.collectAsStateWithLifecycle()  // stops while the app is not visible
    val ui by player.ui.collectAsStateWithLifecycle()
    val songId = ui.current?.videoId
    var drag by remember(songId, ui.remoteDevice) { mutableStateOf<Float?>(null) }
    val dur = p.durationMs
    val currentDuration by rememberUpdatedState(dur)
    val leftToRight = LocalLayoutDirection.current == LayoutDirection.Ltr
    val frac = drag ?: if (dur > 0) (p.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f
    val pos = if (drag != null) (drag!! * dur).toLong() else p.positionMs
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val active = drag != null || hovered
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(fmtTime(pos), style = t(12, color = x.onSurfaceVariant), textAlign = TextAlign.Center, modifier = Modifier.width(40.dp))
        val trackH by animateDpAsState(if (active) 8.dp else 6.dp, lively())
        val thumb by animateFloatAsState(if (active) 1f else 0f, lively())
        BoxWithConstraints(
            Modifier.weight(1f).height(34.dp).testTag("seek")
                .hoverable(interaction)
                .pointerHoverIcon(PointerIcon.Hand)
                .pointerInput(songId, ui.remoteDevice, leftToRight) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val duration = currentDuration
                        if (songId == null || duration <= 0 || size.width == 0) return@awaitEachGesture
                        fun fraction(x: Float): Float {
                            val value = (x / size.width).coerceIn(0f, 1f)
                            return if (leftToRight) value else 1f - value
                        }

                        var horizontal = false
                        drag = fraction(down.position.x)
                        try {
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) break
                                if (!change.pressed) {
                                    change.consume()
                                    player.seekTo((fraction(change.position.x) * duration).toLong())
                                    break
                                }
                                val delta = change.position - down.position
                                val dx = kotlin.math.abs(delta.x)
                                val dy = kotlin.math.abs(delta.y)
                                if (!horizontal && dy > viewConfiguration.touchSlop && dy >= dx) break
                                if (horizontal || dx > viewConfiguration.touchSlop) {
                                    horizontal = true
                                    drag = fraction(change.position.x)
                                    change.consume()
                                }
                            }
                        } finally {
                            drag = null
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            val w = maxWidth
            val thumbX = (w * frac - 7.dp).coerceIn(0.dp, (w - 14.dp).coerceAtLeast(0.dp))
            Box(Modifier.fillMaxWidth().height(trackH).clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(p.loaded).background(x.outlineVariant.copy(alpha = .7f)))
                if (dur > 0) {
                    val total = dur.toFloat()
                    Box(Modifier.matchParentSize().testTag("seekInst")) {
                        if (ui.instRanges.isNotEmpty()) {
                            ui.instRanges.forEach { range ->
                                val start = (range.startMs.toFloat() / total).coerceIn(0f, 1f)
                                val end = (range.endMs.toFloat() / total).coerceIn(0f, 1f)
                                if (end > start) {
                                    Box(
                                        Modifier.offset(x = w * start).width(w * (end - start)).fillMaxHeight()
                                            .background(x.primary.copy(alpha = .38f))
                                            .testTag("seekInstSegment"),
                                    )
                                }
                            }
                        }
                    }
                }
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac).clip(RoundedCornerShape(999.dp)).background(x.primary))
            }
            Box(
                Modifier.offset(x = thumbX).size(14.dp).graphicsLayer { scaleX = thumb; scaleY = thumb }
                    .shadow(2.dp, CircleShape).clip(CircleShape).background(x.primary),
            )
        }
        Text(fmtTime(dur), style = t(12, color = x.onSurfaceVariant), textAlign = TextAlign.Center, modifier = Modifier.width(40.dp))
    }
}

/**
 * Volume of the active remote playback (shown in DevicesSheet on Android; local playback uses system volume).
 * Engine-gain hosts also use it for the local slider. Strictly monochrome: muted uses [XIcons.VolumeOff] in neutral
 * outline tint, never error red.
 */
@Composable
fun VolumeRow(player: Player) {
    val x = LocalX.current
    val ui by player.ui.collectAsStateWithLifecycle()
    var drag by remember { mutableStateOf<Float?>(null) }
    var restore by remember { mutableStateOf(0.5f) }
    val leftToRight = LocalLayoutDirection.current == LayoutDirection.Ltr
    val frac = (drag ?: ui.volume).coerceIn(0f, 1f)
    val muted = frac <= 0.02f
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val active = drag != null || hovered
    val trackH by animateDpAsState(if (active) 8.dp else 6.dp, lively())
    val thumbScale by animateFloatAsState(if (active) 1f else 0.85f, lively())
    LaunchedEffect(frac) { if (frac > 0.02f) restore = frac }
    Row(
        Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(32.dp).clip(CircleShape)
                .pressable(.88f, focusShape = CircleShape) {
                    if (!muted) player.setVolume(0f, commit = true)
                    else player.setVolume(restore.coerceAtLeast(0.1f), commit = true)
                }
                .testTag("volume-mute"),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.material3.Icon(
                if (muted) XIcons.VolumeOff else XIcons.Volume,
                contentDescription = if (muted) tr("Включить звук", "Unmute") else tr("Выключить звук", "Mute"),
                modifier = Modifier.size(20.dp),
                tint = if (muted) x.outline else x.onSurfaceVariant,
            )
        }
        BoxWithConstraints(
            Modifier.weight(1f).height(30.dp).testTag("volume")
                .hoverable(interaction)
                .pointerHoverIcon(PointerIcon.Hand)
                .pointerInput(leftToRight) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (size.width == 0) return@awaitEachGesture
                        fun fraction(px: Float): Float {
                            val value = (px / size.width).coerceIn(0f, 1f)
                            return if (leftToRight) value else 1f - value
                        }
                        var value = fraction(down.position.x)
                        var live: Float? = value
                        drag = value
                        player.setVolume(value, commit = false)
                        down.consume()
                        try {
                            while (true) {
                                val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    value = fraction(change.position.x)
                                    live = null
                                    drag = null
                                    player.setVolume(value, commit = true)
                                    break
                                }
                                if (change.isConsumed) break
                                value = fraction(change.position.x)
                                live = value
                                drag = value
                                player.setVolume(value, commit = false)
                                change.consume()
                            }
                        } finally {
                            drag = null
                            live?.let { player.setVolume(it, commit = true) }
                        }
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            val w = maxWidth
            val thumbX = (w * frac - 7.dp).coerceIn(0.dp, (w - 14.dp).coerceAtLeast(0.dp))
            Box(Modifier.fillMaxWidth().height(trackH).clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(frac).clip(RoundedCornerShape(999.dp)).background(x.primary))
            }
            Box(
                Modifier.offset(x = thumbX).size(14.dp).graphicsLayer { scaleX = thumbScale; scaleY = thumbScale }
                    .shadow(2.dp, CircleShape).clip(CircleShape).background(x.primary),
            )
        }
        Text(
            "${(frac * 100 + 0.5f).toInt()}%",
            style = t(12, color = x.onSurfaceVariant),
            textAlign = TextAlign.Center,
            modifier = Modifier.width(40.dp),
        )
    }
}

/** `nav.rail.glass.soft` at the bottom: the four desktop pages, icons only (the desktop's narrow layout). */
@Composable
fun Rail(active: Page, enabled: Boolean = true, onGo: (Page) -> Unit) {
    val x = LocalX.current
    val items = listOf(
        Page.HOME to (XIcons.Home to tr("Главная", "Home")), Page.SEARCH to (XIcons.Search to tr("Поиск", "Search")),
        Page.LIBRARY to (XIcons.Library to tr("Библиотека", "Library")),
        Page.SETTINGS to (XIcons.Settings to tr("Настройки", "Settings")),
    )
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            // Opaque on a phone: a blur behind an opaque fill is invisible work (owner, 30.11.2026).
            .glass(RoundedCornerShape(999.dp), x.glassFillStrong)
            // 50 dp in all (owner, 06.12.2026: lower than before, same 24 dp icons, a pill like Instagram's).
            .padding(5.dp).testTag("rail"),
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
            Modifier.offset(x = left.value).width((right.value - left.value).coerceAtLeast(0.dp)).height(40.dp)
                .clip(RoundedCornerShape(999.dp)).background(x.secondaryContainer),
        )
        Row(Modifier.fillMaxWidth()) {
            for ((page, iconLabel) in items) {
                val (icon, label) = iconLabel
                val on = page == active
                Box(
                    Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(999.dp))
                        .pressable(1.03f, .92f, enabled = enabled, focusShape = RoundedCornerShape(999.dp)) { onGo(page) },
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.material3.Icon(icon, label, Modifier.size(24.dp),
                        tint = if (on) x.onSecondaryContainer else x.onSurfaceVariant)
                }
            }
        }
    }
}

/**
 * Fixed mini player of the medium layout: sits under the page (not floating over it), so pages keep their full
 * scrolling area and the content inset needs no hidden bottom rail. Tapping the card opens the full-screen player;
 * the transport buttons act on the same single [Player] instance as every other player UI.
 */
@Composable
fun MiniPlayerBar(
    ui: PlayerUi,
    player: Player,
    onExpand: () -> Unit,
    onCopyText: ((String) -> Unit)?,
    onOpenArtist: (String, String) -> Unit,
    onOpenQueue: () -> Unit,
    onOpenDevices: (() -> Unit)? = null,
    focusAvailable: Boolean = true,
    showVolumeControl: Boolean = isDesktopPlatform,
    onSongContextMenu: ((Song) -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val song = ui.current?.let { if (ui.queueContext == "downloads") it.copy(thumb = null) else it }
    var showVolumePopover by remember { mutableStateOf(false) }
    AnimatedVisibility(
        visible = song != null,
        enter = expandVertically(spring(dampingRatio = .75f, stiffness = 460f)) + fadeIn(tween(120)),
        exit = shrinkVertically(spring(dampingRatio = .95f, stiffness = 600f)) + fadeOut(tween(140)),
        modifier = modifier.fillMaxWidth(),
    ) {
        val p by player.progress.collectAsStateWithLifecycle()
        val frac = if (p.durationMs > 0) (p.positionMs.toFloat() / p.durationMs).coerceIn(0f, 1f) else 0f
        val barShape = RoundedCornerShape(20.dp)
        Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
            Box(
                Modifier.fillMaxWidth()
                    .glass(barShape, x.glassFillStrong)
                    .onSecondaryClick(enabled = song != null && onSongContextMenu != null) {
                        song?.let { onSongContextMenu?.invoke(it) }
                    }
                    .pressable(.995f, .99f, focusShape = barShape, onClick = onExpand)
                    .testTag("mini-player"),
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(44.dp).shadow(4.dp, RoundedCornerShape(10.dp), spotColor = Color.Black.copy(alpha = .35f))
                            .clip(RoundedCornerShape(10.dp)).background(x.surfaceContainer),
                    ) {
                        if (song?.thumb != null) {
                            AsyncImage(model = song.thumb, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val title = song?.title.orEmpty()
                            Text(title, style = t(14, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false).copyableText(title, onCopyText, onExpand))
                            if (song != null) PlaybackQualityBadge(ui, "mini")
                            val focusBadge = ui.focusBadge
                            if (song != null && ui.vocalOff && focusBadge != null) QualityBadge(focusBadge, ui.vocalReady)
                        }
                        if (song != null) {
                            val status = statusLine(ui, song)
                            val lineColor = if (ui.load is Load.Error) x.err else x.onSurfaceVariant
                            if (status == song.artistLine) {
                                ArtistLine(song, lineColor, onOpenArtist, onCopyText, onExpand)
                            } else {
                                Text(status, style = t(13, color = lineColor), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        val remoteDevice = ui.remoteDevice
                        if (remoteDevice != null && onOpenDevices != null) RemotePlaybackLabel(remoteDevice, onOpenDevices)
                    }
                    if (focusAvailable) VocalBtn(ui.vocalOff, size = 44.dp, iconSize = 24.dp) { player.toggleVocal() }
                    IconBtn(XIcons.Prev, tr("Предыдущий трек", "Previous track"), size = 44.dp, iconSize = 26.dp) { player.prev() }
                    PlayBtn(ui.wantPlay, size = 48.dp) { player.toggle() }
                    IconBtn(XIcons.Next, tr("Следующий трек", "Next track"), size = 44.dp, iconSize = 26.dp,
                        enabled = canGoNext(ui)) { player.next() }
                    if (showVolumeControl) {
                        Box {
                            val muted = ui.volume <= 0.02f
                            IconBtn(
                                icon = if (muted) XIcons.VolumeOff else XIcons.Volume,
                                desc = tr("Громкость", "Volume"),
                                size = 44.dp,
                                iconSize = 21.dp,
                                on = showVolumePopover,
                                modifier = Modifier.testTag("mini-volume-btn"),
                            ) { showVolumePopover = !showVolumePopover }
                            DropdownMenu(
                                expanded = showVolumePopover,
                                onDismissRequest = { showVolumePopover = false },
                                containerColor = x.glassFillStrong,
                                shape = RoundedCornerShape(16.dp),
                                modifier = Modifier.width(236.dp).padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                VolumeRow(player)
                            }
                        }
                    }
                    IconBtn(XIcons.Queue, tr("Очередь", "Queue"), size = 44.dp, iconSize = 22.dp, onClick = onOpenQueue)
                }
                Box(
                    Modifier.align(Alignment.BottomCenter).padding(start = 14.dp, end = 14.dp, bottom = 6.dp)
                        .fillMaxWidth().height(2.dp).clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh),
                ) {
                    Box(Modifier.fillMaxHeight().fillMaxWidth(frac).clip(RoundedCornerShape(999.dp)).background(x.primary))
                }
            }
        }
    }
}
