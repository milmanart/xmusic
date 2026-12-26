package win.milmanart.xmusic.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.Quality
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
                            developerMode = false,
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

            // Sound tab: Focus module toggle is replaced by an honest status row with the reason.
            onNodeWithText("Звук").performClick()
            waitForIdle()
            assertEquals(SettingsTab.PLAYBACK, tab)
            // Shown in the noise-cancelling card and in the Focus placement card: two read-only rows, no toggle.
            onAllNodesWithText("xcore DLL не найден", substring = true).assertCountEquals(2)
            onAllNodesWithText("Вкл").assertCountEquals(0)
            onAllNodesWithText("Выкл").assertCountEquals(0)

            // Focus placement rows report real states.
            onNodeWithTag("capability-FOCUS_NPU").assertIsDisplayed()
            onNodeWithText("NPU не найден", substring = true).assertIsDisplayed()
            onNodeWithTag("capability-FOCUS_GPU").assertIsDisplayed()
            onNodeWithTag("capability-FOCUS_HOST").assertIsDisplayed()

            // Equalizer: profile may exist, DSP is not active — status and note, no sliders.
            onNodeWithTag("capability-EQUALIZER").assertIsDisplayed()
            onNodeWithText("DSP-фильтр xcore в разработке", substring = true).assertIsDisplayed()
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
