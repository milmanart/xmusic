package win.milmanart.xmusic.ui

import androidx.compose.animation.core.tween
import win.milmanart.xmusic.tr
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.Collection
import win.milmanart.xmusic.innertube.DiscoveryTopic
import win.milmanart.xmusic.innertube.HomeDiscovery
import win.milmanart.xmusic.innertube.HomeFeed
import win.milmanart.xmusic.innertube.HomeFilter
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.ExploreView
import win.milmanart.xmusic.innertube.LibraryCategory
import win.milmanart.xmusic.innertube.LibraryOrder
import win.milmanart.xmusic.innertube.LibraryPageData
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.SearchResults
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.update.State as UpdateState
import win.milmanart.xmusic.update.UpdateUi

enum class Page { HOME, SEARCH, LIBRARY, SETTINGS, COLLECTION }

/** Page state that survives switching pages (the desktop keeps search results and the home feed the same way). */
class PageCache {
    var query by mutableStateOf("")
    var search by mutableStateOf<SearchResults?>(null)
    internal var home by mutableStateOf<HomeFeed?>(null)
    internal var publicHome by mutableStateOf<HomeFeed?>(null)
    internal var homeFilter by mutableStateOf<HomeFilter?>(null)
    internal var filteredHome by mutableStateOf<HomeFeed?>(null)
    internal var showingDiscovery by mutableStateOf(false)
    internal var exploreView by mutableStateOf(ExploreView.ALL)
    internal var libraryTab by mutableIntStateOf(0)
    internal var libraryCategory by mutableStateOf(LibraryCategory.ALL)
    internal var libraryOrder by mutableStateOf(LibraryOrder.ACTIVITY)
    internal var discovery by mutableStateOf<HomeDiscovery?>(null)
    internal var homeTopic by mutableStateOf<DiscoveryTopic?>(null)
    internal var homeTopicShelves by mutableStateOf<List<Shelf>?>(null)
    internal var library by mutableStateOf<LibraryPageData?>(null)
}

/** `.stage`: a page column with the desktop's paddings; the last rows can scroll above the floating chrome. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Stage(
    tag: String,
    refreshing: Boolean = false,
    onRefresh: (() -> Unit)? = null,
    content: LazyListScope.() -> Unit,
) {
    val chrome = LocalChrome.current
    val list = rememberLazyListState()
    val connection = remember(chrome, list) { RailScrollConnection(chrome, list) }
    val page: @Composable () -> Unit = {
        LazyColumn(
            Modifier.fillMaxSize().testTag(tag).nestedScroll(connection),
            state = list,
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 0.dp, bottom = chrome.contentInset()),
            content = content,
        )
    }
    if (onRefresh == null) {
        page()
    } else {
        val x = LocalX.current
        val pull = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = onRefresh,
            state = pull,
            modifier = Modifier.fillMaxSize(),
            indicator = {
                PullToRefreshDefaults.Indicator(
                    modifier = Modifier.align(Alignment.TopCenter),
                    isRefreshing = refreshing,
                    state = pull,
                    containerColor = x.surfaceContainerHigh,
                    color = x.primary,
                )
            },
        ) { page() }
    }
}

internal suspend fun <T> retryCatalogRequest(load: suspend () -> T): T {
    var pauseMs = 1000L
    while (true) {
        try {
            return load()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            delay(pauseMs)
            pauseMs = (pauseMs * 2).coerceAtMost(30_000L)
        }
    }
}

private class CatalogRefresh {
    var request by mutableIntStateOf(0)
        private set
    var completed = 0
    var refreshing by mutableStateOf(false)

    fun refresh() {
        refreshing = true
        request++
    }
}

@Composable
private fun rememberCatalogRefresh(
    key: Any?,
    loaded: Boolean,
    enabled: Boolean = true,
    load: suspend () -> Unit,
): CatalogRefresh {
    val refresh = remember(key) { CatalogRefresh() }
    val latestLoad by rememberUpdatedState(load)
    LaunchedEffect(refresh, refresh.request, loaded, enabled) {
        val request = refresh.request
        val manual = request != refresh.completed
        if (!enabled || (loaded && !manual)) return@LaunchedEffect
        retryCatalogRequest {
            refresh.refreshing = manual
            try {
                latestLoad()
                refresh.completed = request
            } finally {
                refresh.refreshing = false
            }
        }
    }
    return refresh
}

/** Hides the rail while the page scrolls down and brings it back on the way up or at the very top. */
private class RailScrollConnection(
    private val chrome: ChromeState,
    private val list: LazyListState,
) : NestedScrollConnection {
    private var travelled = 0f

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source != NestedScrollSource.UserInput) return Offset.Zero
        // The rail is there for navigation: it never goes away while there is no player card to tuck under.
        if (chrome.playerHeightPx == 0) {
            chrome.railVisible = true
            return Offset.Zero
        }
        travelled += consumed.y
        if (travelled <= -24f) {
            chrome.railVisible = false
            travelled = 0f
        } else if (travelled >= 24f) {
            chrome.railVisible = true
            travelled = 0f
        }
        if (list.firstVisibleItemIndex == 0 && list.firstVisibleItemScrollOffset == 0) chrome.railVisible = true
        return Offset.Zero
    }
}

/** `.row-scroll` of tiles. */
private fun LazyListScope.tileRow(key: String, tiles: List<Tile>, open: (Tile) -> Unit) {
    item(key) {
        LazyRow(contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            items(tiles, key = { it.kind.name + it.id }) { tile -> TileCard(tile) { open(tile) } }
        }
    }
}

// ---- Главная ----

@Composable
fun HomePage(cache: PageCache, yt: InnerTube, ytSignedIn: Boolean = false, open: (Tile) -> Unit,
             update: UpdateUi = UpdateUi(), onPlay: (List<Song>) -> Unit, onInstall: () -> Unit = {}) {
    val personal = if (ytSignedIn) cache.home else null
    val publicFeed = cache.publicHome
    val baseFeed = personal ?: publicFeed
    val showingDiscovery = cache.showingDiscovery
    val filter = cache.homeFilter
    val feed = if (filter != null) cache.filteredHome else baseFeed
    val discovery = cache.discovery
    val selected = cache.homeTopic
    val selectedShelves = cache.homeTopicShelves
    val exploreView = cache.exploreView
    val refreshPublic = rememberCatalogRefresh(Unit, publicFeed != null, enabled = !showingDiscovery) {
        cache.publicHome = yt.home(personalized = false)
    }
    val refreshDiscovery = rememberCatalogRefresh(exploreView to ytSignedIn, discovery != null, enabled = showingDiscovery) {
        val result = yt.discovery(exploreView, personalized = ytSignedIn)
        if (cache.exploreView == exploreView && yt.signedIn.value == ytSignedIn) cache.discovery = result
    }
    val refreshPersonal = rememberCatalogRefresh(ytSignedIn, personal != null, enabled = ytSignedIn) {
        val loaded = yt.home(personalized = true)
        if (yt.signedIn.value) cache.home = loaded
    }
    val refreshFilter = rememberCatalogRefresh(ytSignedIn to filter, cache.filteredHome != null,
        enabled = !showingDiscovery && filter != null) {
        filter?.let {
            val loaded = yt.home(personalized = ytSignedIn, filter = it)
            if (cache.homeFilter == it && yt.signedIn.value == ytSignedIn) cache.filteredHome = loaded
        }
    }
    val refreshTopic = rememberCatalogRefresh(selected, selectedShelves != null, enabled = showingDiscovery && selected != null) {
        selected?.let { topic ->
            val shelves = yt.topicPlaylists(topic)
            if (cache.homeTopic == topic) cache.homeTopicShelves = shelves
        }
    }
    val refreshing = if (showingDiscovery) refreshPublic.refreshing || refreshDiscovery.refreshing || refreshTopic.refreshing
        else refreshPublic.refreshing || refreshPersonal.refreshing || refreshFilter.refreshing
    Stage("home", refreshing, {
        when {
            showingDiscovery -> {
                refreshDiscovery.refresh()
                if (selected != null) refreshTopic.refresh()
            }
            filter != null -> refreshFilter.refresh()
            ytSignedIn -> {
                refreshPersonal.refresh()
                if (personal == null) refreshPublic.refresh()
            }
            else -> refreshPublic.refresh()
        }
    }) {
        item { PageTitle(tr("Главная", "Home")) }
        item("update") { UpdateBanner(update, onInstall) }
        item("home-views") {
            val options = listOf(false to tr("Для вас", "For you"), true to tr("Навигатор", "Explore"))
            Box(Modifier.padding(start = 4.dp, end = 4.dp, bottom = 16.dp)) {
                Segment(options, showingDiscovery) { cache.showingDiscovery = it }
            }
        }

        if (!showingDiscovery) {
            val filters = baseFeed?.filters.orEmpty()
            if (filters.isNotEmpty()) item("home-filters") {
                HomeFilters(filters, filter, tr("Все", "All")) { chosen ->
                    if (chosen != cache.homeFilter) {
                        cache.filteredHome = null
                        cache.homeFilter = chosen
                    }
                }
            }
            if (feed == null) item("feed-loading") { SkeletonRows(4) }
            feed?.shelves.orEmpty().forEachIndexed { index, shelf ->
                catalogShelf("feed-$index", shelf, open, onPlay)
            }
            if (feed?.continuation != null) item("feed-more") {
                val signedSource = if (filter != null) ytSignedIn else personal != null
                LaunchedEffect(feed, signedSource, filter) {
                    val updated = retryCatalogRequest { yt.homeMore(feed, signedSource) }
                    when {
                        filter != null && cache.filteredHome === feed && cache.homeFilter == filter &&
                            yt.signedIn.value == ytSignedIn -> cache.filteredHome = updated
                        filter == null && signedSource && cache.home === feed && yt.signedIn.value -> cache.home = updated
                        filter == null && !signedSource && cache.publicHome === feed -> cache.publicHome = updated
                        else -> Unit
                    }
                }
                SkeletonRows(1)
            }
            return@Stage
        }

        item("explore-links") {
            val links = listOf(
                Triple(ExploreView.RELEASES, tr("Новинки", "New releases"), XIcons.Library),
                Triple(ExploreView.CHARTS, tr("Чарты", "Charts"), XIcons.Queue),
                Triple(ExploreView.MOODS, tr("Настроения и жанры", "Moods and genres"), XIcons.Search),
            )
            Row(Modifier.fillMaxWidth().padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for ((view, label, icon) in links) {
                    val x = LocalX.current
                    Column(
                        Modifier.weight(1f).pressable(.98f, .97f) {
                            cache.discovery = null
                            cache.homeTopic = null
                            cache.homeTopicShelves = null
                            cache.exploreView = if (view == exploreView) ExploreView.ALL else view
                        }.glass(RoundedCornerShape(18.dp), if (view == exploreView) x.glassFillStrong else x.glassFill)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(icon, contentDescription = null, tint = if (x.dark) Color.White else x.onSurface)
                        Text(label, style = t(13, FontWeight.SemiBold), maxLines = 2)
                    }
                }
            }
        }
        if (discovery == null) item("explore-loading") { SkeletonRows(4) }
        discovery?.shelves.orEmpty().forEachIndexed { index, shelf ->
            val title = if (shelf.title.isBlank() && exploreView == ExploreView.RELEASES) {
                tr("Новые альбомы и синглы", "New albums and singles")
            } else shelf.title
            catalogShelf("explore-$index", shelf.copy(title = title), open, onPlay)
        }
        discovery?.groups.orEmpty().forEachIndexed { index, group ->
            if (group.title.isNotBlank()) item("topics-title-$index") { SectionTitle(group.title) }
            item("topics-$index") {
                HomeTopics(group.topics, selected) { topic ->
                    cache.homeTopicShelves = null
                    cache.homeTopic = topic.takeUnless { it == selected }
                }
            }
            if (group.topics.any { it == selected }) {
                if (selectedShelves == null) item("topic-loading-$index") { SkeletonRows(2) }
                selectedShelves.orEmpty().forEachIndexed { shelfIndex, shelf ->
                    catalogShelf("topic-$index-$shelfIndex", shelf, open, onPlay)
                }
            }
        }
    }
}

@Composable
private fun HomeFilters(filters: List<HomeFilter>, selected: HomeFilter?, all: String, onSelect: (HomeFilter?) -> Unit) {
    LazyRow(
        Modifier.testTag("home-filters"),
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { HomeChip(all, selected == null) { onSelect(null) } }
        items(filters, key = { it.params }) { filter ->
            HomeChip(filter.title, selected == filter) { onSelect(filter.takeUnless { it == selected }) }
        }
    }
}

@Composable
private fun HomeChip(title: String, active: Boolean, onClick: () -> Unit) {
    val x = LocalX.current
    val shape = RoundedCornerShape(999.dp)
    Box(
        Modifier.clip(shape)
            .background(if (active) x.primary else x.surfaceContainer)
            .border(1.dp, if (active) x.primary else x.outlineVariant, shape)
            .selectable(active, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 15.dp),
    ) {
        Text(title, style = t(13, FontWeight.SemiBold, color = if (active) x.onPrimary else x.onSurface),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun LazyListScope.catalogShelf(
    key: String, shelf: Shelf, open: (Tile) -> Unit, onPlay: (List<Song>) -> Unit,
) {
    val songs = shelf.tiles.mapNotNull { it.song }
    val compact = shelf.compact && songs.isNotEmpty() && songs.size == shelf.tiles.size
    if (shelf.title.isNotBlank()) item("$key-title") {
        if (compact) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Box(Modifier.weight(1f)) { SectionTitle(shelf.title) }
                val label = tr("Слушать всё", "Play all")
                IconBtn(XIcons.Play, label) { onPlay(songs) }
            }
        } else SectionTitle(shelf.title)
    }
    if (compact) item(key) {
        LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            items(shelf.tiles.chunked(4)) { group ->
                Column(Modifier.width(276.dp).glass(RoundedCornerShape(18.dp)).padding(4.dp)) {
                    group.forEach { tile -> tile.song?.let { song ->
                        TrackRow(shelf.tiles.indexOf(tile) + 1, song, false) { open(tile) }
                    } }
                }
            }
        }
    } else tileRow(key, shelf.tiles, open)
    item("$key-space") { Spacer(Modifier.height(10.dp)) }
}

@Composable
private fun HomeTopics(topics: List<DiscoveryTopic>, selected: DiscoveryTopic?, onSelect: (DiscoveryTopic) -> Unit) {
    val columns = remember(topics) { topics.chunked(2) }
    LazyRow(
        Modifier.testTag("home-topics"),
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(columns, key = { it.first().params }) { column ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (topic in column) {
                    HomeChip(topic.title, topic == selected) { onSelect(topic) }
                }
            }
        }
    }
}

// ---- Поиск ----

@Composable
fun SearchPage(cache: PageCache, yt: InnerTube, player: Player, ui: PlayerUi, open: (Tile) -> Unit) {
    val x = LocalX.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    var submitted by remember { mutableStateOf(cache.search?.query.orEmpty()) }
    var focused by remember { mutableStateOf(false) }
    val resultsLoaded = cache.search?.query == submitted
    val refresh = rememberCatalogRefresh(submitted, resultsLoaded, enabled = submitted.isNotBlank()) {
        cache.search = yt.search(submitted)
    }

    fun run() {
        val q = cache.query.trim()
        if (q.isEmpty()) return
        focus.clearFocus()
        keyboard?.hide()
        if (submitted == q) refresh.refresh() else submitted = q
    }
    LaunchedEffect(Unit) { if (cache.search == null) requester.requestFocus() }

    Stage("search", refresh.refreshing, if (cache.query.isNotBlank()) ::run else null) {
        item { PageTitle(tr("Поиск", "Search")) }
        item {
            // `.search-box .field`: 52 dp pill, outline, focus ring in the primary colour.
            val shape = RoundedCornerShape(999.dp)
            Row(
                Modifier.padding(start = 4.dp, end = 4.dp, bottom = 14.dp).fillMaxWidth().height(52.dp)
                    .then(if (focused) Modifier.shadow(0.dp, shape).border(3.dp, x.primary.copy(alpha = .22f), shape) else Modifier)
                    .clip(shape).background(x.surfaceContainer)
                    .border(1.dp, if (focused) x.primary else x.outlineVariant, shape)
                    .padding(start = 16.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(XIcons.Search, null, Modifier.size(24.dp), tint = x.onSurfaceVariant)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (cache.query.isEmpty()) Text(tr("Песни, альбомы, исполнители", "Songs, albums, artists"), style = t(16, color = x.outline), maxLines = 1)
                    BasicTextField(
                        value = cache.query,
                        onValueChange = { cache.query = it },
                        singleLine = true,
                        textStyle = t(16),
                        cursorBrush = SolidColor(x.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { run() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(requester).onFocusChanged { focused = it.isFocused }
                            .testTag("search-field"),
                    )
                }
            }
        }
        val r = cache.search
        when {
            submitted.isNotBlank() && !resultsLoaded -> item { SkeletonRows(8) }
            r == null -> Unit
            r.songs.isEmpty() && r.albums.isEmpty() && r.playlists.isEmpty() -> item { EmptyCard(tr("Ничего не нашлось", "Nothing found")) }
            else -> {
                if (r.songs.isNotEmpty()) {
                    item("songs-t") { SectionTitle(tr("Песни", "Songs")) }
                    item("songs") {
                        TrackList(r.songs, ui.current?.videoId) { i -> player.playSong(r.songs[i]) }
                        Spacer(Modifier.height(26.dp))
                    }
                }
                if (r.albums.isNotEmpty()) {
                    item("albums-t") { SectionTitle(tr("Альбомы", "Albums")) }
                    tileRow("albums", r.albums, open)
                    item("albums-s") { Spacer(Modifier.height(12.dp)) }
                }
                if (r.playlists.isNotEmpty()) {
                    item("pl-t") { SectionTitle(tr("Плейлисты", "Playlists")) }
                    tileRow("pl", r.playlists, open)
                }
            }
        }
    }
}

// ---- Библиотека ----

@Composable
fun LibraryPage(
    cache: PageCache,
    yt: InnerTube,
    ytSignedIn: Boolean,
    player: Player,
    ui: PlayerUi,
    open: (Tile) -> Unit,
    onYouTubeSignIn: (() -> Unit)? = null,
    connectLinked: Boolean = false,
    onQrSyncClick: (() -> Unit)? = null,
    onQuickSignIn: (() -> Unit)? = null,
) {
    val tab = cache.libraryTab
    val category = if (tab == 2) LibraryCategory.UPLOADS else cache.libraryCategory
    val order = cache.libraryOrder
    val uri = LocalUriHandler.current
    val refresh = rememberCatalogRefresh(Triple(ytSignedIn, category, order), cache.library != null,
        enabled = ytSignedIn && tab != 1) {
        val data = yt.libraryPage(category, order)
        if (cache.libraryTab == tab && (tab == 2 || cache.libraryCategory == category) && cache.libraryOrder == order) {
            cache.library = data
        }
    }
    Stage("library", refresh.refreshing, if (ytSignedIn) refresh::refresh else null) {
        item { PageTitle(tr("Библиотека", "Library")) }
        if (!ytSignedIn) {
            item {
                Card(tr("Войдите в аккаунт", "Sign in to your account")) {
                    StatusLine(
                        if (connectLinked) tr("Отсканируйте QR на ПК или войдите в браузере, чтобы подтянуть библиотеку и рекомендации.",
                            "Scan the QR code on your PC or sign in in the browser to load your library and recommendations.")
                        else tr("Войдите через Google, чтобы подтянуть личные рекомендации, плейлисты и синхронизацию с ПК.",
                            "Sign in with Google to load your personal recommendations, playlists and PC sync.")
                    )
                    if (connectLinked && onQrSyncClick != null) {
                        Spacer(Modifier.height(14.dp))
                        Btn(tr("Сканировать QR с ПК", "Scan QR from PC"), null, primary = true) { onQrSyncClick() }
                        if (onYouTubeSignIn != null) {
                            Spacer(Modifier.height(10.dp))
                            Btn(tr("Войти в браузере", "Sign in in browser"), XIcons.User, primary = false) { onYouTubeSignIn() }
                        }
                    } else {
                        if (onYouTubeSignIn != null) {
                            Spacer(Modifier.height(14.dp))
                            Btn(tr("Войти через Google", "Sign in with Google"), XIcons.User, primary = true) { onYouTubeSignIn() }
                        }
                        if (onQuickSignIn != null) {
                            Spacer(Modifier.height(10.dp))
                            Btn(tr("Быстрый вход (аккаунт + QR)", "Quick sign-in (account + QR)"), null, primary = onYouTubeSignIn == null) { onQuickSignIn() }
                        }
                    }
                }
            }
        } else {
            item("library-tabs") {
                val tabs = listOf(0 to tr("Библиотека", "Library"), 1 to tr("Скачанное", "Downloads"),
                    2 to tr("Загруженное", "Uploads"))
                Segment(tabs, tab) { selected ->
                    if (selected != tab) {
                        cache.library = null
                        cache.libraryTab = selected
                    }
                }
            }
            if (tab == 1) {
                item("downloads") {
                    Card(tr("Скачанное", "Downloads")) {
                        StatusLine(tr("Скачанные треки YouTube Music хранятся на устройстве",
                            "YouTube Music downloads stay on the device"))
                        Spacer(Modifier.height(12.dp))
                        Btn(tr("Открыть YouTube Music", "Open YouTube Music"), null, primary = false) {
                            uri.openUri("https://music.youtube.com/library")
                        }
                    }
                }
                return@Stage
            }
            item("library-controls") {
                if (tab == 0) {
                    val labels = listOf(
                        tr("Все", "All"), tr("Плейлисты", "Playlists"), tr("Песни", "Songs"), tr("Альбомы", "Albums"),
                        tr("Исполнители", "Artists"), tr("Профили", "Profiles"), tr("Подкасты", "Podcasts"),
                    )
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(LibraryCategory.entries.dropLast(1).zip(labels)) { (choice, label) ->
                            HomeChip(label, choice == category) {
                                if (choice != category) {
                                    cache.library = null
                                    cache.libraryCategory = choice
                                }
                            }
                        }
                    }
                }
                var openSort by remember { mutableStateOf(false) }
                val labels = listOf(
                    tr("Недавние действия", "Recent activity"), tr("Недавно добавленные", "Recently added"),
                    tr("По алфавиту", "Alphabetical"), tr("В обратном порядке", "Reverse alphabetical"),
                )
                Box(Modifier.padding(top = 8.dp, bottom = 10.dp)) {
                    Btn(labels[order.ordinal], null, primary = false) { openSort = true }
                    DropdownMenu(expanded = openSort, onDismissRequest = { openSort = false }) {
                        LibraryOrder.entries.forEach { choice ->
                            DropdownMenuItem(text = { Text(labels[choice.ordinal]) }, onClick = {
                                openSort = false
                                if (choice != order) {
                                    cache.library = null
                                    cache.libraryOrder = choice
                                }
                            })
                        }
                    }
                }
            }
            val lib = cache.library
            val cards = lib?.items.orEmpty().filterNot { it.kind == Tile.Kind.PLAYLIST && it.id.removePrefix("VL") == "LM" }
            val items = when (order) {
                LibraryOrder.TITLE -> cards.sortedBy { it.title.lowercase() }
                LibraryOrder.REVERSE_TITLE -> cards.sortedByDescending { it.title.lowercase() }
                else -> cards
            }
            if (category == LibraryCategory.ALL || category == LibraryCategory.PLAYLISTS) item("library-liked") {
                val label = tr("Понравившиеся", "Liked Music")
                Btn(label, XIcons.Heart, primary = false) { open(Tile(Tile.Kind.PLAYLIST, "VLLM", label, "", null)) }
                Spacer(Modifier.height(12.dp))
            }
            if (lib == null) item("library-loading") { SkeletonRows(5) }
            if (lib != null && items.isEmpty() && lib.next == null && category !in setOf(LibraryCategory.ALL, LibraryCategory.PLAYLISTS)) {
                item("library-empty") { StatusLine(tr("Пока пусто", "Nothing here yet")) }
            }
            if (category == LibraryCategory.SONGS && items.isNotEmpty()) item("library-songs") {
                val songs = items.mapNotNull { it.song }
                TrackList(songs, ui.current?.videoId) { i -> player.playQueue(songs, i) }
            } else {
                items(items.chunked(2)) { group ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        group.forEach { tile ->
                            Box(Modifier.weight(1f)) { TileCard(tile, width = 300.dp) { open(tile) } }
                        }
                        if (group.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
            if (lib?.next != null) item("library-more") {
                var requested by remember(lib.next) { mutableStateOf(false) }
                if (requested) {
                    LaunchedEffect(lib, tab, order, category) {
                        val more = retryCatalogRequest { yt.libraryPage(category, order, lib.next) }
                        if (cache.library === lib) {
                            cache.library = more.copy(items = (lib.items + more.items).distinctBy { it.kind to it.id })
                        }
                    }
                    SkeletonRows(1)
                } else Btn(tr("Показать ещё", "Show more"), null, primary = false) { requested = true }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(ui: PlayerUi, player: Player, onClose: () -> Unit) {
    val x = LocalX.current
    ModalBottomSheet(onDismissRequest = onClose, containerColor = x.surface) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
            SectionTitle(tr("Очередь", "Queue"))
            if (ui.queue.isEmpty()) StatusLine(tr("Очередь пуста", "Queue is empty"))
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                items((ui.index.coerceAtLeast(0) until ui.queue.size).toList()) { i ->
                    TrackRow(i + 1, ui.queue[i], i == ui.index) { player.jump(i) }
                }
            }
        }
    }
}

// ---- Настройки ----

private val QUALITY_INFO: Map<Quality, String> get() = mapOf(
    Quality.AUTO to tr("Подстраивается под интернет: на быстром — максимум, при медленном или затыках — легче, чтобы не прерывалось.",
        "Adapts to your connection: maximum on fast internet, lighter on slow or stuttering links so playback keeps going."),
    Quality.HIGH to tr("Максимум, что YouTube отдаёт вашему аккаунту.",
        "The highest quality YouTube gives your account."),
    Quality.LOW to tr("Экономит трафик. В режиме фокуса звук из такого потока заметно проще.",
        "Saves data. In Focus mode this stream sounds noticeably simpler."),
)

@Composable
fun SettingsPage(theme: String, onTheme: (String) -> Unit, quality: Quality, onQuality: (Quality) -> Unit,
                 version: String, update: UpdateUi = UpdateUi(), onInstall: () -> Unit = {},
                 onCheckUpdate: (() -> Unit)? = null,
                 onAutoCheckUpdate: (() -> Unit)? = null,
                 connect: ConnectClient? = null, connectUi: ConnectUi = ConnectUi(),
                 onGoogleSignIn: (suspend () -> Result<String>)? = null,
                 ytSignedIn: Boolean = false, onYouTubeSignIn: (() -> Unit)? = null, onYouTubeSignOut: (() -> Unit)? = null,
                 onQrYouTubeSync: (suspend () -> Result<Unit>)? = null, onOpenQrSync: (() -> Unit)? = null,
                 onToast: (String) -> Unit = {},
                 developerMode: Boolean,
                 onDeveloperMode: (Boolean) -> Unit,
                 onCopyFocusDiagnostics: (() -> Boolean)? = null,
                 onCopyPlaybackDiagnostics: (() -> Unit)? = null,
                 tab: SettingsTab = SettingsTab.GENERAL,
                 onTab: (SettingsTab) -> Unit = {},
                 focusHost: FocusHostUi = FocusHostUi(),
                 onFocusHostToggle: ((Boolean) -> Unit)? = null,
                 language: String = "system",
                 onLanguage: (String) -> Unit = {}) {
    val x = LocalX.current
    val uriHandler = LocalUriHandler.current
    LaunchedEffect(Unit) { onAutoCheckUpdate?.invoke() }
    Stage("settings") {
        item { PageTitle(tr("Настройки", "Settings")) }
        item("update") { UpdateBanner(update, onInstall) }
        // Categories as on Windows 0.3.33 (owner, 06.12.2026): the same segment as «Для вас / Навигатор» on Home.
        // No «Горячие клавиши» on a phone: headset and notification buttons go through MediaSession.
        item("settings-tabs") {
            Box(Modifier.padding(start = 4.dp, end = 4.dp, bottom = 16.dp)) {
                Segment(listOf(SettingsTab.GENERAL to tr("Общие", "General"),
                    SettingsTab.PLAYBACK to tr("Воспроизведение", "Playback")), tab, onTab)
            }
        }
        item("settings-panel") {
            AnimatedContent(
                targetState = tab,
                transitionSpec = { fadeIn(soft()) togetherWith fadeOut(tween(90)) },
                label = "settings-tab",
            ) { shown ->
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    when (shown) {
                        SettingsTab.GENERAL -> {
                            if (connect != null) {
                                ConnectSettingsCard(
                                    ui = connectUi,
                                    connect = connect,
                                    onGoogleSignIn = onGoogleSignIn,
                                    ytSignedIn = ytSignedIn,
                                    onYouTubeSignIn = onYouTubeSignIn,
                                    onYouTubeSignOut = onYouTubeSignOut,
                                    onQrYouTubeSync = onQrYouTubeSync,
                                    onOpenQrSync = onOpenQrSync,
                                    onToast = onToast,
                                    focusHost = focusHost,
                                    developerMode = developerMode,
                                    onFocusHostToggle = onFocusHostToggle,
                                )
                            }
                            Card(tr("Оформление", "Appearance")) {
                                SetRow(tr("Тема", "Theme"), null) {
                                    Segment(listOf("system" to tr("Как в системе", "System"), "light" to tr("Светлая", "Light"),
                                        "dark" to tr("Тёмная", "Dark")), theme, onTheme)
                                }
                                // Language names are written in their own language, never translated.
                                SetRow(tr("Язык", "Language"), null) {
                                    Segment(listOf("system" to tr("Как в системе", "System"), "ru" to "Русский", "en" to "English"),
                                        language, onLanguage)
                                }
                            }
                            Card(tr("О программе", "About")) {
                                Text(tr("xMusic $version — открытый клиент YouTube Music для Android. Шрифт Onest (OFL).",
                                    "xMusic $version — an open-source YouTube Music client for Android. Onest font (OFL)."),
                                    style = t(14, color = x.onSurfaceVariant))
                                if (SubtitleTranslator.languages.isNotEmpty()) {
                                    Text(
                                        tr("Перевод субтитров на устройстве с Google Translate",
                                            "On-device subtitle translation with Google Translate"),
                                        style = t(12, color = x.onSurfaceVariant),
                                        modifier = Modifier.pressable(.98f) {
                                            uriHandler.openUri("https://developers.google.com/ml-kit/language/translation")
                                        }.padding(top = 8.dp),
                                    )
                                }
                                if (onCheckUpdate != null) {
                                    Spacer(Modifier.height(12.dp))
                                    val canCheck = !update.checking && when (update.state) {
                                        UpdateState.IDLE, UpdateState.AVAILABLE, UpdateState.ERROR -> true
                                        else -> false
                                    }
                                    Btn(if (update.checking) tr("Проверка…", "Checking…")
                                        else tr("Проверить обновления", "Check for updates"), null,
                                        primary = false, enabled = canCheck, onClick = onCheckUpdate,
                                    )
                                    if (!update.checkMessage.isNullOrBlank()) {
                                        StatusLine(update.checkMessage)
                                    }
                                }
                            }
                            Card(tr("Режим разработчика", "Developer mode")) {
                                Btn(if (developerMode) tr("Выключить дев-мод", "Turn off dev mode")
                                    else tr("Включить дев-мод", "Turn on dev mode"), null, primary = false) {
                                    onDeveloperMode(!developerMode)
                                }
                                if (developerMode && onCopyPlaybackDiagnostics != null) {
                                    Spacer(Modifier.height(16.dp))
                                    val label = tr("Скопировать журнал воспроизведения", "Copy playback log")
                                    Btn(label, null, primary = false, onClick = onCopyPlaybackDiagnostics)
                                }
                                if (developerMode && onCopyFocusDiagnostics != null) {
                                    Spacer(Modifier.height(16.dp))
                                    Text(tr("Диагностика Focus", "Focus diagnostics"), style = t(14, FontWeight.SemiBold))
                                    Spacer(Modifier.height(8.dp))
                                    Btn(tr("Скопировать замеры", "Copy measurements"), null, primary = false) {
                                        val copied = onCopyFocusDiagnostics()
                                        onToast(if (copied) tr("Замеры Focus скопированы", "Focus measurements copied")
                                            else tr("Не удалось скопировать замеры", "Couldn't copy measurements"))
                                    }
                                }
                            }
                        }
                        SettingsTab.PLAYBACK -> {
                            Card(tr("Звук", "Audio")) {
                                SetRow(tr("Поток", "Stream"),
                                    tr("Новое качество включится со следующего трека", "New quality applies from the next track")) {
                                    Segment(listOf(Quality.AUTO to tr("Авто", "Auto"), Quality.HIGH to tr("Высокое", "High"),
                                        Quality.LOW to tr("Экономия", "Data saver")), quality, onQuality)
                                }
                                StatusLine(QUALITY_INFO.getValue(quality))
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Settings categories (Windows has a third, «Горячие клавиши»). */
enum class SettingsTab { GENERAL, PLAYBACK }

/** `.card.glass` with an `h2`. */
@Composable
internal fun Card(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)).padding(20.dp)) {
        Text(title, style = t(18, FontWeight.SemiBold), modifier = Modifier.padding(bottom = 6.dp))
        content()
    }
}

/** `.set-row`: label (bold + muted line) and its control; on a phone the control goes under the label. */
@Composable
internal fun SetRow(title: String, sub: String?, control: @Composable () -> Unit) {
    val x = LocalX.current
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Column {
            Text(title, style = t(14, FontWeight.SemiBold))
            if (sub != null) Text(sub, style = t(13, color = x.onSurfaceVariant))
        }
        control()
    }
}

/** `.status-line`. */
@Composable
internal fun StatusLine(text: String) {
    val x = LocalX.current
    Text(text, style = t(13, color = x.onSurfaceVariant),
        modifier = Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 10.dp))
}

// ---- Альбом / плейлист ----

@Composable
internal fun ArtistPage(
    tile: Tile,
    yt: InnerTube,
    player: Player,
    ui: PlayerUi,
    onBack: () -> Unit,
    onCopyText: ((String) -> Unit)?,
) {
    val x = LocalX.current
    var artist by remember(tile.id, tile.title) { mutableStateOf<TrackArtist?>(null) }
    var loaded by remember(tile.id, tile.title) { mutableStateOf(false) }
    val refresh = rememberCatalogRefresh(tile.id to tile.title, loaded) {
        val id = tile.id.ifBlank { yt.findTrackArtist(tile.title).orEmpty() }
        artist = if (id.isBlank()) null else yt.trackArtist(id)
        loaded = true
    }
    Stage("artist", refresh.refreshing, refresh::refresh) {
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconBtn(XIcons.Back, tr("Назад", "Back"), size = 44.dp, iconSize = 23.dp, onClick = onBack)
                val name = artist?.name ?: tile.title
                Text(name, style = t(25, FontWeight.Bold),
                    modifier = Modifier.copyableText(name, onCopyText).weight(1f))
            }
        }
        val data = artist
        when {
            !loaded -> item { SkeletonRows(5) }
            data == null -> item { EmptyCard(tr("Исполнитель не найден", "Artist not found")) }
            else -> {
                item {
                    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(15.dp)) {
                        Art(data.portrait ?: tile.thumb, Modifier.size(96.dp), 48.dp)
                        Column(Modifier.weight(1f)) {
                            data.audience?.takeIf { it.isNotBlank() }?.let { Text(it, style = t(14, color = x.onSurfaceVariant)) }
                            if (data.songs.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                Btn(tr("Слушать", "Play"), XIcons.Play, primary = true) { player.playQueue(data.songs, 0) }
                            }
                        }
                    }
                }
                data.description?.let { text -> item { Card(tr("Об исполнителе", "About the artist")) { Text(text, style = t(14, color = x.onSurfaceVariant)) } } }
                if (data.songs.isNotEmpty()) {
                    item {
                        Text(tr("Популярные треки", "Popular tracks"), style = t(18, FontWeight.SemiBold),
                            modifier = Modifier.padding(vertical = 10.dp))
                        TrackList(data.songs, ui.current?.videoId) { player.playQueue(data.songs, it) }
                    }
                }
            }
        }
    }
}

@Composable
fun CollectionPage(tile: Tile, yt: InnerTube, player: Player, ui: PlayerUi) {
    val x = LocalX.current
    var data by remember(tile.id) { mutableStateOf<Collection?>(null) }
    var loaded by remember(tile.id) { mutableStateOf(false) }
    val refresh = rememberCatalogRefresh(tile.id, loaded) {
        var c = yt.collection(tile.id).let { data ->
            data.copy(title = data.title.ifBlank { tile.title }, subtitle = data.subtitle.ifBlank { tile.subtitle },
                thumb = data.thumb ?: tile.thumb)
        }
        data = c
        var token = c.continuation
        val maxPages = if (c.browseId.removePrefix("VL").startsWith("RD")) 3 else 20
        var pages = 0
        while (token != null && pages++ < maxPages) {
            val current = token
            val (more, next) = retryCatalogRequest { yt.collectionMore(c.browseId, current) }
            if (more.isEmpty()) break
            c = c.copy(songs = (c.songs + more).distinctBy { it.videoId }, continuation = next)
            data = c
            token = next
        }
        loaded = true
    }
    Stage("collection", refresh.refreshing, refresh::refresh) {
        val d = data
        when {
            d == null -> item { SkeletonRows(8) }
            else -> {
                item {
                    // `.hero`: cover, kind, title, muted line, actions.
                    Row(Modifier.padding(top = 10.dp, bottom = 16.dp), verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Art(d.thumb ?: tile.thumb,
                            Modifier.size(140.dp).shadow(10.dp, RoundedCornerShape(20.dp), spotColor = Color.Black.copy(alpha = .45f)), 20.dp)
                        Column(Modifier.weight(1f)) {
                            Text(if (d.isAlbum) tr("АЛЬБОМ", "ALBUM") else tr("ПЛЕЙЛИСТ", "PLAYLIST"),
                                style = t(12, FontWeight.SemiBold, x.onSurfaceVariant, spacing = .08f))
                            Text(d.title.ifBlank { tile.title }, style = t(26, FontWeight.Bold, spacing = -.02f).copy(lineHeight = androidx.compose.ui.unit.TextUnit(29f, androidx.compose.ui.unit.TextUnitType.Sp)),
                                maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 6.dp))
                            Text(listOf(d.subtitle, tr("${d.songs.size} треков", "${d.songs.size} tracks")).filter { it.isNotBlank() }.joinToString(" · "),
                                style = t(14, color = x.onSurfaceVariant), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                item {
                    Row(Modifier.padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Btn(tr("Слушать", "Play"), XIcons.Play, primary = true, enabled = d.songs.isNotEmpty()) { player.playQueue(d.songs, 0) }
                        Btn(tr("Перемешать", "Shuffle"), XIcons.Shuffle, primary = false, enabled = d.songs.size > 1) { player.playQueue(d.songs.shuffled(), 0) }
                    }
                }
                item {
                    if (d.songs.isEmpty()) EmptyCard(tr("Здесь пока пусто", "Nothing here yet"))
                    else TrackList(d.songs, ui.current?.videoId) { i -> player.playQueue(d.songs, i) }
                }
            }
        }
    }
}
