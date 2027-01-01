package win.milmanart.xmusic.ui

import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.rememberHazeState
import io.ktor.client.HttpClient
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import java.awt.event.InputEvent
import java.awt.event.KeyEvent as AwtKeyEvent
import javax.swing.JPanel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, InternalComposeUiApi::class)
class DesktopAppBindingsTest {

    @Test
    fun recorderConsumesTransportAndEscape() = runDesktopComposeUiTest(width = 900, height = 2200) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, AppTestEngine())
        val dispatcher = WindowKeyDispatcher()
        var bindings by mutableStateOf(
            mapOf(
                KeyActionUi.NEXT to "Ctrl+Alt+Right",
                KeyActionUi.PREV to "Ctrl+Alt+V",
            ),
        )
        val bound = mutableListOf<Pair<KeyActionUi, String>>()
        var resets = 0
        fun keysUi(): DesktopKeysUi = DesktopKeysUi(
            enabled = true,
            mediaKeys = true,
            bindings = bindings,
            busy = false,
            failedCombos = listOf("Ctrl+Alt+P"),
            keyName = { event ->
                when (event.key) {
                    Key.Spacebar -> "Ctrl+Alt+Space"
                    Key.V -> "Ctrl+Alt+V"
                    Key.A -> null
                    else -> null
                }
            },
            onEnabled = {},
            onMediaKeys = {},
            onBind = { action, combo ->
                bound.add(action to combo)
                bindings = if (combo.isEmpty()) bindings - action else bindings + (action to combo)
            },
            onReset = { resets++ },
        )
        try {
            setContent {
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = AppPrefs(mutableMapOf("ui.settings_tab" to "HOTKEYS")),
                    version = "0.3.test",
                    capabilities = null,
                    windowKeyDispatcher = dispatcher,
                    initialPage = Page.SETTINGS,
                    desktop = DesktopUiBindings(
                        audio = DesktopAudioUi(),
                        account = DesktopAccountUi(),
                        hotkeys = keysUi(),
                        quality = Quality.AUTO,
                        onQualityChange = {},
                        onOpenExternalLink = {},
                        onThemeChanged = {},
                    ),
                )
            }
            waitForIdle()
            onNodeWithTag("hotkey-NEXT").assertIsDisplayed()
            onNodeWithText("Заняты другим приложением: Ctrl+Alt+P").assertIsDisplayed()

            fun dispatch(event: KeyEvent): Boolean = runOnUiThread { dispatcher.dispatch(event) }
            fun down(key: Key, ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false) =
                KeyEvent(key = key, type = KeyEventType.KeyDown, isCtrlPressed = ctrl, isAltPressed = alt, isShiftPressed = shift, nativeEvent = null)
            fun up(key: Key, ctrl: Boolean = false, alt: Boolean = false) =
                KeyEvent(key = key, type = KeyEventType.KeyUp, isCtrlPressed = ctrl, isAltPressed = alt, nativeEvent = null)

            // Recording NEXT consumes a transport key (Space) before shortcutFor, binds once, ignores auto-repeat,
            // and only ends capture after key release.
            onNodeWithTag("hotkey-record-NEXT").performClick()
            waitForIdle()
            onNodeWithTag("hotkey-record-NEXT").assertIsSelected()
            assertEquals(Key.Spacebar, down(Key.Spacebar).key)
            assertTrue(dispatch(down(Key.Spacebar)), "recorded key must be consumed")
            assertEquals(listOf(KeyActionUi.NEXT to "Ctrl+Alt+Space"), bound)
            assertTrue(dispatch(down(Key.Spacebar)), "repeat KeyDown is consumed")
            assertEquals(1, bound.size, "auto-repeat must not bind twice")
            assertTrue(dispatch(up(Key.Spacebar)))
            assertTrue(dispatch(down(Key.Spacebar)), "capture ended after release; normal handler consumes Space")
            assertEquals(1, bound.size, "no bind after release")
            dispatch(up(Key.Spacebar))
            waitForIdle()

            // Escape cancels capture and is consumed instead of navigating/handling shortcuts.
            onNodeWithTag("hotkey-record-PREV").performClick()
            waitForIdle()
            assertTrue(dispatch(down(Key.Escape)))
            dispatch(up(Key.Escape))
            assertTrue(dispatch(down(Key.Spacebar)))
            dispatch(up(Key.Spacebar))
            assertEquals(1, bound.size, "Esc must cancel without binding")
            waitForIdle()

            // A single modifier saves nothing, keeps capture active and is consumed.
            onNodeWithTag("hotkey-record-VOLUME_UP").performClick()
            waitForIdle()
            assertTrue(dispatch(down(Key.CtrlLeft, ctrl = true)))
            assertTrue(dispatch(up(Key.CtrlLeft, ctrl = true)))
            assertEquals(1, bound.size, "modifier alone must not bind")
            onAllNodesWithText("Недопустимое сочетание").assertCountEquals(0)
            assertTrue(dispatch(down(Key.Escape)))
            dispatch(up(Key.Escape))
            waitForIdle()

            // Invalid key shows the localized error and does not bind.
            onNodeWithTag("hotkey-record-PLAY_PAUSE").performClick()
            waitForIdle()
            assertTrue(dispatch(down(Key.A)))
            dispatch(up(Key.A))
            waitForIdle()
            assertEquals(1, bound.size)
            onNodeWithText("Недопустимое сочетание").assertIsDisplayed()
            dispatch(down(Key.Escape))
            dispatch(up(Key.Escape))
            waitForIdle()

            // Duplicate combo reports which command will lose the binding; the bind still goes to the host once.
            onNodeWithTag("hotkey-record-PLAY_PAUSE").performClick()
            waitForIdle()
            assertTrue(dispatch(down(Key.V, ctrl = true, alt = true)))
            dispatch(up(Key.V, ctrl = true, alt = true))
            waitForIdle()
            assertEquals(2, bound.size)
            assertEquals(KeyActionUi.PLAY_PAUSE to "Ctrl+Alt+V", bound.last())
            onNodeWithText("Уже назначено для «Предыдущий трек»").assertIsDisplayed()
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun cyrillicSearchAndRepeatNextReachDispatcher() = runDesktopComposeUiTest(width = 900, height = 1000) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, AppTestEngine())
        val dispatcher = WindowKeyDispatcher()
        val songs = listOf(
            Song("song-aaaaaa", "First"),
            Song("song-bbbbbb", "Second"),
        )
        try {
            player.playQueue(songs, 0)
            waitUntil(timeoutMillis = 5_000) { player.ui.value.queue.size == 2 }
            setContent {
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = AppPrefs(),
                    version = "0.3.test",
                    capabilities = null,
                    windowKeyDispatcher = dispatcher,
                    initialPage = Page.SETTINGS,
                    desktop = DesktopUiBindings(
                        audio = DesktopAudioUi(),
                        account = DesktopAccountUi(),
                        hotkeys = null,
                        quality = Quality.AUTO,
                        onQualityChange = {},
                        onOpenExternalLink = {},
                        onThemeChanged = {},
                    ),
                )
            }
            waitForIdle()

            fun dispatch(event: KeyEvent): Boolean = runOnUiThread { dispatcher.dispatch(event) }
            fun awtEvent(
                keyCode: Int,
                keyChar: Char,
                ctrl: Boolean = false,
                id: Int = AwtKeyEvent.KEY_PRESSED,
                key: Key = Key.A,
                type: KeyEventType = KeyEventType.KeyDown,
            ): KeyEvent {
                val modifiers = if (ctrl) InputEvent.CTRL_DOWN_MASK else 0
                val awt = AwtKeyEvent(JPanel(), id, System.currentTimeMillis(), modifiers, keyCode, keyChar)
                return KeyEvent(
                    key = key,
                    type = type,
                    codePoint = keyChar.code,
                    isCtrlPressed = ctrl,
                    nativeEvent = awt,
                )
            }
            fun down(key: Key, ctrl: Boolean = false) =
                KeyEvent(key = key, type = KeyEventType.KeyDown, isCtrlPressed = ctrl, nativeEvent = null)

            // Ctrl+а on the Russian layout reaches the dispatcher and focuses the real search field.
            val cyrillicSearch = awtEvent(AwtKeyEvent.VK_F, 'а', ctrl = true)
            assertTrue(dispatch(cyrillicSearch))
            waitForIdle()
            onNodeWithTag("search-field").assertIsFocused()
            onNodeWithTag("search-field").performTextInput("muse")
            waitForIdle()
            onNodeWithTag("search-field").assertTextContains("muse")

            // With text focus, transport/arrow shortcuts are left to the field (dispatcher returns false).
            assertFalse(dispatch(down(Key.Spacebar)))
            assertFalse(dispatch(down(Key.DirectionRight, ctrl = true)))

            // Escape blurs the field; Ctrl+Right (Next) then reaches Player and respects canGoNext.
            assertTrue(dispatch(down(Key.Escape)))
            waitForIdle()
            assertEquals(0, player.ui.value.index)
            assertTrue(dispatch(awtEvent(AwtKeyEvent.VK_RIGHT, AwtKeyEvent.CHAR_UNDEFINED, ctrl = true, key = Key.DirectionRight)))
            waitUntil(timeoutMillis = 3_000) { player.ui.value.index == 1 }
            // At the end with repeat off canGoNext is false: consumed but no wrap/extra next.
            assertTrue(dispatch(awtEvent(AwtKeyEvent.VK_RIGHT, AwtKeyEvent.CHAR_UNDEFINED, ctrl = true, key = Key.DirectionRight)))
            waitForIdle()
            assertEquals(1, player.ui.value.index)
            assertTrue(canGoNext(player.ui.value).not())
            assertNull(player.ui.value.remoteDevice)
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun allExternalTargetsUseHostAndEncodeIds() = runDesktopComposeUiTest(width = 1200, height = 1000) {
        val previous = Lang.current
        Lang.set("ru")
        // --- Pure URL builders: Ktor path/query encoders, only IDs encoded, unsafe ids refused ---
        val symbols = "a&b#c/d e\u0436\u044f"
        assertEquals(
            "https://music.youtube.com/channel/" + symbols.encodeURLPathPart(),
            catalogProfileUrl(symbols),
        )
        assertEquals(
            "https://music.youtube.com/browse/" + symbols.encodeURLPathPart(),
            catalogPodcastUrl(symbols),
        )
        assertEquals(
            "https://music.youtube.com/watch?v=" + symbols.encodeURLParameter(),
            catalogWatchUrl(symbols),
        )
        val profilePath = catalogProfileUrl(symbols)!!.substringAfter("/channel/")
        assertFalse(profilePath.contains('/'))
        assertTrue(profilePath.contains("%2F"))
        assertTrue(profilePath.contains("%23"))
        val watchValue = catalogWatchUrl(symbols)!!.substringAfter("?v=")
        assertFalse(watchValue.contains('&') || watchValue.contains('#') || watchValue.contains('/'))
        assertTrue(watchValue.contains("%26") && watchValue.contains("%23") && watchValue.contains("%2F"))
        assertEquals("https://music.youtube.com/watch?v=a%20b", catalogWatchUrl("a b"))
        // Empty ids, dot segments and control characters are refused.
        for (bad in listOf("", ".", "..", "a\u0001b", "a\nb")) {
            assertNull(catalogProfileUrl(bad), "profile must reject [$bad]")
            assertNull(catalogPodcastUrl(bad), "podcast must reject [$bad]")
            assertNull(catalogWatchUrl(bad), "watch must reject [$bad]")
        }
        assertEquals(
            "https://music.youtube.com/channel/" + symbols.encodeURLPathPart(),
            catalogTileUrl(Tile(Tile.Kind.PROFILE, symbols, "P", "", null)),
        )
        assertEquals(
            "https://music.youtube.com/browse/" + symbols.encodeURLPathPart(),
            catalogTileUrl(Tile(Tile.Kind.PODCAST, symbols, "P", "", null)),
        )
        assertEquals(
            "https://music.youtube.com/watch?v=" + symbols.encodeURLParameter(),
            catalogTileUrl(Tile(Tile.Kind.UPLOAD, symbols, "U", "", null)),
        )
        assertNull(catalogTileUrl(Tile(Tile.Kind.ALBUM, "MPREb_x", "A", "", null)))
        assertEquals("https://developers.google.com/ml-kit/language/translation", ML_KIT_TRANSLATION_URL)

        // --- Host wrapper: exactly one delegation; no fallback/original handler; host refusal is final ---
        val hostCalls = mutableListOf<String>()
        val baseCalls = mutableListOf<String>()
        val baseHandler = object : UriHandler {
            override fun openUri(uri: String) { baseCalls.add(uri) }
        }
        val desktop = DesktopUiBindings(
            audio = DesktopAudioUi(),
            account = DesktopAccountUi(),
            hotkeys = null,
            quality = Quality.AUTO,
            onQualityChange = {},
            onOpenExternalLink = { hostCalls.add(it) },
            onThemeChanged = {},
        )
        val wrapper = effectiveDesktopUriHandler(baseHandler, desktop)
        assertTrue(wrapper !== baseHandler)
        wrapper.openUri(ML_KIT_TRANSLATION_URL)
        assertEquals(listOf(ML_KIT_TRANSLATION_URL), hostCalls)
        assertTrue(baseCalls.isEmpty(), "desktop handler replaces the platform handler, never both")
        // Without desktop the original handler is kept.
        assertSame(baseHandler, effectiveDesktopUriHandler(baseHandler, null))
        baseHandler.openUri("https://example.test/plain")
        assertEquals(listOf("https://example.test/plain"), baseCalls)

        // --- PlayerBar watch link goes through the desktop host once with the encoded id ---
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, AppTestEngine())
        val watchSong = Song(symbols, "Needs sign-in", listOf("Artist"), emptyList())
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { TrackMedia() },
            writeLike = { _, _ -> true },
            signedIn = true,
        )
        try {
            val panelHostCalls = mutableListOf<String>()
            val panelBaseCalls = mutableListOf<String>()
            val panelBase = object : UriHandler {
                override fun openUri(uri: String) { panelBaseCalls.add(uri) }
            }
            val panelDesktop = desktop.copy(onOpenExternalLink = { panelHostCalls.add(it) })
            val panelWrapper = effectiveDesktopUriHandler(panelBase, panelDesktop)
            setContent {
                AppBindingsTestTheme {
                    CompositionLocalProvider(
                        LocalUriHandler provides panelWrapper,
                        LocalTrackInteractions provides provider,
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.MEDIUM,
                    ) {
                        Box(Modifier.fillMaxSize()) {
                            SharedTransitionLayout {
                                PlayerOverlay(
                                    ui = PlayerUi(
                                        queue = listOf(watchSong),
                                        index = 0,
                                        load = Load.YouTubeSignInRequired,
                                    ),
                                    player = player,
                                    expanded = true,
                                    bottom = 0.dp,
                                    chrome = ChromeState(),
                                    haze = rememberHazeState(),
                                    onExpand = {},
                                    onCollapse = {},
                                    onOpenArtist = { _, _ -> },
                                    onOpenAlbum = { _, _ -> },
                                    onCopyText = null,
                                    signedIn = true,
                                    onSignIn = null,
                                    onLikeChanged = {},
                                    onOpenQueue = {},
                                    capabilities = null,
                                    onSongContextMenu = null,
                                    onAccountSettings = null,
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            runBlocking { provider.awaitIdle() }
            waitForIdle()
            onNodeWithText("Открыть в YouTube Music").assertIsDisplayed().performClick()
            waitForIdle()
            val expectedWatch = "https://music.youtube.com/watch?v=" + symbols.encodeURLParameter()
            assertEquals(listOf(expectedWatch), panelHostCalls, "one click, one encoded host delegation")
            assertTrue(panelBaseCalls.isEmpty(), "no second opening through the original handler")
        } finally {
            provider.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun desktopNullKeepsLegacyUi() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, AppTestEngine())
        try {
            val prefs = AppPrefs(mutableMapOf("ui.settings_tab" to "GENERAL", "ui.theme" to "dark"))
            setContent {
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = prefs,
                    version = "0.3.test",
                    capabilities = null,
                    windowKeyDispatcher = WindowKeyDispatcher(),
                    initialPage = Page.SETTINGS,
                    desktopSettingsCard = { _ ->
                        Text("legacy-settings-card", Modifier.testTag("legacy-settings-card"))
                    },
                    personalizationCard = {
                        Text("legacy-personalization", Modifier.testTag("legacy-personalization"))
                    },
                    desktop = null,
                )
            }
            waitForIdle()

            // Legacy slots are rendered; no fourth hotkeys tab and no desktop account/audio surfaces.
            onNodeWithText("Общие").assertIsDisplayed()
            onNodeWithText("Звук").assertIsDisplayed()
            onNodeWithText("Загрузки").assertIsDisplayed()
            onAllNodesWithText("Горячие клавиши").assertCountEquals(0)
            onNodeWithTag("legacy-settings-card").assertIsDisplayed()
            onNodeWithTag("legacy-personalization").assertIsDisplayed()
            onAllNodesWithText("YouTube Music").assertCountEquals(0)
            onAllNodesWithText("Устройство вывода").assertCountEquals(0)

            // Legacy stream copy and no desktop device/EQ cards on Playback.
            onNodeWithText("Звук").performClick()
            waitForIdle()
            onNodeWithText("Новое качество включится со следующего трека").assertIsDisplayed()
            onAllNodesWithText("Устройство вывода").assertCountEquals(0)
            onNodeWithText("Эквалайзер").assertDoesNotExist()
            onNodeWithTag("desktop-device").assertDoesNotExist()
            onNodeWithTag("eq-band-0").assertDoesNotExist()
            onNodeWithTag("yt-receive").assertDoesNotExist()
            onNodeWithTag("yt-send").assertDoesNotExist()
            assertEquals("PLAYBACK", prefs.get("ui.settings_tab"))
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun systemThemeTracksHostWithoutChangingPreference() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, AppTestEngine())
        try {
            val prefs = AppPrefs(mutableMapOf("ui.theme" to "system", "ui.settings_tab" to "GENERAL"))
            var systemDark by mutableStateOf(false)
            val themeChanges = mutableListOf<String>()
            setContent {
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = prefs,
                    version = "0.3.test",
                    capabilities = null,
                    initialPage = Page.SETTINGS,
                    desktopSettingsCard = { _ ->
                        Text(
                            if (LocalX.current.dark) "dark-theme" else "light-theme",
                            Modifier.testTag("theme-probe"),
                        )
                    },
                    desktop = DesktopUiBindings(
                        audio = DesktopAudioUi(),
                        account = DesktopAccountUi(),
                        hotkeys = null,
                        quality = Quality.AUTO,
                        onQualityChange = {},
                        onOpenExternalLink = {},
                        onThemeChanged = { themeChanges.add(it) },
                        systemDark = systemDark,
                    ),
                )
            }
            waitForIdle()
            onNodeWithTag("theme-probe").assertTextContains("light-theme")
            assertEquals("system", prefs.get("ui.theme"))
            assertTrue(themeChanges.isEmpty())

            // Host system-dark changes drive XTheme while the preference stays "system" (Segment still system).
            runOnUiThread { systemDark = true }
            waitForIdle()
            onNodeWithTag("theme-probe").assertTextContains("dark-theme")
            assertEquals("system", prefs.get("ui.theme"))
            assertTrue(themeChanges.isEmpty())
            onAllNodesWithText("Как в системе")[0].assertIsDisplayed()

            runOnUiThread { systemDark = false }
            waitForIdle()
            onNodeWithTag("theme-probe").assertTextContains("light-theme")
            assertEquals("system", prefs.get("ui.theme"))

            // Explicit choices are still written to ui.theme and reported to the host.
            onNodeWithText("Тёмная").performClick()
            waitForIdle()
            onNodeWithTag("theme-probe").assertTextContains("dark-theme")
            assertEquals("dark", prefs.get("ui.theme"))
            assertEquals(listOf("dark"), themeChanges)

            onNodeWithText("Светлая").performClick()
            waitForIdle()
            onNodeWithTag("theme-probe").assertTextContains("light-theme")
            assertEquals("light", prefs.get("ui.theme"))
            assertEquals(listOf("dark", "light"), themeChanges)

            onAllNodesWithText("Как в системе")[0].performClick()
            waitForIdle()
            onNodeWithTag("theme-probe").assertTextContains("light-theme")
            assertEquals("system", prefs.get("ui.theme"))
            assertEquals(listOf("dark", "light", "system"), themeChanges)
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun hotkeyRecorderReleaseRecoveryAndManualEnter() = runDesktopComposeUiTest(width = 900, height = 2000) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val recorder = HotkeyRecorderState()
            val bound = mutableListOf<Pair<KeyActionUi, String>>()
            var bindings by mutableStateOf(mapOf(KeyActionUi.NEXT to "Ctrl+Alt+Right"))
            var busy by mutableStateOf(false)
            fun makeKeys(): DesktopKeysUi = DesktopKeysUi(
                enabled = true,
                mediaKeys = false,
                bindings = bindings,
                busy = busy,
                failedCombos = emptyList(),
                keyName = { event ->
                    when (event.key) {
                        Key.Spacebar -> "Ctrl+Alt+Space"
                        Key.V -> "Ctrl+Alt+V"
                        else -> null
                    }
                },
                onEnabled = {},
                onMediaKeys = {},
                onBind = { action, combo ->
                    bound.add(action to combo)
                    bindings = if (combo.isEmpty()) bindings - action else bindings + (action to combo)
                },
                onReset = {},
            )
            setContent {
                AppBindingsTestTheme {
                    CompositionLocalProvider(
                        LocalHotkeyRecorder provides recorder,
                        LocalShortcutState provides ShortcutState(),
                    ) {
                        DesktopHotkeyControls(makeKeys(), FeatureState.Ready("hotkeys"))
                    }
                }
            }
            waitForIdle()
            fun down(key: Key, ctrl: Boolean = false, alt: Boolean = false, shift: Boolean = false) =
                KeyEvent(
                    key = key,
                    type = KeyEventType.KeyDown,
                    isCtrlPressed = ctrl,
                    isAltPressed = alt,
                    isShiftPressed = shift,
                    nativeEvent = null,
                )
            fun up(key: Key, ctrl: Boolean = false, alt: Boolean = false) =
                KeyEvent(key = key, type = KeyEventType.KeyUp, isCtrlPressed = ctrl, isAltPressed = alt, nativeEvent = null)
            fun handle(event: KeyEvent): Boolean? = runOnUiThread { recorder.handleKeyEvent(event, makeKeys()) }

            // Submitted combo whose KeyUp never arrives: another non-modifier KeyDown ends capture instead of
            // swallowing every following key in the window.
            onNodeWithTag("hotkey-record-NEXT").performClick()
            waitForIdle()
            assertEquals(true, handle(down(Key.V, ctrl = true, alt = true)))
            assertEquals(listOf(KeyActionUi.NEXT to "Ctrl+Alt+V"), bound)
            runOnUiThread { assertTrue(recorder.target == KeyActionUi.NEXT && recorder.awaitingRelease) }
            assertEquals(true, handle(down(Key.Spacebar)))
            runOnUiThread {
                assertTrue(recorder.target == null && !recorder.awaitingRelease, "missing KeyUp must not stick")
            }
            waitForIdle()
            assertEquals(null, handle(down(Key.Spacebar)), "capture is over; keys are no longer swallowed")
            assertEquals(null, handle(up(Key.Spacebar)))
            waitForIdle()

            // Any non-repeat KeyUp finishes the wait (e.g. Shift released before the character key).
            onNodeWithTag("hotkey-record-PREV").performClick()
            waitForIdle()
            assertEquals(true, handle(down(Key.V, ctrl = true, alt = true)))
            runOnUiThread { assertTrue(recorder.target == KeyActionUi.PREV && recorder.awaitingRelease) }
            assertEquals(true, handle(up(Key.ShiftLeft)))
            runOnUiThread {
                assertTrue(recorder.target == null && !recorder.awaitingRelease)
            }
            waitForIdle()

            // Timeout safety net also releases a stuck capture and closes the submitted record.
            onNodeWithTag("hotkey-record-VOLUME_UP").performClick()
            waitForIdle()
            assertEquals(true, handle(down(Key.V, ctrl = true, alt = true)))
            runOnUiThread {
                assertTrue(recorder.awaitingRelease)
                recorder.timeoutRelease()
                assertTrue(recorder.target == null && !recorder.awaitingRelease)
            }
            waitForIdle()

            // Manual input: blank Enter/NumPadEnter is ignored, busy blocks Enter, valid NumPadEnter binds once.
            bound.clear()
            onNodeWithTag("hotkey-manual-INSTRUMENTAL").performClick()
            waitForIdle()
            onNodeWithTag("hotkey-input-INSTRUMENTAL").performClick()
            onNodeWithTag("hotkey-input-INSTRUMENTAL").performKeyInput { pressKey(Key.Enter) }
            onNodeWithTag("hotkey-input-INSTRUMENTAL").performKeyInput { pressKey(Key.NumPadEnter) }
            waitForIdle()
            assertTrue(bound.isEmpty(), "blank manual text must not call onBind")
            onNodeWithTag("hotkey-input-INSTRUMENTAL").assertExists()

            onNodeWithTag("hotkey-input-INSTRUMENTAL").performTextInput("Ctrl+Alt+I")
            waitForIdle()
            runOnUiThread { busy = true }
            waitForIdle()
            onNodeWithTag("hotkey-input-INSTRUMENTAL").performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertTrue(bound.isEmpty(), "busy must block manual Enter")

            runOnUiThread { busy = false }
            waitForIdle()
            onNodeWithTag("hotkey-input-INSTRUMENTAL").performKeyInput { pressKey(Key.NumPadEnter) }
            waitForIdle()
            assertEquals(listOf(KeyActionUi.INSTRUMENTAL to "Ctrl+Alt+I"), bound)
            onNodeWithTag("hotkey-input-INSTRUMENTAL").assertDoesNotExist()
        } finally {
            Lang.set(previous)
        }
    }
}

private class AppTestEngine : AudioEngine {
    override val version: String = "app-test"
    override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no audio")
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

private class AppPrefs(initial: MutableMap<String, String> = mutableMapOf()) : Prefs {
    val values: MutableMap<String, String> = initial
    override fun get(key: String): String? = values[key]
    override fun put(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

@Composable
private fun AppBindingsTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
