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
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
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
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.update.UpdateControl
import win.milmanart.xmusic.update.UpdateUi

/** Back navigation from the platform (Android back gesture). */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)

/** Status/navigation bar icons that match the app theme (not the system one). */
@Composable
expect fun PlatformSystemBars(dark: Boolean)

/** The floating chrome at the bottom: how tall it is right now and whether the rail is tucked away. */
class ChromeState {
    var railVisible by mutableStateOf(true)
    var playerHeightPx by mutableIntStateOf(0)
    var railHeightPx by mutableIntStateOf(0)

    /** The rail stays while nothing plays: there is no player card to hide under. */
    val railShown: Boolean get() = railVisible || playerHeightPx == 0

    /** The chrome from the top of the player card down to its 8 dp bottom margin. */
    @Composable
    fun height(): Dp {
        val d = LocalDensity.current
        val player = with(d) { playerHeightPx.toDp() }
        val rail = if (railShown) with(d) { railHeightPx.toDp() } else 0.dp
        return (if (playerHeightPx > 0) player + 8.dp else 0.dp) + rail + 8.dp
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
        return (if (playerHeightPx > 0) player + 8.dp else 0.dp) + rail + 16.dp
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
) {
    setSingletonImageLoaderFactory { ctx ->
        ImageLoader.Builder(ctx)
            .components { add(KtorNetworkFetcherFactory(httpClient = { Platform.httpClient() })) }
            .memoryCache { MemoryCache.Builder().maxSizePercent(ctx, 0.15).build() }
            .diskCache(null)  // nothing on disk, covers included
            .build()
    }
    var theme by remember { mutableStateOf(prefs.get("ui.theme") ?: "system") }
    var quality by remember { mutableStateOf(prefs.get("audio.quality")?.let { runCatching { Quality.valueOf(it) }.getOrNull() } ?: Quality.AUTO) }
    LaunchedEffect(quality) { player.quality = quality }

    XTheme(theme) {
        val x = LocalX.current
        val ui by player.ui.collectAsStateWithLifecycle()
        val connectUi by remember(connect) { connect?.ui ?: MutableStateFlow(ConnectUi()) }.collectAsStateWithLifecycle()
        // One Google sign-in per app run, and only when this device has no Connect token yet and the user
        // did not explicitly unlink: the account is created from the Google identity by the broker.
        var autoGoogleTried by remember { mutableStateOf(false) }
        LaunchedEffect(connect) {
            if (!autoGoogleTried && connect != null && !connectUi.linked && onGoogleSignIn != null &&
                prefs.get("connect.manual.unlink") != "1") {
                autoGoogleTried = true
                onGoogleSignIn().getOrNull()?.let { tok -> connect.signInGoogle(tok) }
            }
        }
        // U1: the update card is idle everywhere except on Android, where the Updater feeds it.
        val update by remember(updates) { updates?.ui ?: MutableStateFlow(UpdateUi()) }.collectAsStateWithLifecycle()
        PlatformSystemBars(dark = x.dark)
        val cache = remember { PageCache() }
        var route by remember { mutableStateOf(Route(Page.HOME)) }
        var showDevices by remember { mutableStateOf(false) }
        val rail = if (route.page == Page.COLLECTION) route.from else route.page
        fun open(tile: Tile) {
            if (tile.kind == Tile.Kind.SONG) tile.song?.let { player.playSong(it) }
            else if (tile.kind != Tile.Kind.ARTIST) route = Route(Page.COLLECTION, tile, rail)
        }
        PlatformBackHandler(enabled = showDevices) { showDevices = false }
        PlatformBackHandler(enabled = !showDevices && route.page == Page.COLLECTION) { route = Route(route.from) }

        val toasts = remember { mutableStateListOf<Pair<Long, String>>() }
        LaunchedEffect(Unit) {
            player.toasts.collect { msg -> toasts.add(Platform.monoMs() to msg) }
        }

        // The page is the haze source: the floating cards blur whatever scrolls under them.
        val haze = rememberHazeState()
        val chrome = remember { ChromeState() }
        var expanded by remember { mutableStateOf(false) }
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
            if (chrome.railShown) with(density) { chrome.railHeightPx.toDp() } + 8.dp else 0.dp,
            spring(dampingRatio = .85f, stiffness = 380f),
        )
        val railScale by animateFloatAsState(if (chrome.railShown) 1f else .6f, lively())
        val railAlpha by animateFloatAsState(if (chrome.railShown) 1f else 0f, soft())
        val chromeHeight = chrome.height()
        // The scrim follows the same spring as the player card; `chrome.height()` alone jumps while the rail
        // tucks away, which would expose the list for a few frames (Neon, 30.11.2026).
        val scrimHeight = (if (chrome.playerHeightPx > 0) with(density) { chrome.playerHeightPx.toDp() } + 8.dp else 0.dp) + railOffset

        CompositionLocalProvider(LocalChrome provides chrome) {
            SharedTransitionLayout {
                Box(
                    Modifier.fillMaxSize().background(x.bg)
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
                                Page.HOME -> HomePage(cache, yt, ::open, update) { updates?.install() }
                                Page.SEARCH -> SearchPage(cache, yt, player, ui, ::open)
                                Page.LIBRARY -> LibraryPage()
                                Page.QUEUE -> QueuePage(ui, player)
                                Page.SETTINGS -> SettingsPage(
                                    theme, { theme = it; prefs.put("ui.theme", it) },
                                    quality, { quality = it; prefs.put("audio.quality", it.name) },
                                    version, update, { updates?.install() },
                                    connect, connectUi, onGoogleSignIn,
                                    onToast = { msg -> toasts.add(Platform.monoMs() to msg) },
                                )
                                Page.COLLECTION -> CollectionPage(r.tile!!, yt, player, ui)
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
                            .padding(start = 12.dp, end = 12.dp, bottom = 8.dp)
                            .graphicsLayer {
                                scaleY = railScale
                                alpha = railAlpha
                                transformOrigin = TransformOrigin(.5f, 1f)
                            }
                            .onSizeChanged { chrome.railHeightPx = it.height },
                    ) {
                        Rail(rail, chrome.railShown) { p -> route = Route(p) }
                    }
                    // The player card floats above the rail and morphs into the full-screen player.
                    PlayerOverlay(
                        ui = ui,
                        player = player,
                        expanded = expanded,
                        bottom = 8.dp + railOffset,
                        chrome = chrome,
                        haze = haze,
                        onExpand = { if (ui.current != null) expanded = true },
                        onCollapse = { expanded = false },
                        connectUi = connectUi,
                        onOpenDevices = if (connect != null) {
                            { if (connectUi.linked) showDevices = true else { expanded = false; route = Route(Page.SETTINGS) } }
                        } else null,
                        onSwitchHere = if (connect != null) { { player.takeOverHere() } } else null,
                    )
                    if (showDevices && connect != null) {
                        DevicesSheet(
                            ui = connectUi,
                            connect = connect,
                            onClose = { showDevices = false },
                            onOpenSettings = { showDevices = false; expanded = false; route = Route(Page.SETTINGS) },
                            onToast = { msg -> toasts.add(Platform.monoMs() to msg) },
                        )
                    }
                }
            }
        }
    }
}
