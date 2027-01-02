package win.milmanart.xmusic.ui

import androidx.compose.animation.core.tween
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import win.milmanart.xmusic.tr
import androidx.compose.animation.togetherWith
import androidx.compose.animation.fadeOut
import androidx.compose.animation.fadeIn
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.Collection
import win.milmanart.xmusic.innertube.DiscoveryTopic
import win.milmanart.xmusic.innertube.dedupeSongs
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
import win.milmanart.xmusic.personalization.CandidateGenerator
import win.milmanart.xmusic.personalization.CandidateKind
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.HomeFilterRanker
import win.milmanart.xmusic.personalization.HomeRecommendationUi
import win.milmanart.xmusic.personalization.RankedFilterEntry
import win.milmanart.xmusic.personalization.RecommendationCandidate
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.player.BYTES_PER_GB
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.player.downloadBudgetPercent
import win.milmanart.xmusic.player.downloadMaxGb
import win.milmanart.xmusic.update.State as UpdateState
import win.milmanart.xmusic.update.UpdateUi

enum class Page { HOME, SEARCH, LIBRARY, SETTINGS, COLLECTION }
enum class SearchFilter { ALL, SONGS, VIDEOS, ARTISTS, ALBUMS, PLAYLISTS }

/** Fixed privacy-safe telemetry categories for Downloads filter switches (never group titles or raw keys). */
internal fun downloadFilterCategory(key: String): String = when (key) {
    "" -> "all"
    "smart" -> "smart"
    else -> "group"
}

/** Page state that survives switching pages (the desktop keeps search results and the home feed the same way). */
class PageCache {
    var query by mutableStateOf("")
    var search by mutableStateOf<SearchResults?>(null)
    var searchFilter by mutableStateOf(SearchFilter.ALL)
    var home by mutableStateOf<HomeFeed?>(null)
    var publicHome by mutableStateOf<HomeFeed?>(null)
    var homeError by mutableStateOf<String?>(null)
    var homeFilter by mutableStateOf<HomeFilter?>(null)
    var filteredHome by mutableStateOf<HomeFeed?>(null)
    var showingDiscovery by mutableStateOf(false)
    var exploreView by mutableStateOf(ExploreView.ALL)
    var libraryTab by mutableIntStateOf(0)
    var libraryCategory by mutableStateOf(LibraryCategory.ALL)
    var libraryOrder by mutableStateOf(LibraryOrder.ACTIVITY)
    var discovery by mutableStateOf<HomeDiscovery?>(null)
    var homeTopic by mutableStateOf<DiscoveryTopic?>(null)
    var homeTopicShelves by mutableStateOf<List<Shelf>?>(null)
    var library by mutableStateOf<LibraryPageData?>(null)
    var rankedFiltersSource by mutableStateOf<List<HomeFilter>>(emptyList())
    var rankedFiltersSessionId by mutableStateOf<String?>(null)
    var rankedFiltersReady by mutableStateOf(false)
    var rankedFilters by mutableStateOf<List<Pair<HomeFilter, RankedFilterEntry>>>(emptyList())
    var lastFilterRankLoggedPredId by mutableStateOf<String?>(null)
    /** Snapshot of the mood probability map that produced [rankedFilters] (desktop mood can change at the same id). */
    var rankedFiltersMoodProbs by mutableStateOf<Map<String, Double>>(emptyMap())

    /** Drops cached account data when the signed-in session ends or is replaced (even true → true). */
    fun resetForSession() {
        home = null
        publicHome = null
        homeError = null
        homeFilter = null
        filteredHome = null
        discovery = null
        homeTopic = null
        homeTopicShelves = null
        library = null
        rankedFiltersSource = emptyList()
        rankedFiltersSessionId = null
        rankedFiltersReady = false
        rankedFiltersMoodProbs = emptyMap()
        rankedFilters = emptyList()
        lastFilterRankLoggedPredId = null
    }
}

private val SEARCH_NORMALIZE = Regex("[^\\p{L}\\p{N}]+")

private fun normalizeSearchText(text: String): String =
    text.lowercase().replace(SEARCH_NORMALIZE, " ").trim()

/**
 * Whether the first video of a search result should be promoted above Songs (the old client's top-hit rule):
 * normalize query and first video title to lowercase words (non letters/digits become one space, trim);
 * for two non-empty strings a containment either way matches, otherwise at least ceil(0.6 × N) query tokens
 * longer than 2 characters must occur in the title (N > 0); an empty title never matches.
 */
internal fun promoteVideos(query: String, videos: List<Song>): Boolean {
    val first = videos.firstOrNull() ?: return false
    if (first.title.trim().isEmpty()) return false
    val q = normalizeSearchText(query)
    val t = normalizeSearchText(first.title)
    if (q.isEmpty() || t.isEmpty()) return false
    if (q.contains(t) || t.contains(q)) return true
    val queryTokens = q.split(' ').filter { it.length > 2 }
    val n = queryTokens.size
    if (n == 0) return false
    val titleTokens = t.split(' ').toSet()
    val matched = queryTokens.count { it in titleTokens }
    val needed = (3 * n + 4) / 5
    return matched >= needed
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
    val layout = LocalWindowLayout.current
    val compact = layout == WindowLayout.COMPACT
    val list = rememberLazyListState()
    // Only the phone layout has a floating bottom rail that tucks away under the player card. In the side layouts
    // the page sits inside the scaffold next to the non-floating rail/mini player, so the gesture is not attached.
    val connection = remember(chrome, list, compact) {
        if (compact) RailScrollConnection(chrome, list) else null
    }
    val page: @Composable () -> Unit = {
        Box(Modifier.fillMaxSize()) {
            LazyColumn(
                Modifier.fillMaxSize().testTag(tag)
                    .then(if (connection != null) Modifier.nestedScroll(connection) else Modifier),
                state = list,
                // Phone: the floating chrome hangs over the full-height page. Medium/expanded: the scaffold already
                // reserves the mini player, so the page gets normal margins and no hidden bottom gap.
                contentPadding = PaddingValues(
                    start = if (compact) 4.dp else 20.dp,
                    end = if (compact) 4.dp else 20.dp,
                    top = if (compact) 0.dp else 8.dp,
                    bottom = if (compact) chrome.contentInset() else WindowLayoutSpec.SIDE_LAYOUT_PAGE_BOTTOM_INSET,
                ),
                content = content,
            )
            PlatformVerticalScrollbar(
                state = list,
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 3.dp, top = 6.dp, bottom = 6.dp),
            )
        }
    }
    if (onRefresh == null || !compact) {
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

suspend fun <T> retryCatalogRequest(load: suspend () -> T): T {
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
private fun LazyListScope.tileRow(key: String, tiles: List<Tile>, open: (Tile) -> Unit,
                                  onLongPress: ((Tile) -> Unit)? = null) {
    item(key) {
        HorizontalShelfRow(
            contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            items(tiles, key = { it.kind.name + it.id }) { tile ->
                TileCard(tile, onLongPress = onLongPress?.let { { it(tile) } }) { open(tile) }
            }
        }
    }
}

// ---- Главная ----

@Composable
fun HomePage(cache: PageCache, yt: InnerTube, ytSignedIn: Boolean = false, open: (Tile) -> Unit,
             update: UpdateUi = UpdateUi(), onPlay: (List<Song>) -> Unit, onInstall: () -> Unit = {},
             onOpenArtist: ((String, String) -> Unit)? = null,
             homeRec: HomeRecommendationUi? = null,
             onRecImpression: ((String) -> Unit)? = null,
             onMoodChipsVisible: ((String, List<Pair<String, Int>>) -> Unit)? = null,
             onCandidatesDiscovered: ((List<RecommendationCandidate>) -> Unit)? = null,
             onSongLongPress: ((Song) -> Unit)? = null, onTileLongPress: ((Tile) -> Unit)? = null,
             onOpenTopic: ((DiscoveryTopic) -> Unit)? = null,
             connectLinked: Boolean = false,
             onContinueSignIn: (() -> Unit)? = null) {
    val personal = if (ytSignedIn) cache.home else null
    val needsYoutubeTransfer = connectLinked && !ytSignedIn
    // A public/guest feed is never used as a stand-in for the user's own account home.
    val publicFeed = if (!ytSignedIn && !connectLinked) cache.publicHome else null
    val baseFeed = if (ytSignedIn) personal else publicFeed
    val showingDiscovery = cache.showingDiscovery
    val filter = cache.homeFilter
    val feed = if (filter != null) cache.filteredHome else baseFeed
    val discovery = cache.discovery
    val selected = cache.homeTopic
    val selectedShelves = cache.homeTopicShelves
    val exploreView = cache.exploreView
    val refreshPublic = rememberCatalogRefresh(
        ytSignedIn to connectLinked,
        publicFeed != null,
        enabled = !ytSignedIn && !connectLinked && !showingDiscovery,
    ) {
        cache.publicHome = yt.home(personalized = false)
    }
    val refreshDiscovery = rememberCatalogRefresh(exploreView to ytSignedIn, discovery != null, enabled = showingDiscovery) {
        val result = yt.discovery(exploreView, personalized = ytSignedIn)
        if (cache.exploreView == exploreView && yt.signedIn.value == ytSignedIn) cache.discovery = result
    }
    val refreshPersonal = rememberCatalogRefresh(ytSignedIn, personal != null, enabled = ytSignedIn) {
        try {
            val loaded = yt.home(personalized = true)
            if (yt.signedIn.value) {
                cache.home = loaded
                cache.homeError = null
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (yt.signedIn.value) {
                cache.homeError = tr(
                    "Не удалось загрузить персональные рекомендации",
                    "Could not load personal recommendations",
                )
            }
            throw t
        }
    }
    val refreshFilter = rememberCatalogRefresh(ytSignedIn to filter, cache.filteredHome != null,
        enabled = !showingDiscovery && filter != null && !needsYoutubeTransfer) {
        filter?.let {
            val loaded = yt.home(personalized = ytSignedIn, filter = it)
            if (cache.homeFilter == it && yt.signedIn.value == ytSignedIn) cache.filteredHome = loaded
        }
    }
    val refreshTopic = rememberCatalogRefresh(selected, selectedShelves != null, enabled = showingDiscovery && selected != null) {
        selected?.let { topic ->
            val shelves = yt.topicPlaylists(topic)
            if (cache.homeTopic == topic) cache.homeTopicShelves = shelves
            val themeHint = CandidateGenerator.moodThemeHint(topic.title)
            val discovered = shelves.flatMap { it.tiles }
                .filter { it.kind == Tile.Kind.PLAYLIST }
                .map { t ->
                    RecommendationCandidate(
                        candidateId = "curated:${t.id}",
                        kind = CandidateKind.CURATED_MOOD,
                        playlistId = t.id,
                        title = t.title,
                        subtitle = t.subtitle,
                        thumb = t.thumb,
                        themeHint = themeHint,
                        moodCategoryId = topic.title,
                    )
                }
            if (discovered.isNotEmpty()) onCandidatesDiscovered?.invoke(discovered)
        }
    }
    val refreshing = if (showingDiscovery) refreshPublic.refreshing || refreshDiscovery.refreshing || refreshTopic.refreshing
        else refreshPublic.refreshing || refreshPersonal.refreshing || refreshFilter.refreshing
    // Fill the candidate cache from already loaded Home shelves (a clean install has no Library cache yet).
    LaunchedEffect(feed) {
        val discovered = feed?.shelves.orEmpty().flatMap { shelf ->
            shelf.tiles.mapNotNull { t ->
                if (t.kind != Tile.Kind.PLAYLIST) return@mapNotNull null
                val canonical = CandidateGenerator.canonicalPlaylistId(t.id)
                if (canonical.isBlank() || canonical == "LM") return@mapNotNull null
                val kind = CandidateKind.CURATED_MOOD
                RecommendationCandidate(
                    candidateId = CandidateGenerator.candidateId(kind, canonical),
                    kind = kind,
                    playlistId = canonical,
                    title = t.title,
                    subtitle = t.subtitle,
                    thumb = t.thumb,
                    themeHint = CandidateGenerator.moodThemeHint("${shelf.title} ${t.title}"),
                    moodCategoryId = shelf.title.takeIf { it.isNotBlank() },
                )
            }
        }.distinctBy { it.playlistId }
        if (discovered.isNotEmpty()) onCandidatesDiscovered?.invoke(discovered)
    }
    val filters = baseFeed?.filters.orEmpty()
    val recReady = homeRec?.ready == true
    val rankKey = homeRec?.predictionId ?: homeRec?.sessionId
    val rankMoodProbs = if (recReady) homeRec?.moodProbs.orEmpty() else emptyMap()
    // On desktop losing a previously ready recommendation also drops the cached ranking with its mood snapshot.
    val desktopReadyLost = isDesktopPlatform && cache.rankedFiltersReady && !recReady
    val needRank = filters != cache.rankedFiltersSource ||
        desktopReadyLost ||
        (recReady && (
            !cache.rankedFiltersReady ||
                rankKey != cache.rankedFiltersSessionId ||
                rankMoodProbs != cache.rankedFiltersMoodProbs
            ))
    val orderedFilters = remember(filters, recReady, rankKey, rankMoodProbs, needRank, cache.rankedFilters) {
        if (needRank) {
            HomeFilterRanker.rank(
                filters.map { it.title },
                if (recReady) homeRec else null,
            ).map { entry -> filters[entry.index] to entry }
        } else {
            cache.rankedFilters
        }
    }
    LaunchedEffect(needRank, orderedFilters, filters, recReady, rankKey, rankMoodProbs) {
        if (needRank) {
            cache.rankedFiltersSource = filters
            cache.rankedFiltersReady = recReady
            cache.rankedFiltersSessionId = if (recReady) rankKey else null
            cache.rankedFiltersMoodProbs = if (recReady) rankMoodProbs else emptyMap()
            cache.rankedFilters = orderedFilters
        }
    }
    LaunchedEffect(showingDiscovery, orderedFilters, homeRec?.predictionId, recReady) {
        val predId = homeRec?.predictionId
        if (!showingDiscovery && recReady && predId != null && orderedFilters.isNotEmpty() && cache.lastFilterRankLoggedPredId != predId) {
            cache.lastFilterRankLoggedPredId = predId
            Telemetry.log(
                "home_filter_rank",
                source = "HOME",
                label = orderedFilters.first().first.title,
                predictionId = predId,
                payload = buildJsonObject {
                    put("predictionId", predId)
                    put("filters", buildJsonArray {
                        orderedFilters.forEach { (f, _) -> add(JsonPrimitive(f.title)) }
                    })
                    put("probs", buildJsonArray {
                        orderedFilters.forEach { (_, e) -> add(JsonPrimitive(e.probability)) }
                    })
                    put("relevance", buildJsonArray {
                        orderedFilters.forEach { (_, e) -> add(JsonPrimitive(e.relevance)) }
                    })
                },
            )
        }
    }
    val refreshHome: () -> Unit = {
        when {
            showingDiscovery -> {
                refreshDiscovery.refresh()
                if (selected != null) refreshTopic.refresh()
            }
            filter != null -> refreshFilter.refresh()
            ytSignedIn -> refreshPersonal.refresh()
            needsYoutubeTransfer -> Unit
            else -> refreshPublic.refresh()
        }
    }
    val nonCompact = LocalWindowLayout.current != WindowLayout.COMPACT
    Stage("home", refreshing, refreshHome) {
        item {
            PageTitle(
                text = tr("Главная", "Home"),
                trailing = if (nonCompact) {
                    {
                        IconBtn(
                            icon = XIcons.Refresh,
                            desc = tr("Обновить", "Refresh"),
                            size = 38.dp,
                            iconSize = 20.dp,
                            enabled = !refreshing,
                            modifier = Modifier.testTag("home-refresh"),
                            onClick = refreshHome,
                        )
                    }
                } else null,
            )
        }
        item("update") { UpdateBanner(update, onInstall) }
        item("home-views") {
            val options = listOf(false to tr("Для вас", "For you"), true to tr("Навигатор", "Explore"))
            Box(Modifier.padding(start = 4.dp, end = 4.dp, bottom = 16.dp)) {
                Segment(options, showingDiscovery) { cache.showingDiscovery = it }
            }
        }

        if (!showingDiscovery) {
            if (orderedFilters.isNotEmpty()) item("home-filters") {
                HomeFilters(
                    filters = orderedFilters,
                    hasPrediction = recReady || cache.rankedFiltersReady,
                    selected = filter,
                    all = tr("Все", "All"),
                    sessionId = homeRec?.sessionId,
                    predictionId = homeRec?.predictionId,
                    onMoodChipsVisible = { session, items ->
                        items.forEach { (key, rank) ->
                            Telemetry.log(
                                "home_filter_impression",
                                source = "HOME",
                                predictionId = homeRec?.predictionId,
                                label = key,
                                payload = buildJsonObject {
                                    put("sessionId", session)
                                    put("canonicalKey", key)
                                    put("rank", rank)
                                    put("probability", orderedFilters.getOrNull(rank)?.second?.probability)
                                },
                            )
                        }
                        onMoodChipsVisible?.invoke(session, items)
                    },
                ) { chosen, rank, entry ->
                    if (chosen != cache.homeFilter) {
                        Telemetry.log(
                            "home_filter_change",
                            source = "HOME",
                            label = chosen?.title ?: "all",
                            predictionId = homeRec?.predictionId,
                            payload = buildJsonObject {
                                put("from", cache.homeFilter?.title ?: "all")
                                put("to", chosen?.title ?: "all")
                                put("rank", rank)
                                entry?.let {
                                    put("canonicalKey", it.canonicalKey)
                                    put("probability", it.probability)
                                    put("isPodcast", it.isPodcast)
                                }
                                homeRec?.predictionId?.let { put("predictionId", it) }
                            },
                        )
                        cache.filteredHome = null
                        cache.homeFilter = chosen
                    }
                }
            }
            if (needsYoutubeTransfer) {
                item("home-connect-youtube") {
                    Card(tr("Аккаунт подключён", "Account connected")) {
                        StatusLine(
                            tr(
                                "Google-аккаунт подключён, но YouTube Music на этом устройстве ещё не перенесён. Продолжите вход, чтобы загрузить ваши персональные рекомендации.",
                                "Your Google account is connected, but YouTube Music is not on this device yet. Continue sign-in to load your personal recommendations.",
                            )
                        )
                        if (onContinueSignIn != null) {
                            Spacer(Modifier.height(14.dp))
                            Btn(
                                tr("Продолжить вход", "Continue sign-in"),
                                XIcons.User,
                                primary = true,
                                modifier = Modifier.testTag("home-continue-youtube-signin"),
                            ) { onContinueSignIn() }
                        }
                    }
                }
                return@Stage
            }
            if (feed == null) item("feed-loading") {
                Box(Modifier.testTag("home-loading")) { SkeletonRows(4) }
                val error = if (ytSignedIn && filter == null) cache.homeError else null
                if (error != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(
                        error,
                        style = t(13, color = LocalX.current.err),
                        modifier = Modifier.testTag("home-personal-error"),
                    )
                    Spacer(Modifier.height(8.dp))
                    Btn(
                        tr("Повторить", "Try again"),
                        null,
                        primary = false,
                        modifier = Modifier.testTag("home-personal-retry"),
                    ) { refreshPersonal.refresh() }
                }
            }
            feed?.shelves.orEmpty().forEachIndexed { index, shelf ->
                catalogShelf("feed-$index", shelf, open, onPlay, onOpenArtist, onSongLongPress, onTileLongPress, onOpenTopic)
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
                            val nextView = if (view == exploreView) ExploreView.ALL else view
                            Telemetry.log(
                                "explore_view_toggle",
                                source = "HOME",
                                label = view.name,
                                payload = buildJsonObject {
                                    put("from", exploreView.name)
                                    put("to", nextView.name)
                                },
                            )
                            cache.discovery = null
                            cache.homeTopic = null
                            cache.homeTopicShelves = null
                            cache.exploreView = nextView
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
            catalogShelf("explore-$index", shelf.copy(title = title), open, onPlay, onOpenArtist, onSongLongPress, onTileLongPress, onOpenTopic)
        }
        discovery?.groups.orEmpty().forEachIndexed { index, group ->
            if (group.title.isNotBlank()) item("topics-title-$index") { SectionTitle(group.title) }
            item("topics-$index") {
                HomeTopics(group.topics, selected) { topic ->
                    val next = topic.takeUnless { it == selected }
                    Telemetry.log(
                        "topic_select",
                        source = "HOME",
                        label = topic.title,
                        payload = buildJsonObject {
                            put("from", selected?.title)
                            put("to", next?.title)
                        },
                    )
                    cache.homeTopicShelves = null
                    cache.homeTopic = next
                }
            }
            if (group.topics.any { it == selected }) {
                if (selectedShelves == null) item("topic-loading-$index") { SkeletonRows(2) }
                selectedShelves.orEmpty().forEachIndexed { shelfIndex, shelf ->
                    catalogShelf("topic-$index-$shelfIndex", shelf, open, onPlay, onOpenArtist, onSongLongPress, onTileLongPress, onOpenTopic)
                }
            }
        }
    }
}

@Composable
private fun HomeFilters(
    filters: List<Pair<HomeFilter, RankedFilterEntry>>,
    hasPrediction: Boolean,
    selected: HomeFilter?,
    all: String,
    sessionId: String? = null,
    predictionId: String? = null,
    onMoodChipsVisible: ((String, List<Pair<String, Int>>) -> Unit)? = null,
    onSelect: (HomeFilter?, Int, RankedFilterEntry?) -> Unit,
) {
    val rowState = rememberLazyListState()
    val reportedKeys = remember(sessionId, predictionId) { mutableSetOf<String>() }
    val currentFilters by rememberUpdatedState(filters)
    val currentOnVisible by rememberUpdatedState(onMoodChipsVisible)
    LaunchedEffect(rowState, sessionId, predictionId) {
        val sid = sessionId ?: return@LaunchedEffect
        fun currentlyVisibleKeys(): Set<String> {
            val info = rowState.layoutInfo
            val vpStart = info.viewportStartOffset
            val vpEnd = info.viewportEndOffset
            return info.visibleItemsInfo.mapNotNull { item ->
                val listIdx = item.index - 1
                if (listIdx !in currentFilters.indices || item.size <= 0) return@mapNotNull null
                val visStart = maxOf(item.offset, vpStart)
                val visEnd = minOf(item.offset + item.size, vpEnd)
                val visFrac = (visEnd - visStart).toFloat() / item.size.toFloat()
                if (visFrac < 0.5f) return@mapNotNull null
                val entry = currentFilters[listIdx].second
                val key = entry.canonicalKey ?: return@mapNotNull null
                if (entry.isPodcast) null else key
            }.toSet()
        }
        snapshotFlow {
            val info = rowState.layoutInfo
            val vpStart = info.viewportStartOffset
            val vpEnd = info.viewportEndOffset
            info.visibleItemsInfo.mapNotNull { item ->
                val listIdx = item.index - 1 // item 0 is "All"
                if (listIdx !in currentFilters.indices || item.size <= 0) return@mapNotNull null
                val visStart = maxOf(item.offset, vpStart)
                val visEnd = minOf(item.offset + item.size, vpEnd)
                val visFrac = (visEnd - visStart).toFloat() / item.size.toFloat()
                if (visFrac < 0.5f) return@mapNotNull null
                val entry = currentFilters[listIdx].second
                val key = entry.canonicalKey ?: return@mapNotNull null
                if (entry.isPodcast) return@mapNotNull null
                key to listIdx
            }
        }.distinctUntilChanged().collectLatest { visible ->
            val fresh = visible.filter { (key, _) -> key !in reportedKeys }
            if (fresh.isEmpty()) return@collectLatest
            delay(1_000L)
            val stillVisible = currentlyVisibleKeys()
            val confirmed = fresh.filter { (key, _) -> key in stillVisible && reportedKeys.add(key) }
            if (confirmed.isNotEmpty()) currentOnVisible?.invoke(sid, confirmed)
        }
    }
    HorizontalShelfRow(
        modifier = Modifier.testTag("home-filters"),
        state = rowState,
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item { HomeChip(all, selected == null) { onSelect(null, 0, null) } }
        itemsIndexed(filters, key = { _, (filter, _) -> filter.params }) { idx, (filter, entry) ->
            HomeChip(
                title = filter.title,
                active = selected == filter,
                gradient = entry.gradient,
                isPodcast = entry.isPodcast,
                hasPrediction = hasPrediction,
            ) {
                onSelect(filter.takeUnless { it == selected }, idx + 1, entry)
            }
        }
    }
}

@Composable
private fun HomeChip(
    title: String,
    active: Boolean,
    gradient: Float = 0f,
    isPodcast: Boolean = false,
    hasPrediction: Boolean = false,
    onClick: () -> Unit,
) {
    val compact = LocalWindowLayout.current == WindowLayout.COMPACT
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val x = LocalX.current
    val shape = RoundedCornerShape(999.dp)
    val g = if (isPodcast || !hasPrediction) 0f else gradient.coerceIn(0f, 1f)
    val bg = when {
        active -> x.primary
        hovered -> lerp(x.surfaceContainerHigh, x.primary.copy(alpha = if (x.dark) 0.28f else 0.20f), g)
        else -> lerp(x.surfaceContainer, x.primary.copy(alpha = if (x.dark) 0.22f else 0.16f), g)
    }
    val borderColor = if (active) x.primary else lerp(x.outlineVariant, x.primary.copy(alpha = if (x.dark) 0.68f else 0.50f), g)
    val textColor = when {
        active -> x.onPrimary
        hasPrediction && !isPodcast -> lerp(x.onSurfaceVariant, x.onSurface, 0.35f + 0.65f * g)
        isPodcast -> x.onSurfaceVariant
        else -> x.onSurface
    }
    Box(
        Modifier.heightIn(min = if (compact) 44.dp else 36.dp)
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .hoverable(interaction)
            .pointerHoverIcon(PointerIcon.Hand)
            .selectable(active, interactionSource = interaction, indication = null, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = if (compact) 13.dp else 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(title, style = t(13, FontWeight.SemiBold, color = textColor),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun LazyListScope.catalogShelf(
    key: String, shelf: Shelf, open: (Tile) -> Unit, onPlay: (List<Song>) -> Unit,
    onOpenArtist: ((String, String) -> Unit)? = null, onSongLongPress: ((Song) -> Unit)? = null,
    onTileLongPress: ((Tile) -> Unit)? = null, onOpenTopic: ((DiscoveryTopic) -> Unit)? = null,
) {
    if (shelf.topics.isNotEmpty()) {
        if (shelf.title.isNotBlank()) item("$key-title") { SectionTitle(shelf.title) }
        item("$key-topics") {
            HomeTopics(shelf.topics, null) { topic -> onOpenTopic?.invoke(topic) }
        }
        item("$key-space") { Spacer(Modifier.height(10.dp)) }
        return
    }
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
        val colWidth = if (LocalWindowLayout.current == WindowLayout.COMPACT) 276.dp else 300.dp
        val chunks = remember(shelf.tiles) { shelf.tiles.chunked(4) }
        HorizontalShelfRow(horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 8.dp)) {
            itemsIndexed(chunks) { chunkIdx, group ->
                Column(Modifier.width(colWidth).glass(RoundedCornerShape(18.dp)).padding(4.dp)) {
                    group.forEachIndexed { rowIdx, tile -> tile.song?.let { song ->
                        TrackRow(
                            n = chunkIdx * 4 + rowIdx + 1,
                            song = song,
                            current = false,
                            onOpenArtist = onOpenArtist,
                            onLongPress = onSongLongPress?.let { { it(song) } },
                            compact = true,
                        ) { open(tile) }
                    } }
                }
            }
        }
    } else tileRow(key, shelf.tiles, open, onTileLongPress)
    item("$key-space") { Spacer(Modifier.height(10.dp)) }
}

@Composable
private fun HomeTopics(topics: List<DiscoveryTopic>, selected: DiscoveryTopic?, onSelect: (DiscoveryTopic) -> Unit) {
    val columns = remember(topics) { topics.chunked(2) }
    HorizontalShelfRow(
        modifier = Modifier.testTag("home-topics"),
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
fun SearchPage(cache: PageCache, yt: InnerTube, player: Player, ui: PlayerUi, open: (Tile) -> Unit,
               onOpenArtist: ((String, String) -> Unit)? = null, onSongLongPress: ((Song) -> Unit)? = null,
               onTileLongPress: ((Tile) -> Unit)? = null, focusRequest: Int = 0) {
    val x = LocalX.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    val rootFocus = LocalRootFocus.current
    val shortcuts = LocalShortcutState.current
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
        runCatching { rootFocus?.requestFocus() }
        keyboard?.hide()
        Telemetry.log(
            "search_submit",
            source = "SEARCH",
            label = "query",
            payload = buildJsonObject {
                put("queryLength", q.length)
                put("repeatQuery", submitted == q)
                put("resultsLoadedBefore", resultsLoaded)
                if (Telemetry.isDetailed()) {
                    put("query", q)
                    put("previousQuery", submitted)
                }
            },
        )
        if (submitted == q) refresh.refresh() else submitted = q
    }
    LaunchedEffect(Unit) { if (cache.search == null && focusRequest == 0) requester.requestFocus() }
    // Ctrl/Cmd+F (or a repeated search shortcut) asks the page to focus the field again. The request may race
    // the AnimatedContent page transition on first arrival, so retry until the field reports focus.
    LaunchedEffect(focusRequest) {
        if (focusRequest > 0) {
            repeat(20) {
                if (focused) return@LaunchedEffect
                runCatching { requester.requestFocus() }
                delay(40)
            }
        }
    }

    // Always keep PullToRefreshBox in the composition: switching it on/off when the query goes
    // empty <-> non-empty recreates the LazyColumn and drops focus, closing the keyboard.
    Stage("search", refresh.refreshing, ::run) {
        item { PageTitle(tr("Поиск", "Search")) }
        item {
            // `.search-box .field`: 52 dp pill, outline, focus ring in the primary colour, max 640 dp wide.
            val shape = RoundedCornerShape(999.dp)
            Row(
                Modifier.padding(start = 4.dp, end = 4.dp, bottom = 14.dp).widthIn(max = 640.dp).fillMaxWidth().height(52.dp)
                    .then(if (focused) Modifier.shadow(0.dp, shape).border(3.dp, x.primary.copy(alpha = .22f), shape) else Modifier)
                    .clip(shape).background(x.surfaceContainer)
                    .border(1.dp, if (focused) x.primary else x.outlineVariant, shape)
                    .padding(start = 16.dp, end = if (cache.query.isNotEmpty()) 8.dp else 16.dp),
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
                            .trackTextInputFocus("search", shortcuts)
                            .testTag("search-field"),
                    )
                }
                if (cache.query.isNotEmpty()) {
                    IconBtn(
                        icon = XIcons.Close,
                        desc = tr("Очистить", "Clear"),
                        size = 34.dp,
                        iconSize = 18.dp,
                        modifier = Modifier.testTag("search-clear"),
                    ) {
                        cache.query = ""
                        runCatching { requester.requestFocus() }
                    }
                }
            }
        }
        if (cache.search != null || submitted.isNotBlank()) {
            item("search-filters") {
                val tabs = listOf(
                    SearchFilter.ALL to tr("Все", "All"),
                    SearchFilter.SONGS to tr("Песни", "Songs"),
                    SearchFilter.VIDEOS to tr("Видео", "Videos"),
                    SearchFilter.ARTISTS to tr("Исполнители", "Artists"),
                    SearchFilter.ALBUMS to tr("Альбомы", "Albums"),
                    SearchFilter.PLAYLISTS to tr("Плейлисты", "Playlists"),
                )
                HorizontalShelfRow(
                    modifier = Modifier.testTag("search-filters"),
                    contentPadding = PaddingValues(start = 4.dp, end = 4.dp, bottom = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(tabs, key = { it.first.name }) { (tab, label) ->
                        HomeChip(label, cache.searchFilter == tab) { cache.searchFilter = tab }
                    }
                }
            }
        }
        val r = cache.search
        val activeFilter = cache.searchFilter
        val allEmpty = r != null && r.songs.isEmpty() && r.videos.isEmpty() && r.artists.isEmpty() &&
            r.albums.isEmpty() && r.playlists.isEmpty()
        val tabEmpty = r != null && when (activeFilter) {
            SearchFilter.ALL -> allEmpty
            SearchFilter.SONGS -> r.songs.isEmpty()
            SearchFilter.VIDEOS -> r.videos.isEmpty()
            SearchFilter.ARTISTS -> r.artists.isEmpty()
            SearchFilter.ALBUMS -> r.albums.isEmpty()
            SearchFilter.PLAYLISTS -> r.playlists.isEmpty()
        }
        when {
            submitted.isNotBlank() && !resultsLoaded -> item { SkeletonRows(8) }
            r == null -> item("search-empty-hint") {
                Box(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                    EmptyCard(
                        tr("Поиск по каталогу", "Search the catalog"),
                        tr("Введите песню, альбом или исполнителя и нажмите Enter", "Type a song, album or artist and press Enter"),
                    )
                }
            }
            tabEmpty -> item { EmptyCard(tr("Ничего не нашлось", "Nothing found")) }
            else -> {
                val showSongs = (activeFilter == SearchFilter.ALL || activeFilter == SearchFilter.SONGS) && r.songs.isNotEmpty()
                val showVideos = (activeFilter == SearchFilter.ALL || activeFilter == SearchFilter.VIDEOS) && r.videos.isNotEmpty()
                val showArtists = (activeFilter == SearchFilter.ALL || activeFilter == SearchFilter.ARTISTS) && r.artists.isNotEmpty()
                val showAlbums = (activeFilter == SearchFilter.ALL || activeFilter == SearchFilter.ALBUMS) && r.albums.isNotEmpty()
                val showPlaylists = (activeFilter == SearchFilter.ALL || activeFilter == SearchFilter.PLAYLISTS) && r.playlists.isNotEmpty()
                val emitSongs: LazyListScope.() -> Unit = {
                    if (showSongs) {
                        if (activeFilter == SearchFilter.ALL) item("songs-t") { SectionTitle(tr("Песни", "Songs")) }
                        item("songs") {
                            TrackList(r.songs, ui.current?.videoId, onOpenArtist, onSongLongPress) { i ->
                                val song = r.songs[i]
                                Telemetry.log(
                                    "search_select",
                                    source = "SEARCH",
                                    label = "song",
                                    payload = buildJsonObject {
                                        put("kind", "song")
                                        put("position", i)
                                        put("resultCount", r.songs.size)
                                        put("videoId", song.videoId)
                                        put("title", song.title)
                                        put("artists", song.artists.joinToString(", "))
                                        if (Telemetry.isDetailed()) put("query", submitted)
                                    },
                                )
                                player.playSong(song, SelectionMeta(source = ChoiceSource.SEARCH))
                            }
                            Spacer(Modifier.height(26.dp))
                        }
                    }
                }
                val emitVideos: LazyListScope.() -> Unit = {
                    if (showVideos) {
                        if (activeFilter == SearchFilter.ALL) item("videos-t") { SectionTitle(tr("Видео", "Videos")) }
                        item("videos") {
                            TrackList(r.videos, ui.current?.videoId, onOpenArtist, onSongLongPress) { i ->
                                val video = r.videos[i]
                                Telemetry.log(
                                    "search_select",
                                    source = "SEARCH",
                                    label = "video",
                                    payload = buildJsonObject {
                                        put("kind", "video")
                                        put("position", i)
                                        put("resultCount", r.videos.size)
                                        put("videoId", video.videoId)
                                        put("title", video.title)
                                        put("artists", video.artists.joinToString(", "))
                                        if (Telemetry.isDetailed()) put("query", submitted)
                                    },
                                )
                                player.playSong(video, SelectionMeta(source = ChoiceSource.SEARCH))
                            }
                            Spacer(Modifier.height(26.dp))
                        }
                    }
                }
                val videosFirst = isDesktopPlatform && activeFilter == SearchFilter.ALL &&
                    promoteVideos(submitted, r.videos)
                if (videosFirst) {
                    emitVideos()
                    emitSongs()
                } else {
                    emitSongs()
                    emitVideos()
                }
                if (showArtists) {
                    if (activeFilter == SearchFilter.ALL) item("artists-t") { SectionTitle(tr("Исполнители", "Artists")) }
                    tileRow("artists", r.artists, { tile ->
                        Telemetry.log(
                            "search_select",
                            source = "SEARCH",
                            label = "artist",
                            payload = buildJsonObject {
                                put("kind", "artist")
                                put("position", r.artists.indexOf(tile))
                                put("resultCount", r.artists.size)
                                put("tileId", tile.id)
                                put("title", tile.title)
                                if (Telemetry.isDetailed()) put("query", submitted)
                            },
                        )
                        open(tile)
                    }, onTileLongPress)
                    item("artists-s") { Spacer(Modifier.height(12.dp)) }
                }
                if (showAlbums) {
                    if (activeFilter == SearchFilter.ALL) item("albums-t") { SectionTitle(tr("Альбомы", "Albums")) }
                    tileRow("albums", r.albums, { tile ->
                        Telemetry.log(
                            "search_select",
                            source = "SEARCH",
                            label = "album",
                            payload = buildJsonObject {
                                put("kind", "album")
                                put("position", r.albums.indexOf(tile))
                                put("resultCount", r.albums.size)
                                put("tileId", tile.id)
                                put("title", tile.title)
                                if (Telemetry.isDetailed()) put("query", submitted)
                            },
                        )
                        open(tile)
                    }, onTileLongPress)
                    item("albums-s") { Spacer(Modifier.height(12.dp)) }
                }
                if (showPlaylists) {
                    if (activeFilter == SearchFilter.ALL) item("pl-t") { SectionTitle(tr("Плейлисты", "Playlists")) }
                    tileRow("pl", r.playlists, { tile ->
                        Telemetry.log(
                            "search_select",
                            source = "SEARCH",
                            label = "playlist",
                            payload = buildJsonObject {
                                put("kind", "playlist")
                                put("position", r.playlists.indexOf(tile))
                                put("resultCount", r.playlists.size)
                                put("tileId", tile.id)
                                put("title", tile.title)
                                if (Telemetry.isDetailed()) put("query", submitted)
                            },
                        )
                        open(tile)
                    }, onTileLongPress)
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
    onOpenLinkByQr: (() -> Unit)? = null,
    onSignIn: (() -> Unit)? = null,
    connectLinked: Boolean = false,
    onOpenArtist: ((String, String) -> Unit)? = null,
    onCandidatesDiscovered: ((List<RecommendationCandidate>) -> Unit)? = null,
    onSongLongPress: ((Song) -> Unit)? = null,
    onTileLongPress: ((Tile) -> Unit)? = null,
    signInAvailable: Boolean = true,
    downloadsEnabled: Boolean = true,
    onDesktopAccount: (() -> Unit)? = null,
    onOfflineSongLongPress: ((Song) -> Unit)? = null,
) {
    // Without usable offline downloads the «Скачанное» tab is not offered; a previously selected tab falls back to
    // the library itself instead of opening an empty/dead downloads view.
    val tab = if (cache.libraryTab == 1 && !downloadsEnabled) 0 else cache.libraryTab
    LaunchedEffect(downloadsEnabled) { if (cache.libraryTab == 1 && !downloadsEnabled) cache.libraryTab = 0 }
    val category = if (tab == 2) LibraryCategory.UPLOADS else cache.libraryCategory
    val order = cache.libraryOrder
    val refresh = rememberCatalogRefresh(Triple(ytSignedIn, category, order), cache.library != null,
        enabled = ytSignedIn && tab != 1) {
        val data = yt.libraryPage(category, order)
        if (cache.libraryTab == tab && (tab == 2 || cache.libraryCategory == category) && cache.libraryOrder == order) {
            cache.library = data
            val discovered = data.items
                .filter { it.kind == Tile.Kind.PLAYLIST && CandidateGenerator.canonicalPlaylistId(it.id) != "LM" }
                .map { t ->
                    val canonical = CandidateGenerator.canonicalPlaylistId(t.id)
                    RecommendationCandidate(
                        candidateId = CandidateGenerator.candidateId(CandidateKind.OWN_PLAYLIST, canonical),
                        kind = CandidateKind.OWN_PLAYLIST,
                        playlistId = canonical,
                        title = t.title,
                        subtitle = t.subtitle,
                        thumb = t.thumb,
                        themeHint = CandidateGenerator.moodThemeHint(t.title),
                    )
                }
            if (discovered.isNotEmpty()) onCandidatesDiscovered?.invoke(discovered)
        }
    }
    val downloads = player.downloads
    val offline = downloads?.state?.collectAsStateWithLifecycle()?.value
    var filter by remember { mutableStateOf("") }
    val compact = LocalWindowLayout.current == WindowLayout.COMPACT
    val desktopHost = LocalDesktopPlaybackUi.current != null
    val strictUnavailable = LocalDesktopPlaybackUi.current?.bindings?.folder != null
    val downloadsActive = tab == 1 && downloads != null && offline != null
    val activeFilter = if (downloadsActive && offline != null) when {
        filter == "smart" -> "smart"
        filter.isNotEmpty() && offline.groups.containsKey(filter) -> filter
        else -> ""
    } else filter
    LaunchedEffect(downloadsActive, filter, activeFilter) {
        if (downloadsActive && filter != activeFilter) filter = activeFilter
    }
    val canRefresh = ytSignedIn && tab != 1
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val contentWidthDp = (maxWidth.value - if (compact) 8f else 40f).coerceAtLeast(320f)
        val gridCols = if (compact) 2 else maxOf(2, (contentWidthDp / 184f).toInt())
        Stage("library", refresh.refreshing, if (canRefresh) refresh::refresh else null) {
            item {
                PageTitle(
                    text = tr("Библиотека", "Library"),
                    trailing = if (!compact && canRefresh) {
                        {
                            IconBtn(
                                icon = XIcons.Refresh,
                                desc = tr("Обновить", "Refresh"),
                                size = 38.dp,
                                iconSize = 20.dp,
                                enabled = !refresh.refreshing,
                                modifier = Modifier.testTag("library-refresh"),
                                onClick = refresh::refresh,
                            )
                        }
                    } else null,
                )
            }
            if (ytSignedIn || downloadsEnabled) {
                item("library-tabs") {
                    val tabs = buildList {
                        add(0 to tr("Библиотека", "Library"))
                        if (downloadsEnabled) add(1 to tr("Скачанное", "Downloads"))
                        add(2 to tr("Загруженное", "Uploads"))
                    }
                    Box(Modifier.padding(bottom = 12.dp)) {
                        Segment(tabs, tab) { selected ->
                            if (selected != tab) {
                                Telemetry.log(
                                    "library_tab_change",
                                    source = "LIBRARY",
                                    label = selected.toString(),
                                    payload = buildJsonObject {
                                        put("from", tab)
                                        put("to", selected)
                                    },
                                )
                                cache.library = null
                                cache.libraryTab = selected
                            }
                        }
                    }
                }
            }
            if (tab == 1 && downloads != null && offline != null) {
                val byId = offline.saved.associateBy { it.song.videoId }
                val rows = when (activeFilter) {
                    "smart" -> offline.saved.filterNot { it.manual }
                    else -> activeFilter.takeIf { it.isNotEmpty() }
                        ?.let { key -> offline.groups[key]?.ids?.mapNotNull { byId[it] } }
                        ?: offline.saved
                }
                // Unavailable rows are shown with a reason and cannot be opened; they never enter the playback
                // queue. Legacy/mobile hosts without desktop folder actions keep their previous queue behavior.
                val unavailableIds = offline.unavailableIds
                val playableRows = if (strictUnavailable) {
                    rows.filterNot { it.song.videoId in unavailableIds }
                } else {
                    rows
                }
                val playbackSongs = playableRows.map { row ->
                    if (desktopHost) row.song.copy(thumb = null) else row.song
                }
                item("offline-filters") {
                    val mb = offline.saved.sumOf { it.bytes } / 1048576
                    val activeCategory = downloadFilterCategory(activeFilter)
                    HorizontalShelfRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        item { Btn(tr("Все · $mb МБ", "All · $mb MB"), null, activeFilter.isEmpty()) {
                            if (activeFilter.isNotEmpty()) Telemetry.log(
                                "download_filter",
                                source = "DOWNLOADS",
                                label = "all",
                                payload = buildJsonObject { put("from", activeCategory) },
                            )
                            filter = ""
                        } }
                        item { Btn(tr("Умные загрузки", "Smart downloads"), null, activeFilter == "smart") {
                            if (activeFilter != "smart") Telemetry.log(
                                "download_filter",
                                source = "DOWNLOADS",
                                label = "smart",
                                payload = buildJsonObject { put("from", activeCategory) },
                            )
                            filter = "smart"
                        } }
                        offline.groups.forEach { (key, group) ->
                            item { Btn(group.title, null, activeFilter == key) {
                                if (activeFilter != key) Telemetry.log(
                                    "download_filter",
                                    source = "DOWNLOADS",
                                    label = "group",
                                    payload = buildJsonObject { put("from", activeCategory) },
                                )
                                filter = key
                            } }
                        }
                    }
                }
                if (rows.isEmpty()) item { StatusLine(tr("Пока нет загрузок", "No downloads yet")) }
                items(rows.size, key = { "offline:" + rows[it].song.videoId + ":" + it }) { i ->
                    val song = rows[i].song
                    val unavailable = strictUnavailable && song.videoId in unavailableIds
                    // Downloads rows never request remote artwork; playback/restored queues are sanitized too.
                    val displaySong = if (desktopHost) song.copy(thumb = null) else song
                    TrackRow(
                        n = i + 1,
                        song = displaySong,
                        current = !unavailable && song.videoId == ui.current?.videoId,
                        onOpenArtist = onOpenArtist,
                        onLongPress = (onOfflineSongLongPress ?: onSongLongPress)?.let { callback ->
                            { callback(displaySong) }
                        },
                        warmEnabled = false,
                        offline = true,
                        previewEnabled = !desktopHost,
                        trailing = {
                            val rowX = LocalX.current
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                if (unavailable) {
                                    Text(
                                        tr(
                                            "Недоступно — декодер для этого формата недоступен",
                                            "Unavailable — the decoder for this format is unavailable",
                                        ),
                                        style = t(11, color = rowX.err),
                                        modifier = Modifier.testTag("offline-unavailable"),
                                    )
                                }
                                IconBtn(
                                    XIcons.Close,
                                    tr("Удалить загрузку", "Remove download"),
                                    size = 40.dp,
                                    iconSize = 18.dp,
                                    modifier = Modifier.testTag("offline-remove-${song.videoId}"),
                                ) {
                                    downloads.remove(song.videoId)
                                }
                            }
                        },
                    ) {
                        if (!unavailable) {
                            val playIndex = playbackSongs.indexOfFirst { it.videoId == song.videoId }
                            if (playIndex >= 0) {
                                if (desktopHost) player.playQueue(playbackSongs, playIndex, context = "downloads")
                                else player.playQueue(playbackSongs, playIndex)
                            }
                        }
                    }
                }
                return@Stage
            }
            if (!ytSignedIn) {
                item {
                    if (!signInAvailable && onSignIn == null) {
                        Box(Modifier.widthIn(max = 640.dp).fillMaxWidth()) {
                            Card(tr("Гостевой режим", "Guest mode")) {
                                StatusLine(tr("Вход в аккаунт недоступен на этом устройстве. Поиск и публичные подборки работают без входа.",
                                    "Sign-in is unavailable on this device. Search and public picks still work without an account."))
                            }
                        }
                    } else Card(tr("Войдите в аккаунт", "Sign in to your account")) {
                        StatusLine(
                            when {
                                onSignIn != null -> tr(
                                    "Войдите в Google аккаунт, чтобы загрузить библиотеку, личные рекомендации и синхронизацию с другими устройствами.",
                                    "Sign in to your Google account to load your library, recommendations and sync with your other devices.",
                                )
                                else -> tr(
                                    "Войдите через Google, чтобы подтянуть личные рекомендации, плейлисты и синхронизацию с ПК.",
                                    "Sign in with Google to load your personal recommendations, playlists and PC sync.",
                                )
                            }
                        )
                        val signInAction: (() -> Unit)? = onSignIn
                            ?: onDesktopAccount
                            ?: onOpenLinkByQr?.let { { it() } }
                            ?: onYouTubeSignIn
                        if (signInAction != null) {
                            Spacer(Modifier.height(14.dp))
                            Btn(
                                tr("Войти в Google аккаунт", "Sign in to Google account"),
                                XIcons.User,
                                primary = true,
                                modifier = Modifier.testTag("library-signin"),
                            ) { signInAction() }
                        }
                    }
                }
            } else {
                item("library-controls") {
                    val x = LocalX.current
                    if (tab == 0) {
                        val labels = listOf(
                            tr("Все", "All"), tr("Плейлисты", "Playlists"), tr("Песни", "Songs"), tr("Альбомы", "Albums"),
                            tr("Исполнители", "Artists"), tr("Профили", "Profiles"), tr("Подкасты", "Podcasts"),
                        )
                        HorizontalShelfRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            items(LibraryCategory.entries.dropLast(1).zip(labels)) { (choice, label) ->
                                HomeChip(label, choice == category) {
                                    if (choice != category) {
                                        Telemetry.log(
                                            "library_category_change",
                                            source = "LIBRARY",
                                            label = choice.name,
                                            payload = buildJsonObject {
                                                put("from", category.name)
                                                put("to", choice.name)
                                            },
                                        )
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
                        DropdownMenu(
                            expanded = openSort,
                            onDismissRequest = { openSort = false },
                            containerColor = x.glassFillStrong,
                            shape = RoundedCornerShape(16.dp),
                        ) {
                            LibraryOrder.entries.forEach { choice ->
                                DropdownMenuItem(text = { Text(labels[choice.ordinal], style = t(14)) }, onClick = {
                                    openSort = false
                                    if (choice != order) {
                                        Telemetry.log(
                                            "library_sort_change",
                                            source = "LIBRARY",
                                            label = choice.name,
                                            payload = buildJsonObject {
                                                put("from", order.name)
                                                put("to", choice.name)
                                            },
                                        )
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
                    TrackList(songs, ui.current?.videoId, onOpenArtist, onSongLongPress) { i ->
                        player.playQueue(songs, i, SelectionMeta(source = ChoiceSource.LIBRARY))
                    }
                } else {
                    items(items.chunked(gridCols)) { group ->
                        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            group.forEach { tile ->
                                Box(Modifier.weight(1f)) {
                                    TileCard(tile, width = Dp.Unspecified, onLongPress = onTileLongPress?.let { { it(tile) } }) { open(tile) }
                                }
                            }
                            repeat(gridCols - group.size) { Spacer(Modifier.weight(1f)) }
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
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(ui: PlayerUi, player: Player, onOpenArtist: ((String, String) -> Unit)? = null,
               onSongLongPress: ((Song) -> Unit)? = null, onClose: () -> Unit) {
    val x = LocalX.current
    ModalBottomSheet(onDismissRequest = onClose, containerColor = x.surface) {
        QueueContent(
            ui = ui,
            player = player,
            onOpenArtist = onOpenArtist,
            onSongLongPress = onSongLongPress,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
            listModifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
        )
    }
}

/**
 * Queue rows shared by the phone/medium bottom sheet and the expanded right pane: tracks from the current one
 * onwards, tap to jump, remove button for everything after the current track. Callers guarantee that only one
 * instance is on screen (the expanded layout never opens [QueueSheet] and shows this content in the side pane).
 */
@Composable
fun QueueContent(
    ui: PlayerUi,
    player: Player,
    onOpenArtist: ((String, String) -> Unit)? = null,
    onSongLongPress: ((Song) -> Unit)? = null,
    modifier: Modifier = Modifier,
    listModifier: Modifier = Modifier,
    showTitle: Boolean = true,
    compact: Boolean = false,
) {
    val listState = rememberLazyListState()
    Column(modifier.fillMaxWidth()) {
        if (showTitle) SectionTitle(tr("Очередь", "Queue"))
        if (ui.queue.isEmpty()) StatusLine(tr("Очередь пуста", "Queue is empty"))
        else Box(listModifier.fillMaxWidth()) {
            LazyColumn(Modifier.fillMaxSize().testTag("queue-list"), state = listState) {
                items((ui.index.coerceAtLeast(0) until ui.queue.size).toList()) { i ->
                    val song = ui.queue[i]
                    val localOnly = ui.queueContext == "downloads"
                    val displaySong = if (localOnly) song.copy(thumb = null) else song
                    TrackRow(
                        n = i + 1,
                        song = displaySong,
                        current = i == ui.index,
                        onOpenArtist = onOpenArtist,
                        onLongPress = onSongLongPress?.let { { it(displaySong) } },
                        compact = compact,
                        trailing = if (i != ui.index) {
                            {
                                IconBtn(XIcons.Close, tr("Удалить", "Remove"), size = 32.dp, iconSize = 16.dp) {
                                    player.removeAt(i)
                                }
                            }
                        } else null,
                        warmEnabled = !localOnly,
                        offline = localOnly,
                        previewEnabled = !localOnly,
                    ) { player.jump(i) }
                }
            }
            PlatformVerticalScrollbar(listState, Modifier.align(Alignment.CenterEnd).fillMaxHeight().padding(end = 2.dp))
        }
    }
}

// ---- Настройки ----

@Composable
private fun DesktopFocusSettingsControls(
    focus: DesktopFocusUi,
    developerMode: Boolean,
    langRu: Boolean,
) {
    val x = LocalX.current
    Spacer(Modifier.height(10.dp))
    SetRow(
        tr("Качество Focus", "Focus quality"),
        when (focus.preset) {
            "light" -> tr("Самая низкая нагрузка", "Lowest load")
            "max" -> tr("Максимально чистый фон", "Cleanest background")
            else -> tr("Баланс нагрузки и качества", "Balanced load and quality")
        },
    ) {
        Segment(
            listOf(
                "light" to tr("Лёгкое", "Light"),
                "balanced" to tr("Баланс", "Balanced"),
                "max" to tr("Максимум", "Maximum"),
            ),
            focus.preset,
        ) { focus.onPreset(it) }
    }
    SetRow(
        tr("Где считать", "Compute device"),
        tr("DirectML работает на видеокартах NVIDIA, AMD и Intel", "DirectML runs on NVIDIA, AMD and Intel GPUs"),
    ) {
        Segment(
            listOf(
                "auto" to tr("Авто", "Auto"),
                "dml" to tr("Видеокарта", "GPU"),
                "cpu" to tr("Процессор", "CPU"),
            ),
            focus.device,
        ) { focus.onDevice(it) }
    }
    if (developerMode) {
        // Developer-only diagnostic toggle; normal users always get full-speed Focus preparation/render.
        SetRow(
            tr("Щадящий режим (разработка)", "Low-load mode (developer)"),
            tr("Фоновая подготовка идёт неспешно и уступает видеокарту играм", "Background preparation is paced and yields to games"),
        ) {
            Switch(checked = focus.lowLoad, onCheckedChange = { focus.onLowLoad(it) })
        }
    }
    if (focus.onHostToggle != null && (developerMode || focus.hostEnabled || focus.hostSupported)) {
        SetRow(
            tr("Хост Фокуса", "Focus host"),
            when {
                focus.hostBusy -> tr(
                    "Хост занят: новые задачи не принимаются",
                    "Focus host is busy: not accepting new jobs",
                )
                focus.hostOtherName != null && !focus.hostEnabled -> tr(
                    "Сейчас хост «${focus.hostOtherName}». Включите здесь, и там он выключится",
                    "The host is now \"${focus.hostOtherName}\". Turn it on here and it turns off there",
                )
                else -> tr(
                    "Считать минус для телефонов в этой Wi-Fi сети. Хост у аккаунта один",
                    "Compute the instrumental for phones on this Wi-Fi network. An account has one host",
                )
            },
        ) {
            Switch(checked = focus.hostEnabled, onCheckedChange = { focus.onHostToggle?.invoke(it) })
        }
    }
    if (developerMode && focus.diagnostics.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Text(tr("Диагностика Focus", "Focus diagnostics"), style = t(13, FontWeight.SemiBold, x.onSurface))
        focus.diagnostics.forEach { line ->
            Text(
                line,
                style = t(11, color = x.onSurfaceVariant),
                modifier = Modifier.testTag("desktop-focus-diagnostics"),
            )
        }
    }
}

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
                 onGoogleSignIn: (suspend (nonce: String?) -> Result<String>)? = null,
                 ytSignedIn: Boolean = false, onYouTubeSignIn: (() -> Unit)? = null, onYouTubeSignOut: (() -> Unit)? = null,
                 onOpenLinkByQr: (() -> Unit)? = null, onOpenShareLinkQr: (() -> Unit)? = null,
                 onSignIn: (() -> Unit)? = null,
                 onSignOut: (suspend () -> Result<Unit>)? = null,
                 onAccountDeletionDialogChange: ((Boolean) -> Unit)? = null,
                 onToast: (String) -> Unit = {},
                 onCopyText: ((String) -> Unit)? = null,
                 developerMode: Boolean,
                 onDeveloperMode: (Boolean) -> Unit,
                 onCopyFocusDiagnostics: (() -> Boolean)? = null,
                 onCopyPlaybackDiagnostics: (() -> Unit)? = null,
                 onRecheckFocusModel: (() -> Unit)? = null,
                 focusModuleOn: Boolean = false,
                 onFocusModuleToggle: ((Boolean) -> Unit)? = null,
                 tab: SettingsTab = SettingsTab.GENERAL,
                 onTab: (SettingsTab) -> Unit = {},
                 focusHost: FocusHostUi = FocusHostUi(),
                 onFocusHostToggle: ((Boolean) -> Unit)? = null,
                 deviceName: String = "",
                 onDeviceNameSave: ((String) -> Unit)? = null,
                 onPlayHistory: ((String, String) -> Unit)? = null,
                 language: String = "system",
                 onLanguage: (String) -> Unit = {},
                 downloads: Downloads? = null,
                 downloadBudgetState: DesktopDownloadBudgetState? = null,
                 personalizationCard: (@Composable () -> Unit)? = null,
                 modelsDevCard: (@Composable () -> Unit)? = null,
                 desktopSettingsCard: (@Composable (Boolean) -> Unit)? = null,
                 capabilities: CapabilitySnapshot? = null,
                 desktop: DesktopUiBindings? = null) {
    val x = LocalX.current
    val uriHandler = LocalUriHandler.current
    val langRu = Lang.isRu
    // Longer-lived than the animated tab content: pending budget writes survive leaving/reopening the tab.
    val localDownloadBudget = remember(downloads) { DesktopDownloadBudgetState() }
    val retainedDownloadBudget = downloadBudgetState ?: localDownloadBudget
    // A null snapshot keeps the legacy (pre-registry) Settings untouched. With a snapshot every feature is gated
    // honestly: unavailable ones show a status row with the reason instead of a control that cannot work.
    val downloadsVisible = shouldShowDownloadsTab(capabilities)
    val updatesVisible = shouldShowUpdates(capabilities)
    val hotkeysVisible = desktop?.hotkeys != null
    // A previously saved hidden tab (DOWNLOADS or HOTKEYS) falls back to General exactly once via onTab.
    val effectiveTab = when {
        tab == SettingsTab.DOWNLOADS && !downloadsVisible -> SettingsTab.GENERAL
        tab == SettingsTab.HOTKEYS && !hotkeysVisible -> SettingsTab.GENERAL
        else -> tab
    }
    LaunchedEffect(effectiveTab, tab) { if (effectiveTab != tab) onTab(effectiveTab) }
    LaunchedEffect(Unit) { if (updatesVisible) onAutoCheckUpdate?.invoke() }
    Stage("settings") {
        item { PageTitle(tr("Настройки", "Settings")) }
        if (updatesVisible) item("update") { UpdateBanner(update, onInstall) }
        // Categories as on Windows 0.3.33 (owner, 06.12.2026): the same segment as «Для вас / Навигатор» on Home.
        // No «Горячие клавиши» on a phone: headset and notification buttons go through MediaSession. On desktop the
        // fourth tab appears only when the host supplies DesktopKeysUi; a narrow window scrolls instead of clipping.
        item("settings-tabs") {
            Box(
                Modifier.padding(start = 4.dp, end = 4.dp, bottom = 16.dp).horizontalScroll(rememberScrollState()),
            ) {
                Segment(buildList {
                    add(SettingsTab.GENERAL to tr("Общие", "General"))
                    add(SettingsTab.PLAYBACK to tr("Звук", "Sound"))
                    if (downloadsVisible) add(SettingsTab.DOWNLOADS to tr("Загрузки", "Downloads"))
                    if (hotkeysVisible) add(SettingsTab.HOTKEYS to tr("Горячие клавиши", "Hotkeys"))
                }, effectiveTab, onTab)
            }
        }
        item("settings-panel") {
            AnimatedContent(
                targetState = effectiveTab,
                transitionSpec = { fadeIn(soft()) togetherWith fadeOut(tween(90)) },
                label = "settings-tab",
            ) { shown ->
                Column(Modifier.widthIn(max = 860.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    when (shown) {
                        SettingsTab.GENERAL -> {
                            if (connect != null) {
                                if (capabilities == null || capabilityAllowsConnectUi(capabilities)) {
                                    ConnectSettingsCard(
                                        ui = connectUi,
                                        connect = connect,
                                        onGoogleSignIn = onGoogleSignIn,
                                        ytSignedIn = ytSignedIn,
                                        onYouTubeSignIn = onYouTubeSignIn,
                                        onYouTubeSignOut = onYouTubeSignOut,
                                        onOpenLinkByQr = onOpenLinkByQr,
                                        onOpenShareLinkQr = onOpenShareLinkQr,
                                        onSignIn = onSignIn,
                                        onSignOut = onSignOut,
                                        onAccountDeletionDialogChange = onAccountDeletionDialogChange,
                                        onToast = onToast,
                                        onCopyText = onCopyText,
                                        focusHost = focusHost,
                                        developerMode = developerMode,
                                        onFocusHostToggle = onFocusHostToggle,
                                        deviceName = deviceName,
                                        onDeviceNameSave = onDeviceNameSave,
                                        onPlayHistory = onPlayHistory,
                                        capabilities = capabilities,
                                        focusModuleOn = focusModuleOn,
                                        desktopAccount = desktop?.account,
                                    )
                                } else {
                                    Card(tr("Аккаунт", "Account")) {
                                        if (desktop == null) {
                                            if (!capabilityCanInteract(capabilities, FeatureKey.YOUTUBE_SIGN_IN)) {
                                                StatusLine(guestModeStatusText(capabilities[FeatureKey.YOUTUBE_SIGN_IN], langRu))
                                            }
                                            CapabilityStatusRow(
                                                tr("Синхронизация устройств", "Device sync"),
                                                capabilities[FeatureKey.CONNECT_SYNC],
                                                testTag = "capability-CONNECT_SYNC",
                                            )
                                        } else {
                                            // Desktop: status-only Connect plus the one YouTube Music account block.
                                            CapabilityStatusRow(
                                                tr("Синхронизация устройств", "Device sync"),
                                                capabilities[FeatureKey.CONNECT_SYNC],
                                                testTag = "capability-CONNECT_SYNC",
                                            )
                                            DesktopAccountControls(
                                                account = desktop.account,
                                                connectUi = connectUi,
                                                state = capabilities[FeatureKey.YOUTUBE_SIGN_IN],
                                                onToast = onToast,
                                                onSignOut = onSignOut,
                                            )
                                        }
                                        if (focusHost.enabled) {
                                            FocusHostControl(
                                                host = focusHost,
                                                state = capabilities[FeatureKey.FOCUS_HOST],
                                                onFocusHostToggle = onFocusHostToggle,
                                                moduleOn = focusModuleOn,
                                                developerMode = developerMode,
                                                connected = connectUi.linked && connectUi.ready,
                                                langRu = langRu,
                                                legacy = false,
                                            )
                                        }
                                    }
                                }
                            } else if (desktop != null) {
                                Card(tr("Аккаунт", "Account")) {
                                    if (capabilities != null) {
                                        CapabilityStatusRow(
                                            tr("Синхронизация устройств", "Device sync"),
                                            capabilities[FeatureKey.CONNECT_SYNC],
                                            testTag = "capability-CONNECT_SYNC",
                                        )
                                    }
                                    DesktopAccountControls(
                                        account = desktop.account,
                                        connectUi = connectUi,
                                        state = capabilities?.get(FeatureKey.YOUTUBE_SIGN_IN) ?: FeatureState.Unknown,
                                        onToast = onToast,
                                        onSignOut = onSignOut,
                                    )
                                    if (focusHost.enabled) {
                                        FocusHostControl(
                                            host = focusHost,
                                            state = capabilities?.get(FeatureKey.FOCUS_HOST) ?: FeatureState.Unknown,
                                            onFocusHostToggle = onFocusHostToggle,
                                            moduleOn = focusModuleOn,
                                            developerMode = developerMode,
                                            connected = connectUi.linked && connectUi.ready,
                                            langRu = langRu,
                                            legacy = false,
                                        )
                                    }
                                }
                            } else if (capabilities != null && !capabilityCanInteract(capabilities, FeatureKey.YOUTUBE_SIGN_IN)) {
                                Card(tr("Аккаунт", "Account")) {
                                    StatusLine(guestModeStatusText(capabilities[FeatureKey.YOUTUBE_SIGN_IN], langRu))
                                    if (focusHost.enabled) {
                                        FocusHostControl(
                                            host = focusHost,
                                            state = capabilities[FeatureKey.FOCUS_HOST],
                                            onFocusHostToggle = onFocusHostToggle,
                                            moduleOn = focusModuleOn,
                                            developerMode = developerMode,
                                            connected = connectUi.linked && connectUi.ready,
                                            langRu = langRu,
                                            legacy = false,
                                        )
                                    }
                                }
                            }
                            desktopSettingsCard?.invoke(developerMode)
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
                                Text(aboutClientLine(version, Platform.name, langRu),
                                    style = t(14, color = x.onSurfaceVariant))
                                if (SubtitleTranslator.languages.isNotEmpty() &&
                                    capabilityIsUsable(capabilities, FeatureKey.SUBTITLE_TRANSLATION)) {
                                    Text(
                                        tr("Перевод субтитров на устройстве с Google Translate",
                                            "On-device subtitle translation with Google Translate"),
                                        style = t(12, color = x.onSurfaceVariant),
                                        modifier = Modifier.pressable(.98f) {
                                            uriHandler.openUri(ML_KIT_TRANSLATION_URL)
                                        }.padding(top = 8.dp),
                                    )
                                }
                                if (onCheckUpdate != null && updatesVisible) {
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
                                if (developerMode && onRecheckFocusModel != null &&
                                    canConfigureFocus(capabilities?.get(FeatureKey.FOCUS_LOCAL), wired = true)) {
                                    Spacer(Modifier.height(10.dp))
                                    Btn(tr("Перепроверить модель Фокуса", "Re-check the Focus model"), null,
                                        primary = false, onClick = onRecheckFocusModel)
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
                            personalizationCard?.invoke()
                            if (developerMode) modelsDevCard?.invoke()
                        }
                        SettingsTab.PLAYBACK -> {
                            val shownQuality = desktop?.quality ?: quality
                            Card(tr("Звук", "Audio")) {
                                SetRow(
                                    tr("Поток", "Stream"),
                                    if (desktop != null) {
                                        // Desktop applies the chosen quality to streaming playback right away via the host.
                                        tr("Применить сейчас к потоковому воспроизведению", "Apply now to streaming playback")
                                    } else {
                                        tr("Новое качество включится со следующего трека", "New quality applies from the next track")
                                    },
                                ) {
                                    Segment(listOf(Quality.AUTO to tr("Авто", "Auto"), Quality.HIGH to tr("Высокое", "High"),
                                        Quality.LOW to tr("Экономия", "Data saver")), shownQuality) { next ->
                                        if (desktop != null) {
                                            if (next != desktop.quality) onQuality(next)
                                        } else {
                                            onQuality(next)
                                        }
                                    }
                                }
                                StatusLine(if (desktop != null) desktopQualityInfo(shownQuality) else QUALITY_INFO.getValue(shownQuality))
                                if (desktop != null) {
                                    if (shownQuality != Quality.HIGH) {
                                        Row(
                                            Modifier.padding(top = 8.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Text(desktopHighDescription(), style = t(12, color = x.onSurfaceVariant))
                                        }
                                    }
                                    desktopFormatCopy(desktop)?.let { copy ->
                                        copy.notice?.let { notice ->
                                            Box(Modifier.testTag("settings-quality-format-notice")) { StatusLine(notice) }
                                        }
                                        if (copy.formats.isNotEmpty()) {
                                            FlowRow(
                                                Modifier.padding(top = 8.dp).testTag("settings-quality-formats"),
                                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                            ) {
                                                Text(
                                                    tr("Доступные форматы:", "Available formats:"),
                                                    style = t(12, FontWeight.SemiBold, x.onSurfaceVariant),
                                                )
                                                copy.formats.forEach { format ->
                                                    Text(format, style = t(12, color = x.onSurfaceVariant))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            desktop?.let {
                                DesktopPlaybackControls(
                                    audio = it.audio,
                                    capabilities = capabilities,
                                    developerMode = developerMode,
                                )
                            }
                            val focusState = capabilities?.get(FeatureKey.FOCUS_LOCAL)
                            val focusRecoverable = focusState == FeatureState.Unknown ||
                                (focusState is FeatureState.Unavailable && when (focusState.reasonCode) {
                                    ReasonCode.DISABLED_BY_USER,
                                    ReasonCode.MODEL_MISSING,
                                    ReasonCode.PROBE_FAILED,
                                    ReasonCode.ARTIFACT_CORRUPT,
                                    ReasonCode.BENCHMARK_PENDING,
                                    -> true
                                    else -> false
                                })
                            val showNoiseCancellingToggle = onFocusModuleToggle != null &&
                                canConfigureFocus(focusState, wired = true)
                            val showFocusRecovery = focusModuleOn && onRecheckFocusModel != null &&
                                focusRecoverable && focusState !is FeatureState.NeedsConsent &&
                                focusState != FeatureState.Probing && !focusHost.enabled
                            val focusControlsAvailable = desktop?.focus != null &&
                                (focusState == null || focusState.isUsable || focusState is FeatureState.NeedsConsent)
                            if (showNoiseCancellingToggle) {
                                Card(tr("Шумоподавление", "Noise cancelling")) {
                                    SetRow(
                                        tr("Модуль шумоподавления", "Noise-cancelling module"),
                                        if (focusModuleOn) {
                                            tr("Включён: модель один раз подбирается под процессор и закрепляется за устройством",
                                                "On: the model is picked once for this processor and pinned to the device")
                                        } else {
                                            tr("Выключен: модель не скачивается, локальный Фокус недоступен",
                                                "Off: nothing is downloaded and local Focus is unavailable")
                                        },
                                    ) {
                                        Segment(listOf(false to tr("Выкл", "Off"), true to tr("Вкл", "On")),
                                            focusModuleOn) { on -> onFocusModuleToggle.invoke(on) }
                                    }
                                    // Raw capability reasons are developer diagnostics only; normal UI shows the control.
                                    if (developerMode && focusState != null && focusState !is FeatureState.Ready) {
                                        StatusLine(
                                            capabilityStatusText(localizedFocusCapabilityState(focusState, langRu), langRu),
                                        )
                                    }
                                }
                            }
                            val showFocusCard = capabilities != null && (
                                developerMode || focusControlsAvailable || showFocusRecovery
                            )
                            if (showFocusCard) {
                                Card(tr("Focus", "Focus")) {
                                    if (developerMode) {
                                        // Technical Focus capability rows are diagnostics only; localized summaries.
                                        val focusKeys = buildList {
                                            if (!showNoiseCancellingToggle) add(FeatureKey.FOCUS_LOCAL)
                                            add(FeatureKey.FOCUS_NPU)
                                            add(FeatureKey.FOCUS_GPU)
                                            add(FeatureKey.FOCUS_HOST)
                                        }
                                        for (key in focusKeys) {
                                            CapabilityStatusRow(
                                                focusCapabilityTitle(key, langRu),
                                                localizedFocusCapabilityState(capabilities[key], langRu),
                                                testTag = "capability-${key.name}",
                                            )
                                        }
                                    }
                                    desktop?.focus?.let { focusUi ->
                                        if (developerMode || focusControlsAvailable) {
                                            DesktopFocusSettingsControls(
                                                focus = focusUi,
                                                developerMode = developerMode,
                                                langRu = langRu,
                                            )
                                        }
                                    }
                                    if (showFocusRecovery) {
                                        Spacer(Modifier.height(10.dp))
                                        Btn(tr("Перепроверить модель Фокуса", "Re-check the Focus model"), null,
                                            primary = false, onClick = onRecheckFocusModel)
                                    }
                                }
                            }
                            if (capabilities != null) {
                                if (desktop == null) {
                                    val eqState = capabilities[FeatureKey.EQUALIZER]
                                    Card(tr("Эквалайзер", "Equalizer")) {
                                        CapabilityStatusRow(
                                            tr("10-полосный эквалайзер", "10-band equalizer"),
                                            eqState,
                                            testTag = "capability-EQUALIZER",
                                        )
                                        if (eqState is FeatureState.Degraded) {
                                            // Profile/presets may exist, but without a Ready DSP path no slider is offered.
                                            StatusLine(tr(
                                                "Профиль и пресеты сохраняются, но обработка звука отключена, пока DSP не активен.",
                                                "Profile and presets are saved, but audio processing is off while DSP is inactive.",
                                            ))
                                        }
                                    }
                                }
                            }
                        }
                        SettingsTab.DOWNLOADS -> {
                            if (desktop != null) {
                                DesktopDownloadSettings(downloads, desktop.folder, retainedDownloadBudget)
                            } else {
                                DownloadSettingsCard(downloads)
                            }
                        }
                        SettingsTab.HOTKEYS -> {
                            val keysUi = desktop?.hotkeys
                            if (keysUi != null) {
                                val hotkeyState = capabilities?.get(FeatureKey.GLOBAL_HOTKEYS) ?: FeatureState.Unknown
                                CompositionLocalProvider(LocalDesktopCapabilities provides capabilities) {
                                    DesktopHotkeyControls(keysUi, hotkeyState)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DownloadSettingsCard(downloads: Downloads?) {
    val x = LocalX.current
    if (downloads == null) {
        Card(tr("Сохранение песен", "Saved songs")) {
            StatusLine(tr("Загрузки недоступны на этом устройстве", "Downloads are unavailable on this device"))
        }
        return
    }
    LaunchedEffect(downloads) { downloads.refreshStorage() }
    val offline = downloads.state.collectAsStateWithLifecycle().value
    val usedMb = offline.saved.sumOf { it.bytes } / (1024L * 1024L)
    val maxGb = downloadMaxGb(offline.availableBytes)
    val committedGb = ((offline.maxBytes + BYTES_PER_GB / 2) / BYTES_PER_GB).toInt().coerceIn(1, maxGb)
    var sliderGb by remember(committedGb, maxGb) { mutableIntStateOf(committedGb) }
    val pct = downloadBudgetPercent(sliderGb, maxGb)
    Card(tr("Сохранение песен", "Saved songs")) {
        SetRow(
            tr("Режим", "Mode"),
            tr("Вручную — только выбранные вами треки. Умное — автоматически сохраняет любимые треки (4+ прослушивания за 30 дней; без прослушиваний за 30 дней удаляются автоматически) в пределах лимита.",
                "Manual — only tracks you save yourself. Smart — automatically keeps favourite tracks (4+ plays in 30 days; unplayed for 30 days are auto-removed) within the limit."),
        ) {
            Segment(listOf(false to tr("Вручную", "Manual"), true to tr("Умное", "Smart")), offline.smart) { on ->
                Telemetry.log(
                    "download_smart_toggle",
                    source = "DOWNLOADS",
                    label = if (on) "on" else "off",
                    payload = buildJsonObject {
                        put("from", offline.smart)
                        put("to", on)
                    },
                )
                downloads.smart(on)
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(tr("Лимит памяти", "Storage limit"), style = t(14, FontWeight.SemiBold))
            Text(
                tr("$sliderGb ГБ ($pct%)", "$sliderGb GB ($pct%)"),
                style = t(14, FontWeight.SemiBold),
            )
        }
        Spacer(Modifier.height(2.dp))
        val sliderColors = SliderDefaults.colors(
            thumbColor = x.primary,
            activeTrackColor = x.primary,
            inactiveTrackColor = x.surfaceContainerHigh,
            disabledThumbColor = x.outline,
            disabledActiveTrackColor = x.outline,
            disabledInactiveTrackColor = x.surfaceContainerHigh,
        )
        if (maxGb > 1) {
            Slider(
                value = sliderGb.toFloat(),
                onValueChange = { sliderGb = it.roundToInt().coerceIn(1, maxGb) },
                onValueChangeFinished = {
                    val bytes = sliderGb.toLong() * BYTES_PER_GB
                    if (bytes != offline.maxBytes) {
                        Telemetry.log(
                            "download_limit_set",
                            source = "DOWNLOADS",
                            payload = buildJsonObject {
                                put("fromBytes", offline.maxBytes)
                                put("toBytes", bytes)
                            },
                        )
                        downloads.setMaxBytes(bytes)
                    }
                },
                valueRange = 1f..maxGb.toFloat(),
                steps = 0,
                colors = sliderColors,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            Slider(
                value = 1f,
                onValueChange = {},
                valueRange = 0f..1f,
                enabled = false,
                colors = sliderColors,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(tr("1 ГБ", "1 GB"), style = t(11, color = x.onSurfaceVariant))
            Text(
                tr("Свободно: $maxGb ГБ (100%)", "Free: $maxGb GB (100%)"),
                style = t(11, color = x.onSurfaceVariant),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            tr("Занято $usedMb МБ · ${offline.saved.size} треков",
                "$usedMb MB used · ${offline.saved.size} tracks"),
            style = t(12, color = x.onSurfaceVariant),
        )
        Spacer(Modifier.height(8.dp))
        StatusLine(
            tr("Треки сохраняются в памяти приложения и доступны без интернета. Ручные загрузки не удаляются автоматически.",
                "Tracks are saved inside app storage for offline playback. Manual downloads are never evicted automatically."),
        )
        offline.progress?.let { StatusLine(it) }
    }
}

/** Settings categories; HOTKEYS exists only on desktop hosts that supply DesktopKeysUi. */
enum class SettingsTab { GENERAL, PLAYBACK, DOWNLOADS, HOTKEYS }

/** `.card.glass` with an `h2`. */
@Composable
fun Card(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)).padding(20.dp)) {
        Text(title, style = t(18, FontWeight.SemiBold), modifier = Modifier.padding(bottom = 6.dp))
        content()
    }
}

/** `.set-row`: label (bold + muted line) and its control; horizontal on desktop, stacked on phones. */
@Composable
fun SetRow(title: String, sub: String?, control: @Composable () -> Unit) {
    val x = LocalX.current
    val compact = LocalWindowLayout.current == WindowLayout.COMPACT
    if (compact) {
        Column(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Column {
                Text(title, style = t(14, FontWeight.SemiBold))
                if (sub != null) Text(sub, style = t(13, color = x.onSurfaceVariant))
            }
            control()
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth().height(1.dp).background(x.outlineVariant.copy(alpha = 0.45f)))
            Row(
                Modifier.fillMaxWidth().padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = t(14, FontWeight.SemiBold))
                    if (sub != null) Text(sub, style = t(13, color = x.onSurfaceVariant))
                }
                control()
            }
        }
    }
}

/** `.status-line`. */
@Composable
fun StatusLine(text: String) {
    val x = LocalX.current
    Text(text, style = t(13, color = x.onSurfaceVariant),
        modifier = Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
            .padding(horizontal = 12.dp, vertical = 10.dp))
}

// ---- Альбом / плейлист ----

@Composable
private fun ArtistAction(text: String, icon: ImageVector, primary: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(999.dp)
    val foreground = if (primary) Color.Black else Color.White
    val background = if (primary) Color.White else Color.White.copy(alpha = .16f)
    Row(
        Modifier.heightIn(min = 44.dp).pressable(1.05f, .9f, enabled = enabled, onClick = onClick)
            .graphicsLayer { alpha = if (enabled) 1f else .5f }
            .clip(shape).background(background)
            .border(1.dp, Color.White.copy(alpha = .26f), shape).padding(horizontal = 15.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = foreground)
        Text(text, style = t(14, FontWeight.SemiBold, foreground))
    }
}

@Composable
fun ArtistPage(
    tile: Tile,
    yt: InnerTube,
    player: Player,
    ui: PlayerUi,
    onBack: () -> Unit,
    onCopyText: ((String) -> Unit)?,
    onOpenArtist: ((String, String) -> Unit)? = null,
    onSongLongPress: ((Song) -> Unit)? = null,
    onOpenTile: ((Tile) -> Unit)? = null,
    onTileLongPress: ((Tile) -> Unit)? = null,
) {
    val x = LocalX.current
    val nonCompact = LocalWindowLayout.current != WindowLayout.COMPACT
    var artist by remember(tile.id, tile.title) { mutableStateOf<TrackArtist?>(null) }
    var loaded by remember(tile.id, tile.title) { mutableStateOf(false) }
    var expandedAbout by remember(tile.id, tile.title) { mutableStateOf(false) }
    val refresh = rememberCatalogRefresh(tile.id to tile.title, loaded) {
        val id = tile.id.ifBlank { yt.findTrackArtist(tile.title).orEmpty() }
        artist = if (id.isBlank()) null else yt.trackArtist(id)
        loaded = true
    }
    Stage("artist", refresh.refreshing, refresh::refresh) {
        val data = artist
        val heroName = data?.name?.takeIf { it.isNotBlank() } ?: tile.title
        val heroArt = data?.portrait ?: tile.thumb ?: data?.songs?.firstOrNull()?.thumb
        val subtitle = data?.audience?.takeIf { it.isNotBlank() } ?: tile.subtitle.takeIf { it.isNotBlank() }
        val meta = SelectionMeta(source = ChoiceSource.ARTIST, playlistTitle = heroName)
        item("artist-hero") {
            // `.artist-hero`: full-width artwork, dark gradient and the desktop's typography.
            Box(Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 300.dp)
                .clip(RoundedCornerShape(24.dp)).background(x.surfaceContainer)) {
                if (heroArt != null) Art(heroArt, Modifier.matchParentSize(), 0.dp)
                Box(Modifier.matchParentSize().background(Brush.verticalGradient(
                    0f to Color.Black.copy(alpha = .06f),
                    .42f to Color.Black.copy(alpha = .48f),
                    1f to Color.Black.copy(alpha = .84f),
                )))
                Box(Modifier.align(Alignment.TopStart).padding(10.dp).size(40.dp)
                    .clip(CircleShape).background(Color.Black.copy(alpha = .32f))
                    .pressable(.88f, focusShape = CircleShape, onClick = onBack), contentAlignment = Alignment.Center) {
                    Icon(XIcons.Back, tr("Назад", "Back"), Modifier.size(23.dp), tint = Color.White)
                }
                if (nonCompact) {
                    Box(Modifier.align(Alignment.TopEnd).padding(10.dp).size(40.dp)
                        .clip(CircleShape).background(Color.Black.copy(alpha = .32f))
                        .pressable(.88f, enabled = !refresh.refreshing, focusShape = CircleShape) { refresh.refresh() },
                        contentAlignment = Alignment.Center) {
                        Icon(XIcons.Refresh, tr("Обновить", "Refresh"), Modifier.size(20.dp), tint = Color.White)
                    }
                }
                Column(Modifier.align(Alignment.BottomStart).fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 64.dp, bottom = 18.dp)) {
                    Text(tr("ИСПОЛНИТЕЛЬ", "ARTIST"),
                        style = t(12, FontWeight.SemiBold, Color.White.copy(alpha = .78f), spacing = .08f))
                    Text(heroName, style = t(34, FontWeight.Bold, Color.White, spacing = -.03f).copy(lineHeight = 38.sp),
                        maxLines = 3, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 8.dp, bottom = 8.dp).copyableText(heroName, onCopyText))
                    if (subtitle != null) Text(subtitle, style = t(14, color = Color.White.copy(alpha = .84f)))
                    if (data != null) {
                        Spacer(Modifier.height(18.dp))
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            ArtistAction(tr("Слушать", "Play"), XIcons.Play, primary = true, enabled = data.songs.isNotEmpty()) {
                                player.playQueue(data.songs, 0, meta)
                            }
                            ArtistAction(tr("Перемешать", "Shuffle"), XIcons.Shuffle, primary = false, enabled = data.songs.size > 1) {
                                player.playQueue(data.songs.shuffled(), 0, meta)
                            }
                        }
                    }
                }
            }
        }
        when {
            !loaded -> item { SkeletonRows(5) }
            data == null -> item { EmptyCard(tr("Исполнитель не найден", "Artist not found")) }
            else -> {
                data.description?.takeIf { it.isNotBlank() }?.let { text ->
                    item {
                        Text(text, style = t(14, color = x.onSurfaceVariant),
                            maxLines = if (expandedAbout) Int.MAX_VALUE else 3,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 12.dp)
                                .clickable { expandedAbout = !expandedAbout })
                    }
                }
                if (data.songs.isNotEmpty()) {
                    item {
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 4.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(tr("Популярные треки", "Popular tracks"), style = t(18, FontWeight.SemiBold),
                                modifier = Modifier.weight(1f))
                            val allSongsId = data.allSongsId
                            if (allSongsId != null && onOpenTile != null) {
                                val all = tr("Все песни", "All songs")
                                Text(all, style = t(14, FontWeight.SemiBold, x.primary),
                                    modifier = Modifier.clip(CircleShape).clickable {
                                        onOpenTile(Tile(Tile.Kind.PLAYLIST, allSongsId, all, heroName, heroArt))
                                    }.padding(12.dp))
                            }
                        }
                        TrackList(data.songs, ui.current?.videoId, onOpenArtist, onSongLongPress) {
                            player.playQueue(data.songs, it, meta)
                        }
                    }
                }
                data.shelves.forEachIndexed { index, shelf ->
                    if (shelf.tiles.isNotEmpty() && onOpenTile != null) {
                        if (shelf.title.isNotBlank()) item("artist-shelf-title-$index") {
                            Text(shelf.title, style = t(18, FontWeight.SemiBold),
                                modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 12.dp, bottom = 2.dp))
                        }
                        tileRow("artist-shelf-$index", shelf.tiles, onOpenTile, onTileLongPress)
                    }
                }
            }
        }
    }
}

@Composable
fun CollectionPage(
    tile: Tile,
    yt: InnerTube,
    player: Player,
    ui: PlayerUi,
    onOpenArtist: ((String, String) -> Unit)? = null,
    selectionMeta: SelectionMeta? = null,
    onCuratedTracks: ((moodCategoryId: String, playlistId: String, trackIds: List<String>) -> Unit)? = null,
    onSongLongPress: ((Song) -> Unit)? = null,
    downloadsEnabled: Boolean = true,
    onBack: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val nonCompact = LocalWindowLayout.current != WindowLayout.COMPACT
    var data by remember(tile.id) { mutableStateOf<Collection?>(null) }
    var loaded by remember(tile.id) { mutableStateOf(false) }
    val refresh = rememberCatalogRefresh(tile.id, loaded) {
        var c = yt.collection(tile.id).let { data ->
            data.copy(title = data.title.ifBlank { tile.title }, subtitle = data.subtitle.ifBlank { tile.subtitle },
                thumb = data.thumb ?: tile.thumb)
        }
        data = c
        val moodId = selectionMeta?.moodCategoryId
        if (!moodId.isNullOrBlank() && c.songs.isNotEmpty()) {
            onCuratedTracks?.invoke(moodId, c.browseId, c.songs.map { it.videoId })
        }
        var token = c.continuation
        val isMix = c.browseId.removePrefix("VL").startsWith("RD")
        val seen = mutableSetOf<String>()
        while (token != null && (!isMix || seen.size < 3) && seen.add(token)) {
            val current = token
            val (more, next) = retryCatalogRequest { yt.collectionMore(c.browseId, current) }
            if (more.isEmpty()) break
            val combined = c.songs + more
            c = c.copy(
                songs = if (isMix) combined.dedupeSongs() else combined.distinctBy { it.videoId },
                continuation = next,
            )
            data = c
            token = next
        }
        loaded = true
    }
    Stage("collection", refresh.refreshing, refresh::refresh) {
        if (onBack != null || nonCompact) {
            item("collection-nav") {
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (onBack != null) {
                        val pill = RoundedCornerShape(999.dp)
                        Row(
                            Modifier.height(36.dp)
                                .glass(pill, x.glassFill)
                                .pressable(.96f, focusShape = pill, onClick = onBack)
                                .padding(horizontal = 12.dp)
                                .testTag("collection-back"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(XIcons.Back, null, Modifier.size(18.dp), tint = x.onSurface)
                            Text(tr("Назад", "Back"), style = t(13, FontWeight.SemiBold, x.onSurface))
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (nonCompact) {
                        IconBtn(
                            icon = XIcons.Refresh,
                            desc = tr("Обновить", "Refresh"),
                            size = 38.dp,
                            iconSize = 20.dp,
                            enabled = !refresh.refreshing,
                            modifier = Modifier.testTag("collection-refresh"),
                            onClick = refresh::refresh,
                        )
                    }
                }
            }
        }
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
                    val colMeta = (selectionMeta ?: SelectionMeta(
                        source = if (d.isAlbum) ChoiceSource.ALBUM else ChoiceSource.PLAYLIST,
                    )).copy(
                        playlistId = d.browseId,
                        playlistTitle = d.title.ifBlank { tile.title },
                    )
                    FlowRow(Modifier.padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Btn(tr("Слушать", "Play"), XIcons.Play, primary = true, enabled = d.songs.isNotEmpty()) { player.playQueue(d.songs, 0, colMeta) }
                        Btn(tr("Перемешать", "Shuffle"), XIcons.Shuffle, primary = false, enabled = d.songs.size > 1) { player.playQueue(d.songs.shuffled(), 0, colMeta) }
                        if (downloadsEnabled) player.downloads?.let { downloads ->
                            Btn(if (d.isAlbum) tr("Скачать альбом", "Download album") else tr("Скачать плейлист", "Download playlist"),
                                XIcons.Download, false, loaded && d.songs.isNotEmpty()) {
                                downloads.save(d.songs, d.browseId, d.title.ifBlank { tile.title })
                            }
                        }
                    }
                }
                item {
                    val colMeta = (selectionMeta ?: SelectionMeta(
                        source = if (d.isAlbum) ChoiceSource.ALBUM else ChoiceSource.PLAYLIST,
                    )).copy(
                        playlistId = d.browseId,
                        playlistTitle = d.title.ifBlank { tile.title },
                    )
                    if (d.songs.isEmpty()) EmptyCard(tr("Здесь пока пусто", "Nothing here yet"))
                    else TrackList(d.songs, ui.current?.videoId, onOpenArtist, onSongLongPress) { i -> player.playQueue(d.songs, i, colMeta) }
                }
            }
        }
    }
}
