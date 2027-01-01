package win.milmanart.xmusic.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.ui.LocalShortcutState
import win.milmanart.xmusic.ui.PersonalizationSettingsCard
import win.milmanart.xmusic.ui.ShortcutState
import win.milmanart.xmusic.ui.XTheme
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopSettingsCardTest {
    private class NullEngine : AudioEngine {
        override val version: String = "null-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    private fun withLang(lang: String, block: () -> Unit) {
        val prev = Lang.current
        try {
            Lang.set(lang)
            block()
        } finally {
            Lang.set(prev)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun technicalConnectTrayAndCapabilitySettingsAreHiddenInNormalUi() {
        val dir = Files.createTempDirectory("xmusic-settings-card-test-")
        val graph = DesktopGraph.create(
            profileDir = dir,
            audioEngineFactory = { NullEngine() },
            connectConfig = DesktopConnectConfig.Disabled,
        )
        try {
            withLang("ru") {
                runDesktopComposeUiTest(width = 900, height = 760) {
                    setContent {
                        XTheme("dark") {
                            CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                                DesktopSettingsCard(graph, developerMode = false)
                            }
                        }
                    }
                    waitForIdle()
                    // Technical broker/tray/capability controls are hidden from the normal user UI.
                    onNodeWithTag("desktop-connect-url").assertDoesNotExist()
                    onNodeWithTag("desktop-connect-override").assertDoesNotExist()
                    onNodeWithTag("desktop-capability-CONNECT_SYNC").assertDoesNotExist()
                    onNodeWithTag("desktop-capability-SYSTEM_TRAY").assertDoesNotExist()
                    onNodeWithTag("desktop-capability-GLOBAL_HOTKEYS").assertDoesNotExist()
                    onNodeWithTag("desktop-capability-MEDIA_SESSION").assertDoesNotExist()
                    onNodeWithTag("desktop-capability-SLEEP_INHIBIT").assertDoesNotExist()
                    onNodeWithText("Компьютер (режим разработчика)").assertDoesNotExist()
                    onNodeWithText("Адрес брокера Connect (wss://; изменения применяются после перезапуска)").assertDoesNotExist()
                    onNodeWithText("Сворачивать в трей при закрытии").assertDoesNotExist()
                    onNodeWithText("Окно скрывается, музыка продолжает играть").assertDoesNotExist()
                    onNodeWithText("Медиасессия ОС (SMTC)").assertDoesNotExist()
                    onNodeWithText("Удержание сна при воспроизведении").assertDoesNotExist()
                    onNodeWithText("Переменная окружения XMUSIC_CONNECT_URL задана и переопределяет адрес из профиля.").assertDoesNotExist()
                }
            }
        } finally {
            graph.shutdownBlocking()
            deleteRecursively(dir)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun developerModeShowsBrokerOverrideAndCapabilityDiagnostics() {
        val dir = Files.createTempDirectory("xmusic-settings-card-dev-test-")
        val graph = DesktopGraph.create(
            profileDir = dir,
            audioEngineFactory = { NullEngine() },
            connectConfig = DesktopConnectConfig.Disabled,
        )
        try {
            withLang("ru") {
                val shortcuts = ShortcutState()
                runDesktopComposeUiTest(width = 900, height = 900) {
                    setContent {
                        XTheme("dark") {
                            CompositionLocalProvider(LocalShortcutState provides shortcuts) {
                                DesktopSettingsCard(graph, developerMode = true)
                            }
                        }
                    }
                    waitForIdle()
                    onNodeWithText("Компьютер (режим разработчика)").assertIsDisplayed()
                    onNodeWithTag("desktop-capability-CONNECT_SYNC").assertExists()
                    onNodeWithTag("desktop-capability-MEDIA_SESSION").assertExists()
                    onNodeWithTag("desktop-capability-SLEEP_INHIBIT").assertExists()
                    onNodeWithTag("desktop-connect-url").assertExists()
                    // The field still suppresses window shortcuts while typing.
                    assertFalse(shortcuts.textInputFocused)
                    onNodeWithTag("desktop-connect-url").performClick()
                    waitForIdle()
                    assertTrue(shortcuts.textInputFocused)
                    onNodeWithTag("desktop-connect-url").performTextInput("wss://example.test/v1/ws")
                    waitForIdle()
                    assertTrue(shortcuts.textInputFocused)
                    // Close-to-tray is automatic now, so even developer diagnostics expose no toggle.
                    onNodeWithText("Сворачивать в трей при закрытии").assertDoesNotExist()
                }
            }
        } finally {
            graph.shutdownBlocking()
            deleteRecursively(dir)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun historyCardUsesCommittedStateAndShowsOfflineEraseWhileOff() {
        withLang("ru") {
            val toggles = ArrayList<Boolean>()
            var erases = 0
            val waitingText = "На устройстве удалено. Ожидается подтверждение сервера"
            var committed by mutableStateOf(false)
            runDesktopComposeUiTest(width = 900, height = 900) {
                setContent {
                    XTheme("dark") {
                        CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                            PersonalizationSettingsCard(
                                historyEnabled = committed,
                                onHistoryToggle = { on ->
                                    // The card itself never flips committed state optimistically.
                                    toggles += on
                                },
                                onEraseHistory = { erases++ },
                                onExportBackup = {},
                                onImportBackup = {},
                                onExportActionLog = {},
                                statusText = null,
                                storageAvailable = true,
                                eraseDetail = waitingText,
                            )
                        }
                    }
                }
                waitForIdle()
                // Deletion status stays visible even while history is off.
                onNodeWithText(waitingText).assertIsDisplayed()
                onNodeWithText("Выкл").assertExists()
                onNodeWithText("Вкл").assertExists()
                // Clicking On only invokes the callback; committed state remains Off until publication.
                onNodeWithText("Вкл").performClick()
                waitForIdle()
                assertEquals(listOf(true), toggles)
                assertFalse(committed, "card must not optimistically change committed state")
                onNodeWithText(waitingText).assertIsDisplayed()
                // Export/import/action log actions are present and go through callbacks.
                onNodeWithText("Экспорт копии").assertExists()
                onNodeWithText("Восстановить").assertExists()
                onNodeWithText("Экспорт логов (JSONL)").assertExists()
                // Desktop confirmation explains account mood preferences and this device's uploaded diagnostics.
                onNodeWithText("Очистить историю").performClick()
                waitForIdle()
                onNodeWithText("Очистить историю?").assertExists()
                onNodeWithText(
                    "Все локальные события, оценки, обучающие примеры и веса теневой модели будут удалены. " +
                        "Предпочтения настроений в привязанном аккаунте Connect и загруженная с этого устройства " +
                        "диагностика также будут удалены.",
                ).assertExists()
                onNodeWithText("Очистить").performClick()
                waitForIdle()
                assertEquals(1, erases)
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun storageFailureHidesMutatingActions() {
        withLang("ru") {
            val failed = DesktopHistoryStatus(persistent = false, enabled = false, failed = true)
            val ruCard = desktopPersonalizationCard(failed, null, null, null, ru = true)
            val enCard = desktopPersonalizationCard(failed, null, null, null, ru = false)
            assertFalse(ruCard.storageAvailable)
            assertEquals("Хранилище истории недоступно", ruCard.statusText)
            assertNull(ruCard.eraseDetail)
            assertFalse(enCard.storageAvailable)
            assertEquals("History storage unavailable", enCard.statusText)
            assertNull(enCard.eraseDetail)

            val toggles = ArrayList<Boolean>()
            var erases = 0
            var exports = 0
            var imports = 0
            var logs = 0
            var statusText by mutableStateOf(ruCard.statusText)
            runDesktopComposeUiTest(width = 900, height = 760) {
                setContent {
                    XTheme("dark") {
                        CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                            PersonalizationSettingsCard(
                                historyEnabled = false,
                                onHistoryToggle = { toggles += it },
                                onEraseHistory = { erases++ },
                                onExportBackup = { exports++ },
                                onImportBackup = { imports++ },
                                onExportActionLog = { logs++ },
                                statusText = statusText,
                                storageAvailable = false,
                                eraseDetail = null,
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Хранилище истории недоступно").assertIsDisplayed()
                // Reason only: no history switch, erase, import/export, action log or dialog trigger.
                onNodeWithText("Очистить историю").assertDoesNotExist()
                onNodeWithText("Экспорт копии").assertDoesNotExist()
                onNodeWithText("Восстановить").assertDoesNotExist()
                onNodeWithText("Экспорт логов (JSONL)").assertDoesNotExist()
                onNodeWithText("Вкл").assertDoesNotExist()
                onNodeWithText("Выкл").assertDoesNotExist()
                assertEquals(0, erases + exports + imports + logs)
                assertTrue(toggles.isEmpty())
                // The reason text localizes when the language changes.
                statusText = enCard.statusText
                waitForIdle()
                onNodeWithText("History storage unavailable").assertIsDisplayed()
                onNodeWithText("Erase history").assertDoesNotExist()
                onNodeWithText("Export backup").assertDoesNotExist()
            }
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun onlyMatchingConfirmationShowsServerSuccess() {
        Lang.set("ru")
        val base = DesktopHistoryStatus(persistent = true, enabled = false, generation = 6L)
        // Waiting for server: pending true, no confirmation yet.
        val pendingRu = desktopPersonalizationCard(
            base.copy(pending = true),
            confirmedErase = null,
            observedPendingGeneration = 6L,
            locallyErasedGeneration = 6L,
            ru = true,
        )
        assertEquals(listOf("На устройстве удалено. Ожидается подтверждение сервера"), pendingRu.eraseLines)
        assertFalse(pendingRu.eraseLines.any { it.contains("Сервер подтвердил") })

        // Cleanup incomplete takes priority over local-only success.
        val cleanupRu = desktopPersonalizationCard(
            base.copy(cleanupPending = true),
            confirmedErase = null,
            observedPendingGeneration = null,
            locallyErasedGeneration = 6L,
            ru = true,
        )
        assertEquals(listOf("Локальная очистка не завершена"), cleanupRu.eraseLines)
        assertFalse(cleanupRu.eraseLines.any { it.contains("История удалена") })

        // Local-only success.
        val localRu = desktopPersonalizationCard(
            base,
            confirmedErase = null,
            observedPendingGeneration = null,
            locallyErasedGeneration = 6L,
            ru = true,
        )
        assertEquals(listOf("История удалена на этом устройстве"), localRu.eraseLines)

        // Independent warning for a previous connection appends alongside pending/current outcome.
        val bothRu = desktopPersonalizationCard(
            base.copy(pending = true, pendingElsewhere = true),
            confirmedErase = null,
            observedPendingGeneration = 6L,
            locallyErasedGeneration = 6L,
            ru = true,
        )
        assertEquals(
            listOf(
                "На устройстве удалено. Ожидается подтверждение сервера",
                "Остался запрос на удаление для прежнего подключения",
            ),
            bothRu.eraseLines,
        )

        // Pending disappearing on a switch without a matching confirmed generation never shows server success.
        val switchedAway = desktopPersonalizationCard(
            base,
            confirmedErase = null,
            observedPendingGeneration = 6L,
            locallyErasedGeneration = null,
            ru = true,
        )
        assertTrue(switchedAway.eraseLines.isEmpty())
        val wrongGen = desktopPersonalizationCard(
            base,
            confirmedErase = 5L,
            observedPendingGeneration = 6L,
            locallyErasedGeneration = null,
            ru = true,
        )
        assertTrue(wrongGen.eraseLines.isEmpty())
        val untracked = desktopPersonalizationCard(
            base,
            confirmedErase = 6L,
            observedPendingGeneration = null,
            locallyErasedGeneration = null,
            ru = true,
        )
        assertTrue(untracked.eraseLines.isEmpty())
        // Tracked pending -> matching confirmed transition shows server confirmation only.
        val confirmedRu = desktopPersonalizationCard(
            base,
            confirmedErase = 6L,
            observedPendingGeneration = 6L,
            locallyErasedGeneration = 6L,
            ru = true,
        )
        assertEquals(listOf("Сервер подтвердил удаление"), confirmedRu.eraseLines)
        // English texts mirror every outcome.
        val confirmedEn = desktopPersonalizationCard(
            base,
            confirmedErase = 6L,
            observedPendingGeneration = 6L,
            locallyErasedGeneration = 6L,
            ru = false,
        )
        assertEquals(listOf("Server confirmed deletion"), confirmedEn.eraseLines)
        val pendingEn = desktopPersonalizationCard(
            base.copy(pending = true, pendingElsewhere = true),
            confirmedErase = null,
            observedPendingGeneration = 6L,
            locallyErasedGeneration = 6L,
            ru = false,
        )
        assertEquals(
            listOf(
                "Erased locally. Waiting for server confirmation",
                "A deletion request remains for a previous connection",
            ),
            pendingEn.eraseLines,
        )

        // Compose render: real RU/EN texts from the model plus callbacks.
        var exports = 0
        var imports = 0
        var logs = 0
        var erases = 0
        runDesktopComposeUiTest(width = 900, height = 900) {
            setContent {
                XTheme("dark") {
                    CompositionLocalProvider(LocalShortcutState provides ShortcutState()) {
                        val card = desktopPersonalizationCard(
                            base,
                            confirmedErase = 6L,
                            observedPendingGeneration = 6L,
                            locallyErasedGeneration = 6L,
                            ru = Lang.isRu,
                        )
                        PersonalizationSettingsCard(
                            historyEnabled = false,
                            onHistoryToggle = {},
                            onEraseHistory = { erases++ },
                            onExportBackup = { exports++ },
                            onImportBackup = { imports++ },
                            onExportActionLog = { logs++ },
                            statusText = card.statusText,
                            storageAvailable = card.storageAvailable,
                            eraseDetail = card.eraseDetail,
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithText("Сервер подтвердил удаление").assertIsDisplayed()
            onNodeWithText("Экспорт копии").performClick()
            onNodeWithText("Восстановить").performClick()
            onNodeWithText("Экспорт логов (JSONL)").performClick()
            waitForIdle()
            assertEquals(1, exports)
            assertEquals(1, imports)
            assertEquals(1, logs)
            assertEquals(0, erases)
            Lang.set("en")
            waitForIdle()
            onNodeWithText("Server confirmed deletion").assertIsDisplayed()
            onNodeWithText("Сервер подтвердил удаление").assertDoesNotExist()
            Lang.set("ru")
            waitForIdle()
        }
    }
}
