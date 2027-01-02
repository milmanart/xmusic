package win.milmanart.xmusic.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.connect.IncomingLinkPrompt
import win.milmanart.xmusic.connect.LinkAttemptPhase
import win.milmanart.xmusic.connect.OutgoingLinkAttempt
import win.milmanart.xmusic.connect.linkShownReference
import win.milmanart.xmusic.tr

@OptIn(ExperimentalTestApi::class)
class AccountSignInUiTest {
    private val keyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private fun ytUri(sender: String = "sender-1", sid: String = "sid-1") =
        "xmusic://yt-sync?d=$sender&s=$sid&k=$keyB64"

    @Test
    fun automaticOfferValidationRequiresSenderAndDerivedReference() {
        val raw = ytUri("sender-1", "sid-ref")
        val ref = linkShownReference("sid-ref")
        assertEquals(6, ref.length)
        assertTrue(ref.all { it.isDigit() })
        val ok = validateAutomaticOffer(raw, "sender-1", ref)
        assertTrue(ok != null)
        assertNull(validateAutomaticOffer(raw, "sender-2", ref), "wrong sender must be rejected")
        assertNull(validateAutomaticOffer(raw, "sender-1", "000000".let { if (it == ref) "111111" else it }))
        assertNull(validateAutomaticOffer("https://example.com", "sender-1", ref))
        assertNull(validateAutomaticOffer("xmusic://pair?c=123456", "sender-1", ref))
    }

    @Test
    fun errorAndPlatformHelpersNeverEchoRawText() {
        Lang.set("ru")
        assertEquals("Вход отклонён на другом устройстве", linkEndedMessage("declined"))
        assertEquals("Время ожидания истекло — попробуйте ещё раз", linkEndedMessage("expired"))
        assertEquals("Не удалось завершить вход", linkEndedMessage("SECRET-MARKER"))
        assertTrue("SECRET-MARKER" !in linkEndedMessage("SECRET-MARKER"))
        val safe = safeReceiveErrorMessage(RuntimeException("SECRET-MARKER token=abc"))
        assertTrue("SECRET-MARKER" !in safe)
        assertEquals("Android", platformDisplayName("android"))
        assertEquals("Windows", platformDisplayName("windows"))
        assertNull(platformDisplayName(""))
    }

    @Test
    fun automaticReceiveDialogValidatesShownPasteAndSurfacesErrorFallbacks() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val raw = ytUri("sender-1", "sid-recv")
            val ref = linkShownReference("sid-recv")
            val attempt = OutgoingLinkAttempt(
                attempt = 3,
                rid = "rid-1",
                toDeviceId = "sender-1",
                expiresTs = Long.MAX_VALUE,
                ref = ref,
                phase = LinkAttemptPhase.SHOWN,
            )
            val received = mutableListOf<Triple<String, String, String>>()
            var error by mutableStateOf<String?>(null)
            var attemptState by mutableStateOf<OutgoingLinkAttempt?>(attempt)
            var busy by mutableStateOf(false)
            var authorizing by mutableStateOf(false)
            var cancelClicks = 0
            var retryClicks = 0
            var closeClicks = 0
            var localClicks = 0
            var manualClicks = 0
            setContent {
                AccountTestTheme {
                    AutomaticLinkReceiveDialog(
                        attempt = attemptState,
                        busy = busy,
                        error = error,
                        authorizing = authorizing,
                        onCancel = { cancelClicks++ },
                        onRetry = { retryClicks++ },
                        onClose = { closeClicks++ },
                        onReceive = { rawUri, rid, sender, _ -> received.add(Triple(rawUri, rid, sender)) },
                        onLocalYouTube = { localClicks++ },
                        onManualQr = { manualClicks++ },
                    )
                }
            }
            waitForIdle()
            // Windows: masked paste field with disabled submit until valid.
            onNodeWithTag("account-signin-dialog").assertIsDisplayed()
            onNodeWithTag("link-qr-submit").assertIsNotEnabled()
            onNodeWithTag("link-qr-field").performTextInput("not-a-qr")
            waitForIdle()
            onNodeWithTag("link-qr-submit").performClick()
            waitForIdle()
            assertTrue(received.isEmpty())
            onNodeWithText("Это не QR-код xMusic").assertExists()

            // Wrong sender is rejected locally before the host callback.
            onNodeWithTag("link-qr-field").performTextInput(ytUri("sender-evil", "sid-recv"))
            waitForIdle()
            onNodeWithTag("link-qr-submit").performClick()
            waitForIdle()
            assertTrue(received.isEmpty())

            onNodeWithTag("link-qr-field").performTextInput(raw)
            waitForIdle()
            onNodeWithTag("link-qr-submit").performClick()
            waitForIdle()
            assertEquals(1, received.size)
            assertEquals(raw, received[0].first)
            assertEquals("rid-1", received[0].second)
            assertEquals("sender-1", received[0].third)

            // Saving state has no cancel/close escape while save + ACK are in flight.
            runOnUiThread { busy = true }
            waitForIdle()
            onNodeWithTag("account-signin-saving").assertIsDisplayed()
            onAllNodesWithText("Отмена").assertCountEquals(0)

            // Authorizing shows the Google confirmation step with cancel.
            runOnUiThread {
                busy = false
                attemptState = null
                authorizing = true
            }
            waitForIdle()
            onNodeWithTag("account-signin-authorizing").assertIsDisplayed()
            onNodeWithTag("link-qr-cancel").performClick()
            waitForIdle()
            assertEquals(1, cancelClicks)

            // Error state exposes retry, Android local-YouTube fallback, manual QR compatibility and close.
            runOnUiThread {
                authorizing = false
                error = "Нет связи с сервером"
            }
            waitForIdle()
            onNodeWithTag("account-signin-retry").performClick()
            onNodeWithTag("account-signin-local-youtube").performClick()
            onNodeWithTag("account-signin-manual-qr").performClick()
            onNodeWithTag("account-signin-close").performClick()
            waitForIdle()
            assertEquals(1, retryClicks)
            assertEquals(1, localClicks)
            assertEquals(1, manualClicks)
            assertEquals(1, closeClicks)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun autoShareDialogShowsQrMarksShownHidesAfterPullAndClosesOnAck() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val uri = ytUri("phone-b", "sid-share")
            val ref = linkShownReference("sid-share")
            val prompt = IncomingLinkPrompt(
                rid = "rid-share",
                fromDeviceId = "pc-a",
                fromName = "Alex PC",
                platform = "windows",
                expiresTs = Long.MAX_VALUE,
                promptId = 1,
            )
            var offer by mutableStateOf(YtSyncOfferUi(uri = uri, remainingSec = 60, generation = 1, linkId = "rid-share", ref = ref))
            var marked = mutableListOf<Pair<String, String>>()
            var done = 0
            var declined = 0
            val copied = mutableListOf<String>()
            setContent {
                AccountTestTheme {
                    AutoLinkShareDialog(
                        prompt = prompt,
                        offer = offer,
                        desktopMode = false,
                        onMarkShown = { rid, r -> marked.add(rid to r) },
                        onDecline = { declined++ },
                        onDone = { done++ },
                        onCopyText = { copied.add(it) },
                    )
                }
            }
            waitForIdle()
            onNodeWithTag("auto-link-share-dialog").assertIsDisplayed()
            onNodeWithText("Alex PC", substring = true).assertExists()
            onNodeWithText("Windows", substring = true).assertExists()
            onNodeWithTag("share-link-qr").assertExists()
            waitForIdle()
            assertEquals(listOf("rid-share" to ref), marked, "markShown fires once with rid + derived ref")

            // Copy-link fallback for Windows receiver stays available on Android before first pull.
            onNodeWithTag("share-link-copy").performClick()
            waitForIdle()
            assertEquals(listOf(uri), copied)

            // First valid pull hides QR and copy immediately; dialog stays open waiting for ACK.
            runOnUiThread { offer = offer.copy(uri = null, remainingSec = 60, sent = true) }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithTag("share-link-copy").assertDoesNotExist()
            onNodeWithTag("share-link-saving").assertIsDisplayed()
            assertEquals(0, done)

            // Positive ACK fires onDone; a stale offer from another prompt must not close/draw this one.
            runOnUiThread {
                offer = YtSyncOfferUi(uri = uri, remainingSec = 50, generation = 99, linkId = "other-rid", ref = "123456")
            }
            waitForIdle()
            onNodeWithTag("share-link-qr").assertDoesNotExist()
            onNodeWithTag("share-link-loading").assertIsDisplayed()
            assertEquals(0, done)

            runOnUiThread { offer = offer.copy(linkId = "rid-share", ref = ref, done = true) }
            waitForIdle()
            waitForIdle()
            assertEquals(1, done)
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun autoShareDialogShowsErrorAndDeclineAndDesktopHasNoCopy() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("ru")
        try {
            val prompt = IncomingLinkPrompt(
                rid = "rid-err",
                fromDeviceId = "android-a",
                fromName = "Pixel",
                platform = "android",
                expiresTs = Long.MAX_VALUE,
            )
            var offer by mutableStateOf(
                YtSyncOfferUi(linkId = "rid-err", error = "not_signed_in", generation = 2),
            )
            var declined = 0
            setContent {
                AccountTestTheme {
                    AutoLinkShareDialog(
                        prompt = prompt,
                        offer = offer,
                        desktopMode = true,
                        onMarkShown = { _, _ -> },
                        onDecline = { declined++ },
                        onDone = {},
                    )
                }
            }
            waitForIdle()
            onNodeWithText("Android", substring = true).assertExists()
            onNodeWithText("Сначала войдите в YouTube Music").assertExists()
            onNodeWithTag("share-link-copy").assertDoesNotExist()
            onNodeWithTag("share-link-decline").performClick()
            waitForIdle()
            assertEquals(1, declined)

            // Expired offer shows expired, never an endless "creating" spinner.
            runOnUiThread { offer = YtSyncOfferUi(linkId = "rid-err", remainingSec = 0, generation = 2) }
            waitForIdle()
            onNodeWithText("Код истёк").assertExists()
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun coldStartGoogleOfferPredicateMatchesPostLogoutAndGuardRules() {
        fun allowed(
            claimAvailable: Boolean = true,
            capabilitySettled: Boolean = true,
            blockingModal: Boolean = false,
            connectAllowed: Boolean = true,
            signInAllowed: Boolean = true,
            linked: Boolean = false,
            signedIn: Boolean = false,
            signOutPending: Boolean = false,
            pickerAvailable: Boolean = true,
            online: Boolean = true,
        ) = canAutoOfferColdStartGoogleSignIn(
            claimAvailable, capabilitySettled, blockingModal, connectAllowed, signInAllowed,
            linked, signedIn, signOutPending, pickerAvailable, online,
        )
        // Successful logout leaves linked=false / signedIn=false / signOutPending=false (manual.unlink is ignored).
        assertTrue(allowed(), "next cold launch after logout must offer Google again")
        assertFalse(allowed(claimAvailable = false), "one process-scoped latch per cold launch")
        assertFalse(allowed(capabilitySettled = false), "unknown/probing capabilities must not consume the latch")
        assertFalse(allowed(blockingModal = true), "Focus/update/account-deletion modal defers the offer")
        assertFalse(allowed(connectAllowed = false) || allowed(signInAllowed = false), "capabilities gate the offer")
        assertFalse(allowed(linked = true) || allowed(signedIn = true), "already signed-in devices never auto-offer")
        assertFalse(allowed(signOutPending = true), "unfinished sign-out cleanup waits")
        assertFalse(allowed(pickerAvailable = false) || allowed(online = false), "picker/network required")
    }
}

@androidx.compose.runtime.Composable
private fun AccountTestTheme(content: @androidx.compose.runtime.Composable () -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme()) {
        CompositionLocalProvider(
            LocalX provides DarkX,
            LocalFont provides FontFamily.Default,
            content = content,
        )
    }
}
