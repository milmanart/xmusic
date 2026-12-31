package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.MouseButton
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.DownloadState
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.OfflineFile
import win.milmanart.xmusic.player.SaveIssue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopDownloadControlsTest {
    private val mib = 1_048_576L

    private class FakeDownloads(initial: DownloadState) : Downloads {
        val mutable = MutableStateFlow(initial)
        override val state: StateFlow<DownloadState> get() = mutable
        val maxBytesCalls = mutableListOf<Long>()
        val smartCalls = mutableListOf<Boolean>()
        val removed = mutableListOf<String>()
        var refreshCalls = 0
        var autoApplyMaxBytes = true

        override fun refreshStorage() { refreshCalls++ }
        override fun smart(enabled: Boolean) {
            smartCalls.add(enabled)
            mutable.value = mutable.value.copy(smart = enabled)
        }
        override fun setMaxBytes(bytes: Long) {
            maxBytesCalls.add(bytes)
            if (autoApplyMaxBytes) mutable.value = mutable.value.copy(maxBytes = bytes)
        }
        override fun save(songs: List<Song>, group: String, title: String) = Unit
        override fun remove(id: String) { removed.add(id) }
        override fun heard(song: Song) = Unit
        override fun heard(song: Song, allowNetwork: Boolean) = Unit
        override fun open(id: String): OfflineFile? = null
    }

    private fun newFake(
        maxBytes: Long = 500L * 1_048_576L,
        smart: Boolean = true,
        availableBytes: Long = 10L * 1024L * 1_048_576L,
    ) = FakeDownloads(
        DownloadState(
            smart = smart,
            maxBytes = maxBytes,
            availableBytes = availableBytes,
            smartBytes = 40L * 1_048_576L,
            manualBytes = 80L * 1_048_576L,
            manualCount = 2,
        ),
    )

    @Test
    fun presetsExactBoundsAndDisplayedValues() {
        assertEquals(500, DESKTOP_DEFAULT_SMART_MIB)
        assertEquals(listOf(500, 1024, 2048, 5120), DESKTOP_SMART_PRESETS_MIB)
        assertEquals(100, clampSmartTargetMiB(1))
        assertEquals(100, clampSmartTargetMiB(100))
        assertEquals(500, clampSmartTargetMiB(500))
        assertEquals(10240, clampSmartTargetMiB(10240))
        assertEquals(10240, clampSmartTargetMiB(99999))
        assertEquals(100L * mib, smartTargetBytes(1))
        assertEquals(524_288_000L, smartTargetBytes(500))
        assertEquals(1_073_741_824L, smartTargetBytes(1024))
        assertEquals(2_147_483_648L, smartTargetBytes(2048))
        assertEquals(5_368_709_120L, smartTargetBytes(5120))
        assertEquals(100, smartTargetMiB(1L))
        assertEquals(500, smartTargetMiB(500L * mib))
        assertEquals(10240, smartTargetMiB(99_999L * mib))

        val previous = Lang.current
        Lang.set("ru")
        try {
            assertEquals("500 МиБ", smartTargetLabel(500))
            assertEquals("1 ГиБ", smartTargetLabel(1024))
            assertEquals("10 ГиБ", smartTargetLabel(10240))
            runDesktopComposeUiTest(width = 900, height = 1400) {
                val fake = newFake()
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = null)
                        }
                    }
                }
                waitForIdle()
                assertEquals(1, fake.refreshCalls)
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")
                onNodeWithText("Ручные загрузки ограничены только свободным местом на диске и никогда не удаляются умной очисткой.")
                    .assertExists()
                onNodeWithText("Лимит умных загрузок").assertExists()

                onNodeWithTag("smart-preset-1024").performClick()
                waitForIdle()
                assertEquals(listOf(1_073_741_824L), fake.maxBytesCalls)
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("1 ГиБ")

                onNodeWithTag("smart-preset-2048").performClick()
                waitForIdle()
                assertEquals(2_147_483_648L, fake.maxBytesCalls.last())
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("2 ГиБ")

                onNodeWithTag("smart-preset-5120").performClick()
                waitForIdle()
                assertEquals(5_368_709_120L, fake.maxBytesCalls.last())
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("5 ГиБ")

                // Clicking the already-active preset is a no-op (no feedback write).
                val callsBefore = fake.maxBytesCalls.size
                onNodeWithTag("smart-preset-5120").performClick()
                waitForIdle()
                assertEquals(callsBefore, fake.maxBytesCalls.size)

                onNodeWithTag("smart-preset-500").performClick()
                waitForIdle()
                assertEquals(524_288_000L, fake.maxBytesCalls.last())
                assertEquals(4, fake.maxBytesCalls.size)
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")

                // Out-of-range external values are clamped for display.
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 1L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("100 МиБ")
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 99_999L * mib)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("10 ГиБ")
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun sliderPreviewDoesNotCommitUntilReleaseAndCommitsOnce() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1400) {
                val fake = newFake()
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = null)
                        }
                    }
                }
                waitForIdle()
                val slider = onNodeWithTag("desktop-smart-target")
                slider.performMouseInput {
                    moveTo(center)
                    press(MouseButton.Primary)
                    moveTo(Offset(center.x + 120f, center.y))
                }
                waitForIdle()
                assertTrue(fake.maxBytesCalls.isEmpty(), "dragging must not call setMaxBytes")
                val preview = onNodeWithTag("desktop-smart-target-value")
                    .fetchSemanticsNode().config[SemanticsProperties.Text]
                    .joinToString("") { it.text }
                assertTrue(preview != "500 МиБ", "preview should track the dragged value: $preview")

                slider.performMouseInput { release(MouseButton.Primary) }
                waitForIdle()
                assertEquals(1, fake.maxBytesCalls.size, "one release commits exactly once")
                val committed = fake.maxBytesCalls.single()
                assertTrue(committed in 100L * mib..10240L * mib, "committed target out of bounds: $committed")
                assertEquals(0L, committed % mib, "slider commits exact MiB values")
                assertEquals(committed, fake.mutable.value.maxBytes)
                onNodeWithTag("desktop-smart-target-value")
                    .assertTextEquals(smartTargetLabel(smartTargetMiB(committed)))
                waitForIdle()
                assertEquals(1, fake.maxBytesCalls.size, "recomposition must not re-commit")
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun sliderReconcilesDelayedRejectedAndSupersededWrites() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1400) {
                val fake = newFake()
                fake.autoApplyMaxBytes = false
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = null)
                        }
                    }
                }
                waitForIdle()
                val slider = onNodeWithTag("desktop-smart-target")

                // Delayed write: UI reconciles to authoritative state until the host accepts the value.
                slider.performSemanticsAction(SemanticsActions.SetProgress) { it(1024f) }
                waitForIdle()
                assertEquals(listOf(1_073_741_824L), fake.maxBytesCalls)
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 1_073_741_824L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("1 ГиБ")

                // Rejected write: authoritative state never changes; no uncommitted value remains stuck.
                slider.performSemanticsAction(SemanticsActions.SetProgress) { it(2048f) }
                waitForIdle()
                assertEquals(2, fake.maxBytesCalls.size)
                assertEquals(2_147_483_648L, fake.maxBytesCalls.last())
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("1 ГиБ")

                // Superseded/delayed writes reconcile through every authoritative update to the final value.
                slider.performSemanticsAction(SemanticsActions.SetProgress) { it(5120f) }
                waitForIdle()
                assertEquals(3, fake.maxBytesCalls.size)
                assertEquals(5_368_709_120L, fake.maxBytesCalls.last())
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 2_147_483_648L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("2 ГиБ")
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 5_368_709_120L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("5 ГиБ")

                // Later external changes are never blocked by an old pending commit.
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 500L * mib)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun rapidReversalSupersedesPendingRequestInsteadOfSuppressingCommittedSelection() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1400) {
                val fake = newFake()
                fake.autoApplyMaxBytes = false
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = null)
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("smart-preset-1024").performClick()
                waitForIdle()
                assertEquals(listOf(1_073_741_824L), fake.maxBytesCalls)
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")

                // Immediately returning to the still-committed 500 MiB is a reversal, not a no-op: it must
                // supersede the delayed 1024 MiB request.
                onNodeWithTag("smart-preset-500").performClick()
                waitForIdle()
                assertEquals(listOf(1_073_741_824L, 524_288_000L), fake.maxBytesCalls)

                // Even if the delayed 1024 write lands first, the explicit later 500 write reconciles the UI.
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 1_073_741_824L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("1 ГиБ")
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 524_288_000L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")

                // With no pending request, clicking the committed preset stays a true no-op.
                val callsBefore = fake.maxBytesCalls.size
                onNodeWithTag("smart-preset-500").performClick()
                waitForIdle()
                assertEquals(callsBefore, fake.maxBytesCalls.size)
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun pendingBudgetReversalSurvivesLeavingAndReopeningDownloadsTab() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1800) {
                val fake = newFake()
                fake.autoApplyMaxBytes = false
                var tab by mutableStateOf(SettingsTab.DOWNLOADS)
                setContent {
                    DownloadTestTheme {
                        CompositionLocalProvider(
                            LocalChrome provides ChromeState(),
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
                                onTab = { tab = it },
                                downloads = fake,
                                capabilities = null,
                                desktop = DesktopUiBindings(
                                    audio = DesktopAudioUi(),
                                    account = DesktopAccountUi(),
                                    hotkeys = null,
                                    quality = Quality.AUTO,
                                    onQualityChange = {},
                                    onOpenExternalLink = {},
                                    onThemeChanged = {},
                                    folder = null,
                                ),
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("smart-preset-1024").performClick()
                waitForIdle()
                assertEquals(listOf(1_073_741_824L), fake.maxBytesCalls)
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")

                // Leave and reopen the Downloads tab while the 1024 MiB write is still delayed.
                runOnUiThread { tab = SettingsTab.GENERAL }
                waitForIdle()
                runOnUiThread { tab = SettingsTab.DOWNLOADS }
                waitForIdle()

                // Clicking the still-committed 500 MiB must be a reversal that supersedes the retained 1024 write.
                onNodeWithTag("smart-preset-500").performClick()
                waitForIdle()
                assertEquals(
                    listOf(1_073_741_824L, 524_288_000L),
                    fake.maxBytesCalls,
                    "reopening the tab must retain the pending 1024 request so the 500 reversal is not suppressed",
                )
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 1_073_741_824L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("1 ГиБ")
                fake.mutable.value = fake.mutable.value.copy(maxBytes = 524_288_000L)
                waitForIdle()
                onNodeWithTag("desktop-smart-target-value").assertTextEquals("500 МиБ")
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun smartToggleWiresDownloadsAndManualCopyIsExplicit() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1400) {
                val fake = newFake(smart = false)
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = null)
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Ручные загрузки ограничены только свободным местом на диске и никогда не удаляются умной очисткой.")
                    .assertExists()
                onNodeWithText("Умное").performClick()
                waitForIdle()
                assertEquals(listOf(true), fake.smartCalls)
                onNodeWithText("Вручную").performClick()
                waitForIdle()
                assertEquals(listOf(true, false), fake.smartCalls)
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun folderControlsShowStatusesNoticesAndWireActions() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            assertEquals("Файл не найден", folderIssueLabel(SaveIssue.NO_MATCH))
            assertEquals("Несколько совпадений", folderIssueLabel(SaveIssue.AMBIGUOUS))
            assertEquals("Недостаточно места", folderIssueLabel(SaveIssue.SPACE))
            assertEquals("Ошибка чтения или записи", folderIssueLabel(SaveIssue.IO))
            assertEquals("Ошибка сети", folderIssueLabel(SaveIssue.NETWORK))
            runDesktopComposeUiTest(width = 900, height = 1800) {
                var chooseCalls = 0
                var clearCalls = 0
                var rescanCalls = 0
                val fallbackCalls = mutableListOf<Boolean>()
                var folder by mutableStateOf(
                    DesktopFolderActions(
                        choose = { chooseCalls++ },
                        clear = { clearCalls++ },
                        rescan = { rescanCalls++ },
                        setNetworkFallback = { fallbackCalls.add(it) },
                    ),
                )
                val fake = newFake()
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = folder)
                        }
                    }
                }
                waitForIdle()

                // NONE: no configured folder, clear/rescan disabled, fallback hidden.
                onNodeWithTag("desktop-folder-name").assertTextEquals("Папка не выбрана")
                onNodeWithTag("desktop-folder-status").assertTextEquals("Папка не выбрана")
                onNodeWithText("Выбрать папку").assertExists()
                onNodeWithTag("desktop-folder-choose").assertIsEnabled()
                onNodeWithTag("desktop-folder-clear").assertIsNotEnabled()
                onNodeWithTag("desktop-folder-rescan").assertIsNotEnabled()
                onNodeWithText("Скачивать из сети, если в папке нет подходящего файла").assertDoesNotExist()

                // SCANNING / READY.
                runOnUiThread { folder = folder.copy(name = "Музыка", status = FolderStatus.SCANNING) }
                waitForIdle()
                onNodeWithTag("desktop-folder-name").assertTextEquals("Музыка")
                onNodeWithTag("desktop-folder-status").assertTextEquals("Поиск файлов…")
                onNodeWithTag("desktop-folder-rescan").assertIsNotEnabled()

                runOnUiThread { folder = folder.copy(status = FolderStatus.READY) }
                waitForIdle()
                onNodeWithTag("desktop-folder-status").assertTextEquals("Готово")
                onNodeWithText("Сменить папку").assertExists()
                onNodeWithTag("desktop-folder-choose").performClick()
                onNodeWithTag("desktop-folder-clear").assertIsEnabled().performClick()
                onNodeWithTag("desktop-folder-rescan").assertIsEnabled().performClick()
                waitForIdle()
                assertEquals(1, chooseCalls)
                assertEquals(1, clearCalls)
                assertEquals(1, rescanCalls)

                // Explicit hybrid fallback toggle only for a configured root.
                onNodeWithText("Скачивать из сети, если в папке нет подходящего файла").assertExists()
                onNodeWithText("Вкл").performClick()
                waitForIdle()
                assertEquals(listOf(true), fallbackCalls)
                runOnUiThread { folder = folder.copy(networkFallback = true) }
                waitForIdle()
                onNodeWithText("Выкл").performClick()
                waitForIdle()
                assertEquals(listOf(true, false), fallbackCalls)

                // PARTIAL with an issue reason.
                runOnUiThread { folder = folder.copy(status = FolderStatus.PARTIAL, issue = SaveIssue.NO_MATCH) }
                waitForIdle()
                onNodeWithTag("desktop-folder-status").assertTextEquals("Поиск не завершён")
                onNodeWithText("Последняя ошибка: Файл не найден").assertExists()

                // UNAVAILABLE (unplugged/denied): rescan remains possible, copies notice is honest.
                runOnUiThread { folder = folder.copy(status = FolderStatus.UNAVAILABLE, issue = SaveIssue.IO) }
                waitForIdle()
                onNodeWithTag("desktop-folder-status").assertTextEquals("Папка недоступна")
                onNodeWithText(
                    "Папка недоступна: диск отключён или доступ запрещён. Уже сохранённые копии остаются доступны.",
                ).assertExists()
                onNodeWithTag("desktop-folder-rescan").assertIsEnabled()
                onNodeWithText("Скачивать из сети, если в папке нет подходящего файла").assertExists()

                // Session-only persistence failure is surfaced explicitly.
                runOnUiThread { folder = folder.copy(status = FolderStatus.READY, issue = null, sessionOnly = true) }
                waitForIdle()
                onNodeWithText("Папка используется только в этом сеансе: сохранить настройку не удалось.")
                    .assertExists()
                assertTrue(folder.name == "Музыка")
                onAllNodesWithText("/tmp", substring = true).assertCountEquals(0)

                // BLOCKED: requires explicit choose/clear; fallback and rescan are disabled/hidden.
                runOnUiThread {
                    folder = folder.copy(status = FolderStatus.BLOCKED, sessionOnly = false, name = "Музыка")
                }
                waitForIdle()
                onNodeWithTag("desktop-folder-status").assertTextEquals("Папка заблокирована")
                onNodeWithText(
                    "Сохранённая настройка папки повреждена или недоступна. Выберите папку заново или отключите её.",
                ).assertExists()
                onNodeWithTag("desktop-folder-rescan").assertIsNotEnabled()
                onNodeWithText("Скачивать из сети, если в папке нет подходящего файла").assertDoesNotExist()

                // English copy follows the live language.
                runOnUiThread {
                    Lang.set("en")
                    folder = folder.copy(status = FolderStatus.READY)
                }
                waitForIdle()
                onNodeWithTag("desktop-folder-status").assertTextEquals("Ready")
                onNodeWithText("Download from the network if no suitable file is found").assertExists()
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun delayedOnGrantStillAcceptsOffClickWhileEffectiveConsentIsFalse() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1800) {
                val fallbackCalls = mutableListOf<Boolean>()
                var folder by mutableStateOf(
                    DesktopFolderActions(
                        choose = {},
                        clear = {},
                        rescan = {},
                        setNetworkFallback = { fallbackCalls.add(it) },
                        name = "Музыка",
                        status = FolderStatus.READY,
                        networkFallback = false,
                        networkFallbackRequested = false,
                    ),
                )
                val fake = newFake()
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = folder)
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Вкл").performClick()
                waitForIdle()
                assertEquals(listOf(true), fallbackCalls)

                // Pending grant: requested is On, durable/effective consent is still Off.
                runOnUiThread {
                    folder = folder.copy(networkFallbackRequested = true, networkFallback = false)
                }
                waitForIdle()
                onNodeWithText("Выкл").performClick()
                waitForIdle()
                assertEquals(
                    listOf(true, false),
                    fallbackCalls,
                    "Off must be accepted against the requested pending grant, not compared to effective consent",
                )
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun rapidOnThenOffAgainstSameCompositionForwardsBothSelections() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1800) {
                val fallbackCalls = mutableListOf<Boolean>()
                var folder by mutableStateOf(
                    DesktopFolderActions(
                        choose = {},
                        clear = {},
                        rescan = {},
                        setNetworkFallback = { fallbackCalls.add(it) },
                        name = "Музыка",
                        status = FolderStatus.READY,
                        networkFallback = false,
                        networkFallbackRequested = false,
                    ),
                )
                val fake = newFake()
                setContent {
                    DownloadTestTheme {
                        Box(Modifier.fillMaxSize()) {
                            DesktopDownloadSettings(fake, folder = folder)
                        }
                    }
                }
                waitForIdle()
                // Both clicks happen before any recomposition/state publication from the first click.
                onNodeWithText("Вкл").performClick()
                onNodeWithText("Выкл").performClick()
                waitForIdle()
                assertEquals(
                    listOf(true, false),
                    fallbackCalls,
                    "Off must be forwarded even while the composed requested state is still false",
                )
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun nullDesktopKeepsLegacyWholeGbSettings() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1600) {
                val fake = newFake()
                setContent {
                    DownloadTestTheme {
                        CompositionLocalProvider(
                            LocalChrome provides ChromeState(),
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
                                tab = SettingsTab.DOWNLOADS,
                                onTab = {},
                                downloads = fake,
                                capabilities = null,
                                desktop = null,
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Лимит памяти").assertExists()
                onNodeWithText("Лимит умных загрузок").assertDoesNotExist()
                onNodeWithText("Папка музыки").assertDoesNotExist()
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun desktopSettingsUseNewControlsAndFolderSection() {
        val previous = Lang.current
        Lang.set("ru")
        try {
            runDesktopComposeUiTest(width = 900, height = 1800) {
                val fake = newFake()
                setContent {
                    DownloadTestTheme {
                        CompositionLocalProvider(
                            LocalChrome provides ChromeState(),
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
                                tab = SettingsTab.DOWNLOADS,
                                onTab = {},
                                downloads = fake,
                                capabilities = null,
                                desktop = DesktopUiBindings(
                                    audio = DesktopAudioUi(),
                                    account = DesktopAccountUi(),
                                    hotkeys = null,
                                    quality = Quality.AUTO,
                                    onQualityChange = {},
                                    onOpenExternalLink = {},
                                    onThemeChanged = {},
                                    folder = DesktopFolderActions(
                                        choose = {},
                                        clear = {},
                                        rescan = {},
                                        setNetworkFallback = {},
                                        name = "Музыка",
                                        status = FolderStatus.READY,
                                    ),
                                ),
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Лимит умных загрузок").assertExists()
                onNodeWithText("Лимит памяти").assertDoesNotExist()
                onNodeWithText("Папка музыки").assertExists()
                onNodeWithTag("desktop-folder-name").assertTextEquals("Музыка")
                onAllNodesWithTag("offline-unavailable").assertCountEquals(0)
            }
        } finally {
            Lang.set(previous)
        }
    }
}

@Composable
private fun DownloadTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
