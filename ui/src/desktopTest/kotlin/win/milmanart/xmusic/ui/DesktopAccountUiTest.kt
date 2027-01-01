package win.milmanart.xmusic.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.innertube.InnerTube
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopAccountUiTest {

    @Test
    fun googleWorksWithoutYoutubeAndNeverAutolaunches() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val prefs = AccountPrefs()
        val connect = testConnectClient(http, prefs)
        val player = testPlayer()
        try {
            val googleCalls = mutableListOf<String?>()
            val youtubeSignInCalls = mutableListOf<Unit>()
            var youtubeCapability by mutableStateOf<FeatureState>(
                FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "disabled for test"),
            )
            var connectCapability by mutableStateOf<FeatureState>(FeatureState.Ready("connect"))
            val registry = CapabilityRegistry(
                mapOf(
                    FeatureKey.YOUTUBE_SIGN_IN to youtubeCapability,
                    FeatureKey.CONNECT_SYNC to connectCapability,
                ),
            )
            setContent {
                LaunchedEffect(youtubeCapability, connectCapability) {
                    registry.setAll(
                        mapOf(
                            FeatureKey.YOUTUBE_SIGN_IN to youtubeCapability,
                            FeatureKey.CONNECT_SYNC to connectCapability,
                        ),
                    )
                }
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = prefs,
                    version = "0.3.test",
                    connect = connect,
                    onGoogleSignIn = { nonce ->
                        googleCalls.add(nonce)
                        Result.failure(IllegalStateException("browser should not launch"))
                    },
                    onYouTubeSignIn = { youtubeSignInCalls.add(Unit) },
                    capabilities = registry,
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

            // Google Connect button exists although YOUTUBE_SIGN_IN is disabled and nothing was launched automatically.
            onNodeWithText("Войти в xMusic Connect через Google").assertIsDisplayed()
            assertEquals(emptyList(), googleCalls)
            assertEquals(emptyList(), youtubeSignInCalls)

            // Reconnect surfaces (temporarily offline / sign-in required) keep the same unlinked Google action.
            runOnUiThread { connectCapability = FeatureState.Unavailable(ReasonCode.SERVICE_UNAVAILABLE) }
            waitForIdle()
            onNodeWithText("Войти в xMusic Connect через Google").assertIsDisplayed()
            assertEquals(emptyList(), googleCalls)
            runOnUiThread { connectCapability = FeatureState.Unavailable(ReasonCode.SIGN_IN_REQUIRED) }
            waitForIdle()
            onNodeWithText("Войти в xMusic Connect через Google").assertIsDisplayed()
            assertEquals(emptyList(), googleCalls)
            assertEquals(emptyList(), youtubeSignInCalls)

            // OAuth absent: the host notice is shown and pairing controls stay reachable.
            runOnUiThread { connectCapability = FeatureState.Ready("connect") }
            waitForIdle()
            onNodeWithText("Свяжите это устройство", substring = true).assertDoesNotExist()
            onNodeWithText("Привязать это устройство").assertExists()
        } finally {
            kotlinx.coroutines.runBlocking { player.shutdown() }
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun linkDeviceButtonOpensScannerDialogAndManualCodeEntry() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            setContent {
                AccountTestTheme {
                    ConnectSettingsCard(
                        ui = ConnectUi(),
                        connect = connect,
                        onGoogleSignIn = null,
                        onToast = {},
                        desktopAccount = DesktopAccountUi(),
                    )
                }
            }
            waitForIdle()
            onNodeWithText("Привязать это устройство").assertExists().performClick()
            waitForIdle()
            onNodeWithText("Привязать устройство").assertExists()
            onNodeWithText("Ввести код").assertExists().performClick()
            waitForIdle()
            onNodeWithTag("link-device-code").assertExists().performTextInput("123")
            waitForIdle()
            onNodeWithText("Привязать").assertIsNotEnabled()
            onNodeWithTag("link-device-code").performTextInput("456")
            waitForIdle()
            onNodeWithText("Привязать").assertIsEnabled()
            onNodeWithText("Сканировать QR").assertExists()
        } finally {
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun pairCodeDialogCopiesCodeOnDesktopClick() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            val copied = mutableListOf<String>()
            setContent {
                AccountTestTheme {
                    ConnectSettingsCard(
                        ui = ConnectUi(linked = true, ready = true, deviceId = "pc-1", pairCode = "123456"),
                        connect = connect,
                        onGoogleSignIn = null,
                        onToast = {},
                        onCopyText = { copied.add(it) },
                        desktopAccount = DesktopAccountUi(),
                    )
                }
            }
            waitForIdle()
            onNodeWithTag("pair-qr").assertExists()
            onNodeWithText("123 456").assertExists()
            onNodeWithTag("pair-code").performClick()
            waitForIdle()
            assertEquals(listOf("123456"), copied)
        } finally {
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun googleNoticeShownWhenOAuthMissing() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            setContent {
                AccountTestTheme {
                    ConnectSettingsCard(
                        ui = ConnectUi(),
                        connect = connect,
                        onGoogleSignIn = null,
                        onToast = {},
                        capabilities = CapabilitySnapshot(
                            mapOf(
                                FeatureKey.CONNECT_SYNC to FeatureState.Ready("connect"),
                                FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER),
                            ),
                        ),
                        desktopAccount = DesktopAccountUi(googleNotice = "OAuth не настроен"),
                    )
                }
            }
            waitForIdle()
            onNodeWithText("OAuth не настроен").assertIsDisplayed()
            onNodeWithText("Привязать это устройство").assertExists()
        } finally {
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun restoredYoutubeVisibleWithoutConnect() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            val info = YouTubeAccountInfo(
                name = "Listener",
                email = "hidden@example.com",
                handle = "listener_handle",
                avatarUrl = "http://insecure.example/avatar.png",
            )
            var signOutCalls = 0
            val toasts = mutableListOf<String>()
            var account by mutableStateOf(
                DesktopAccountUi(
                    signedIn = true,
                    account = info,
                    premium = null,
                    onSignOutAll = {
                        signOutCalls++
                        Result.success(Unit)
                    },
                ),
            )
            val degraded = FeatureState.Degraded(
                ReasonCode.SERVICE_UNAVAILABLE,
                "Сессия YouTube Music истекла — войдите снова",
            )
            var capabilities by mutableStateOf(
                CapabilitySnapshot(
                    mapOf(
                        FeatureKey.CONNECT_SYNC to FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER),
                        FeatureKey.YOUTUBE_SIGN_IN to degraded,
                    ),
                ),
            )
            val chrome = ChromeState()
            setContent {
                AccountTestTheme {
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
                            connect = connect,
                            connectUi = ConnectUi(),
                            onToast = { toasts.add(it) },
                            tab = SettingsTab.GENERAL,
                            onTab = {},
                            capabilities = capabilities,
                            desktop = DesktopUiBindings(
                                audio = DesktopAudioUi(),
                                account = account,
                                hotkeys = null,
                                quality = Quality.AUTO,
                                onQualityChange = {},
                                onOpenExternalLink = {},
                                onThemeChanged = {},
                            ),
                        )
                    }
                }
            }
            waitForIdle()

            // Connect is unavailable (status-only), but the restored YouTube Music session and its exit are visible.
            onNodeWithTag("capability-CONNECT_SYNC").assertExists()
            onNodeWithText("YouTube Music").assertExists()
            onNodeWithText("Listener").assertIsDisplayed()
            onNodeWithText("listener_handle").assertIsDisplayed()
            onAllNodesWithText("hidden@example.com").assertCountEquals(0)
            // Unknown/false Premium never claims the absence of a subscription; only true shows the badge.
            onAllNodesWithText("Premium").assertCountEquals(0)
            onAllNodesWithText(degraded.message, substring = true).assertCountEquals(1)

            val signOut = onNodeWithText("Выйти из YouTube Music")
            signOut.assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, signOutCalls)
            assertEquals("Вы вышли", toasts.last())

            // Recomposition states: missing account details, loading check, premium badge.
            runOnUiThread { account = account.copy(account = null) }
            waitForIdle()
            onNodeWithText("Данные аккаунта недоступны").assertIsDisplayed()

            runOnUiThread { account = account.copy(account = info, loading = true, premium = false) }
            waitForIdle()
            onNodeWithText("Проверяем аккаунт…").assertIsDisplayed()
            onAllNodesWithText("Premium").assertCountEquals(0)

            runOnUiThread { account = account.copy(loading = false, premium = false) }
            waitForIdle()
            onAllNodesWithText("Premium").assertCountEquals(0)

            runOnUiThread { account = account.copy(premium = true) }
            waitForIdle()
            onNodeWithText("Premium").assertIsDisplayed()
        } finally {
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun qrDirectionRequiresReadyAndClearsDraft() {
        val previous = Lang.current
        Lang.set("ru")
        // --- Receive on PC and send from PC conditions ---
        runDesktopComposeUiTest(width = 900, height = 1800) {
            val http = HttpClient()
            val connect = testConnectClient(http, AccountPrefs())
            try {
                val received = mutableListOf<String>()
                val toasts = mutableListOf<String>()
                var deferred = CompletableDeferred<Result<Unit>>()
                var ui by mutableStateOf(ConnectUi(linked = true, ready = true, deviceId = "pc-1"))
                fun guestAccount() = DesktopAccountUi(
                    signedIn = false,
                    loading = false,
                    onReceiveUri = { raw ->
                        received.add(raw)
                        deferred.await()
                    },
                )
                var account by mutableStateOf(guestAccount())
                var sendCalls = 0
                val capabilities = CapabilitySnapshot(
                    mapOf(
                        FeatureKey.CONNECT_SYNC to FeatureState.Ready("connect"),
                        FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Ready("youtube-auth"),
                    ),
                )
                setContent {
                    AccountTestTheme {
                        CompositionLocalProvider(LocalWindowLayout provides WindowLayout.EXPANDED) {
                            ConnectSettingsCard(
                                ui = ui,
                                connect = connect,
                                onGoogleSignIn = null,
                                onToast = { toasts.add(it) },
                                onOpenYtSyncQr = { sendCalls++ },
                                capabilities = capabilities,
                                desktopAccount = account,
                            )
                        }
                    }
                }
                waitForIdle()

                onNodeWithTag("yt-send").assertDoesNotExist()
                onNodeWithTag("yt-receive").assertIsDisplayed().performClick()
                waitForIdle()
                onNodeWithTag("yt-receive-dialog").assertIsDisplayed()
                onNodeWithTag("yt-receive-connect").assertIsNotEnabled()
                onNodeWithText("Вставьте ссылку из QR-кода телефона", substring = true).assertExists()

                val secret = "xmusic://yt-sync?d=secret-value&s=1&k=2"
                onNodeWithTag("yt-receive-field").performTextInput(secret)
                waitForIdle()
                onNodeWithTag("yt-receive-connect").assertIsEnabled().performClick()
                waitForIdle()
                // Text is removed from state immediately on submit; a repeated submit is blocked while busy.
                assertEquals(listOf(secret), received)
                onNodeWithTag("yt-receive-connect").assertIsNotEnabled()
                onAllNodesWithText("secret-value", substring = true).assertCountEquals(0)

                runOnUiThread {
                    deferred.complete(Result.failure(RuntimeException("secret-value boom")))
                }
                waitForIdle()
                assertEquals(listOf(secret), received)
                onNodeWithText("Не удалось получить сессию. Обновите код и повторите попытку").assertExists()
                onAllNodesWithText("secret-value", substring = true).assertCountEquals(0)
                onAllNodesWithText("boom", substring = true).assertCountEquals(0)

                // Non-xMusic input is rejected locally and never sent to the host callback.
                onNodeWithTag("yt-receive-field").performTextInput("not-a-qr")
                waitForIdle()
                onNodeWithTag("yt-receive-connect").performClick()
                waitForIdle()
                assertEquals(1, received.size)
                onNodeWithText("Это не QR-код xMusic").assertExists()

                // Esc cancels the dialog and clears the draft.
                onNodeWithTag("yt-receive-field").performClick()
                onNodeWithTag("yt-receive-field").performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithTag("yt-receive-dialog").assertDoesNotExist()

                // Disconnect while the dialog is open hides the receive action and clears the field.
                onNodeWithTag("yt-receive").performClick()
                waitForIdle()
                onNodeWithTag("yt-receive-field").performTextInput("xmusic://yt-sync?d=draft")
                waitForIdle()
                runOnUiThread { ui = ui.copy(linked = false) }
                waitForIdle()
                onNodeWithTag("yt-receive-dialog").assertDoesNotExist()
                onNodeWithTag("yt-receive").assertDoesNotExist()
                runOnUiThread { ui = ui.copy(linked = true, ready = true, deviceId = "pc-1") }
                waitForIdle()
                onNodeWithTag("yt-receive").assertIsDisplayed().performClick()
                waitForIdle()
                onNodeWithTag("yt-receive-connect").assertIsNotEnabled()
                onNodeWithTag("yt-receive-cancel").performClick()
                waitForIdle()
                onNodeWithTag("yt-receive-dialog").assertDoesNotExist()

                // Loading during submission (applyCookies sets loading = true) keeps the dialog open until the
                // coroutine owned by the controls scope finishes; only success closes it and no toast is emitted.
                deferred = CompletableDeferred()
                onNodeWithTag("yt-receive").performClick()
                waitForIdle()
                onNodeWithTag("yt-receive-field").performTextInput("xmusic://yt-sync?d=second")
                waitForIdle()
                onNodeWithTag("yt-receive-connect").performClick()
                waitForIdle()
                assertEquals(2, received.size)
                runOnUiThread { account = account.copy(loading = true) }
                waitForIdle()
                onNodeWithTag("yt-receive-dialog").assertIsDisplayed()
                onNodeWithTag("yt-receive-connect").assertIsNotEnabled()
                onNodeWithTag("yt-receive").assertDoesNotExist()
                deferred.complete(Result.success(Unit))
                waitForIdle()
                assertEquals(2, received.size)
                onNodeWithTag("yt-receive-dialog").assertDoesNotExist()
                assertTrue(toasts.isEmpty())
                runOnUiThread { account = account.copy(loading = false) }
                waitForIdle()
                onNodeWithTag("yt-receive").assertIsDisplayed()

                // Send from PC requires confirmed YouTube, linked + ready Connect, device id and callback.
                runOnUiThread { account = account.copy(signedIn = true, account = YouTubeAccountInfo("User")) }
                waitForIdle()
                onNodeWithTag("yt-send").assertIsDisplayed().performClick()
                waitForIdle()
                assertEquals(1, sendCalls)
                runOnUiThread { ui = ui.copy(ready = false) }
                waitForIdle()
                onNodeWithTag("yt-send").assertDoesNotExist()
                runOnUiThread { ui = ui.copy(ready = true, deviceId = " ") }
                waitForIdle()
                onNodeWithTag("yt-send").assertDoesNotExist()
                runOnUiThread { ui = ui.copy(deviceId = "pc-1", linked = false) }
                waitForIdle()
                onNodeWithTag("yt-send").assertDoesNotExist()
                runOnUiThread { ui = ui.copy(linked = true) }
                waitForIdle()
                onNodeWithTag("yt-send").assertIsDisplayed()
            } finally {
                connect.close()
                http.close()
            }
        }

        // --- Sender sheet: TTL, localized error categories and ACK close ---
        runDesktopComposeUiTest(width = 800, height = 900) {
            try {
                var offer by mutableStateOf(YtSyncOfferUi(uri = "xmusic://yt-sync?d=abc", remainingSec = 0))
                var refreshes = 0
                var closes = 0
                setContent {
                    AccountTestTheme {
                        YtSyncShowSheet(
                            offer = offer,
                            onRefresh = { refreshes++ },
                            onClose = { closes++ },
                        )
                    }
                }
                waitForIdle()
                // Expired QR is not drawn; "Code expired" and Refresh remain.
                onNodeWithTag("yt-qr", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithText("Код истёк").assertExists()
                onNodeWithText("Обновить").assertIsDisplayed().performClick()
                waitForIdle()
                assertEquals(1, refreshes)

                runOnUiThread { offer = offer.copy(remainingSec = 60) }
                waitForIdle()
                onNodeWithTag("yt-qr", useUnmergedTree = true).assertExists()
                onNodeWithText("Код действует 1:00").assertExists()

                runOnUiThread { offer = offer.copy(error = "save_failed", remainingSec = 60) }
                waitForIdle()
                onNodeWithText("Не удалось получить сессию. Обновите код и повторите попытку").assertExists()
                onAllNodesWithText("save_failed", substring = true).assertCountEquals(0)

                runOnUiThread { offer = offer.copy(error = "not_xmusic") }
                waitForIdle()
                onNodeWithText("Это не QR-код xMusic").assertExists()
                onAllNodesWithText("not_xmusic", substring = true).assertCountEquals(0)

                runOnUiThread { offer = offer.copy(error = "not_linked", remainingSec = 60) }
                waitForIdle()
                onNodeWithText("Устройство не привязано").assertExists()
                onAllNodesWithText("not_linked", substring = true).assertCountEquals(0)

                runOnUiThread { offer = offer.copy(error = "offline", remainingSec = 60) }
                waitForIdle()
                onNodeWithText("Нет связи с сервером — попробуйте ещё раз").assertExists()

                runOnUiThread { offer = offer.copy(error = "not_signed_in", remainingSec = 60) }
                waitForIdle()
                onNodeWithText("Сначала войдите в YouTube Music").assertExists()

                runOnUiThread { offer = offer.copy(error = null, remainingSec = 0) }
                waitForIdle()
                onNodeWithTag("yt-qr", useUnmergedTree = true).assertDoesNotExist()
                onNodeWithText("Код истёк").assertExists()

                runOnUiThread { offer = offer.copy(done = true) }
                waitForIdle()
                waitForIdle()
                assertEquals(1, closes)
            } finally {
                Lang.set(previous)
            }
        }
    }

    @Test
    fun ytSyncOfferErrorCodesMapToLocalizedMessages() {
        val cases = listOf(
            Triple("expired", "Код истёк", "Code expired"),
            Triple("not_xmusic", "Это не QR-код xMusic", "This is not an xMusic QR code"),
            Triple("not_linked", "Устройство не привязано", "This device is not linked"),
            Triple("offline", "Нет связи с сервером — попробуйте ещё раз", "No connection to the server — try again"),
            Triple("not_signed_in", "Сначала войдите в YouTube Music", "Sign in to YouTube Music first"),
            Triple(
                "save_failed",
                "Не удалось получить сессию. Обновите код и повторите попытку",
                "Could not receive the session. Refresh the code and try again",
            ),
            Triple("cancelled", "Отменено", "Cancelled"),
        )
        for ((code, ru, en) in cases) {
            assertEquals(ru, ytSyncOfferErrorText(code, langRu = true), "RU mapping for $code")
            assertEquals(en, ytSyncOfferErrorText(code, langRu = false), "EN mapping for $code")
        }
        // Unknown host text never lands raw in the UI and keeps the generic localized fallback.
        assertEquals(
            "Не удалось получить сессию. Обновите код и повторите попытку",
            ytSyncOfferErrorText("some unexpected sentence", langRu = true),
        )
        assertEquals(
            "Could not receive the session. Refresh the code and try again",
            ytSyncOfferErrorText("some unexpected sentence", langRu = false),
        )
    }

    @Test
    fun receiveKeepsDialogOnLoadingShowsFailureAndCancelsJob() = runDesktopComposeUiTest(width = 900, height = 1400) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var deferred = CompletableDeferred<Result<Unit>>()
            var cancellations = 0
            var account by mutableStateOf(
                DesktopAccountUi(
                    signedIn = false,
                    loading = false,
                    onReceiveUri = { _ ->
                        try {
                            deferred.await()
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            cancellations++
                            throw e
                        }
                    },
                ),
            )
            val connectUi = ConnectUi(linked = true, ready = true, deviceId = "pc-1")
            val toasts = mutableListOf<String>()
            setContent {
                AccountTestTheme {
                    CompositionLocalProvider(LocalWindowLayout provides WindowLayout.EXPANDED) {
                        DesktopAccountControls(
                            account = account,
                            connectUi = connectUi,
                            state = FeatureState.Ready("youtube-auth"),
                            onShowQr = null,
                            onToast = { toasts.add(it) },
                        )
                    }
                }
            }
            waitForIdle()
            fun submit(uri: String) {
                onNodeWithTag("yt-receive").performClick()
                waitForIdle()
                onNodeWithTag("yt-receive-field").performTextInput(uri)
                waitForIdle()
                onNodeWithTag("yt-receive-connect").performClick()
                waitForIdle()
            }
            val failureText = "Не удалось получить сессию. Обновите код и повторите попытку"

            // loading = true (applyCookies) + Result.failure: dialog stays open and shows the error inline.
            submit("xmusic://yt-sync?d=first")
            runOnUiThread { account = account.copy(loading = true) }
            waitForIdle()
            onNodeWithTag("yt-receive-dialog").assertIsDisplayed()
            runOnUiThread { deferred.complete(Result.failure(RuntimeException("boom-secret"))) }
            waitForIdle()
            onNodeWithTag("yt-receive-dialog").assertIsDisplayed()
            onNodeWithText(failureText).assertExists()
            onAllNodesWithText("boom-secret", substring = true).assertCountEquals(0)
            assertTrue(toasts.isEmpty())
            // Closing the failed dialog afterwards does not cancel anything (the job already finished).
            onNodeWithTag("yt-receive-cancel").performClick()
            waitForIdle()
            onNodeWithTag("yt-receive-dialog").assertDoesNotExist()
            assertEquals(0, cancellations)

            // Host flips to signed in while submitting and the callback fails: dialog goes away, failure toast remains.
            runOnUiThread {
                account = account.copy(loading = false, signedIn = false)
                deferred = CompletableDeferred()
            }
            waitForIdle()
            submit("xmusic://yt-sync?d=second")
            runOnUiThread { account = account.copy(signedIn = true, loading = true) }
            waitForIdle()
            onNodeWithTag("yt-receive-dialog").assertIsDisplayed()
            runOnUiThread { deferred.complete(Result.failure(RuntimeException("late"))) }
            waitForIdle()
            onNodeWithTag("yt-receive-dialog").assertDoesNotExist()
            assertEquals(listOf(failureText), toasts)

            // Explicit Cancel cancels the running receive job and never reports a result afterwards.
            toasts.clear()
            runOnUiThread {
                account = account.copy(signedIn = false, loading = false)
                deferred = CompletableDeferred()
            }
            waitForIdle()
            submit("xmusic://yt-sync?d=third")
            onNodeWithTag("yt-receive-cancel").performClick()
            waitForIdle()
            onNodeWithTag("yt-receive-dialog").assertDoesNotExist()
            waitUntil(timeoutMillis = 2_000) { cancellations == 1 }
            assertTrue(toasts.isEmpty())
            runOnUiThread { deferred.complete(Result.success(Unit)) }
            waitForIdle()
            assertTrue(toasts.isEmpty())
            onNodeWithTag("yt-receive").assertIsDisplayed()

            // Esc during submit cancels the job the same way.
            deferred = CompletableDeferred()
            submit("xmusic://yt-sync?d=fourth")
            onNodeWithTag("yt-receive-field").performClick()
            onNodeWithTag("yt-receive-field").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("yt-receive-dialog").assertDoesNotExist()
            waitUntil(timeoutMillis = 2_000) { cancellations == 2 }
            assertTrue(toasts.isEmpty())
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun signOutCallsOwnerOnce() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            var deferred = CompletableDeferred<Result<Unit>>()
            var ownerCalls = 0
            var legacySignOutCalls = 0
            val toasts = mutableListOf<String>()
            var account by mutableStateOf(
                DesktopAccountUi(
                    signedIn = true,
                    account = YouTubeAccountInfo("User"),
                    onSignOutAll = {
                        ownerCalls++
                        deferred.await()
                    },
                ),
            )
            val ui = ConnectUi(linked = true, ready = true, deviceId = "pc-1")
            val capabilities = CapabilitySnapshot(
                mapOf(
                    FeatureKey.CONNECT_SYNC to FeatureState.Ready("connect"),
                    FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Ready("youtube-auth"),
                ),
            )
            setContent {
                AccountTestTheme {
                    CompositionLocalProvider(LocalWindowLayout provides WindowLayout.EXPANDED) {
                        ConnectSettingsCard(
                            ui = ui,
                            connect = connect,
                            onGoogleSignIn = null,
                            onYouTubeSignOut = { legacySignOutCalls++ },
                            onToast = { toasts.add(it) },
                            capabilities = capabilities,
                            desktopAccount = account,
                        )
                    }
                }
            }
            waitForIdle()

            // One combined exit button owned by DesktopAccountControls; the legacy generic sign-out is gone.
            onAllNodesWithText("Выйти").assertCountEquals(0)
            val button = onNodeWithText("Выйти из Connect и YouTube Music")
            button.assertIsDisplayed().performClick()
            button.performClick()
            waitForIdle()
            assertEquals(1, ownerCalls)
            assertEquals(0, legacySignOutCalls)
            onNodeWithText("Выйти из Connect и YouTube Music").assertIsNotEnabled()
            assertTrue(toasts.isEmpty(), "no success toast before the owner confirms")
            // A session generation change while the owner is still working must not unlock the button early.
            runOnUiThread { account = account.copy(sessionGeneration = account.sessionGeneration + 1) }
            waitForIdle()
            onNodeWithText("Выйти из Connect и YouTube Music").assertIsNotEnabled()
            assertTrue(toasts.isEmpty())

            // Failure: failure toast only, owner was called once for this click.
            deferred.complete(Result.failure(RuntimeException("boom")))
            waitForIdle()
            assertEquals(1, ownerCalls)
            assertEquals(listOf("Не удалось завершить выход"), toasts)
            assertTrue("Вы вышли" !in toasts)

            // Retry: success toast appears only after a confirmed Result.success.
            deferred = CompletableDeferred()
            onNodeWithText("Выйти из Connect и YouTube Music").assertIsEnabled().performClick()
            waitForIdle()
            assertEquals(2, ownerCalls)
            assertTrue(toasts.size == 1)
            deferred.complete(Result.success(Unit))
            waitForIdle()
            assertEquals(2, ownerCalls)
            assertEquals(listOf("Не удалось завершить выход", "Вы вышли"), toasts)
            assertEquals(0, legacySignOutCalls)
        } finally {
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }
}

private class AccountPrefs : Prefs {
    private val map = mutableMapOf<String, String>()
    override fun get(key: String): String? = map[key]
    override fun put(key: String, value: String?) {
        if (value == null) map.remove(key) else map[key] = value
    }
}

private class AccountSecrets : SecretStore {
    private var value: String? = null
    override fun get(): String? = value
    override fun put(json: String) { value = json }
    override fun clear() { value = null }
}

private fun testConnectClient(http: HttpClient, prefs: Prefs): ConnectClient = ConnectClient(
    http = http,
    secrets = AccountSecrets(),
    prefs = prefs,
    device = { DeviceInfo(name = "Test PC", platform = "windows", model = "test", appVersion = "0.3.test") },
    urlProvider = { "ws://127.0.0.1:9/ws" },
    userAgent = "xmusic-test",
)

private class AccountTestEngine : AudioEngine {
    override val version: String = "account-test"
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

private fun testPlayer(): Player {
    val http = HttpClient().apply { close() }
    return Player(InnerTube(http), http, AccountTestEngine())
}

@Composable
private fun AccountTestTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}


