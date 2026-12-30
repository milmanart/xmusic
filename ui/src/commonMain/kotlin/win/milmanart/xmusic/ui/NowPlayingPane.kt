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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.tr

private enum class NowPlayingTab { QUEUE, LYRICS, INFO }

/**
 * Right side pane of the expanded layout: natural-height now-playing header/controls on top (always visible without
 * scrolling, even on 900×640 windows) and a tabbed bottom section (`Queue | Lyrics | Details`) occupying `weight(1f)`.
 *
 * Uses the app's single [Player] instance — no duplicated transport/player state. When nothing is playing, renders a
 * single cohesive empty state instead of duplicating "Nothing is playing" and "Queue is empty".
 */
@Composable
fun NowPlayingPane(
    ui: PlayerUi,
    player: Player,
    onOpenArtist: (String, String) -> Unit,
    onCopyText: ((String) -> Unit)?,
    onSongLongPress: (Song) -> Unit,
    onOpenDevices: (() -> Unit)? = null,
    onOpenAlbum: ((String, String) -> Unit)? = null,
    signedIn: Boolean = false,
    onSignIn: (() -> Unit)? = null,
    onLikeChanged: () -> Unit = {},
    focusAvailable: Boolean = true,
    downloadsAvailable: Boolean = true,
    compactArtwork: Boolean = false,
    capabilities: CapabilitySnapshot? = null,
    modifier: Modifier = Modifier,
    onAccountSettings: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val song = ui.current?.let { if (ui.queueContext == "downloads") it.copy(thumb = null) else it }
    val translationEnabled = capabilityIsUsable(capabilities, FeatureKey.SUBTITLE_TRANSLATION)
    // Same contract as ExpandedPlayer: real platform support is the base, a supplied snapshot can only hide it.
    val videoEnabled = trackVideoAvailable && capabilityIsUsable(capabilities, FeatureKey.TRACK_VIDEO)
    var activeTab by remember { mutableStateOf(NowPlayingTab.QUEUE) }
    val scope = rememberCoroutineScope()

    Box(modifier.padding(top = 12.dp, end = 12.dp, bottom = 12.dp).testTag("side-pane")) {
        BoxWithConstraints(Modifier.fillMaxSize().glass(RoundedCornerShape(24.dp)).padding(14.dp)) {
            val paneHeight = maxHeight
            val paneWidth = maxWidth
            val useHorizontalHeader = compactArtwork || paneHeight < 660.dp

            if (song == null) {
                Column(Modifier.fillMaxSize()) {
                    SectionTitle(tr("Сейчас играет", "Now playing"))
                    Column(
                        Modifier.fillMaxWidth().weight(1f).padding(horizontal = 12.dp).testTag("side-pane-empty"),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            tr("Ничего не играет", "Nothing is playing"),
                            style = t(16, FontWeight.SemiBold, x.onSurface),
                            textAlign = TextAlign.Center,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            tr("Выберите трек, чтобы начать воспроизведение", "Pick a track to start playing"),
                            style = t(13, color = x.onSurfaceVariant),
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            } else {
                val localOnly = ui.queueContext == "downloads"
                val artistId = song.artistIds.firstOrNull { it.isNotBlank() }
                val desktopPlayback = LocalDesktopPlaybackUi.current
                val previewLoader = desktopPlayback?.bindings?.previewArtist
                val previewLoaderState = rememberUpdatedState(previewLoader)
                val sessionGeneration = desktopPlayback?.bindings?.account?.sessionGeneration ?: 0L
                val language = Lang.current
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
                val artist by produceState<TrackArtist?>(null, artistId, sessionGeneration, language, activeTab, localOnly, previewLoader != null) {
                    value = null
                    if (activeTab != NowPlayingTab.INFO || artistId == null || localOnly) return@produceState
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
                var likeOverride by remember(song.videoId, signedIn) { mutableStateOf<Boolean?>(null) }
                var likeBusy by remember(song.videoId, signedIn) { mutableStateOf(false) }
                var likeMessage by remember(song.videoId) { mutableStateOf<String?>(null) }
                val liked = if (interactions != null) interactions.likeState(song.videoId).liked == true else likeOverride ?: media.liked
                var preferVideo by remember { mutableStateOf(false) }
                var failedClip by remember(song.videoId) { mutableStateOf(false) }
                val clipId = media.clipId.takeIf { videoEnabled && preferVideo && !failedClip }
                val clip by produceState<TrackClip?>(null, clipId, localOnly) {
                    value = null
                    if (clipId != null && !localOnly) {
                        value = optionalTrackData { player.trackClip(clipId) }
                        if (value == null) failedClip = true
                    }
                }

                Column(Modifier.fillMaxSize()) {
                    // Top player block: always natural height (never weighted/clipped), so Play/Seek/Volume/Like
                    // remain immediately visible without scrolling on 900x640 and taller windows alike.
                    Column(
                        Modifier.fillMaxWidth()
                            .onSecondaryClick { onSongLongPress(song) },
                    ) {
                        if (!useHorizontalHeader) {
                            val coverSide = if (paneHeight < 780.dp) 128.dp else minOf(paneWidth - 20.dp, 192.dp)
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                                Box(
                                    Modifier.size(coverSide)
                                        .shadow(10.dp, RoundedCornerShape(18.dp), spotColor = Color.Black.copy(alpha = .4f))
                                        .clip(RoundedCornerShape(18.dp)).background(x.surfaceContainer),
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
                            Spacer(Modifier.height(10.dp))
                        }

                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (useHorizontalHeader) {
                                Box(
                                    Modifier.size(52.dp)
                                        .shadow(6.dp, RoundedCornerShape(12.dp), spotColor = Color.Black.copy(alpha = .35f))
                                        .clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer),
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
                                Spacer(Modifier.width(10.dp))
                            }
                            Column(Modifier.weight(1f)) {
                                Text(
                                    song.title,
                                    style = t(if (useHorizontalHeader) 15 else 17, FontWeight.SemiBold),
                                    maxLines = if (useHorizontalHeader) 1 else 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.copyableText(song.title, onCopyText),
                                )
                                ArtistLinks(song, onCopyText, onOpenArtist)
                            }
                            if (videoEnabled && media.clipId != null) {
                                IconBtn(
                                    icon = if (clipId != null) XIcons.Cover else XIcons.Video,
                                    desc = if (clipId != null) tr("Обложка", "Cover") else tr("Видео", "Video"),
                                    size = 36.dp,
                                    iconSize = 20.dp,
                                    on = clipId != null,
                                    modifier = Modifier.testTag("side-pane-media-mode"),
                                ) {
                                    preferVideo = !preferVideo
                                    failedClip = false
                                }
                            }
                            if (interactions != null) {
                                TrackLikeButton(
                                    videoId = song.videoId,
                                    signedIn = signedIn,
                                    size = 36.dp,
                                    iconSize = 20.dp,
                                    modifier = Modifier.testTag("side-pane-like"),
                                    onSignIn = onAccountSettings ?: onSignIn,
                                )
                            } else {
                                val likeDesc = when {
                                    liked -> tr("Убрать из понравившихся", "Remove from liked")
                                    !signedIn && onSignIn == null -> tr("Нравится (вход недоступен)", "Like (sign-in unavailable)")
                                    else -> tr("Нравится", "Like")
                                }
                                IconBtn(
                                    icon = if (liked) XIcons.Heart else XIcons.HeartOutline,
                                    desc = likeDesc,
                                    size = 36.dp,
                                    iconSize = 20.dp,
                                    on = liked,
                                    enabled = !likeBusy && (if (signedIn) loadedMedia != null else onSignIn != null),
                                    modifier = Modifier.testTag("side-pane-like"),
                                ) {
                                    if (!signedIn) {
                                        onSignIn?.invoke()
                                    } else {
                                        likeBusy = true
                                        likeMessage = null
                                        scope.launch {
                                            val updated = player.setLike(song.videoId, !liked)
                                            likeBusy = false
                                            if (updated) {
                                                likeOverride = !liked
                                                onLikeChanged()
                                            } else {
                                                likeMessage = tr("Не удалось изменить отметку", "Couldn't update the like")
                                            }
                                        }
                                    }
                                }
                            }
                            if (downloadsAvailable) {
                                player.downloads?.let { library ->
                                    val offline by library.state.collectAsStateWithLifecycle()
                                    val saved = offline.saved.any { it.song.videoId == song.videoId && it.manual }
                                    IconBtn(
                                        XIcons.Download,
                                        if (saved) tr("Скачано", "Downloaded") else tr("Скачать трек", "Download track"),
                                        size = 36.dp,
                                        iconSize = 20.dp,
                                        on = saved,
                                        enabled = !saved && offline.progress == null,
                                    ) { library.save(listOf(song)) }
                                }
                            }
                        }

                        val remoteDevice = ui.remoteDevice
                        if (remoteDevice != null && onOpenDevices != null) {
                            RemotePlaybackLabel(remoteDevice, onOpenDevices, Modifier.padding(top = 4.dp))
                        }
                        val focus = ui.focusBadge?.takeIf { ui.vocalOff }
                        if (ui.badge != null || ui.details != null || focus != null) {
                            FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                PlaybackQualityBadge(ui, "now-playing")
                                focus?.let { QualityBadge(it, ui.vocalReady) }
                            }
                        }
                        val status = statusLine(ui, song)
                        if (ui.load is Load.Error || (ui.load != Load.Idle && status != song.artistLine)) {
                            Text(
                                status,
                                style = t(12, color = if (ui.load is Load.Error) x.err else x.onSurfaceVariant),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                        if (ui.load == Load.YouTubeSignInRequired && onAccountSettings != null) {
                            Btn(
                                tr("Настроить вход", "Set up sign-in"),
                                null,
                                primary = false,
                                onClick = onAccountSettings,
                            )
                        }
                        likeMessage?.let {
                            Text(it, style = t(12, color = x.onSurfaceVariant), modifier = Modifier.padding(top = 3.dp))
                        }
                        if (failedClip && preferVideo) {
                            Text(
                                tr("Клип недоступен", "Clip unavailable"),
                                style = t(12, color = x.onSurfaceVariant),
                                modifier = Modifier.padding(top = 3.dp),
                            )
                        }
                        AudioDeviceErrorLine(ui, onRetry = { player.retryAudioDevice() })

                        Spacer(Modifier.height(4.dp))
                        SeekRow(player)
                        Spacer(Modifier.height(2.dp))

                        // Single compact transport row so Play/Prev/Next/Shuffle/Repeat (+ Focus/Devices) fit cleanly.
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            IconBtn(
                                XIcons.Shuffle,
                                tr("Перемешать", "Shuffle"),
                                size = 34.dp,
                                iconSize = 18.dp,
                                on = ui.shuffle,
                            ) { player.setShuffle(!ui.shuffle) }
                            IconBtn(
                                XIcons.Prev,
                                tr("Предыдущий трек", "Previous track"),
                                size = 38.dp,
                                iconSize = 24.dp,
                            ) { player.prev() }
                            PlayBtn(ui.wantPlay, size = 46.dp) { player.toggle() }
                            IconBtn(
                                XIcons.Next,
                                tr("Следующий трек", "Next track"),
                                size = 38.dp,
                                iconSize = 24.dp,
                                enabled = canGoNext(ui),
                            ) { player.next() }
                            val nextRep = when (ui.repeat) {
                                "off" -> "all"
                                "all" -> "one"
                                else -> "off"
                            }
                            IconBtn(
                                if (ui.repeat == "one") XIcons.RepeatOne else XIcons.Repeat,
                                tr("Повтор", "Repeat"),
                                size = 34.dp,
                                iconSize = 18.dp,
                                on = ui.repeat != "off",
                            ) { player.setRepeat(nextRep) }
                            if (focusAvailable) {
                                VocalBtn(ui.vocalOff, size = 34.dp, iconSize = 19.dp) { player.toggleVocal() }
                            }
                            if (onOpenDevices != null) {
                                IconBtn(
                                    XIcons.Devices,
                                    tr("Устройства", "Devices"),
                                    size = 34.dp,
                                    iconSize = 19.dp,
                                    on = ui.remoteDevice != null,
                                    onClick = onOpenDevices,
                                )
                            }
                        }

                        VolumeRow(player)
                    }

                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().testTag("side-pane-tabs"), contentAlignment = Alignment.Center) {
                        Segment(
                            options = listOf(
                                NowPlayingTab.QUEUE to tr("Очередь", "Queue"),
                                NowPlayingTab.LYRICS to tr("Текст", "Lyrics"),
                                NowPlayingTab.INFO to tr("О треке", "Details"),
                            ),
                            value = activeTab,
                            onChange = { activeTab = it },
                        )
                    }
                    Spacer(Modifier.height(8.dp))

                    Box(Modifier.fillMaxWidth().weight(1f)) {
                        when (activeTab) {
                            NowPlayingTab.QUEUE -> QueueContent(
                                ui = ui,
                                player = player,
                                onOpenArtist = onOpenArtist,
                                onSongLongPress = onSongLongPress,
                                modifier = Modifier.fillMaxSize(),
                                listModifier = Modifier.fillMaxSize(),
                                showTitle = false,
                                compact = true,
                            )
                            NowPlayingTab.LYRICS -> TrackLyricsPane(
                                song = song,
                                player = player,
                                media = media,
                                mediaReady = loadedMedia != null,
                                translationEnabled = translationEnabled,
                                modifier = Modifier.fillMaxSize().testTag("side-pane-lyrics"),
                                localOnly = localOnly,
                            )
                            NowPlayingTab.INFO -> Column(
                                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).testTag("side-pane-info"),
                            ) {
                                TrackInfoContent(
                                    song = song,
                                    ui = ui,
                                    media = media,
                                    artist = artist,
                                    player = player,
                                    onOpenArtist = onOpenArtist,
                                    onOpenAlbum = onOpenAlbum,
                                    onOpenVideo = if (videoEnabled && media.clipId != null) {
                                        {
                                            failedClip = false
                                            preferVideo = true
                                        }
                                    } else null,
                                    localOnly = localOnly,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
