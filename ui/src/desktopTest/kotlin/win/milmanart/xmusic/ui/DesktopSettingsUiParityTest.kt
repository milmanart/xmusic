package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.ktor.client.HttpClient
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioOutputDevice
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.dsp.EqPresets
import win.milmanart.xmusic.audio.dsp.EqProfile
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.player.Player
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopSettingsUiParityTest {

    @Test
    fun hiddenTabFallsBackOnce() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val reported = mutableListOf<SettingsTab>()
            var tab by mutableStateOf(SettingsTab.HOTKEYS)
            var hotkeys by mutableStateOf<DesktopKeysUi?>(null)
            var capabilities by mutableStateOf<CapabilitySnapshot?>(
                CapabilitySnapshot(
                    mapOf(
                        FeatureKey.OFFLINE_DOWNLOADS to FeatureState.Ready("local"),
                    ),
                ),
            )
            val chrome = ChromeState()
            setContent {
                SettingsParityTheme {
                    CompositionLocalProvider(
                        LocalChrome provides chrome,
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SettingsPage(
                            theme = "dark",
                            onTheme = {},
                            quality = Quality.AUTO,
                            onQuality = {},
                            version = "test",
                            developerMode = false,
                            onDeveloperMode = {},
                            tab = tab,
                            onTab = {
                                reported.add(it)
                                tab = it
                            },
                            capabilities = capabilities,
                            desktop = settingsBindings(hotkeys = hotkeys),
                        )
                    }
                }
            }
            waitForIdle()

            // Saved HOTKEYS without a desktop hotkeys provider falls back to GENERAL exactly once; Downloads stays.
            assertEquals(SettingsTab.GENERAL, tab)
            assertEquals(listOf(SettingsTab.GENERAL), reported)
            onNodeWithText("Горячие клавиши").assertDoesNotExist()
            onNodeWithText("Загрузки").assertIsDisplayed()
            onNodeWithText("Оформление").assertIsDisplayed()

            // Saved DOWNLOADS with downloads hidden also falls back to GENERAL once; HOTKEYS is offered independently.
            reported.clear()
            runOnUiThread {
                tab = SettingsTab.DOWNLOADS
                capabilities = CapabilitySnapshot(
                    mapOf(FeatureKey.OFFLINE_DOWNLOADS to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED)),
                )
                hotkeys = settingsKeys()
            }
            waitForIdle()
            assertEquals(SettingsTab.GENERAL, tab)
            assertEquals(listOf(SettingsTab.GENERAL), reported)
            onNodeWithText("Загрузки").assertDoesNotExist()
            onNodeWithText("Горячие клавиши").assertIsDisplayed()
            onNodeWithText("Оформление").assertIsDisplayed()

            // Clicking the fourth tab shows the editor and reports only that user selection.
            reported.clear()
            onNodeWithText("Горячие клавиши").performClick()
            waitForIdle()
            assertEquals(SettingsTab.HOTKEYS, tab)
            assertEquals(listOf(SettingsTab.HOTKEYS), reported)
            onNodeWithTag("hotkey-NEXT").assertIsDisplayed()
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun outputDevicePickerHiddenNormallyAndShownInDeveloperMode() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var developerMode by mutableStateOf(false)
            var refreshCalls = 0
            val selected = mutableListOf<String?>()
            val audioState = mutableStateOf(
                DesktopAudioUi(
                    outputDevices = listOf(
                        AudioOutputDevice("dev-1", "Speakers", isDefault = true),
                        AudioOutputDevice("dev-2", "Speakers", isDefault = false),
                        AudioOutputDevice("", "No id"),
                        AudioOutputDevice("dev-1", "Duplicate id"),
                    ),
                    selectedOutputDeviceId = null,
                ),
            )
            fun currentAudio(): DesktopAudioUi = audioState.value.copy(
                onRefreshDevices = { refreshCalls++ },
                onSelectOutputDevice = { id ->
                    selected.add(id)
                    audioState.value = audioState.value.copy(selectedOutputDeviceId = id)
                },
            )
            val capabilities = CapabilitySnapshot(
                mapOf(
                    FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                    FeatureKey.EQUALIZER to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING),
                ),
            )
            val chrome = ChromeState()
            setContent {
                SettingsParityTheme {
                    CompositionLocalProvider(
                        LocalChrome provides chrome,
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SettingsPage(
                            theme = "dark",
                            onTheme = {},
                            quality = Quality.AUTO,
                            onQuality = {},
                            version = "test",
                            developerMode = developerMode,
                            onDeveloperMode = {},
                            tab = SettingsTab.PLAYBACK,
                            onTab = {},
                            capabilities = capabilities,
                            desktop = settingsBindings(audio = currentAudio()),
                        )
                    }
                }
            }
            waitForIdle()

            // Normal UI never shows an output-device picker or enumerates devices.
            assertEquals(0, refreshCalls)
            onAllNodesWithText("Устройство вывода").assertCountEquals(0)
            onAllNodesWithTag("desktop-device").assertCountEquals(0)
            onNodeWithTag("desktop-device-refresh").assertDoesNotExist()

            // Developer mode exposes the diagnostic picker and refreshes once on entry.
            runOnUiThread { developerMode = true }
            waitForIdle()
            assertEquals(1, refreshCalls)
            onAllNodesWithTag("desktop-device").assertCountEquals(3)
            onAllNodesWithText("Speakers").assertCountEquals(2)
            // The OS-default flag is marked separately from the selected id.
            onNodeWithText("· По умолчанию в системе").assertExists()

            val rows = onAllNodesWithTag("desktop-device")
            rows[0].assertIsSelected()
            rows[1].assertIsNotSelected()
            rows[2].assertIsNotSelected()

            // Selecting the second "Speakers" row passes its id, not the duplicate name or an index.
            rows[2].performClick()
            waitForIdle()
            assertEquals(listOf<String?>("dev-2"), selected)
            onAllNodesWithTag("desktop-device")[2].assertIsSelected()
            onAllNodesWithTag("desktop-device")[0].assertIsNotSelected()
            assertEquals(1, refreshCalls, "recomposition must not re-issue the tab-entry refresh")

            // Default row maps to null.
            onAllNodesWithTag("desktop-device")[0].performClick()
            waitForIdle()
            assertEquals(listOf<String?>("dev-2", null), selected)

            // Busy blocks another selection until the host finishes applying.
            runOnUiThread { audioState.value = audioState.value.copy(deviceBusy = true) }
            waitForIdle()
            onAllNodesWithTag("desktop-device")[1].assertIsNotEnabled()
            runOnUiThread { audioState.value = audioState.value.copy(deviceBusy = false) }
            waitForIdle()
            onAllNodesWithTag("desktop-device")[1].assertIsEnabled()

            // Empty device list explains itself, keeps refresh and still allows returning to system output.
            runOnUiThread {
                audioState.value = audioState.value.copy(
                    outputDevices = emptyList(),
                    selectedOutputDeviceId = null,
                    deviceNotice = "device notice",
                )
            }
            waitForIdle()
            onNodeWithText("Устройства вывода не найдены").assertIsDisplayed()
            onNodeWithText("device notice").assertIsDisplayed()
            onAllNodesWithTag("desktop-device").assertCountEquals(1)
            onNodeWithTag("desktop-device-refresh").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(2, refreshCalls)
            onAllNodesWithTag("desktop-device")[0].assertIsSelected().performClick()
            waitForIdle()
            assertEquals(null, selected.last())

            // Turning developer mode back off hides the technical picker again.
            runOnUiThread { developerMode = false }
            waitForIdle()
            onAllNodesWithText("Устройство вывода").assertCountEquals(0)
            onAllNodesWithTag("desktop-device").assertCountEquals(0)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun equalizerNarrowLayoutKeepsTenBandsAndKeyboardControls() = runDesktopComposeUiTest(width = 380, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val calls = mutableListOf<EqProfile>()
            val audio = DesktopAudioUi(
                eqProfile = EqProfile.preset(EqPresets.BASS),
                onEqProfileChange = { next -> calls.add(next) },
            )
            val capabilities = CapabilitySnapshot(
                mapOf(
                    FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                    FeatureKey.EQUALIZER to FeatureState.Ready("xcore-fir-4096"),
                ),
            )
            setContent {
                SettingsParityTheme {
                    Box(Modifier.width(340.dp)) {
                        DesktopPlaybackControls(audio = audio, capabilities = capabilities)
                    }
                }
            }
            waitForIdle()
            // All ten vertical faders are present in the scrollable narrow deck; frequency labels are visible.
            for (i in 0 until 10) onNodeWithTag("eq-band-$i").assertExists()
            onNodeWithContentDescription("31 Гц").assertExists()
            onNodeWithContentDescription("16 кГц").assertExists()
            onNodeWithTag("eq-preset-flat").assertExists()
            onNodeWithTag("eq-preset-custom").assertExists()
            onNodeWithTag("eq-preset-electronic").assertExists()
            onNodeWithTag("eq-reset").assertExists()

            // Keyboard arrows adjust the focused band by 0.5 dB without leaking to window volume/seek shortcuts.
            val band0 = onNodeWithTag("eq-band-0")
            band0.performSemanticsAction(SemanticsActions.RequestFocus)
            waitForIdle()
            band0.performKeyInput { pressKey(Key.DirectionUp) }
            waitForIdle()
            assertEquals(1, calls.size)
            assertEquals(EqPresets.CUSTOM, calls.last().effectivePresetId)
            assertEquals(6.5, calls.last().gainsDb[0])
            assertEquals(EqPresets.bass.gains.drop(1), calls.last().gainsDb.drop(1))
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun focusModeDuplicateAndLowLoadStayOutOfNormalSettings() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var developerMode by mutableStateOf(false)
            val capabilities = CapabilitySnapshot(
                mapOf(
                    FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                    FeatureKey.EQUALIZER to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING),
                    FeatureKey.FOCUS_LOCAL to FeatureState.Ready("CPU"),
                    FeatureKey.FOCUS_NPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "NPU is not part of DirectML"),
                    FeatureKey.FOCUS_GPU to FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "No DirectML GPU device"),
                    FeatureKey.FOCUS_HOST to FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "Focus host is turned off"),
                ),
            )
            val focusUi = DesktopFocusUi(
                lowLoad = false,
                hostEnabled = false,
                hostSupported = true,
                onLowLoad = {},
                onHostToggle = {},
            )
            val chrome = ChromeState()
            setContent {
                SettingsParityTheme {
                    CompositionLocalProvider(
                        LocalChrome provides chrome,
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SettingsPage(
                            theme = "dark",
                            onTheme = {},
                            quality = Quality.AUTO,
                            onQuality = {},
                            version = "test",
                            developerMode = developerMode,
                            onDeveloperMode = {},
                            tab = SettingsTab.PLAYBACK,
                            onTab = {},
                            capabilities = capabilities,
                            desktop = settingsBindings(focus = focusUi),
                        )
                    }
                }
            }
            waitForIdle()

            // Normal UI: Focus exists, but no duplicate Focus-mode switch, no low-load toggle, no raw statuses.
            onNodeWithText("Качество Focus").assertIsDisplayed()
            onAllNodesWithText("Режим фокуса").assertCountEquals(0)
            onAllNodesWithText("Убирает вокал в реальном времени; выбор запоминается").assertCountEquals(0)
            onAllNodesWithText("Щадящий режим", substring = true).assertCountEquals(0)
            onNodeWithTag("capability-FOCUS_LOCAL").assertDoesNotExist()
            onNodeWithTag("capability-FOCUS_NPU").assertDoesNotExist()
            onAllNodesWithText("NPU is not part of DirectML", substring = true).assertCountEquals(0)
            onAllNodesWithText("Focus host is turned off", substring = true).assertCountEquals(0)

            // Developer mode exposes diagnostics/localized rows and the low-load diagnostic toggle only.
            runOnUiThread { developerMode = true }
            waitForIdle()
            onNodeWithTag("capability-FOCUS_LOCAL").assertIsDisplayed()
            onNodeWithTag("capability-FOCUS_NPU").assertIsDisplayed()
            onAllNodesWithText("NPU is not part of DirectML", substring = true).assertCountEquals(0)
            onAllNodesWithText("Focus host is turned off", substring = true).assertCountEquals(0)
            onAllNodesWithText("Щадящий режим (разработка)").assertCountEquals(1)
            onAllNodesWithText("Режим фокуса").assertCountEquals(0)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun eqReadyOnlyAndBassEditKeepsNineBands() = runDesktopComposeUiTest(width = 900, height = 2400) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var eqState by mutableStateOf<FeatureState>(FeatureState.Unknown)
            var capabilities by mutableStateOf<CapabilitySnapshot?>(
                CapabilitySnapshot(
                    mapOf(
                        FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                        FeatureKey.EQUALIZER to FeatureState.Unknown,
                    ),
                ),
            )
            var callbackEnabled by mutableStateOf(true)
            var profile by mutableStateOf(EqProfile.preset(EqPresets.BASS))
            val calls = mutableListOf<EqProfile>()
            var retries = 0
            var audio by mutableStateOf(
                DesktopAudioUi(
                    eqProfile = profile,
                    onEqProfileChange = { next ->
                        calls.add(next)
                        profile = next
                    },
                    onRetryEq = { retries++ },
                ),
            )
            fun rebuildAudio(cb: Boolean = callbackEnabled) {
                audio = audio.copy(
                    eqProfile = profile,
                    onEqProfileChange = if (cb) {
                        { next ->
                            calls.add(next)
                            profile = next
                        }
                    } else null,
                    onRetryEq = { retries++ },
                )
            }
            val chrome = ChromeState()
            setContent {
                SettingsParityTheme {
                    CompositionLocalProvider(
                        LocalChrome provides chrome,
                        LocalWindowLayout provides WindowLayout.EXPANDED,
                        LocalUriHandler provides object : UriHandler {
                            override fun openUri(uri: String) = Unit
                        },
                    ) {
                        SettingsPage(
                            theme = "dark",
                            onTheme = {},
                            quality = Quality.AUTO,
                            onQuality = {},
                            version = "test",
                            developerMode = false,
                            onDeveloperMode = {},
                            tab = SettingsTab.PLAYBACK,
                            onTab = {},
                            capabilities = capabilities,
                            desktop = settingsBindings(audio = audio),
                        )
                    }
                }
            }
            waitForIdle()

            val notReady = listOf(
                FeatureState.Unknown,
                FeatureState.Probing,
                FeatureState.Unavailable(ReasonCode.PROBE_FAILED, "probe broke"),
                FeatureState.Degraded(ReasonCode.FALLBACK_ACTIVE, "fallback only"),
            )
            // Four non-ready states never show sliders; each keeps the tagged status row and explicit retry.
            notReady.forEachIndexed { index, state ->
                runOnUiThread {
                    eqState = state
                    capabilities = CapabilitySnapshot(
                        mapOf(
                            FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                            FeatureKey.EQUALIZER to state,
                        ),
                    )
                }
                waitForIdle()
                onNodeWithTag("capability-EQUALIZER").assertExists()
                onAllNodesWithTag("eq-band-0").assertCountEquals(0)
                onNodeWithText("Повторить проверку").assertExists().performClick()
                waitForIdle()
                assertEquals(index + 1, retries)
            }

            // Ready but without a callback is still status-only (no dead sliders).
            runOnUiThread {
                eqState = FeatureState.Ready("xcore-fir-4096")
                capabilities = CapabilitySnapshot(
                    mapOf(
                        FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                        FeatureKey.EQUALIZER to eqState,
                    ),
                )
                callbackEnabled = false
                rebuildAudio(cb = false)
            }
            waitForIdle()
            onNodeWithTag("capability-EQUALIZER").assertExists()
            onAllNodesWithTag("eq-band-0").assertCountEquals(0)

            // A Ready state without a snapshot is also not enough for sliders.
            runOnUiThread { capabilities = null }
            waitForIdle()
            onNodeWithTag("capability-EQUALIZER").assertExists()
            onAllNodesWithTag("eq-band-0").assertCountEquals(0)

            // Ready + snapshot + callback + working engine: seven presets, separate Custom, ten bands.
            runOnUiThread {
                capabilities = CapabilitySnapshot(
                    mapOf(
                        FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                        FeatureKey.EQUALIZER to FeatureState.Ready("xcore-fir-4096"),
                    ),
                )
                callbackEnabled = true
                profile = EqProfile.preset(EqPresets.BASS)
                rebuildAudio(cb = true)
            }
            waitForIdle()
            EqPresets.all.forEach { preset ->
                onNodeWithText(preset.title(true)).assertExists()
            }
            onNodeWithText("Свой").assertExists()
            assertEquals(8, EqPresets.all.size + 1)
            for (i in 0 until 10) onNodeWithTag("eq-band-$i").assertExists()

            // First move while Bass is active keeps the other nine bands of the preset.
            runOnUiThread { calls.clear() }
            onNodeWithTag("eq-band-0").performSemanticsAction(SemanticsActions.SetProgress) { it(7f) }
            waitForIdle()
            assertTrue(calls.isNotEmpty())
            val edited = calls.last()
            assertEquals(EqPresets.CUSTOM, edited.effectivePresetId)
            val bass = EqPresets.bass.gains
            assertEquals(7.0, edited.gainsDb[0])
            assertEquals(bass.drop(1), edited.gainsDb.drop(1))
            assertEquals(bass.drop(1), edited.customGains.drop(1))

            // Reset goes to Flat but keeps the remembered Custom curve.
            calls.clear()
            onNodeWithTag("eq-reset").performClick()
            waitForIdle()
            val flat = calls.last()
            assertEquals(EqPresets.FLAT, flat.effectivePresetId)
            assertTrue(flat.isFlat)
            assertEquals(edited.gainsDb, flat.withPreset(EqPresets.CUSTOM).gainsDb)

            // Switching back to Custom restores the full edited curve.
            calls.clear()
            onNodeWithText("Свой").performClick()
            waitForIdle()
            val custom = calls.last()
            assertEquals(EqPresets.CUSTOM, custom.effectivePresetId)
            assertEquals(edited.gainsDb, custom.gainsDb)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun deviceRefreshRunsWhenEngineBecomesReady() = runDesktopComposeUiTest(width = 900, height = 1400) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var refreshCalls = 0
            var audio by mutableStateOf(
                DesktopAudioUi(
                    outputDevices = listOf(AudioOutputDevice("dev-1", "Speakers", isDefault = false)),
                    onRefreshDevices = { refreshCalls++ },
                ),
            )
            var capabilities by mutableStateOf(
                CapabilitySnapshot(mapOf(FeatureKey.AUDIO_ENGINE to FeatureState.Probing)),
            )
            setContent {
                SettingsParityTheme {
                    Box(Modifier.fillMaxSize()) {
                        DesktopPlaybackControls(audio = audio, capabilities = capabilities, developerMode = true)
                    }
                }
            }
            waitForIdle()

            // Probing on entry: no device refresh yet, only the engine status is shown.
            assertEquals(0, refreshCalls)
            onNodeWithTag("capability-AUDIO_ENGINE").assertExists()
            onAllNodesWithTag("desktop-device").assertCountEquals(0)

            // AUDIO_ENGINE becomes Ready: the pending initial refresh fires exactly once.
            runOnUiThread {
                capabilities = CapabilitySnapshot(
                    mapOf(
                        FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                        FeatureKey.EQUALIZER to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING),
                    ),
                )
            }
            waitForIdle()
            assertEquals(1, refreshCalls)
            onAllNodesWithTag("desktop-device").assertCountEquals(2)

            // Recomposition after devices arrive must not re-issue the tab-entry refresh.
            runOnUiThread { audio = audio.copy(deviceNotice = "device notice") }
            waitForIdle()
            assertEquals(1, refreshCalls)
            onNodeWithText("device notice").assertIsDisplayed()

            // Explicit refresh still works.
            onNodeWithTag("desktop-device-refresh").performClick()
            waitForIdle()
            assertEquals(2, refreshCalls)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun eqDragIgnoresStaleProfileAndNoOpKeepsPreset() = runDesktopComposeUiTest(width = 900, height = 2400) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val calls = mutableListOf<EqProfile>()
            var audio by mutableStateOf(
                DesktopAudioUi(
                    eqProfile = EqProfile.preset(EqPresets.BASS),
                    onEqProfileChange = { next -> calls.add(next) },
                ),
            )
            val capabilities = CapabilitySnapshot(
                mapOf(
                    FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                    FeatureKey.EQUALIZER to FeatureState.Ready("xcore-fir-4096"),
                ),
            )
            setContent {
                SettingsParityTheme {
                    Box(Modifier.fillMaxSize()) {
                        DesktopPlaybackControls(audio = audio, capabilities = capabilities)
                    }
                }
            }
            waitForIdle()
            fun progress(): Float =
                onNodeWithTag("eq-band-0").fetchSemanticsNode()
                    .config[SemanticsProperties.ProgressBarRangeInfo].current

            assertEquals(6.0f, progress(), 0.001f)

            // Contact at the already-current stepped value must not emit a change (preset stays Bass).
            onNodeWithTag("eq-band-0").performSemanticsAction(SemanticsActions.SetProgress) { it(6f) }
            waitForIdle()
            assertTrue(calls.isEmpty(), "no-op slider contact must not turn the preset into Custom")
            assertEquals(6.0f, progress(), 0.001f)

            // Drag while the host coalesces (120 ms): a stale external profile must not pull the thumb back.
            val slider = onNodeWithTag("eq-band-0")
            slider.performMouseInput {
                moveTo(center)
                press(MouseButton.Primary)
                moveTo(Offset(center.x, center.y - 50f))
            }
            waitForIdle()
            assertTrue(calls.isNotEmpty(), "drag must report profile changes")
            val dragged = calls.last()
            assertEquals(EqPresets.CUSTOM, dragged.effectivePresetId)
            val draggedGain = dragged.gainsDb[0]
            assertTrue(draggedGain > 0.0 && draggedGain != 6.0, "dragged gain was $draggedGain")
            // Only band 0 changed; the other nine bands still come from the active Bass preset.
            assertEquals(EqPresets.bass.gains.drop(1), dragged.gainsDb.drop(1))
            assertEquals(draggedGain.toFloat(), progress(), 0.06f)

            // Host still emits the previous profile while the drag is in progress.
            runOnUiThread { audio = audio.copy(eqProfile = EqProfile.preset(EqPresets.BASS)) }
            waitForIdle()
            assertEquals(draggedGain.toFloat(), progress(), 0.06f)

            // Releasing ends the drag; the stale profile still must not revert the draft before the host echo.
            slider.performMouseInput { release(MouseButton.Primary) }
            waitForIdle()
            assertEquals(draggedGain.toFloat(), progress(), 0.06f)

            // Host echoes the coalesced profile: draft and host converge without a jump.
            runOnUiThread { audio = audio.copy(eqProfile = dragged) }
            waitForIdle()
            assertEquals(draggedGain.toFloat(), progress(), 0.06f)

            // A later external change (e.g. a Connect command) is accepted once no local write is pending.
            runOnUiThread { audio = audio.copy(eqProfile = EqProfile.preset(EqPresets.FLAT)) }
            waitForIdle()
            assertEquals(0f, progress(), 0.001f)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun settingsApplyQualityOnceWithoutStartupWrite() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient().apply { close() }
        val player = Player(InnerTube(http), http, SettingsTestEngine())
        try {
            val prefs = SettingsPrefs(
                mutableMapOf(
                    "ui.settings_tab" to "PLAYBACK",
                    "audio.quality" to "HIGH",
                ),
            )
            var quality by mutableStateOf(Quality.LOW)
            val calls = mutableListOf<Quality>()
            var accountLoading by mutableStateOf(false)
            setContent {
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = prefs,
                    version = "0.3.test",
                    initialPage = Page.SETTINGS,
                    desktop = DesktopUiBindings(
                        audio = DesktopAudioUi(),
                        account = DesktopAccountUi(loading = accountLoading),
                        hotkeys = null,
                        quality = quality,
                        onQualityChange = {
                            calls.add(it)
                            quality = it
                        },
                        onOpenExternalLink = {},
                        onThemeChanged = {},
                    ),
                )
            }
            waitForIdle()

            // No startup write from App/composition/Prefs: Player keeps its own default, prefs untouched.
            assertEquals(emptyList(), calls)
            assertEquals(Quality.AUTO, player.quality)
            assertEquals("HIGH", prefs.get("audio.quality"))

            onNodeWithText("Высокое").performClick()
            waitForIdle()
            assertEquals(listOf(Quality.HIGH), calls)
            assertEquals(Quality.AUTO, player.quality, "desktop UI must not write player.quality from App")
            assertEquals("HIGH", prefs.get("audio.quality"))

            // Unrelated recomposition and clicking the already selected segment issue no extra command.
            runOnUiThread { accountLoading = true }
            waitForIdle()
            runOnUiThread { accountLoading = false }
            waitForIdle()
            onNodeWithText("Высокое").performClick()
            waitForIdle()
            assertEquals(listOf(Quality.HIGH), calls)

            // A host-side quality change (e.g. incoming Connect command) only re-renders the selection.
            runOnUiThread { quality = Quality.AUTO }
            waitForIdle()
            assertEquals(listOf(Quality.HIGH), calls)

            onNodeWithText("Экономия").performClick()
            waitForIdle()
            assertEquals(listOf(Quality.HIGH, Quality.LOW), calls)
        } finally {
            kotlinx.coroutines.runBlocking { player.shutdown() }
            http.close()
            Lang.set(previous)
        }
    }
}

private class SettingsTestEngine : AudioEngine {
    override val version: String = "settings-test"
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

private class SettingsPrefs(initial: MutableMap<String, String> = mutableMapOf()) : Prefs {
    val values: MutableMap<String, String> = initial
    override fun get(key: String): String? = values[key]
    override fun put(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

private fun settingsKeys(): DesktopKeysUi = DesktopKeysUi(
    enabled = false,
    mediaKeys = false,
    bindings = mapOf(KeyActionUi.NEXT to "Ctrl+Alt+Right"),
    busy = false,
    failedCombos = emptyList(),
    keyName = { null },
    onEnabled = {},
    onMediaKeys = {},
    onBind = { _, _ -> },
    onReset = {},
)

private fun settingsBindings(
    audio: DesktopAudioUi = DesktopAudioUi(),
    account: DesktopAccountUi = DesktopAccountUi(),
    hotkeys: DesktopKeysUi? = null,
    quality: Quality = Quality.AUTO,
    onQualityChange: (Quality) -> Unit = {},
    focus: DesktopFocusUi? = null,
): DesktopUiBindings = DesktopUiBindings(
    audio = audio,
    account = account,
    hotkeys = hotkeys,
    quality = quality,
    onQualityChange = onQualityChange,
    onOpenExternalLink = {},
    onThemeChanged = {},
    focus = focus,
)

@Composable
private fun SettingsParityTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
