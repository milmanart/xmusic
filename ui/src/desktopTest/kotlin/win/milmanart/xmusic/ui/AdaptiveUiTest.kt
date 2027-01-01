package win.milmanart.xmusic.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.width
import io.ktor.client.HttpClient
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Compose Desktop UI tests (Skiko, offline: no network, no Coil images, no real Player/InnerTube).
 *
 * They render the real layout pieces — AdaptiveWindowLayout, AdaptiveScaffoldLayout, SideNavigationRail,
 * SettingsPage gating — with a tiny stateful page stand-in in place of the network-backed pages.
 */
@OptIn(ExperimentalTestApi::class)
class AdaptiveUiTest {

    @Test
    fun layout_class_changes_and_page_state_survives_resize() = runDesktopComposeUiTest(width = 1400, height = 820) {
        var width by mutableStateOf(400.dp)
        var route by mutableStateOf(Page.HOME)
        var searchQuery by mutableStateOf("")
        var pageCreations = 0
        var layoutChanges = 0
        var lastLayout: WindowLayout? = null

        setContent {
            TestTheme {
                Box(Modifier.size(width = width, height = 720.dp)) {
                    AdaptiveWindowLayout(Modifier.fillMaxSize()) { layout ->
                        SideEffect {
                            if (layout != lastLayout) {
                                lastLayout = layout
                                layoutChanges++
                            }
                        }
                        AdaptiveScaffoldLayout(
                            layout = layout,
                            modifier = Modifier.fillMaxSize(),
                            sidePaneWidth = sidePaneWidthFor(width.value),
                            sideRail = if (layout != WindowLayout.COMPACT) {
                                { SideNavigationRail(active = route, onGo = { route = it }) }
                            } else null,
                            bottomBar = if (layout == WindowLayout.MEDIUM) {
                                { Text("mini", Modifier.fillMaxWidth().testTag("mini-player")) }
                            } else null,
                            sidePane = if (layout == WindowLayout.EXPANDED) {
                                { Text("pane", Modifier.testTag("side-pane")) }
                            } else null,
                        ) {
                            PageStateProbe(
                                query = searchQuery,
                                onQueryChange = { searchQuery = it },
                                onCreated = { pageCreations++ },
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()

        // 400 dp: compact — only the page, no rail, no mini bar, no side pane.
        assertEquals(WindowLayout.COMPACT, lastLayout)
        onNodeWithTag("side-rail").assertDoesNotExist()
        onNodeWithTag("mini-player").assertDoesNotExist()
        onNodeWithTag("side-pane").assertDoesNotExist()
        onNodeWithTag("page-title").assertIsDisplayed()

        // Mutate the state that lives inside the page slot.
        onNodeWithTag("page-counter").performClick()
        onNodeWithTag("page-search").performClick()
        onNodeWithTag("page-search").performTextInput("muse")
        waitForIdle()
        onNodeWithTag("page-counter").assertTextEquals("count:1")
        onNodeWithTag("page-search").assertTextContains("muse")
        assertEquals("muse", searchQuery)

        // 400 -> 720 dp: medium — rail + page + fixed mini player, no side pane, same page instance.
        runOnUiThread { width = 720.dp }
        waitForIdle()
        assertEquals(WindowLayout.MEDIUM, lastLayout)
        onNodeWithTag("side-rail").assertIsDisplayed()
        onNodeWithTag("mini-player").assertIsDisplayed()
        onNodeWithTag("side-pane").assertDoesNotExist()
        onNodeWithTag("page-counter").assertTextEquals("count:1")
        onNodeWithTag("page-search").assertTextContains("muse")
        assertEquals(1, pageCreations, "page must not be recreated when crossing 600 dp")
        assertEquals("muse", searchQuery)

        // Clicking a rail destination changes the route without recreating the page.
        onNodeWithTag("side-nav-SEARCH").performClick()
        waitForIdle()
        assertEquals(Page.SEARCH, route)
        onNodeWithTag("page-counter").assertTextEquals("count:1")

        // 720 -> 1100 dp: expanded — rail + page + right pane, mini bar gone, same page instance.
        runOnUiThread { width = 1100.dp }
        waitForIdle()
        assertEquals(WindowLayout.EXPANDED, lastLayout)
        onNodeWithTag("side-rail").assertIsDisplayed()
        onNodeWithTag("side-pane").assertIsDisplayed()
        onNodeWithTag("mini-player").assertDoesNotExist()
        onNodeWithTag("page-counter").assertTextEquals("count:1")
        onNodeWithTag("page-search").assertTextContains("muse")
        assertEquals(1, pageCreations, "page must not be recreated when crossing 840 dp")
        assertEquals("muse", searchQuery)

        // Back to compact: still the same page instance and state, chrome returns to phone mode.
        runOnUiThread { width = 400.dp }
        waitForIdle()
        assertEquals(WindowLayout.COMPACT, lastLayout)
        onNodeWithTag("side-rail").assertDoesNotExist()
        onNodeWithTag("mini-player").assertDoesNotExist()
        onNodeWithTag("side-pane").assertDoesNotExist()
        onNodeWithTag("page-counter").assertTextEquals("count:1")
        onNodeWithTag("page-search").assertTextContains("muse")
        assertEquals(1, pageCreations)
        assertEquals(4, layoutChanges, "400 -> 720 -> 1100 -> 400 must produce four layout classes")
    }

    @Test
    fun settings_with_snapshot_hides_unavailable_features_and_shows_reasons() =
        runDesktopComposeUiTest(width = 900, height = 1800) {
            val snapshot = CapabilitySnapshot(mapOf(
                FeatureKey.OFFLINE_DOWNLOADS to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, "Загрузки не подключены"),
                FeatureKey.UPDATES to FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED),
                FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED, "Вход ещё не подключён"),
                FeatureKey.EQUALIZER to FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE, "DSP-фильтр xcore в разработке"),
                FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "xcore DLL не найден"),
                FeatureKey.FOCUS_NPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "NPU не найден"),
                FeatureKey.FOCUS_GPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "GPU не найден"),
                FeatureKey.FOCUS_HOST to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING),
                FeatureKey.TRACK_VIDEO to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED),
                FeatureKey.SUBTITLE_TRANSLATION to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED),
            ))
            // Previously saved DOWNLOADS tab: must be redirected to GENERAL because downloads are unavailable.
            var tab by mutableStateOf(SettingsTab.DOWNLOADS)
            var developerMode by mutableStateOf(false)
            val reportedTabs = mutableListOf<SettingsTab>()
            val chrome = ChromeState()
            val shortcuts = ShortcutState()

            setContent {
                TestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides chrome,
                        LocalShortcutState provides shortcuts,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SettingsPage(
                            theme = "dark",
                            onTheme = {},
                            quality = Quality.AUTO,
                            onQuality = {},
                            version = "0.3.30-test",
                            onCheckUpdate = {},
                            onAutoCheckUpdate = {},
                            developerMode = developerMode,
                            onDeveloperMode = {},
                            onFocusModuleToggle = {},
                            tab = tab,
                            onTab = {
                                reportedTabs.add(it)
                                tab = it
                            },
                            capabilities = snapshot,
                        )
                    }
                }
            }
            waitForIdle()

            // Downloads tab is not offered; saved DOWNLOADS tab landed on General.
            onNodeWithText("Загрузки").assertDoesNotExist()
            onNodeWithText("Оформление").assertIsDisplayed()
            assertEquals(SettingsTab.GENERAL, tab)
            assertEquals(listOf(SettingsTab.GENERAL), reportedTabs)

            // Updates hidden even though callbacks were passed.
            onAllNodesWithText("Проверить обновления").assertCountEquals(0)

            // Guest-mode hint instead of sign-in controls.
            onNodeWithText("Гостевой режим · ", substring = true).assertIsDisplayed()

            // Sound tab in normal mode: technical Focus rows and raw English/desktop reasons are hidden.
            onNodeWithText("Звук").performClick()
            waitForIdle()
            assertEquals(SettingsTab.PLAYBACK, tab)
            onNodeWithTag("capability-FOCUS_LOCAL").assertDoesNotExist()
            onNodeWithTag("capability-FOCUS_NPU").assertDoesNotExist()
            onNodeWithTag("capability-FOCUS_GPU").assertDoesNotExist()
            onNodeWithTag("capability-FOCUS_HOST").assertDoesNotExist()
            onAllNodesWithText("xcore DLL не найден", substring = true).assertCountEquals(0)
            onAllNodesWithText("NPU не найден", substring = true).assertCountEquals(0)
            onAllNodesWithText("Вкл").assertCountEquals(0)
            onAllNodesWithText("Выкл").assertCountEquals(0)

            // Equalizer: profile may exist, DSP is not active — status and note, no sliders.
            onNodeWithTag("capability-EQUALIZER").assertIsDisplayed()
            onNodeWithText("DSP-фильтр xcore в разработке", substring = true).assertIsDisplayed()

            // Developer mode reveals localized Focus diagnostics without raw desktop host messages.
            runOnUiThread { developerMode = true }
            waitForIdle()
            onNodeWithTag("capability-FOCUS_LOCAL").assertIsDisplayed()
            onNodeWithTag("capability-FOCUS_NPU").assertIsDisplayed()
            onNodeWithTag("capability-FOCUS_GPU").assertIsDisplayed()
            onNodeWithTag("capability-FOCUS_HOST").assertIsDisplayed()
            onAllNodesWithText("xcore DLL не найден", substring = true).assertCountEquals(0)
            onAllNodesWithText("NPU не найден", substring = true).assertCountEquals(0)
            onAllNodesWithText("не хватает компонента среды выполнения", substring = true).assertCountEquals(2)
            onAllNodesWithText("нужное оборудование не найдено", substring = true).assertCountEquals(2)
        }

    @Test
    fun root_preview_key_handler_toggles_play_but_not_while_text_field_is_focused() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            var toggles = 0
            var query by mutableStateOf("")
            val shortcuts = ShortcutState()
            setContent {
                TestTheme {
                    CompositionLocalProvider(LocalShortcutState provides shortcuts) {
                        val focusRequester = remember { FocusRequester() }
                        LaunchedEffect(focusRequester) { runCatching { focusRequester.requestFocus() } }
                        Box(
                            Modifier.fillMaxSize()
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    val action = shortcutFor(
                                        key = shortcutKeyOf(event.key),
                                        ctrlMeta = event.isCtrlPressed || event.isMetaPressed,
                                        textInputFocused = shortcuts.textInputFocused,
                                        alt = event.isAltPressed,
                                        shift = event.isShiftPressed,
                                    )
                                    if (action == ShortcutAction.TOGGLE_PLAY) {
                                        toggles++
                                        true
                                    } else false
                                }
                                .focusRequester(focusRequester)
                                .focusable(),
                        ) {
                            Column {
                                Text("root", Modifier.testTag("root-label"))
                                BasicTextField(
                                    value = query,
                                    onValueChange = { query = it },
                                    singleLine = true,
                                    modifier = Modifier.testTag("field")
                                        .trackTextInputFocus("field", shortcuts),
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            // The root Box owns the keyboard after the initial focus request: Space toggles playback.
            assertFalse(shortcuts.textInputFocused)
            onRoot().performKeyInput { pressKey(Key.Spacebar) }
            waitForIdle()
            assertEquals(1, toggles)

            // Focus the text field: Space is now typed into it and must NOT toggle playback.
            onNodeWithTag("field").performClick()
            waitForIdle()
            assertTrue(shortcuts.textInputFocused)
            onRoot().performKeyInput { pressKey(Key.Spacebar) }
            waitForIdle()
            // The root handler returned false for Space here (the pure predicate returns NONE for focused text
            // inputs), so the key was left to the focused field instead of toggling playback.
            assertEquals(1, toggles, "Space must not toggle while a text input is focused")
            assertTrue(shortcuts.textInputFocused)
        }

    @Test
    fun settings_without_snapshot_keeps_legacy_downloads_tab_and_updates() =
        runDesktopComposeUiTest(width = 900, height = 1800) {
            var tab by mutableStateOf(SettingsTab.GENERAL)
            val chrome = ChromeState()
            setContent {
                TestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides chrome,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SettingsPage(
                            theme = "dark",
                            onTheme = {},
                            quality = Quality.AUTO,
                            onQuality = {},
                            version = "0.3.30-test",
                            onCheckUpdate = {},
                            developerMode = false,
                            onDeveloperMode = {},
                            tab = tab,
                            onTab = { tab = it },
                            // capabilities = null (default): pre-registry behaviour is untouched
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Общие").assertIsDisplayed()
            onNodeWithText("Загрузки").assertIsDisplayed()
            onNodeWithText("Проверить обновления").assertIsDisplayed()
            onAllNodesWithText("Гостевой режим · ", substring = true).assertCountEquals(0)
            onNodeWithText("Загрузки").performClick()
            waitForIdle()
            assertEquals(SettingsTab.DOWNLOADS, tab)
        }

    @Test
    fun now_playing_pane_at_900x640_shows_controls_tabs_and_readable_queue() =
        runDesktopComposeUiTest(width = 900, height = 640) {
            val http = HttpClient().apply { close() }
            val yt = InnerTube(http)
            val player = Player(yt, http, NoopTestEngine())
            val songs = listOf(
                Song("vid1", "Very Long Track Title That Should Stay Readable", listOf("Artist One"), listOf("UC1"), durationMs = 215_000),
                Song("vid2", "Second Track In Queue", listOf("Artist Two"), listOf("UC2"), durationMs = 190_000),
            )
            val ui = PlayerUi(queue = songs, index = 0, wantPlay = true, playing = true, volume = 0.7f)
            try {
                setContent {
                    TestTheme {
                        CompositionLocalProvider(LocalWindowLayout provides WindowLayout.EXPANDED) {
                            Box(Modifier.size(width = sidePaneWidthFor(900f), height = 640.dp)) {
                                NowPlayingPane(
                                    ui = ui,
                                    player = player,
                                    onOpenArtist = { _, _ -> },
                                    onCopyText = null,
                                    onSongLongPress = {},
                                    compactArtwork = useCompactArtwork(640f),
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                // Core transport/seek/volume/like controls and first queue track are all visible without scrolling.
                onNodeWithTag("play").assertIsDisplayed()
                onNodeWithTag("seek").assertIsDisplayed()
                onNodeWithTag("volume").assertIsDisplayed()
                onNodeWithTag("side-pane-like").assertIsDisplayed()
                onNodeWithTag("side-pane-tabs").assertIsDisplayed()
                onNodeWithTag("queue-list").assertIsDisplayed()

                // Compact TrackRow in queue preserves >= 120 dp for the track title (not crushed to 46 dp).
                val titleBounds = onAllNodesWithTag("track-title", useUnmergedTree = true).onFirst().getUnclippedBoundsInRoot()
                assertTrue(titleBounds.width >= 120.dp, "queue track title width ${titleBounds.width} < 120.dp")

                // Switching tabs Queue -> Lyrics -> Details keeps the player controls visible.
                onNodeWithText("Текст").performClick()
                waitForIdle()
                onNodeWithTag("side-pane-lyrics").assertIsDisplayed()
                onNodeWithTag("play").assertIsDisplayed()

                onNodeWithText("О треке").performClick()
                waitForIdle()
                onNodeWithTag("side-pane-info").assertIsDisplayed()
                onNodeWithTag("play").assertIsDisplayed()
            } finally {
                kotlinx.coroutines.runBlocking { player.shutdown() }
            }
        }

    @Test
    fun now_playing_pane_empty_state_has_no_duplicate_queue_empty() =
        runDesktopComposeUiTest(width = 340, height = 640) {
            val http = HttpClient().apply { close() }
            val player = Player(InnerTube(http), http, NoopTestEngine())
            try {
                setContent {
                    TestTheme {
                        CompositionLocalProvider(LocalWindowLayout provides WindowLayout.EXPANDED) {
                            NowPlayingPane(
                                ui = PlayerUi(),
                                player = player,
                                onOpenArtist = { _, _ -> },
                                onCopyText = null,
                                onSongLongPress = {},
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("side-pane-empty").assertIsDisplayed()
                onNodeWithText("Ничего не играет").assertIsDisplayed()
                onAllNodesWithText("Очередь пуста").assertCountEquals(0)
            } finally {
                kotlinx.coroutines.runBlocking { player.shutdown() }
            }
        }

    @Test
    fun collection_page_displays_back_button_and_invokes_callback() =
        runDesktopComposeUiTest(width = 900, height = 640) {
            val http = HttpClient().apply { close() }
            val yt = InnerTube(http)
            val player = Player(yt, http, NoopTestEngine())
            var backed = false
            try {
                setContent {
                    TestTheme {
                        CompositionLocalProvider(
                            LocalWindowLayout provides WindowLayout.EXPANDED,
                            LocalChrome provides ChromeState(),
                        ) {
                            CollectionPage(
                                tile = Tile(Tile.Kind.ALBUM, "MPREb_test", "Test Album", "Artist", null),
                                yt = yt,
                                player = player,
                                ui = PlayerUi(),
                                onBack = { backed = true },
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("collection-back").assertIsDisplayed()
                onNodeWithTag("collection-refresh").assertIsDisplayed()
                onNodeWithTag("collection-back").performClick()
                waitForIdle()
                assertTrue(backed, "clicking collection-back must invoke onBack")
            } finally {
                kotlinx.coroutines.runBlocking { player.shutdown() }
            }
        }

    @Test
    fun side_navigation_rail_switches_between_wide_and_compact_modes() =
        runDesktopComposeUiTest(width = 1280, height = 720) {
            var wide by mutableStateOf(true)
            setContent {
                TestTheme {
                    SideNavigationRail(active = Page.HOME, onGo = {}, wide = wide)
                }
            }
            waitForIdle()
            onNodeWithTag("side-rail").assertIsDisplayed()
            onNodeWithText("xMusic").assertIsDisplayed()
            onNodeWithText("Главная").assertIsDisplayed()
            onNodeWithText("Библиотека").assertIsDisplayed()

            runOnUiThread { wide = false }
            waitForIdle()
            onNodeWithTag("side-rail").assertIsDisplayed()
            onNodeWithText("x").assertIsDisplayed()
            onNodeWithTag("side-nav-LIBRARY").assertIsDisplayed()
            onAllNodesWithText("Библиотека").assertCountEquals(0)
        }

    @Test
    fun escape_blurs_text_input_and_ctrl_f_and_transport_shortcuts_recover() =
        runDesktopComposeUiTest(width = 800, height = 600) {
            var toggles = 0
            var mutes = 0
            var seeks = 0
            var searchRequests = 0
            var query by mutableStateOf("")
            val shortcuts = ShortcutState()
            setContent {
                TestTheme {
                    val focusManager = LocalFocusManager.current
                    val rootFocus = remember { FocusRequester() }
                    LaunchedEffect(rootFocus) { runCatching { rootFocus.requestFocus() } }
                    CompositionLocalProvider(LocalShortcutState provides shortcuts, LocalRootFocus provides rootFocus) {
                        Box(
                            Modifier.fillMaxSize()
                                .onPreviewKeyEvent { event ->
                                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                                    when (shortcutFor(
                                        key = shortcutKeyOf(event.key),
                                        ctrlMeta = event.isCtrlPressed || event.isMetaPressed,
                                        textInputFocused = shortcuts.textInputFocused,
                                        alt = event.isAltPressed,
                                        shift = event.isShiftPressed,
                                    )) {
                                        ShortcutAction.TOGGLE_PLAY -> { toggles++; true }
                                        ShortcutAction.TOGGLE_MUTE -> { mutes++; true }
                                        ShortcutAction.SEEK_FORWARD -> { seeks++; true }
                                        ShortcutAction.FOCUS_SEARCH -> { searchRequests++; true }
                                        ShortcutAction.BLUR_INPUT -> {
                                            focusManager.clearFocus(force = true)
                                            runCatching { rootFocus.requestFocus() }
                                            true
                                        }
                                        else -> false
                                    }
                                }
                                .focusRequester(rootFocus)
                                .focusable(),
                        ) {
                            BasicTextField(
                                value = query,
                                onValueChange = { query = it },
                                singleLine = true,
                                modifier = Modifier.width(200.dp).testTag("input-box")
                                    .trackTextInputFocus("input-box", shortcuts),
                            )
                        }
                    }
                }
            }
            waitForIdle()
            // Focus text field: Ctrl+F still triggers search, Space/M/Right are NOT swallowed.
            onNodeWithTag("input-box").performClick()
            waitForIdle()
            assertTrue(shortcuts.textInputFocused)
            onRoot().performKeyInput {
                withKeyDown(Key.CtrlLeft) { pressKey(Key.F) }
                pressKey(Key.M)
                pressKey(Key.DirectionRight)
            }
            waitForIdle()
            assertEquals(1, searchRequests, "Ctrl+F must work even when a text field is focused")
            assertEquals(0, mutes)
            assertEquals(0, seeks)

            // Escape blurs the input and restores root focus so Space, M and Right work again.
            onRoot().performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertFalse(shortcuts.textInputFocused)
            onRoot().performKeyInput {
                pressKey(Key.Spacebar)
                pressKey(Key.M)
                pressKey(Key.DirectionRight)
            }
            waitForIdle()
            assertEquals(1, toggles)
            assertEquals(1, mutes)
            assertEquals(1, seeks)
        }

    @Test
    fun monochrome_toast_classification_and_muted_volume_row() =
        runDesktopComposeUiTest(width = 360, height = 160) {
            assertEquals(ToastKind.INFO, inferToastKind("Добавлено в плейлист: Song"))
            assertEquals(ToastKind.INFO, inferToastKind("Device name saved"))
            assertEquals(ToastKind.ERROR, inferToastKind("Ошибка входа"))
            assertEquals(ToastKind.ERROR, inferToastKind("No connection to the server"))

            val http = HttpClient().apply { close() }
            val player = Player(InnerTube(http), http, NoopTestEngine())
            player.restoreVolume(0f)
            try {
                setContent {
                    TestTheme {
                        VolumeRow(player)
                    }
                }
                waitForIdle()
                onNodeWithTag("volume-mute").assertIsDisplayed()
                onNodeWithTag("volume").assertIsDisplayed()
                onNodeWithText("0%").assertIsDisplayed()
            } finally {
                kotlinx.coroutines.runBlocking { player.shutdown() }
            }
        }

    @Test
    fun capability_row_updates_language_immediately_without_restart() =
        runDesktopComposeUiTest(width = 480, height = 180) {
            val prev = Lang.current
            Lang.set("ru")
            try {
                setContent {
                    TestTheme {
                        CapabilityStatusRow(
                            title = "Focus",
                            state = FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED),
                        )
                    }
                }
                waitForIdle()
                onNodeWithText("Недоступно: ещё не реализовано").assertIsDisplayed()

                runOnUiThread { Lang.set("en") }
                waitForIdle()
                onNodeWithText("Unavailable: not implemented yet").assertIsDisplayed()
            } finally {
                Lang.set(prev)
            }
        }

    @Test
    fun declinedModuleCanBeEnabledAndRetriedFromPlayback() =
        runDesktopComposeUiTest(width = 900, height = 1800) {
            var moduleOn by mutableStateOf(false)
            var focusState by mutableStateOf<FeatureState>(
                FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "Пользователь отказался"),
            )
            var hostEnabled by mutableStateOf(false)
            val toggles = mutableListOf<Boolean>()
            var rechecks = 0
            var tab by mutableStateOf(SettingsTab.PLAYBACK)
            setContent {
                TestTheme {
                    val snapshot = CapabilitySnapshot(mapOf(
                        FeatureKey.FOCUS_LOCAL to focusState,
                        FeatureKey.FOCUS_NPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING),
                        FeatureKey.FOCUS_GPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING),
                        FeatureKey.FOCUS_HOST to FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER),
                    ))
                    SettingsPage(
                        theme = "dark",
                        onTheme = {},
                        quality = Quality.AUTO,
                        onQuality = {},
                        version = "0.3.30-test",
                        onCheckUpdate = {},
                        onAutoCheckUpdate = {},
                        developerMode = false,
                        onDeveloperMode = {},
                        focusHost = FocusHostUi(enabled = hostEnabled),
                        focusModuleOn = moduleOn,
                        onFocusModuleToggle = { on ->
                            toggles.add(on)
                            moduleOn = on
                            focusState = if (on) {
                                FeatureState.Unavailable(ReasonCode.MODEL_MISSING)
                            } else {
                                FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "Пользователь отказался")
                            }
                        },
                        onRecheckFocusModel = { rechecks++ },
                        tab = tab,
                        onTab = { tab = it },
                        capabilities = snapshot,
                    )
                }
            }
            waitForIdle()

            // Declined module: the switch is reachable from Playback and enables setup/consent again.
            onNodeWithText("Вкл").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf(true), toggles)
            assertTrue(moduleOn)

            // A recoverable failure shows one recovery action without developer mode.
            onAllNodesWithText("Перепроверить модель Фокуса").assertCountEquals(1)
            onNodeWithText("Перепроверить модель Фокуса").performClick()
            waitForIdle()
            assertEquals(1, rechecks)

            // Suppressed during probing.
            runOnUiThread { focusState = FeatureState.Probing }
            waitForIdle()
            onAllNodesWithText("Перепроверить модель Фокуса").assertCountEquals(0)

            // Suppressed while Focus hosting is enabled.
            runOnUiThread {
                focusState = FeatureState.Unavailable(ReasonCode.MODEL_MISSING)
                hostEnabled = true
            }
            waitForIdle()
            onAllNodesWithText("Перепроверить модель Фокуса").assertCountEquals(0)
        }

    @Test
    fun enabledHostCanBeStoppedWhileWarmingFailedOrDisconnected() =
        runDesktopComposeUiTest(width = 900, height = 1800) {
            var hostState by mutableStateOf<FeatureState>(
                FeatureState.Unavailable(ReasonCode.SERVICE_UNAVAILABLE, "Focus host is turned off"),
            )
            var hostEnabled by mutableStateOf(true)
            var developerMode by mutableStateOf(false)
            val changes = mutableListOf<Boolean>()
            var tab by mutableStateOf(SettingsTab.GENERAL)
            setContent {
                TestTheme {
                    val snapshot = CapabilitySnapshot(mapOf(
                        FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED, "guest"),
                        FeatureKey.CONNECT_SYNC to FeatureState.Unavailable(ReasonCode.SIGN_IN_REQUIRED),
                        FeatureKey.FOCUS_HOST to hostState,
                    ))
                    SettingsPage(
                        theme = "dark",
                        onTheme = {},
                        quality = Quality.AUTO,
                        onQuality = {},
                        version = "0.3.30-test",
                        onCheckUpdate = {},
                        onAutoCheckUpdate = {},
                        developerMode = developerMode,
                        onDeveloperMode = {},
                        focusHost = FocusHostUi(supported = false, enabled = hostEnabled),
                        onFocusHostToggle = { on ->
                            changes.add(on)
                            if (!on) hostEnabled = false
                        },
                        tab = tab,
                        onTab = { tab = it },
                        capabilities = snapshot,
                    )
                }
            }
            waitForIdle()

            // Normal UI shows the operable switch but no raw technical status/reason text.
            onNodeWithTag("focus-host-switch").assertIsDisplayed().assertIsOn()
            onAllNodesWithText("Focus host is turned off", substring = true).assertCountEquals(0)
            onNodeWithTag("capability-FOCUS_HOST").assertDoesNotExist()

            // Developer mode shows the localized diagnostic status too.
            runOnUiThread { developerMode = true }
            waitForIdle()
            onNodeWithTag("focus-host-switch").assertIsDisplayed().assertIsOn()
            onAllNodesWithText("Focus host is turned off", substring = true).assertCountEquals(0)
            onNodeWithText(capabilityStatusText(localizedFocusCapabilityState(hostState, langRu = true), langRu = true), substring = true).assertIsDisplayed()

            runOnUiThread { hostState = FeatureState.Unavailable(ReasonCode.MODEL_MISSING, "Focus host needs a verified Focus model") }
            waitForIdle()
            onNodeWithTag("focus-host-switch").assertIsDisplayed().assertIsOn()
            onAllNodesWithText("Focus host needs a verified Focus model", substring = true).assertCountEquals(0)
            onNodeWithText(capabilityStatusText(localizedFocusCapabilityState(hostState, langRu = true), langRu = true), substring = true).assertIsDisplayed()

            runOnUiThread {
                developerMode = false
                hostState = FeatureState.Unavailable(ReasonCode.SERVICE_UNAVAILABLE)
            }
            waitForIdle()
            onAllNodesWithText(capabilityStatusText(hostState, langRu = true), substring = true).assertCountEquals(0)
            onNodeWithTag("focus-host-switch").assertIsDisplayed().assertIsOn().performClick()
            waitForIdle()
            assertEquals(listOf(false), changes)
            assertFalse(hostEnabled)
        }

    @Test
    fun nullModuleToggleCallbackDoesNotFabricateDesktopControl() =
        runDesktopComposeUiTest(width = 900, height = 1800) {
            var capabilities by mutableStateOf<CapabilitySnapshot?>(null)
            var developerMode by mutableStateOf(false)
            var tab by mutableStateOf(SettingsTab.PLAYBACK)
            setContent {
                TestTheme {
                    SettingsPage(
                        theme = "dark",
                        onTheme = {},
                        quality = Quality.AUTO,
                        onQuality = {},
                        version = "0.3.30-test",
                        onCheckUpdate = {},
                        onAutoCheckUpdate = {},
                        developerMode = developerMode,
                        onDeveloperMode = {},
                        onFocusModuleToggle = null,
                        tab = tab,
                        onTab = { tab = it },
                        capabilities = capabilities,
                    )
                }
            }
            waitForIdle()
            onAllNodesWithText("Вкл").assertCountEquals(0)
            onAllNodesWithText("Выкл").assertCountEquals(0)

            runOnUiThread {
                capabilities = CapabilitySnapshot(mapOf(
                    FeatureKey.FOCUS_LOCAL to FeatureState.Ready("CPU"),
                    FeatureKey.FOCUS_NPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING),
                    FeatureKey.FOCUS_GPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING),
                    FeatureKey.FOCUS_HOST to FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER),
                ))
            }
            waitForIdle()
            onAllNodesWithText("Вкл").assertCountEquals(0)
            onAllNodesWithText("Выкл").assertCountEquals(0)
            // No fabricated control; technical rows stay hidden in normal UI.
            onNodeWithTag("capability-FOCUS_LOCAL").assertDoesNotExist()
            runOnUiThread { developerMode = true }
            waitForIdle()
            onNodeWithTag("capability-FOCUS_LOCAL").assertIsDisplayed()
        }
}

private class NoopTestEngine : AudioEngine {
    override val version: String = "noop-test"
    override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no audio in UI tests")
    override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
    override fun setNext(track: AudioTrack?) = Unit
    override fun play(fadeMs: Int) = Unit
    override fun pause(fadeMs: Int) = Unit
    override fun seek(sample: Long) = Unit
    override fun setVolume(volume: Float) = Unit
    override fun setVocalOff(on: Boolean) = Unit
    override fun status() = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0)
    override fun pollEvent(): EngineEvent? = null
    override fun stopDevice() = Unit
}

@Composable
private fun TestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}

/** Stateful page stand-in: remembers a counter and shows the hoisted search query (like SearchPage's field). */
@Composable
private fun PageStateProbe(
    query: String,
    onQueryChange: (String) -> Unit,
    onCreated: () -> Unit,
) {
    var counter by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { onCreated() }
    Column(Modifier.fillMaxSize().testTag("page-slot")) {
        Text("страница", Modifier.testTag("page-title"))
        Box(
            Modifier.testTag("page-counter").clickable { counter++ },
        ) {
            Text("count:$counter")
        }
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            modifier = Modifier.testTag("page-search")
                .trackTextInputFocus("page-search", LocalShortcutState.current),
        )
        SideEffect { }
    }
}
