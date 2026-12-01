package win.milmanart.xmusic.ui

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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.Collection
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.SearchResults
import win.milmanart.xmusic.innertube.Shelf
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.update.UpdateUi

enum class Page { HOME, SEARCH, LIBRARY, QUEUE, SETTINGS, COLLECTION }

/** Page state that survives switching pages (the desktop keeps search results and the home feed the same way). */
class PageCache {
    var query by mutableStateOf("")
    var search by mutableStateOf<SearchResults?>(null)
    var home by mutableStateOf<List<Shelf>?>(null)
}

/** `.stage`: a page column with the desktop's paddings; the last rows can scroll above the floating chrome. */
@Composable
fun Stage(tag: String, content: LazyListScope.() -> Unit) {
    val chrome = LocalChrome.current
    val list = rememberLazyListState()
    val connection = remember(chrome, list) { RailScrollConnection(chrome, list) }
    LazyColumn(
        Modifier.fillMaxSize().testTag(tag).nestedScroll(connection),
        state = list,
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp, top = 0.dp, bottom = chrome.contentInset()),
        content = content,
    )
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
fun HomePage(cache: PageCache, yt: InnerTube, open: (Tile) -> Unit,
             update: UpdateUi = UpdateUi(), onInstall: () -> Unit = {}) {
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        if (cache.home == null) {
            try {
                cache.home = yt.home()
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
        }
    }
    Stage("home") {
        item { PageTitle(greeting(Platform.localHour())) }
        item("update") { UpdateBanner(update, onInstall) }
        val home = cache.home
        when {
            error != null -> item { ErrorCard(error!!) }
            home == null -> item { SkeletonRows(4) }
            else -> for ((i, shelf) in home.withIndex()) {
                val tiles = shelf.tiles.filter { it.kind != Tile.Kind.ARTIST }
                if (tiles.isEmpty()) continue
                item("t$i") { SectionTitle(shelf.title) }
                tileRow("r$i", tiles, open)
                item("s$i") { Spacer(Modifier.height(12.dp)) }
            }
        }
    }
}

// ---- Поиск ----

@Composable
fun SearchPage(cache: PageCache, yt: InnerTube, player: Player, ui: PlayerUi, open: (Tile) -> Unit) {
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val requester = remember { FocusRequester() }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var focused by remember { mutableStateOf(false) }

    fun run() {
        val q = cache.query.trim()
        if (q.isEmpty()) return
        focus.clearFocus()
        keyboard?.hide()
        loading = true
        error = null
        scope.launch {
            try {
                cache.search = yt.search(q)
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            } finally {
                loading = false
            }
        }
    }
    // The desktop focuses the field when the page opens.
    LaunchedEffect(Unit) { if (cache.search == null) requester.requestFocus() }

    Stage("search") {
        item { PageTitle("Поиск") }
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
                    if (cache.query.isEmpty()) Text("Песни, альбомы, исполнители", style = t(16, color = x.outline), maxLines = 1)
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
            loading -> item { SkeletonRows(8) }
            error != null -> item { ErrorCard(error!!) }
            r == null -> Unit
            r.songs.isEmpty() && r.albums.isEmpty() && r.playlists.isEmpty() -> item { EmptyCard("Ничего не нашлось") }
            else -> {
                if (r.songs.isNotEmpty()) {
                    item("songs-t") { SectionTitle("Песни") }
                    item("songs") {
                        TrackList(r.songs, ui.current?.videoId) { i -> player.playSong(r.songs[i]) }
                        Spacer(Modifier.height(26.dp))
                    }
                }
                if (r.albums.isNotEmpty()) {
                    item("albums-t") { SectionTitle("Альбомы") }
                    tileRow("albums", r.albums, open)
                    item("albums-s") { Spacer(Modifier.height(12.dp)) }
                }
                if (r.playlists.isNotEmpty()) {
                    item("pl-t") { SectionTitle("Плейлисты") }
                    tileRow("pl", r.playlists, open)
                }
            }
        }
    }
}

// ---- Библиотека ----

@Composable
fun LibraryPage() {
    Stage("library") {
        item { PageTitle("Библиотека") }
        item { EmptyCard("Ваша музыка — после входа", "Понравившиеся и плейлисты из YouTube Music.") }
    }
}

// ---- Очередь ----

@Composable
fun QueuePage(ui: PlayerUi, player: Player) {
    Stage("queue") {
        item { PageTitle("Очередь") }
        if (ui.queue.isEmpty()) {
            item { EmptyCard("Очередь пуста", "Включите песню — дальше подтянется радио по ней, как в YouTube Music.") }
        } else {
            item { SectionTitle("Сейчас и далее") }
            item {
                val from = ui.index.coerceAtLeast(0)
                Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp)).padding(6.dp)) {
                    for (i in from until ui.queue.size) {
                        TrackRow(i + 1, ui.queue[i], i == ui.index) { player.jump(i) }
                    }
                }
            }
        }
    }
}

// ---- Настройки ----

private val QUALITY_INFO = mapOf(
    Quality.AUTO to "Подстраивается под интернет: на быстром — максимум, при медленном или затыках — легче, чтобы не прерывалось.",
    Quality.HIGH to "Максимум, что YouTube отдаёт вашему аккаунту.",
    Quality.LOW to "Экономит трафик. В режиме фокуса звук из такого потока заметно проще.",
)

@Composable
fun SettingsPage(theme: String, onTheme: (String) -> Unit, quality: Quality, onQuality: (Quality) -> Unit,
                 version: String, update: UpdateUi = UpdateUi(), onInstall: () -> Unit = {},
                 connect: ConnectClient? = null, connectUi: ConnectUi = ConnectUi(),
                 onGoogleSignIn: (suspend () -> Result<String>)? = null, onToast: (String) -> Unit = {}) {
    val x = LocalX.current
    Stage("settings") {
        item { PageTitle("Настройки") }
        item("update") { UpdateBanner(update, onInstall) }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                if (connect != null) {
                    ConnectSettingsCard(connectUi, connect, onGoogleSignIn, onToast)
                }
                Card("Качество звука") {
                    SetRow("Поток", "Новое качество включится со следующего трека") {
                        Segment(listOf(Quality.AUTO to "Авто", Quality.HIGH to "Высокое", Quality.LOW to "Экономия"), quality, onQuality)
                    }
                    StatusLine(QUALITY_INFO.getValue(quality))
                }
                Card("Звук и оформление") {
                    SetRow("Тема", null) {
                        Segment(listOf("system" to "Как в системе", "light" to "Светлая", "dark" to "Тёмная"), theme, onTheme)
                    }
                }
                Card("О программе") {
                    Text("xMusic $version — открытый клиент YouTube Music для Android. Шрифт Onest (OFL).",
                        style = t(14, color = x.onSurfaceVariant))
                }
            }
        }
    }
}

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
fun CollectionPage(tile: Tile, yt: InnerTube, player: Player, ui: PlayerUi) {
    val x = LocalX.current
    var data by remember(tile.id) { mutableStateOf<Collection?>(null) }
    var error by remember(tile.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(tile.id) {
        try {
            var c = yt.collection(tile.id)
            data = c
            var token = c.continuation
            var guard = 0
            while (token != null && guard++ < 20) {   // long playlists come in pages of ~100
                val (more, next) = yt.collectionMore(token)
                if (more.isEmpty()) break
                c = c.copy(songs = (c.songs + more).distinctBy { it.videoId }, continuation = next)
                data = c
                token = next
            }
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
    }
    Stage("collection") {
        val d = data
        when {
            error != null -> item { ErrorCard(error!!) }
            d == null -> item { SkeletonRows(8) }
            else -> {
                item {
                    // `.hero`: cover, kind, title, muted line, actions.
                    Row(Modifier.padding(top = 10.dp, bottom = 16.dp), verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                        Art(d.thumb ?: tile.thumb,
                            Modifier.size(140.dp).shadow(10.dp, RoundedCornerShape(20.dp), spotColor = Color.Black.copy(alpha = .45f)), 20.dp)
                        Column(Modifier.weight(1f)) {
                            Text(if (d.isAlbum) "АЛЬБОМ" else "ПЛЕЙЛИСТ", style = t(12, FontWeight.SemiBold, x.onSurfaceVariant, spacing = .08f))
                            Text(d.title.ifBlank { tile.title }, style = t(26, FontWeight.Bold, spacing = -.02f).copy(lineHeight = androidx.compose.ui.unit.TextUnit(29f, androidx.compose.ui.unit.TextUnitType.Sp)),
                                maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(vertical = 6.dp))
                            Text(listOf(d.subtitle, "${d.songs.size} треков").filter { it.isNotBlank() }.joinToString(" · "),
                                style = t(14, color = x.onSurfaceVariant), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                item {
                    Row(Modifier.padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Btn("Слушать", XIcons.Play, primary = true, enabled = d.songs.isNotEmpty()) { player.playQueue(d.songs, 0) }
                        Btn("Перемешать", XIcons.Shuffle, primary = false, enabled = d.songs.size > 1) { player.playQueue(d.songs.shuffled(), 0) }
                    }
                }
                item {
                    if (d.songs.isEmpty()) EmptyCard("Здесь пока пусто")
                    else TrackList(d.songs, ui.current?.videoId) { i -> player.playQueue(d.songs, i) }
                }
            }
        }
    }
}
