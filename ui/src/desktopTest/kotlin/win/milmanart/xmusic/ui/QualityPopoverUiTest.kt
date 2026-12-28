package win.milmanart.xmusic.ui

import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.rememberHazeState
import io.ktor.client.HttpClient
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
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.PlaybackDetails
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.TrackMedia
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class QualityPopoverUiTest {

    private val ruStream = PlaybackDetails(
        actual = AudioFormat(codec = "opus", container = "webm", itag = 251, kbps = 160, sampleRateHz = 48000, profile = ""),
        best = AudioFormat(codec = "aac", container = "mp4", itag = 141, kbps = 256, sampleRateHz = 44100, profile = "lc"),
        offline = false,
        remote = false,
    )
    private val ruSong = Song("vid-qual-01", "Quality Song", listOf("Artist"), listOf("UC1"), durationMs = 180_000)

    private fun bindings(
        quality: Quality = Quality.AUTO,
        account: DesktopAccountUi = DesktopAccountUi(signedIn = true, premium = null),
        onQualityChange: (Quality) -> Unit = {},
        formats: List<String> = listOf("WebM/Opus", "MP4/AAC"),
        formatNotice: String? = null,
        previewArtist: (suspend (String) -> win.milmanart.xmusic.innertube.TrackArtist?)? = { null },
    ): DesktopUiBindings = DesktopUiBindings(
        audio = DesktopAudioUi(),
        account = account,
        hotkeys = null,
        quality = quality,
        onQualityChange = onQualityChange,
        onOpenExternalLink = {},
        onThemeChanged = {},
        formats = formats,
        formatNotice = formatNotice,
        previewArtist = previewArtist,
    )

    @Test
    fun allFourSurfacesOpenInteractivePopoverWithoutParentAction() = runDesktopComposeUiTest(width = 1000, height = 800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, QualityPopoverEngine())
        val provider = TrackInteractions(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            readMedia = { TrackMedia() },
            writeLike = { _, _ -> true },
            signedIn = true,
        )
        var surface by mutableStateOf("compact")
        var parentActions = 0
        var qualityChanges = 0
        val desktop = DesktopUiBindings(
            audio = DesktopAudioUi(),
            account = DesktopAccountUi(signedIn = true, premium = true),
            hotkeys = null,
            quality = Quality.AUTO,
            onQualityChange = { qualityChanges++ },
            onOpenExternalLink = {},
            onThemeChanged = {},
            formats = listOf("WebM/Opus", "MP4/AAC"),
            formatNotice = "AAC недоступен. Для потоков используется WebM/Opus",
            previewArtist = { null },
        )
        val ui = PlayerUi(
            queue = listOf(ruSong),
            index = 0,
            playing = false,
            wantPlay = false,
            load = Load.Idle,
            badge = "Opus 160",
            premium = false,
            vocalOff = true,
            focusBadge = "CPU",
            details = ruStream,
        )
        try {
            setContent {
                QualityTestTheme {
                    CompositionLocalProvider(
                        LocalChrome provides ChromeState(),
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalTrackInteractions provides provider,
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SharedTransitionLayout {
                            when (surface) {
                                "compact" -> PlayerOverlay(
                                    ui = ui, player = player, expanded = false, bottom = 0.dp,
                                    chrome = ChromeState(), haze = rememberHazeState(),
                                    onExpand = { parentActions++ }, onCollapse = {},
                                    onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> },
                                    onCopyText = null, signedIn = true, onSignIn = null,
                                    onLikeChanged = {}, onOpenQueue = {},
                                )
                                "expanded" -> PlayerOverlay(
                                    ui = ui, player = player, expanded = true, bottom = 0.dp,
                                    chrome = ChromeState(), haze = rememberHazeState(),
                                    onExpand = { parentActions++ }, onCollapse = { parentActions++ },
                                    onOpenArtist = { _, _ -> }, onOpenAlbum = { _, _ -> },
                                    onCopyText = null, signedIn = true, onSignIn = null,
                                    onLikeChanged = {}, onOpenQueue = {},
                                )
                                "mini" -> MiniPlayerBar(
                                    ui = ui, player = player, onExpand = { parentActions++ },
                                    onCopyText = null, onOpenArtist = { _, _ -> }, onOpenQueue = {},
                                )
                                else -> NowPlayingPane(
                                    ui = ui, player = player, onOpenArtist = { _, _ -> },
                                    onCopyText = null, onSongLongPress = { parentActions++ },
                                    compactArtwork = true, modifier = Modifier.fillMaxSize(),
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            runBlocking { provider.awaitIdle() }
            waitForIdle()

            for (s in listOf("compact", "expanded", "mini", "now-playing")) {
                runOnUiThread {
                    surface = s
                    parentActions = 0
                    qualityChanges = 0
                }
                waitForIdle()
                onAllNodesWithTag("quality-badge").assertCountEquals(1)
                onNodeWithTag("quality-badge").performClick()
                waitForIdle()
                onNodeWithTag("quality-menu").assertIsDisplayed()
                onNodeWithText("Качество звука").assertIsDisplayed()
                onNodeWithText("Opus · 160 кбит/с · 48 кГц").assertIsDisplayed()
                onNodeWithText("AAC · 256 кбит/с · 44,1 кГц").assertIsDisplayed()
                onNodeWithText("≈ 72 МБ/ч").assertIsDisplayed()
                assertEquals(0, parentActions, "$s: opening quality must not expand/collapse/parent-action")
                assertEquals(0, qualityChanges, "$s: opening quality must not change preference")
                onNodeWithTag("quality-mode-AUTO").performClick()
                waitForIdle()
                assertEquals(0, qualityChanges, "same choice must be a no-op")
                onAllNodesWithTag("quality-menu").assertCountEquals(0)
                onNodeWithTag("quality-badge").performClick()
                waitForIdle()
                onNodeWithText("Настройки звука").assertIsDisplayed()
                onNodeWithTag("quality-badge").performClick()
                waitForIdle()
                onAllNodesWithTag("quality-menu").assertCountEquals(0)
            }
        } finally {
            provider.close()
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun streamDetailsShowActualBestConsumptionAndNullableAccountEvidence() = runDesktopComposeUiTest(width = 900, height = 800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val calls = mutableListOf<Quality>()
        var soundCalls = 0
        var account by mutableStateOf(DesktopAccountUi(signedIn = true, premium = null))
        var ui by mutableStateOf(
            PlayerUi(
                queue = listOf(ruSong), index = 0, load = Load.Idle,
                badge = "Opus 160", premium = false, details = ruStream,
            ),
        )
        try {
            setContent {
                QualityTestTheme {
                    CompositionLocalProvider(
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(
                            bindings(quality = Quality.AUTO, account = account, onQualityChange = { calls.add(it) }),
                            openSound = { soundCalls++ },
                        ),
                    ) {
                        Box(Modifier.padding(16.dp)) {
                            PlaybackQualityBadge(ui, "compact")
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Opus 160").assertIsDisplayed()
            onNodeWithTag("quality-badge").performClick()
            waitForIdle()
            onNodeWithText("Opus · 160 кбит/с · 48 кГц").assertIsDisplayed()
            onNodeWithText("AAC · 256 кбит/с · 44,1 кГц").assertIsDisplayed()
            onNodeWithText("≈ 72 МБ/ч").assertIsDisplayed()
            onNodeWithText("Лучшее из найденного").assertIsDisplayed()
            onNodeWithText("Premium не проверен").assertIsDisplayed()
            // Best format is a Premium format, shown separately from the account evidence.
            onAllNodesWithText("Premium").assertCountEquals(1)
            onNodeWithText("Лучший доступный Opus, иначе AAC").assertIsDisplayed()
            onNodeWithText("Настройки звука").assertIsDisplayed()
            onNodeWithText("Доступные форматы:").assertIsDisplayed()
            onNodeWithText("WebM/Opus").assertIsDisplayed()
            onNodeWithText("MP4/AAC").assertIsDisplayed()

            // Account evidence is nullable and separate from actual/best format evidence.
            runOnUiThread { account = account.copy(premium = true) }
            waitForIdle()
            onNodeWithText("Premium подтверждён").assertIsDisplayed()
            runOnUiThread { account = account.copy(premium = false) }
            waitForIdle()
            onNodeWithText("Форматы Premium не найдены").assertIsDisplayed()
            runOnUiThread { account = DesktopAccountUi(signedIn = false) }
            waitForIdle()
            onNodeWithText("Вход не выполнен").assertIsDisplayed()

            // Selecting a different mode calls the host once; same choice does nothing.
            onNodeWithTag("quality-mode-LOW").performClick()
            waitForIdle()
            assertEquals(listOf(Quality.LOW), calls)
            onNodeWithTag("quality-menu").assertDoesNotExist()

            // The settings action routes through the host's openSound callback.
            runOnUiThread { account = DesktopAccountUi(signedIn = true, premium = true) }
            waitForIdle()
            onNodeWithTag("quality-badge").performClick()
            waitForIdle()
            onNodeWithText("Настройки звука").performClick()
            waitForIdle()
            assertEquals(1, soundCalls)
            onNodeWithTag("quality-menu").assertDoesNotExist()

            // Unresolved playback details are absent (no actual/best/usage rows), modes still accessible.
            runOnUiThread { ui = PlayerUi(queue = listOf(ruSong), index = 0, load = Load.Idle, badge = "Opus 160") }
            waitForIdle()
            onNodeWithTag("quality-badge").performClick()
            waitForIdle()
            onAllNodesWithTag("quality-now").assertCountEquals(0)
            onAllNodesWithTag("quality-best").assertCountEquals(0)
            onAllNodesWithTag("quality-usage").assertCountEquals(0)
            onNodeWithText("Premium подтверждён").assertIsDisplayed()
        } finally {
            runBlocking { /* no player */ }
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun offlineRemoteAndPausedModes() = runDesktopComposeUiTest(width = 900, height = 800) {
        val previous = Lang.current
        Lang.set("ru")
        val offline = PlaybackDetails(
            actual = AudioFormat(codec = "aac", container = "mp4", itag = 140, kbps = 128, sampleRateHz = 44100, profile = "lc"),
            best = AudioFormat(codec = "aac", container = "mp4", itag = 141, kbps = 256, sampleRateHz = 44100, profile = "lc"),
            offline = true,
            remote = false,
        )
        val remote = PlaybackDetails(
            actual = AudioFormat(codec = "opus", container = "", itag = 0, kbps = 160, sampleRateHz = 0, profile = ""),
            best = null,
            offline = false,
            remote = true,
        )
        var ui by mutableStateOf(
            PlayerUi(queue = listOf(ruSong), index = 0, load = Load.Idle, badge = "AAC 128", details = offline),
        )
        var account by mutableStateOf(DesktopAccountUi(signedIn = true, premium = false))
        val changes = mutableListOf<Quality>()
        try {
            setContent {
                QualityTestTheme {
                    CompositionLocalProvider(
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(
                            bindings(quality = Quality.AUTO, account = account, onQualityChange = { changes.add(it) }),
                            openSound = {},
                        ),
                    ) {
                        Box(Modifier.padding(16.dp)) { PlaybackQualityBadge(ui, "compact") }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("AAC 128").assertIsDisplayed()
            onNodeWithTag("quality-badge").performClick()
            waitForIdle()
            onNodeWithText("AAC · 128 кбит/с · 44,1 кГц").assertIsDisplayed()
            onNodeWithText("Скачано").assertIsDisplayed()
            onNodeWithText("Качество изменится для новых потоков").assertIsDisplayed()
            onAllNodesWithTag("quality-usage").assertCountEquals(0)
            onAllNodesWithTag("quality-best").assertCountEquals(0)
            onAllNodesWithText("Лучшее из найденного").assertCountEquals(0)
            onAllNodesWithTag("quality-remote-note").assertCountEquals(0)
            onNodeWithTag("quality-mode-LOW").performClick()
            waitForIdle()
            assertEquals(listOf(Quality.LOW), changes)

            // Remote mirror: wire codec/kbps/premium + remote note only, no best, no kHz.
            runOnUiThread {
                ui = PlayerUi(
                    queue = listOf(ruSong), index = 0, load = Load.Idle,
                    badge = "Opus 160", premium = true, details = remote,
                )
            }
            waitForIdle()
            onNodeWithTag("quality-badge").performClick()
            waitForIdle()
            onNodeWithText("На другом устройстве").assertIsDisplayed()
            onNodeWithText("Opus · 160 кбит/с").assertIsDisplayed()
            onNodeWithTag("quality-stream-premium").assertIsDisplayed()
            onAllNodesWithText("48 кГц").assertCountEquals(0)
            onAllNodesWithTag("quality-best").assertCountEquals(0)
            onAllNodesWithTag("quality-offline-note").assertCountEquals(0)

            // Paused stream stays playable and shows the same controls.
            runOnUiThread {
                ui = PlayerUi(
                    queue = listOf(ruSong), index = 0, load = Load.Idle, playing = false, wantPlay = false,
                    badge = "Opus 160", premium = false, details = ruStream,
                )
                account = DesktopAccountUi(signedIn = true, premium = true)
            }
            waitForIdle()
            onNodeWithTag("quality-badge").performClick()
            waitForIdle()
            onNodeWithText("Сейчас").assertIsDisplayed()
            onNodeWithText("≈ 72 МБ/ч").assertIsDisplayed()
            onNodeWithText("Premium подтверждён").assertIsDisplayed()
            onNodeWithTag("quality-mode-HIGH").performClick()
            waitForIdle()
            assertEquals(listOf(Quality.LOW, Quality.HIGH), changes)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun keyboardEnterOpensAndEscapeDismisses() = runDesktopComposeUiTest(width = 900, height = 800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val ui = PlayerUi(
            queue = listOf(ruSong), index = 0, load = Load.Idle,
            badge = "Opus 160", details = ruStream,
        )
        try {
            setContent {
                QualityTestTheme {
                    CompositionLocalProvider(
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(bindings(), openSound = {}),
                    ) {
                        Box(Modifier.padding(16.dp)) { PlaybackQualityBadge(ui, "mini") }
                    }
                }
            }
            waitForIdle()
            val badge = onNodeWithTag("quality-badge")
            badge.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            badge.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            onNodeWithTag("quality-menu").assertIsDisplayed()
            onNodeWithTag("quality-mode-AUTO").assertIsSelected()
            onNodeWithTag("quality-mode-AUTO").performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            onNodeWithTag("quality-mode-AUTO").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("quality-menu").assertDoesNotExist()
            // Space opens too; Escape dismisses again.
            badge.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            badge.performKeyInput { pressKey(Key.Spacebar) }
            waitForIdle()
            onNodeWithTag("quality-menu").assertIsDisplayed()
            onNodeWithTag("quality-mode-AUTO").performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            onNodeWithTag("quality-mode-AUTO").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("quality-menu").assertDoesNotExist()
        } finally {
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun passiveBadgesStayPassiveForMobileLoadingSignInAndFocus() = runDesktopComposeUiTest(width = 900, height = 700) {
        val previous = Lang.current
        Lang.set("ru")
        var desktop by mutableStateOf<DesktopPlaybackUi?>(null)
        var ui by mutableStateOf(
            PlayerUi(queue = listOf(ruSong), index = 0, load = Load.Idle, badge = "Opus 160", details = ruStream),
        )
        try {
            setContent {
                QualityTestTheme {
                    CompositionLocalProvider(LocalDesktopPlaybackUi provides desktop) {
                        Column(Modifier.padding(16.dp)) {
                            PlaybackQualityBadge(ui, "compact")
                            if (ui.vocalOff) ui.focusBadge?.let { QualityBadge(it, ui.vocalReady) }
                        }
                    }
                }
            }
            waitForIdle()
            // Mobile / no desktop: passive badge text, no menu trigger.
            onNodeWithText("Opus 160").assertIsDisplayed()
            onAllNodesWithTag("quality-badge").assertCountEquals(0)
            onNodeWithText("Opus 160").performClick()
            waitForIdle()
            onAllNodesWithTag("quality-menu").assertCountEquals(0)

            runOnUiThread {
                desktop = DesktopPlaybackUi(bindings(), openSound = {})
                ui = ui.copy(load = Load.Resolving)
            }
            waitForIdle()
            onAllNodesWithTag("quality-badge").assertCountEquals(0)
            onNodeWithText("Opus 160").performClick()
            waitForIdle()
            onAllNodesWithTag("quality-menu").assertCountEquals(0)

            runOnUiThread { ui = ui.copy(load = Load.YouTubeSignInRequired) }
            waitForIdle()
            onAllNodesWithTag("quality-badge").assertCountEquals(0)

            runOnUiThread { ui = ui.copy(load = Load.Waiting) }
            waitForIdle()
            onAllNodesWithTag("quality-badge").assertCountEquals(0)

            // Focus badge stays a separate passive badge even when stream badge is interactive.
            runOnUiThread { ui = ui.copy(load = Load.Idle, vocalOff = true, focusBadge = "CPU") }
            waitForIdle()
            onAllNodesWithTag("quality-badge").assertCountEquals(1)
            onNodeWithText("CPU").assertIsDisplayed().performClick()
            waitForIdle()
            onAllNodesWithTag("quality-menu").assertCountEquals(0)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun settingsAndPopoverExposeFormatsNoticeAndHighLabelInRuEnNarrowLayouts() = runDesktopComposeUiTest(width = 380, height = 1000) {
        val previous = Lang.current
        Lang.set("ru")
        val calls = mutableListOf<Quality>()
        val desktop = bindings(
            quality = Quality.HIGH,
            onQualityChange = { calls.add(it) },
            formats = listOf("WebM/Opus"),
            formatNotice = "AAC недоступен. Для потоков используется WebM/Opus",
        )
        val ui = PlayerUi(
            queue = listOf(ruSong), index = 0, load = Load.Idle,
            badge = "Opus 160", details = ruStream,
        )
        try {
            setContent {
                QualityTestTheme {
                    CompositionLocalProvider(
                        LocalDesktopPlaybackUi provides DesktopPlaybackUi(desktop, openSound = {}),
                    ) {
                        Column(Modifier.fillMaxSize()) {
                            Box(Modifier.padding(8.dp)) { PlaybackQualityBadge(ui, "mini") }
                            Box(Modifier.weight(1f)) {
                                SettingsPage(
                                    theme = "dark", onTheme = {}, quality = Quality.AUTO, onQuality = {},
                                    version = "test", developerMode = false, onDeveloperMode = {},
                                    tab = SettingsTab.PLAYBACK, onTab = {}, desktop = desktop,
                                )
                            }
                        }
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Лучший доступный Opus, иначе AAC").assertExists()
            onNodeWithText("Доступные форматы:").assertExists()
            onNodeWithText("WebM/Opus").assertExists()
            onNodeWithText("AAC недоступен. Для потоков используется WebM/Opus").assertExists()
            onNodeWithTag("quality-badge").performClick()
            waitForIdle()
            onNodeWithTag("quality-menu").assertIsDisplayed()
            onNodeWithTag("quality-mode-HIGH").assertIsSelected()
            onAllNodesWithText("Лучший доступный Opus, иначе AAC").assertCountEquals(2)
            onAllNodesWithText("AAC недоступен. Для потоков используется WebM/Opus").assertCountEquals(2)
            onAllNodesWithText("Доступные форматы:").assertCountEquals(2)
            onAllNodesWithText("WebM/Opus").assertCountEquals(2)

            // Language switch updates both surfaces.
            runOnUiThread { Lang.set("en") }
            waitForIdle()
            onNodeWithTag("quality-menu").assertIsDisplayed()
            onAllNodesWithText("Best available Opus, then AAC").assertCountEquals(2)
            onAllNodesWithText("Available formats:").assertCountEquals(2)
            onAllNodesWithText("WebM/Opus").assertCountEquals(2)
            // Settings proxy onQuality is wired only for real changes by App; direct SettingsPage guards too.
            onAllNodesWithText("Data saver").assertCountEquals(2)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun settingsNavigationActionsRouteToSoundSettings() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, QualityPopoverEngine())
        var captured: DesktopPlaybackUi? = null
        val prefs = QualityPrefs(mutableMapOf("ui.settings_tab" to "GENERAL"))
        val qualityCalls = mutableListOf<Quality>()
        val desktop = bindings(
            quality = Quality.AUTO,
            onQualityChange = { qualityCalls.add(it) },
            formats = listOf("WebM/Opus", "MP4/AAC"),
            formatNotice = "AAC недоступен. Для потоков используется WebM/Opus",
        )
        try {
            setContent {
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = prefs,
                    version = "0.3.test",
                    capabilities = null,
                    initialPage = Page.SETTINGS,
                    personalizationCard = { captured = LocalDesktopPlaybackUi.current },
                    desktop = desktop,
                )
            }
            waitForIdle()
            val local = captured
            assertTrue(local != null, "App must provide current desktop bindings")
            runOnUiThread { local!!.openSound() }
            waitForIdle()
            assertEquals("PLAYBACK", prefs.get("ui.settings_tab"))
            assertTrue(onAllNodesWithText("Звук", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            onNodeWithText("Лучший доступный Opus, иначе AAC").assertExists()
            onNodeWithText("Доступные форматы:").assertExists()
            onNodeWithText("WebM/Opus").assertExists()
            onNodeWithText("MP4/AAC").assertExists()
            onNodeWithText("AAC недоступен. Для потоков используется WebM/Opus").assertExists()
            // Settings selecting the already active mode does not write to the host.
            onNodeWithText("Авто").performClick()
            waitForIdle()
            assertTrue(qualityCalls.isEmpty(), "same choice in Settings must be a no-op")
            assertEquals("PLAYBACK", prefs.get("ui.settings_tab"))
            onNodeWithText("Экономия").performClick()
            waitForIdle()
            assertEquals(listOf(Quality.LOW), qualityCalls)
        } finally {
            runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }
}

private class QualityPopoverEngine : AudioEngine {
    override val version: String = "quality-test"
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

private class QualityPrefs(initial: MutableMap<String, String> = mutableMapOf()) : win.milmanart.xmusic.innertube.Prefs {
    val values: MutableMap<String, String> = initial
    override fun get(key: String): String? = values[key]
    override fun put(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

@Composable
private fun QualityTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
