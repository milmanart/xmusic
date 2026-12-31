package win.milmanart.xmusic.desktop

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.font.FontFamily
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.ui.ConnectSettingsCard
import win.milmanart.xmusic.ui.DarkX
import win.milmanart.xmusic.ui.DesktopAccountUi
import win.milmanart.xmusic.ui.LocalFont
import win.milmanart.xmusic.ui.LocalX
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class ConnectDeleteFlowUiTest {
    private class TestPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        @Synchronized override fun get(key: String): String? = map[key]
        @Synchronized override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    @Test
    fun deleteSyncDataPickerReplacementNeverSendsAccountDeleteToReplacementSession() = runDesktopComposeUiTest(width = 900, height = 1600) {
        val previous = Lang.current
        Lang.set("en")
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val prefs = TestPrefs()
            val client = ConnectClient(
                http = http,
                secrets = InMemorySecretStore(),
                prefs = prefs,
                device = { DeviceInfo("Test PC", "windows", "test", "1.0") },
                urlProvider = { broker.url() },
                userAgent = "xMusic/test",
            )
            val pickerEntered = CompletableDeferred<Unit>()
            val finishPicker = CompletableDeferred<String>()
            val toasts = CopyOnWriteArrayList<String>()
            try {
                assertTrue(runBlocking { client.pair("123456") }.isSuccess)
                waitUntil(timeoutMillis = 5_000L) { client.ui.value.ready }
                val ticketA = client.syncSession.value
                assertTrue(ticketA != null && client.isCurrent(ticketA))
                setContent {
                    MaterialTheme(colorScheme = darkColorScheme()) {
                        CompositionLocalProvider(LocalX provides DarkX, LocalFont provides FontFamily.Default) {
                            val ui by client.ui.collectAsState()
                            ConnectSettingsCard(
                                ui = ui,
                                connect = client,
                                onGoogleSignIn = { challenge ->
                                    pickerEntered.complete(Unit)
                                    Result.success(finishPicker.await())
                                },
                                onToast = { toasts.add(it) },
                                desktopAccount = DesktopAccountUi(),
                            )
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Delete sync data").assertIsDisplayed().performClick()
                waitForIdle()
                onNodeWithText("Delete").assertIsDisplayed().performClick()
                waitUntil(timeoutMillis = 5_000L) { pickerEntered.isCompleted }
                assertEquals("a1", client.ui.value.accountId)

                // Replace A with B on the same client while the Google picker for A's deletion is suspended.
                broker.nextIdentity("a2", "dev2", "tok-b")
                assertTrue(runBlocking { client.pair("654321") }.isSuccess)
                waitUntil(timeoutMillis = 5_000L) { client.ui.value.ready && client.ui.value.accountId == "a2" && client.ui.value.deviceId == "dev2" }
                val ticketB = client.syncSession.value
                assertTrue(ticketB != null && client.isCurrent(ticketB))

                finishPicker.complete("fake-id-token")
                waitUntil(timeoutMillis = 10_000L) { toasts.isNotEmpty() }
                assertTrue(
                    broker.receivedMessages("account.delete").isEmpty(),
                    "stale deletion confirmation must never transmit account.delete through replacement session B",
                )
                assertTrue(client.ui.value.linked && client.ui.value.ready)
                assertEquals("a2", client.ui.value.accountId)
                assertTrue(client.isCurrent(ticketB))
            } finally {
                finishPicker.complete("cleanup-token")
                client.close()
                http.close()
                Lang.set(previous)
            }
        }
    }
}
