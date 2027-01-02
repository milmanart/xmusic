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
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import io.ktor.client.HttpClient
import kotlinx.coroutines.CancellationException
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
import win.milmanart.xmusic.qr.buildCombinedLinkQrUri
import win.milmanart.xmusic.qr.sha256Hex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DesktopAccountUiTest {
    private val key = "A".repeat(43)
    private fun ytUri(did: String = "first") = "xmusic://yt-sync?d=$did&s=sid&k=$key"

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

            // One unified primary action exists; nothing auto-launches on desktop and old split actions are gone.
            onNodeWithTag("account-signin").assertIsDisplayed()
            onAllNodesWithText("Войти в Google аккаунт").assertCountEquals(1)
            onAllNodesWithText("Привязать это устройство").assertCountEquals(0)
            onAllNodesWithText("Привязать по QR").assertCountEquals(0)
            onAllNodesWithText("Привязать другое устройство").assertCountEquals(0)
            onAllNodesWithText("Сканировать QR с ПК").assertCountEquals(0)
            onAllNodesWithText("Быстрый вход (аккаунт + QR)").assertCountEquals(0)
            onAllNodesWithText("Войти в xMusic Connect через Google").assertCountEquals(0)
            onNodeWithTag("account-link-qr").assertDoesNotExist()
            onNodeWithTag("account-share-qr").assertDoesNotExist()
            assertEquals(emptyList(), googleCalls)
            assertEquals(emptyList(), youtubeSignInCalls)

            // Reconnect surfaces (temporarily offline / sign-in required) keep the same unified action.
            runOnUiThread { connectCapability = FeatureState.Unavailable(ReasonCode.SERVICE_UNAVAILABLE) }
            waitForIdle()
            onNodeWithTag("account-signin").assertIsDisplayed()
            runOnUiThread { connectCapability = FeatureState.Unavailable(ReasonCode.SIGN_IN_REQUIRED) }
            waitForIdle()
            onNodeWithTag("account-signin").assertIsDisplayed()
            assertEquals(emptyList(), googleCalls)
            assertEquals(emptyList(), youtubeSignInCalls)

            // The unified dialog shows a clear retryable error and keeps manual QR/code compatibility reachable
            // even when the broker is unreachable and YouTube capability is disabled.
            runOnUiThread { connectCapability = FeatureState.Ready("connect") }
            waitForIdle()
            onNodeWithTag("account-signin").performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 5_000) {
                onAllNodesWithTag("account-signin-dialog").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithTag("account-signin-manual-qr").assertIsDisplayed()
            assertEquals(emptyList(), googleCalls)
            assertEquals(emptyList(), youtubeSignInCalls)
            onNodeWithTag("account-signin-manual-qr").performClick()
            waitForIdle()
            onNodeWithTag("link-qr-dialog").assertIsDisplayed()
            onNodeWithTag("link-qr-cancel").performClick()
            waitForIdle()
            onNodeWithTag("link-qr-dialog").assertDoesNotExist()
        } finally {
            kotlinx.coroutines.runBlocking { player.shutdown() }
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun linkByQrButtonOpensUnifiedDialogAndValidatesInput() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            var show by mutableStateOf(false)
            val toasts = mutableListOf<String>()
            val ui = ConnectUi()
            setContent {
                AccountTestTheme {
                    ConnectSettingsCard(
                        ui = ui,
                        connect = connect,
                        onGoogleSignIn = null,
                        onOpenLinkByQr = { show = true },
                        onSignIn = { show = true },
                        onToast = { toasts.add(it) },
                        desktopAccount = DesktopAccountUi(),
                    )
                    if (show) {
                        LinkByQrDialog(
                            connect = connect,
                            connectUi = ui,
                            ytSignedIn = false,
                            signInAllowed = true,
                            onGoogleSignIn = null,
                            onYouTubeSignIn = null,
                            onReceiveYtSyncUri = null,
                            sessionGeneration = 0L,
                            onDismiss = { show = false },
                            onToast = { toasts.add(it) },
                        )
                    }
                }
            }
            waitForIdle()
            onNodeWithTag("account-signin").assertExists().performClick()
            waitForIdle()
            onNodeWithTag("link-qr-dialog").assertIsDisplayed()
            onNodeWithText("6 цифр или xmusic://…").assertExists()
            onAllNodesWithText("Ввести код").assertCountEquals(0)
            onNodeWithTag("link-qr-submit").assertIsNotEnabled()

            onNodeWithTag("link-qr-field").performTextInput("not-a-qr")
            waitForIdle()
            onNodeWithTag("link-qr-submit").assertIsEnabled().performClick()
            waitForIdle()
            onNodeWithTag("link-qr-error").assertExists()
            onNodeWithText("Это не QR-код xMusic").assertExists()
            onNodeWithTag("link-qr-submit").assertIsNotEnabled()

            onNodeWithTag("link-qr-field").performTextInput("123456")
            waitForIdle()
            onNodeWithTag("link-qr-submit").assertIsEnabled()
            onNodeWithTag("link-qr-field").performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            onNodeWithTag("link-qr-dialog").assertDoesNotExist()

            // Reopen: the draft was cleared and Esc closed the dialog.
            runOnUiThread { show = true }
            waitForIdle()
            onNodeWithTag("link-qr-submit").assertIsNotEnabled()
            onNodeWithTag("link-qr-cancel").performClick()
            waitForIdle()
            onNodeWithTag("link-qr-dialog").assertDoesNotExist()
            assertTrue(toasts.isEmpty())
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
                        onOpenLinkByQr = {},
                        onSignIn = {},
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
            onNodeWithTag("account-signin").assertExists()
            onNodeWithTag("account-link-qr").assertDoesNotExist()
            onAllNodesWithText("Привязать это устройство").assertCountEquals(0)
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
            onNodeWithTag("yt-receive").assertDoesNotExist()
            onNodeWithTag("yt-send").assertDoesNotExist()

            onAllNodesWithText("Выйти из YouTube Music").assertCountEquals(0)
            onAllNodesWithText("Выйти из Connect и YouTube Music").assertCountEquals(0)
            val signOut = onNodeWithTag("account-sign-out")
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
    fun shareLinkQrDialogShowsCombinedCodeAndCopiesOnDesktopClick() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val copied = mutableListOf<String>()
            var refreshes = 0
            var closes = 0
            setContent {
                AccountTestTheme {
                    ShareLinkQrDialog(
                        pairCode = "123456",
                        pairRemainingSec = 90L,
                        ytOffer = YtSyncOfferUi(uri = ytUri("pc-1"), remainingSec = 90),
                        expectYtSync = true,
                        pairBusy = false,
                        pairError = null,
                        desktopMode = true,
                        onRefresh = { refreshes++ },
                        onClose = { closes++ },
                        onCopyText = { copied.add(it) },
                    )
                }
            }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertExists()
            onNodeWithText("123 456").assertExists()
            onNodeWithTag("pair-code").performClick()
            waitForIdle()
            assertEquals(listOf("123456"), copied)
            onNodeWithText("Код действует 1:30").assertExists()
            onNodeWithTag("share-link-refresh").performClick()
            waitForIdle()
            assertEquals(1, refreshes)
            assertEquals(0, closes)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun shareLinkQrDialogWaitStateExpiryErrorsAndCopyLink() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var pairCode by mutableStateOf<String?>(null)
            var pairRemaining by mutableStateOf<Long?>(null)
            var offer by mutableStateOf(YtSyncOfferUi())
            var stale by mutableStateOf<String?>(null)
            var pairBusy by mutableStateOf(false)
            var pairError by mutableStateOf<String?>(null)
            val copied = mutableListOf<String>()
            var refreshes = 0
            var closes = 0
            setContent {
                AccountTestTheme {
                    ShareLinkQrDialog(
                        pairCode = pairCode,
                        pairRemainingSec = pairRemaining,
                        ytOffer = offer,
                        expectYtSync = true,
                        staleYtFingerprint = stale,
                        pairBusy = pairBusy,
                        pairError = pairError,
                        desktopMode = false,
                        onRefresh = { refreshes++ },
                        onClose = { closes++ },
                        onCopyText = { copied.add(it) },
                    )
                }
            }
            waitForIdle()
            onNodeWithText("Создаём QR-код…").assertExists()
            onNodeWithTag("share-link-qr").assertDoesNotExist()

            // Pair code alone is not enough for a combined QR: wait for the YouTube offer too.
            runOnUiThread {
                pairCode = "123456"
                pairRemaining = 60L
            }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithText("Создаём QR-код…").assertExists()
            onNodeWithTag("pair-code").assertExists()

            val uri = ytUri("pc-1")
            runOnUiThread { offer = YtSyncOfferUi(uri = uri, remainingSec = 45) }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertExists()
            onNodeWithText("Код действует 0:45").assertExists()
            onNodeWithTag("share-link-copy").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(listOf(buildCombinedLinkQrUri("123456", uri)), copied)

            // A stale offer URI from before Refresh is never combined with the new pair code.
            runOnUiThread { stale = sha256Hex(uri) }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithText("Создаём QR-код…").assertExists()
            runOnUiThread {
                stale = null
                offer = offer.copy(remainingSec = 45)
            }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertExists()

            // min(pairRemaining, ytRemaining) expires the QR even while the pair code is still valid.
            runOnUiThread { pairRemaining = 0L }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithText("Код истёк").assertExists()
            onNodeWithTag("share-link-copy").assertDoesNotExist()
            onNodeWithTag("share-link-refresh").performClick()
            waitForIdle()
            assertEquals(1, refreshes)

            // Error categories are localized; raw host codes never reach the UI.
            runOnUiThread {
                pairRemaining = 60L
                offer = offer.copy(remainingSec = 60, error = "save_failed")
            }
            waitForIdle()
            onNodeWithText("Не удалось получить сессию. Обновите код и повторите попытку").assertExists()
            onAllNodesWithText("save_failed", substring = true).assertCountEquals(0)
            onNodeWithTag("share-link-qr").assertDoesNotExist()

            runOnUiThread { offer = offer.copy(error = "not_xmusic") }
            waitForIdle()
            onNodeWithText("Это не QR-код xMusic").assertExists()
            onAllNodesWithText("not_xmusic", substring = true).assertCountEquals(0)

            runOnUiThread { offer = offer.copy(error = "not_linked") }
            waitForIdle()
            onNodeWithText("Устройство не привязано").assertExists()

            runOnUiThread { offer = offer.copy(error = "offline") }
            waitForIdle()
            onNodeWithText("Нет связи с сервером — попробуйте ещё раз").assertExists()

            runOnUiThread { offer = offer.copy(error = "not_signed_in") }
            waitForIdle()
            onNodeWithText("Сначала войдите в YouTube Music").assertExists()

            runOnUiThread { offer = offer.copy(error = null, remainingSec = 0) }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithText("Код истёк").assertExists()

            runOnUiThread { pairError = "Нет связи с сервером"; pairCode = null }
            waitForIdle()
            onNodeWithTag("share-link-error").assertExists()
            onNodeWithText("Нет связи с сервером").assertExists()
            runOnUiThread { pairError = null; pairCode = "654321" }
            waitForIdle()

            runOnUiThread { offer = offer.copy(done = true) }
            waitForIdle()
            waitForIdle()
            assertTrue(closes >= 1)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun unifiedLinkReceiveFlowHandlesSelfInvalidFailureCancelAndEsc() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val http = HttpClient()
            val connect = testConnectClient(http, AccountPrefs())
            try {
                var show by mutableStateOf(true)
                var signedIn by mutableStateOf(false)
                var deferred = CompletableDeferred<Result<Unit>>()
                val received = mutableListOf<String>()
                var cancellations = 0
                val toasts = mutableListOf<String>()
                val fixedUi = ConnectUi(linked = true, ready = true, deviceId = "pc-1")
                setContent {
                    AccountTestTheme {
                        if (show) {
                            LinkByQrDialog(
                                connect = connect,
                                connectUi = fixedUi,
                                ytSignedIn = signedIn,
                                signInAllowed = true,
                                onGoogleSignIn = null,
                                onYouTubeSignIn = null,
                                onReceiveYtSyncUri = { raw ->
                                    received.add(raw)
                                    try {
                                        deferred.await()
                                    } catch (e: CancellationException) {
                                        cancellations++
                                        throw e
                                    }
                                },
                                sessionGeneration = 0L,
                                onDismiss = { show = false },
                                onToast = { toasts.add(it) },
                            )
                        }
                    }
                }
                waitForIdle()
                fun submit(uri: String) {
                    onNodeWithTag("link-qr-field").performTextInput(uri)
                    waitForIdle()
                    onNodeWithTag("link-qr-submit").performClick()
                    waitForIdle()
                }
                val failureText = "Не удалось получить сессию. Обновите код и повторите попытку"
                onNodeWithTag("link-qr-dialog").assertIsDisplayed()
                onNodeWithTag("link-qr-submit").assertIsNotEnabled()

                // Foreign/invalid input and self-QR are rejected locally before any host callback.
                submit("https://example.com/qr")
                onNodeWithText("Это не QR-код xMusic").assertExists()
                assertEquals(emptyList(), received)
                onNodeWithTag("link-qr-field").performTextInput(ytUri("pc-1"))
                waitForIdle()
                onNodeWithTag("link-qr-submit").performClick()
                waitForIdle()
                onNodeWithText("Нельзя использовать QR-код этого же устройства").assertExists()
                assertEquals(emptyList(), received)

                // Failure while linked keeps the dialog open with inline error; no raw exception leaks.
                val secretUri = ytUri("secret-value")
                submit(secretUri)
                assertEquals(listOf(secretUri), received)
                onNodeWithTag("link-qr-submit").assertIsNotEnabled()
                onAllNodesWithText("secret-value", substring = true).assertCountEquals(0)
                runOnUiThread { deferred.complete(Result.failure(RuntimeException("boom-secret"))) }
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertIsDisplayed()
                onNodeWithText(failureText).assertExists()
                onAllNodesWithText("boom-secret", substring = true).assertCountEquals(0)
                assertTrue(toasts.isEmpty())
                onNodeWithTag("link-qr-cancel").performClick()
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertDoesNotExist()
                assertEquals(0, cancellations)

                // Host flips to signed in while submitting and the callback fails: dialog closes, failure toast stays.
                runOnUiThread {
                    show = true
                    signedIn = false
                    deferred = CompletableDeferred()
                }
                waitForIdle()
                submit(ytUri("second"))
                runOnUiThread { signedIn = true }
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertIsDisplayed()
                runOnUiThread { deferred.complete(Result.failure(RuntimeException("late"))) }
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertDoesNotExist()
                assertEquals(listOf(failureText), toasts)

                // Explicit Cancel cancels the running receive job and never reports a result afterwards.
                toasts.clear()
                runOnUiThread {
                    show = true
                    signedIn = false
                    deferred = CompletableDeferred()
                }
                waitForIdle()
                submit(ytUri("third"))
                onNodeWithTag("link-qr-cancel").performClick()
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertDoesNotExist()
                waitUntil(timeoutMillis = 2_000) { cancellations == 1 }
                assertTrue(toasts.isEmpty())
                runOnUiThread { deferred.complete(Result.success(Unit)) }
                waitForIdle()
                assertTrue(toasts.isEmpty())

                // Esc during submit cancels the job the same way.
                runOnUiThread {
                    show = true
                    deferred = CompletableDeferred()
                }
                waitForIdle()
                submit(ytUri("fourth"))
                onNodeWithTag("link-qr-field").performClick()
                onNodeWithTag("link-qr-field").performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertDoesNotExist()
                waitUntil(timeoutMillis = 2_000) { cancellations == 2 }
                assertTrue(toasts.isEmpty())
            } finally {
                connect.close()
                http.close()
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun legacyYtOnlyQrWithoutGoogleExplainsCodeRequirementAndSessionChangeCloses() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val http = HttpClient()
            val connect = testConnectClient(http, AccountPrefs())
            try {
                var show by mutableStateOf(true)
                var generation by mutableStateOf(0L)
                setContent {
                    AccountTestTheme {
                        if (show) {
                            LinkByQrDialog(
                                connect = connect,
                                connectUi = ConnectUi(),
                                ytSignedIn = false,
                                signInAllowed = true,
                                onGoogleSignIn = null,
                                onYouTubeSignIn = null,
                                onReceiveYtSyncUri = { Result.success(Unit) },
                                sessionGeneration = generation,
                                onDismiss = { show = false },
                                onToast = {},
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithTag("link-qr-field").performTextInput(ytUri("phone"))
                waitForIdle()
                onNodeWithTag("link-qr-submit").performClick()
                waitForIdle()
                onNodeWithText("Этот QR только для YouTube Music. Сначала привяжите устройство 6-значным кодом.").assertExists()

                onNodeWithTag("link-qr-field").performTextInput("xmusic://draft")
                waitForIdle()
                runOnUiThread { generation = 1L }
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertDoesNotExist()
            } finally {
                connect.close()
                http.close()
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun androidInventoryHasOnlyUnifiedAccountButtons() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            var ui by mutableStateOf(ConnectUi())
            var ytSignedIn by mutableStateOf(false)
            var capabilities by mutableStateOf<CapabilitySnapshot?>(
                CapabilitySnapshot(
                    mapOf(
                        FeatureKey.CONNECT_SYNC to FeatureState.Ready("connect"),
                        FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Ready("youtube-auth"),
                    ),
                ),
            )
            var signInClicks = 0
            var manualClicks = 0
            setContent {
                AccountTestTheme {
                    ConnectSettingsCard(
                        ui = ui,
                        connect = connect,
                        onGoogleSignIn = { Result.failure(IllegalStateException("picker")) },
                        ytSignedIn = ytSignedIn,
                        onYouTubeSignIn = {},
                        onSignIn = { signInClicks++ },
                        onOpenShareLinkQr = { manualClicks++ },
                        onToast = {},
                        capabilities = capabilities,
                    )
                }
            }
            waitForIdle()
            // Unlinked + no YouTube: one unified primary button; no split/legacy buttons.
            onNodeWithTag("account-signin").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, signInClicks)
            onNodeWithTag("account-manual-qr").assertDoesNotExist()
            onNodeWithTag("account-link-qr").assertDoesNotExist()
            onNodeWithTag("account-share-qr").assertDoesNotExist()
            onAllNodesWithText("Войти через Google").assertCountEquals(0)
            onAllNodesWithText("Привязать по QR").assertCountEquals(0)
            onAllNodesWithText("Привязать другое устройство").assertCountEquals(0)
            onAllNodesWithText("Быстрый вход (аккаунт + QR)").assertCountEquals(0)
            onAllNodesWithText("Сканировать QR с ПК").assertCountEquals(0)

            // Linked + ready + no YouTube: still the same single unified primary action.
            runOnUiThread { ui = ConnectUi(linked = true, ready = true, deviceId = "phone-1") }
            waitForIdle()
            onNodeWithTag("account-signin").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(2, signInClicks)
            onNodeWithTag("account-manual-qr").assertDoesNotExist()
            onAllNodesWithText("Сканировать QR с ПК").assertCountEquals(0)
            onAllNodesWithText("Войти в браузере").assertCountEquals(0)

            // Fully signed in: the primary action disappears; manual QR/6-digit flow remains secondary fallback.
            runOnUiThread { ytSignedIn = true }
            waitForIdle()
            onNodeWithTag("account-signin").assertDoesNotExist()
            onNodeWithTag("account-manual-qr").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, manualClicks)
            onAllNodesWithText("Показать QR").assertCountEquals(0)
            onAllNodesWithText("Пригласить другое устройство").assertCountEquals(0)

            // Offline linked + no YouTube: unified action stays reachable (it reports the offline error with fallbacks).
            runOnUiThread {
                ytSignedIn = false
                ui = ConnectUi(linked = true, ready = false, deviceId = "phone-1")
            }
            waitForIdle()
            onNodeWithTag("account-signin").assertIsDisplayed()
            onNodeWithTag("account-manual-qr").assertDoesNotExist()
            onNodeWithTag("account-browser-fallback").assertDoesNotExist()
            onAllNodesWithText("Сканировать QR с ПК").assertCountEquals(0)

            // Guest mode: Connect-only unified action when unlinked, manual sharing once linked/ready.
            runOnUiThread {
                capabilities = CapabilitySnapshot(
                    mapOf(
                        FeatureKey.CONNECT_SYNC to FeatureState.Ready("connect"),
                        FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER),
                    ),
                )
                ui = ConnectUi()
                ytSignedIn = false
            }
            waitForIdle()
            onNodeWithTag("account-signin").assertIsDisplayed()
            onNodeWithTag("account-browser-fallback").assertDoesNotExist()
            runOnUiThread { ui = ConnectUi(linked = true, ready = true, deviceId = "phone-1") }
            waitForIdle()
            onNodeWithTag("account-signin").assertDoesNotExist()
            onNodeWithTag("account-manual-qr").assertIsDisplayed()
        } finally {
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun receiverDialogAllowsDesktopConnectRecoverableYoutubeSyncWhenCapabilityIsUnavailable() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val http = HttpClient()
            val connect = testConnectClient(http, AccountPrefs())
            try {
                var show by mutableStateOf(true)
                var deferred = CompletableDeferred<Result<Unit>>()
                val received = mutableListOf<String>()
                setContent {
                    AccountTestTheme {
                        if (show) {
                            LinkByQrDialog(
                                connect = connect,
                                connectUi = ConnectUi(linked = true, ready = true, deviceId = "pc-1"),
                                ytSignedIn = false,
                                signInAllowed = false,
                                ytSyncAllowed = true,
                                onGoogleSignIn = null,
                                onYouTubeSignIn = null,
                                onReceiveYtSyncUri = { raw ->
                                    received.add(raw)
                                    deferred.await()
                                },
                                sessionGeneration = 0L,
                                onDismiss = { show = false },
                                onToast = {},
                            )
                        }
                    }
                }
                waitForIdle()
                // Capability gate says YOUTUBE_SIGN_IN is not interactive (unlinked desktop), but ytSyncAllowed keeps
                // the recoverable receive path usable.
                onNodeWithTag("link-qr-field").performTextInput(ytUri("phone"))
                waitForIdle()
                onNodeWithTag("link-qr-submit").performClick()
                waitForIdle()
                assertEquals(1, received.size)
                runOnUiThread { deferred.complete(Result.success(Unit)) }
                waitForIdle()
                onNodeWithTag("link-qr-dialog").assertDoesNotExist()
            } finally {
                connect.close()
                http.close()
            }
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun shareLinkQrDialogShowsSentAndRetiredStatesWithoutStuckLoadingOrCopying() = runDesktopComposeUiTest(width = 900, height = 1800) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            var offer by mutableStateOf(YtSyncOfferUi(uri = ytUri("pc-1"), remainingSec = 60))
            var stale by mutableStateOf<String?>(null)
            val copied = mutableListOf<String>()
            setContent {
                AccountTestTheme {
                    ShareLinkQrDialog(
                        pairCode = "123456",
                        pairRemainingSec = 60L,
                        ytOffer = offer,
                        expectYtSync = true,
                        staleYtFingerprint = stale,
                        pairBusy = false,
                        pairError = null,
                        desktopMode = false,
                        onRefresh = {},
                        onClose = {},
                        onCopyText = { copied.add(it) },
                    )
                }
            }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertExists()

            // Sender consumed the offer: URI retires while the ACK is pending. Show "sent", not permanent creating.
            runOnUiThread { offer = YtSyncOfferUi(uri = null, remainingSec = 0, sent = true) }
            waitForIdle()
            onNodeWithText("Отправлено, жду сохранения…").assertExists()
            onNodeWithText("Создаём QR-код…").assertDoesNotExist()
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithTag("share-link-copy").assertDoesNotExist()
            onNodeWithTag("pair-code").performClick()
            waitForIdle()
            assertTrue(copied.isEmpty(), "sent/retired sender codes must not be copyable")

            // Host expired the offer (uri=null, remaining=0): show expired, never an endless creating spinner.
            runOnUiThread { offer = YtSyncOfferUi(uri = null, remainingSec = 0, sent = false) }
            waitForIdle()
            onNodeWithText("Код истёк").assertExists()
            onNodeWithText("Создаём QR-код…").assertDoesNotExist()
            onNodeWithTag("share-link-copy").assertDoesNotExist()
            onNodeWithTag("pair-code").performClick()
            waitForIdle()
            assertTrue(copied.isEmpty(), "expired sender codes must not be copyable")

            // A refresh resets retired state for the new offer generation.
            runOnUiThread {
                stale = sha256Hex(ytUri("pc-1"))
                offer = YtSyncOfferUi(uri = ytUri("pc-1"), remainingSec = 60)
            }
            waitForIdle()
            // Same URI as the stale fingerprint is ignored (waiting for the fresh one).
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithText("Создаём QR-код…").assertExists()
            runOnUiThread { offer = YtSyncOfferUi(uri = ytUri("pc-2"), remainingSec = 60) }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertExists()
        } finally {
            Lang.set(previous)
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
        assertEquals(
            "Не удалось получить сессию. Обновите код и повторите попытку",
            ytSyncOfferErrorText("some unexpected sentence", langRu = true),
        )
        assertEquals(
            "Could not receive the session. Refresh the code and try again",
            ytSyncOfferErrorText("some unexpected sentence", langRu = false),
        )
        // Newly mapped declined pairing errors never echo broker text.
        assertEquals(
            "Запрос на привязку отклонён",
            connectErrorText(win.milmanart.xmusic.connect.ConnectException("pair_denied", "raw"), langRu = true),
        )
        assertEquals(
            "Linking request was declined",
            connectErrorText(win.milmanart.xmusic.connect.ConnectException("denied", "raw"), langRu = false),
        )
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

            // One unified explicit account sign-out button with a stable test tag; old split labels are gone.
            onAllNodesWithText("Выйти").assertCountEquals(0)
            onAllNodesWithText("Выйти из Connect и YouTube Music").assertCountEquals(0)
            onAllNodesWithText("Выйти из YouTube Music").assertCountEquals(0)
            onAllNodesWithText("Выйти из аккаунта").assertCountEquals(1)
            val button = onNodeWithTag("account-sign-out")
            button.assertIsDisplayed().performClick()
            button.performClick()
            waitForIdle()
            assertEquals(1, ownerCalls)
            assertEquals(0, legacySignOutCalls)
            onNodeWithTag("account-sign-out").assertIsNotEnabled()
            assertTrue(toasts.isEmpty(), "no success toast before the owner confirms")
            runOnUiThread { account = account.copy(sessionGeneration = account.sessionGeneration + 1) }
            waitForIdle()
            onNodeWithTag("account-sign-out").assertIsNotEnabled()
            assertTrue(toasts.isEmpty())

            deferred.complete(Result.failure(RuntimeException("boom")))
            waitForIdle()
            assertEquals(1, ownerCalls)
            assertEquals(listOf("Не удалось завершить выход"), toasts)
            assertTrue("Вы вышли" !in toasts)

            deferred = CompletableDeferred()
            onNodeWithTag("account-sign-out").assertIsEnabled().performClick()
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
    @Test
    fun appFullSignOutInvokesOwnerAndReturnsGuestMode() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val prefs = AccountPrefs()
        val connect = testConnectClient(http, prefs)
        val player = testPlayer()
        try {
            var ownerCalls = 0
            val accountState = mutableStateOf(
                DesktopAccountUi(signedIn = true, account = YouTubeAccountInfo("User")),
            )
            accountState.value = accountState.value.copy(
                onSignOutAll = {
                    ownerCalls++
                    accountState.value = accountState.value.copy(signedIn = false)
                    Result.success(Unit)
                },
            )
            val registry = CapabilityRegistry(
                mapOf(
                    FeatureKey.CONNECT_SYNC to FeatureState.Ready("connect"),
                    FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Ready("youtube-auth"),
                ),
            )
            setContent {
                App(
                    yt = InnerTube(http),
                    player = player,
                    prefs = prefs,
                    version = "0.3.test",
                    connect = connect,
                    onGoogleSignIn = { Result.failure(IllegalStateException("offline")) },
                    capabilities = registry,
                    initialPage = Page.SETTINGS,
                    desktop = DesktopUiBindings(
                        audio = DesktopAudioUi(),
                        account = accountState.value,
                        hotkeys = null,
                        quality = Quality.AUTO,
                        onQualityChange = {},
                        onOpenExternalLink = {},
                        onThemeChanged = {},
                    ),
                )
            }
            waitForIdle()
            // The unlinked test Connect client may still offer its own unified entry, but the signed-in desktop
            // account must always expose the single explicit sign-out action.
            onNodeWithTag("account-sign-out").assertIsDisplayed()
            onNodeWithTag("account-sign-out").performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 5_000) { ownerCalls == 1 }
            onNodeWithTag("account-sign-out").assertDoesNotExist()
            onNodeWithTag("account-signin").assertIsDisplayed()
            onNodeWithText("Вы вышли").assertExists()
        } finally {
            kotlinx.coroutines.runBlocking { player.shutdown() }
            connect.close()
            http.close()
            Lang.set(previous)
        }
    }

    @Test
    fun mobileSignOutIsExplicitTaggedAndRestoresUnifiedSignInAction() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        val http = HttpClient()
        val connect = testConnectClient(http, AccountPrefs())
        try {
            var ui by mutableStateOf(ConnectUi(linked = true, ready = true, deviceId = "phone-1"))
            var ytSignedIn by mutableStateOf(true)
            var signInClicks = 0
            var signOutClicks = 0
            val toasts = mutableListOf<String>()
            val capabilities = CapabilitySnapshot(
                mapOf(
                    FeatureKey.CONNECT_SYNC to FeatureState.Ready("connect"),
                    FeatureKey.YOUTUBE_SIGN_IN to FeatureState.Ready("youtube-auth"),
                ),
            )
            setContent {
                AccountTestTheme {
                    ConnectSettingsCard(
                        ui = ui,
                        connect = connect,
                        onGoogleSignIn = { Result.failure(IllegalStateException("picker")) },
                        ytSignedIn = ytSignedIn,
                        onSignIn = { signInClicks++ },
                        onSignOut = {
                            signOutClicks++
                            ui = ConnectUi()
                            ytSignedIn = false
                            Result.success(Unit)
                        },
                        onToast = { toasts.add(it) },
                        capabilities = capabilities,
                    )
                }
            }
            waitForIdle()
            onAllNodesWithText("Выйти").assertCountEquals(0)
            onNodeWithTag("account-sign-out").assertIsDisplayed()
            onNodeWithText("Выйти из аккаунта").assertIsDisplayed()
            onNodeWithTag("account-sign-in-not-yet").assertDoesNotExist()
            onNodeWithTag("account-sign-out").performClick()
            waitForIdle()
            assertEquals(1, signOutClicks)
            assertEquals(listOf("Вы вышли"), toasts)
            // Guest mode returns: sign-out disappears and the single unified sign-in action is available again.
            onNodeWithTag("account-sign-out").assertDoesNotExist()
            onNodeWithTag("account-signin").assertIsDisplayed().performClick()
            waitForIdle()
            assertEquals(1, signInClicks)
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
