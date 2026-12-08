package win.milmanart.xmusic.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.memory.MemoryCache
import coil3.network.ktor3.KtorNetworkFetcherFactory
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import win.milmanart.xmusic.AppLanguage
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.update.UpdateControl
import win.milmanart.xmusic.update.UpdateUi

/** Back navigation from the platform (Android back gesture). */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)

/**
 * The phone's own Focus host (spec B4): [supported] is "this device can compute Focus for others" (QNN HTP), [enabled]
 * is the user's switch, [otherHostName] is the account's host when it is another device (so the subtitle can say who
 * would be switched off by enabling here).
 */
data class FocusHostUi(
    val supported: Boolean = false,
    val enabled: Boolean = false,
    val otherHostName: String? = null,
)

/** Status/navigation bar icons that match the app theme (not the system one). */
@Composable
expect fun PlatformSystemBars(dark: Boolean)

private val chromeGap = 4.dp
/** How far the floating rail (and the player card above it) hangs above the gesture bar (owner, 06.12.2026). */
private val chromeBottom = 12.dp

/** The floating chrome at the bottom: how tall it is right now and whether the rail is tucked away. */
class ChromeState {
    var railVisible by mutableStateOf(true)
    var playerHeightPx by mutableIntStateOf(0)
    var railHeightPx by mutableIntStateOf(0)

    /** The rail stays while nothing plays: there is no player card to hide under. */
    val railShown: Boolean get() = railVisible || playerHeightPx == 0

    /** The floating controls and the margins around them. */
    @Composable
    fun height(): Dp {
        val d = LocalDensity.current
        val player = with(d) { playerHeightPx.toDp() }
        val rail = if (railShown) with(d) { railHeightPx.toDp() } else 0.dp
        return (if (playerHeightPx > 0) player + (if (railShown) chromeGap else 0.dp) else 0.dp) + rail + chromeBottom
    }

    /**
     * The bottom padding of a page. It keeps the rail's height even when the rail is tucked away, so hiding
     * the rail on scroll never changes the list's content padding (no jump under the finger).
     */
    @Composable
    fun contentInset(): Dp {
        val d = LocalDensity.current
        val player = with(d) { playerHeightPx.toDp() }
        val rail = with(d) { railHeightPx.toDp() }
        return (if (playerHeightPx > 0) player + chromeGap else 0.dp) + rail + chromeGap + chromeBottom
    }
}

val LocalChrome = staticCompositionLocalOf { ChromeState() }

private data class Route(val page: Page, val tile: Tile? = null, val from: Page = Page.HOME)

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun App(
    yt: InnerTube,
    player: Player,
    prefs: Prefs,
    version: String,
    updates: UpdateControl? = null,
    connect: ConnectClient? = null,
    onGoogleSignIn: (suspend () -> Result<String>)? = null,
    onYouTubeSignIn: (() -> Unit)? = null,
    onYouTubeSignOut: (() -> Unit)? = null,
    onQrYouTubeSync: (suspend () -> Result<Unit>)? = null,
    onCopyFocusDiagnostics: (() -> Boolean)? = null,
    onCopyText: ((String) -> Boolean)? = null,
    focusHost: FocusHostUi = FocusHostUi(),
    onFocusHostToggle: ((Boolean) -> Unit)? = null,
    focusModelOffer: FocusModelOffer? = null,
    onFocusModelAnswer: (Boolean) -> Unit = {},
) {
    setSingletonImageLoaderFactory { ctx ->
        ImageLoader.Builder(ctx)
            .components { add(KtorNetworkFetcherFactory(httpClient = { Platform.httpClient() })) }
            .memoryCache { MemoryCache.Builder().maxSizePercent(ctx, 0.15).build() }
            .diskCache(null)  // nothing on disk, covers included
            .build()
    }
    var theme by remember { mutableStateOf(prefs.get("ui.theme") ?: "system") }
    var language by remember { mutableStateOf(AppLanguage.choice()) }
    // The last open settings category is remembered (as on Windows).
    var settingsTab by remember {
        mutableStateOf(prefs.get("ui.settings_tab")?.let { runCatching { SettingsTab.valueOf(it) }.getOrNull() } ?: SettingsTab.GENERAL)
    }
    fun openSettingsTab(t: SettingsTab) {
        settingsTab = t
        prefs.put("ui.settings_tab", t.name)
    }
    var quality by remember { mutableStateOf(prefs.get("audio.quality")?.let { runCatching { Quality.valueOf(it) }.getOrNull() } ?: Quality.AUTO) }
    var developerMode by remember(prefs) { mutableStateOf(prefs.get("ui.developer_mode") == "1") }
    LaunchedEffect(quality) { player.quality = quality }

    XTheme(theme) {
        val x = LocalX.current
        val ui by player.ui.collectAsStateWithLifecycle()
        val connectUi by remember(connect) { connect?.ui ?: MutableStateFlow(ConnectUi()) }.collectAsStateWithLifecycle()
        val ytSignedIn by yt.signedIn.collectAsStateWithLifecycle()
        // U1: the update card is idle everywhere except on Android, where the Updater feeds it.
        val update by remember(updates) { updates?.ui ?: MutableStateFlow(UpdateUi()) }.collectAsStateWithLifecycle()
        PlatformSystemBars(dark = x.dark)
        // A new language: YouTube texts must be fetched again (hl), so the page cache starts over.
        val cache = remember(Lang.current) { PageCache() }
        var lastYtSignedIn by remember { mutableStateOf(ytSignedIn) }
        LaunchedEffect(ytSignedIn) {
            if (lastYtSignedIn != ytSignedIn) {
                lastYtSignedIn = ytSignedIn
                cache.home = null
                cache.homeFilter = null
                cache.filteredHome = null
                cache.library = null
            }
        }
        var route by remember { mutableStateOf(Route(Page.HOME)) }
        var artistReturn by remember { mutableStateOf<Route?>(null) }
        var expanded by remember { mutableStateOf(false) }
        var showQueue by remember { mutableStateOf(false) }
        val catalogUri = LocalUriHandler.current
        var showDevices by remember { mutableStateOf(false) }
        var showQrSyncSheet by remember { mutableStateOf(false) }
        var qrAutoLaunch by remember { mutableStateOf(false) }
        val rail = if (route.page == Page.COLLECTION) route.from else route.page
        fun open(tile: Tile) {
            when (tile.kind) {
                Tile.Kind.SONG -> tile.song?.let { player.playSong(it) }
                Tile.Kind.PROFILE -> catalogUri.openUri("https://music.youtube.com/channel/${tile.id}")
                Tile.Kind.PODCAST -> catalogUri.openUri("https://music.youtube.com/browse/${tile.id}")
                Tile.Kind.UPLOAD -> catalogUri.openUri("https://music.youtube.com/watch?v=${tile.id}")
                else -> {
                artistReturn = null
                    route = Route(Page.COLLECTION, tile, rail)
                }
            }
        }
        fun leaveCollection() {
            val previous = artistReturn
            artistReturn = null
            route = previous ?: Route(route.from)
            if (previous != null && ui.current != null) expanded = true
        }
        PlatformBackHandler(enabled = showQrSyncSheet) { showQrSyncSheet = false }
        PlatformBackHandler(enabled = !showQrSyncSheet && showDevices) { showDevices = false }
        PlatformBackHandler(enabled = !showQrSyncSheet && !showDevices && route.page == Page.COLLECTION && !expanded) { leaveCollection() }

        val toasts = remember { mutableStateListOf<Pair<Long, String>>() }
        var clipboardNotice by remember { mutableStateOf<Pair<Long, String>?>(null) }
        val copyText: ((String) -> Unit)? = onCopyText?.let { copy ->
            { text ->
                val copied = copy(text)
                val message = if (copied) tr("Скопировано", "Copied") else tr("Не удалось скопировать", "Could not copy")
                clipboardNotice = Platform.monoMs() to message
            }
        }
        LaunchedEffect(clipboardNotice) {
            if (clipboardNotice != null) {
                delay(2400)
                clipboardNotice = null
            }
        }
        val appScope = rememberCoroutineScope()
        suspend fun runQuickGoogleQrSignIn(): Boolean {
            val c = connect ?: return false
            val picker = onGoogleSignIn ?: return false
            val tok = picker().getOrElse { err ->
                val msg = err.message ?: tr("Ошибка входа", "Sign-in error")
                if (msg != tr("Вход отменён", "Sign-in cancelled")) toasts.add(Platform.monoMs() to msg)
                return false
            }
            val res = c.signInGoogle(tok)
            if (res.isFailure) {
                toasts.add(Platform.monoMs() to (res.exceptionOrNull()?.message ?: tr("Ошибка входа", "Sign-in error")))
                return false
            }
            if (!yt.signedIn.value) {
                if (onQrYouTubeSync != null) {
                    qrAutoLaunch = true
                    showQrSyncSheet = true
                } else {
                    onYouTubeSignIn?.invoke()
                }
            }
            return true
        }
        LaunchedEffect(connect, onGoogleSignIn) {
            if (connect != null && onGoogleSignIn != null && !connect.ui.value.linked && !yt.signedIn.value &&
                prefs.get("connect.manual.unlink") != "1"
            ) {
                runQuickGoogleQrSignIn()
            }
        }
        LaunchedEffect(Unit) {
            player.toasts.collect { msg -> toasts.add(Platform.monoMs() to msg) }
        }

        // The page is the haze source: the floating cards blur whatever scrolls under them.
        val haze = rememberHazeState()
        val chrome = remember { ChromeState() }
        PlatformBackHandler(enabled = !showDevices && expanded) { expanded = false }
        LaunchedEffect(ui.current) {
            if (ui.current == null) {
                chrome.playerHeightPx = 0
                chrome.railVisible = true
                expanded = false
            }
        }
        LaunchedEffect(route.page) { chrome.railVisible = true }

        val density = LocalDensity.current
        // The player card hangs over the rail; when the rail tucks away the card drops into the freed space.
        val railOffset by animateDpAsState(
            if (chrome.railShown) with(density) { chrome.railHeightPx.toDp() } + (if (chrome.playerHeightPx > 0) chromeGap else 0.dp) else 0.dp,
            spring(dampingRatio = .85f, stiffness = 380f),
        )
        val railScale by animateFloatAsState(if (chrome.railShown) 1f else .6f, lively())
        val railAlpha by animateFloatAsState(if (chrome.railShown) 1f else 0f, soft())
        val chromeHeight = chrome.height()
        // The scrim follows the same spring as the player card; `chrome.height()` alone jumps while the rail
        // tucks away, which would expose the list for a few frames (Neon, 30.11.2026).
        // Opaque as before, but lower (owner, 06.12.2026): it reaches only the middle of the topmost floating element
        // (the player card, or the rail when nothing plays), so the upper half floats over the page.
        val topHalf = with(density) {
            (if (chrome.playerHeightPx > 0) chrome.playerHeightPx else if (chrome.railShown) chrome.railHeightPx else 0).toDp()
        } / 2
        val scrimHeight = with(density) { chrome.playerHeightPx.toDp() } + railOffset + chromeBottom - topHalf

        CompositionLocalProvider(LocalChrome provides chrome) {
            SharedTransitionLayout {
                Box(
                    Modifier.fillMaxSize().background(if (expanded) x.glassFillStrong else x.bg)
                        // The keyboard covers the player and the rail (it does not push them up over the page).
                        .windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime)),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        // `.page { animation: page-in }`: fade + rise on --spring-soft.
                        AnimatedContent(
                            targetState = route,
                            transitionSpec = {
                                (fadeIn(soft()) + slideInVertically(soft()) { 14 } + scaleIn(soft(), initialScale = .985f)) togetherWith
                                    fadeOut(tween(90))
                            },
                        ) { r ->
                            when (r.page) {
                                Page.HOME -> HomePage(cache, yt, ytSignedIn, ::open, update, { player.playQueue(it, 0) }) { updates?.install() }
                                Page.SEARCH -> SearchPage(cache, yt, player, ui, ::open)
                                Page.LIBRARY -> LibraryPage(
                                    cache = cache,
                                    yt = yt,
                                    ytSignedIn = ytSignedIn,
                                    player = player,
                                    ui = ui,
                                    open = ::open,
                                    onYouTubeSignIn = onYouTubeSignIn,
                                    connectLinked = connectUi.linked,
                                    onQrSyncClick = if (onQrYouTubeSync != null) {
                                        { qrAutoLaunch = true; showQrSyncSheet = true }
                                    } else null,
                                    onQuickSignIn = if (connect != null && onGoogleSignIn != null && onQrYouTubeSync != null) {
                                        { appScope.launch { runQuickGoogleQrSignIn() } }
                                    } else null,
                                )
                                Page.SETTINGS -> SettingsPage(
                                    theme, { theme = it; prefs.put("ui.theme", it) },
                                    quality, { quality = it; prefs.put("audio.quality", it.name) },
                                    version, update, { updates?.install() },
                                    onCheckUpdate = if (updates != null) { { updates.checkNow(true) } } else null,
                                    onAutoCheckUpdate = if (updates != null) { { updates.checkNow(false) } } else null,
                                    connect, connectUi, onGoogleSignIn,
                                    ytSignedIn, onYouTubeSignIn, onYouTubeSignOut,
                                    onQrYouTubeSync = onQrYouTubeSync,
                                    onOpenQrSync = if (onQrYouTubeSync != null) {
                                        { qrAutoLaunch = true; showQrSyncSheet = true }
                                    } else null,
                                    onToast = { msg -> toasts.add(Platform.monoMs() to msg) },
                                    developerMode = developerMode,
                                    onDeveloperMode = {
                                        prefs.put("ui.developer_mode", if (it) "1" else null)
                                        developerMode = it
                                    },
                                    onCopyFocusDiagnostics = onCopyFocusDiagnostics,
                                    onCopyPlaybackDiagnostics = copyText?.let { copy ->
                                        {
                                            val history = yt.playbackDiagnostics()
                                            val empty = tr("Пока нет событий", "No events yet")
                                            copy("xMusic $version | playback\n${history.ifBlank { empty }}")
                                        }
                                    },
                                    tab = settingsTab,
                                    onTab = ::openSettingsTab,
                                    focusHost = focusHost,
                                    onFocusHostToggle = onFocusHostToggle,
                                    language = language,
                                    onLanguage = { language = it; AppLanguage.setChoice(it) },
                                )
                                Page.COLLECTION -> {
                                    val tile = r.tile ?: return@AnimatedContent
                                    if (tile.kind == Tile.Kind.ARTIST) {
                                        ArtistPage(tile, yt, player, ui, ::leaveCollection, copyText)
                                    } else {
                                        CollectionPage(tile, yt, player, ui)
                                    }
                                }
                            }
                        }
                    }
                    // `.toasts`: bottom centre, glass-strong cards; errors in the error container.
                    Column(
                        Modifier.align(Alignment.BottomCenter).padding(bottom = chromeHeight + 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        for (toast in toasts.toList()) {
                            androidx.compose.runtime.key(toast.first) {
                                var shown by remember { mutableStateOf(false) }
                                LaunchedEffect(Unit) {
                                    shown = true
                                    delay(4500)
                                    shown = false
                                    delay(250)
                                    toasts.remove(toast)
                                }
                                AnimatedVisibility(shown, enter = fadeIn(lively()) + slideInVertically(lively()) { it / 2 },
                                    exit = fadeOut(tween(220)) + slideOutVertically(tween(220)) { it / 3 }) {
                                    Text(toast.second, style = t(14, FontWeight.Medium, x.err),
                                        modifier = Modifier.glass(RoundedCornerShape(16.dp), x.errContainer).padding(horizontal = 18.dp, vertical = 12.dp))
                                }
                            }
                        }
                    }
                    // A solid scrim behind the whole bottom chrome: the page never peeks between the player
                    // card and the rail, and the rail's rounded corners do not show list fragments (owner, 30.11.2026).
                    Box(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(scrimHeight)
                            .background(x.bg),
                    )
                    // `nav.rail.glass.soft`, floating: it slides under the player card when the page scrolls down.
                    Box(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .padding(start = 12.dp, end = 12.dp, bottom = chromeBottom)
                            .graphicsLayer {
                                scaleY = railScale
                                alpha = railAlpha
                                transformOrigin = TransformOrigin(.5f, 1f)
                            }
                            .onSizeChanged { chrome.railHeightPx = it.height },
                    ) {
                        Rail(rail, chrome.railShown) { p ->
                            artistReturn = null
                            route = Route(p)
                        }
                    }
                    // The player card floats above the rail and morphs into the full-screen player.
                    PlayerOverlay(
                        ui = ui,
                        player = player,
                        expanded = expanded,
                        bottom = chromeBottom + railOffset,
                        chrome = chrome,
                        haze = haze,
                        onExpand = { if (ui.current != null) expanded = true },
                        onCollapse = { expanded = false },
                        onOpenArtist = { id, name ->
                            artistReturn = route
                            route = Route(Page.COLLECTION, Tile(Tile.Kind.ARTIST, id, name, "", null), rail)
                            expanded = false
                        },
                        onCopyText = copyText,
                        signedIn = ytSignedIn,
                        onSignIn = onYouTubeSignIn,
                        onLikeChanged = { cache.library = null },
                        onOpenQueue = { showQueue = true },
                        connectUi = connectUi,
                        onOpenDevices = if (connect != null) {
                            {
                                if (connectUi.linked) showDevices = true
                                else { expanded = false; openSettingsTab(SettingsTab.GENERAL); route = Route(Page.SETTINGS) }
                            }
                        } else null,
                    )
                    AnimatedContent(
                        targetState = clipboardNotice?.second,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = if (expanded) 76.dp else chromeHeight + 8.dp),
                        transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(160)) },
                        label = "clipboard",
                    ) { notice ->
                        if (notice != null) {
                            Text(notice, style = t(13, FontWeight.Medium),
                                modifier = Modifier.glass(RoundedCornerShape(16.dp), x.glassFillStrong)
                                    .semantics { liveRegion = LiveRegionMode.Polite }
                                    .padding(horizontal = 16.dp, vertical = 9.dp))
                        }
                    }
                    if (showQueue) QueueSheet(ui, player) { showQueue = false }
                    if (showDevices && connect != null) {
                        DevicesSheet(
                            ui = connectUi,
                            connect = connect,
                            onClose = { showDevices = false },
                            onOpenSettings = {
                                showDevices = false; expanded = false
                                openSettingsTab(SettingsTab.GENERAL)  // account and devices live under «Общие»
                                route = Route(Page.SETTINGS)
                            },
                            onToast = { msg -> toasts.add(Platform.monoMs() to msg) },
                        )
                    }
                    if (showQrSyncSheet && onQrYouTubeSync != null) {
                        YtSyncSheet(
                            autoLaunch = qrAutoLaunch,
                            onQrSync = onQrYouTubeSync,
                            onBrowserSignIn = if (onYouTubeSignIn != null) {
                                { showQrSyncSheet = false; qrAutoLaunch = false; onYouTubeSignIn() }
                            } else null,
                            onClose = { showQrSyncSheet = false; qrAutoLaunch = false },
                            onToast = { msg -> toasts.add(Platform.monoMs() to msg) },
                        )
                    }
                    // A missing Focus model: the whole app asks once, at the root, before anything is downloaded.
                    if (focusModelOffer != null) {
                        FocusModelDialog(focusModelOffer, onFocusModelAnswer)
                    }
                }
            }
        }
    }
}
