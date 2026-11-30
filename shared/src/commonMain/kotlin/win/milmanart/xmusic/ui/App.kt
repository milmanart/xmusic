package win.milmanart.xmusic.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.memory.MemoryCache
import coil3.network.ktor3.KtorNetworkFetcherFactory
import kotlinx.coroutines.delay
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.player.Player

/** Back navigation from the platform (Android back gesture). */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)

/** Status/navigation bar icons that match the app theme (not the system one). */
@Composable
expect fun PlatformSystemBars(dark: Boolean)

private data class Route(val page: Page, val tile: Tile? = null, val from: Page = Page.HOME)

@Composable
fun App(yt: InnerTube, player: Player, prefs: Prefs, version: String) {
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
        PlatformSystemBars(dark = x.dark)
        val cache = remember { PageCache() }
        var route by remember { mutableStateOf(Route(Page.HOME)) }
        val rail = if (route.page == Page.COLLECTION) route.from else route.page
        fun open(tile: Tile) {
            if (tile.kind == Tile.Kind.SONG) tile.song?.let { player.playSong(it) }
            else if (tile.kind != Tile.Kind.ARTIST) route = Route(Page.COLLECTION, tile, rail)
        }
        PlatformBackHandler(enabled = route.page == Page.COLLECTION) { route = Route(route.from) }

        val toasts = remember { mutableStateListOf<Pair<Long, String>>() }
        LaunchedEffect(Unit) {
            player.toasts.collect { msg -> toasts.add(Platform.monoMs() to msg) }
        }

        Column(
            Modifier.fillMaxSize().background(x.bg)
                // The keyboard covers the player and the rail (it does not push them up over the page).
                .windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime)).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // `.page { animation: page-in }`: fade + rise on --spring-soft.
                AnimatedContent(
                    targetState = route,
                    transitionSpec = {
                        (fadeIn(soft()) + slideInVertically(soft()) { 14 } + scaleIn(soft(), initialScale = .985f)) togetherWith
                            fadeOut(tween(90))
                    },
                ) { r ->
                    when (r.page) {
                        Page.HOME -> HomePage(cache, yt, ::open)
                        Page.SEARCH -> SearchPage(cache, yt, player, ui, ::open)
                        Page.LIBRARY -> LibraryPage()
                        Page.QUEUE -> QueuePage(ui, player)
                        Page.SETTINGS -> SettingsPage(
                            theme, { theme = it; prefs.put("ui.theme", it) },
                            quality, { quality = it; prefs.put("audio.quality", it.name) },
                            version,
                        )
                        Page.COLLECTION -> CollectionPage(r.tile!!, yt, player, ui)
                    }
                }
                // `.toasts`: bottom centre, glass-strong cards; errors in the error container.
                Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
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
            }
            PlayerBar(ui, player)
            Rail(rail) { p -> route = Route(p) }
        }
    }
}

