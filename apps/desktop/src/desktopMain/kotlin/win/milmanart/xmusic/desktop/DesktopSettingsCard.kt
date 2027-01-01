package win.milmanart.xmusic.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.desktop.discord.DesktopDiscordCard
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.Btn
import win.milmanart.xmusic.ui.CapabilityStatusRow
import win.milmanart.xmusic.ui.Card
import win.milmanart.xmusic.ui.LocalShortcutState
import win.milmanart.xmusic.ui.LocalX
import win.milmanart.xmusic.ui.StatusLine
import win.milmanart.xmusic.ui.t
import win.milmanart.xmusic.ui.trackTextInputFocus

/**
 * Desktop-only settings card rendered inside the shared Settings page.
 *
 * In the normal user UI only user-facing desktop integrations (Discord) are shown: Connect uses the release
 * production broker, close-to-tray works whenever the tray is installed, and SMTC/sleep inhibition run
 * automatically. Technical broker/tray/capability diagnostics appear only while developer mode is enabled.
 */
@Composable
fun DesktopSettingsCard(graph: DesktopGraph, developerMode: Boolean) {
    if (developerMode) {
        DeveloperDesktopSettingsCard(graph)
        Spacer(Modifier.height(14.dp))
    }
    DesktopDiscordCard(graph)
}

@Composable
private fun DeveloperDesktopSettingsCard(graph: DesktopGraph) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val prefs = graph.prefs
    val snapshot by graph.capabilities.snapshot.collectAsStateWithLifecycle()
    val integration = graph.integration
    val shortcuts = LocalShortcutState.current
    val scope = rememberCoroutineScope()

    var brokerUrl by remember { mutableStateOf(prefs.get(DesktopConnectConfig.PREF_URL).orEmpty()) }
    var connectNote by remember { mutableStateOf<String?>(null) }
    val connectConfig = graph.connectConfig
    val effectiveBrokerUrl = (connectConfig as? DesktopConnectConfig.Configured)?.url
    val builtInBrokerUrl = if (graph.releaseMode) DesktopReleaseDefaults.RELEASE_CONNECT_BROKER_URL else null

    fun disableConnect() {
        scope.launch {
            withContext(Dispatchers.IO) { prefs.put(DesktopConnectConfig.PREF_ENABLED, "0") }
            connectNote = if (langRu) "Сохранено. Перезапустите xMusic, чтобы отключить синхронизацию."
            else "Saved. Restart xMusic to turn device sync off."
        }
    }

    Card(tr("Компьютер (режим разработчика)", "Desktop (developer mode)")) {
        // ---- Developer diagnostics: Connect broker override, tray/SMTC/sleep capability states ----
        CapabilityStatusRow(
            tr("Синхронизация устройств (Connect)", "Device sync (Connect)"),
            snapshot[FeatureKey.CONNECT_SYNC],
            testTag = "desktop-capability-CONNECT_SYNC",
        )
        Spacer(Modifier.height(6.dp))
        Text(
            tr("Адрес брокера Connect (wss://; изменения применяются после перезапуска)", "Connect broker address (wss://; applies after restart)"),
            style = t(13, color = x.onSurfaceVariant),
        )
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
        ) {
            if (brokerUrl.isEmpty()) {
                Text(effectiveBrokerUrl ?: builtInBrokerUrl ?: "wss://host/v1/ws", style = t(14, color = x.outline))
            }
            BasicTextField(
                value = brokerUrl,
                onValueChange = { brokerUrl = it; connectNote = null },
                singleLine = true,
                textStyle = t(14),
                cursorBrush = SolidColor(x.primary),
                modifier = Modifier.fillMaxWidth()
                    .testTag("desktop-connect-url")
                    .trackTextInputFocus("desktop-connect-url", shortcuts),
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(tr("Сохранить и включить", "Save and enable"), null, primary = true) {
                if (brokerUrl.isBlank() && builtInBrokerUrl != null) {
                    // Release build, empty field: enable with the built-in production broker.
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            prefs.put(DesktopConnectConfig.PREF_URL, null)
                            prefs.put(DesktopConnectConfig.PREF_ENABLED, "1")
                        }
                        brokerUrl = ""
                        connectNote = if (langRu) "Сохранено. Перезапустите xMusic, чтобы включить встроенный брокер."
                        else "Saved. Restart xMusic to enable the built-in broker."
                    }
                } else {
                    val check = DesktopConnectConfig.validateUrl(brokerUrl)
                    if (check is UrlCheck.Valid) {
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                prefs.put(DesktopConnectConfig.PREF_URL, check.url)
                                prefs.put(DesktopConnectConfig.PREF_ENABLED, "1")
                            }
                            brokerUrl = check.url
                            connectNote = if (langRu) "Сохранено. Перезапустите xMusic, чтобы применить адрес."
                            else "Saved. Restart xMusic to apply the broker address."
                        }
                    } else {
                        val problem = (check as UrlCheck.Invalid).problem
                        val state = connectCapabilityState(DesktopConnectConfig.Invalid(problem), null, false)
                        connectNote = (state as? FeatureState.Unavailable)?.message
                            ?: (if (langRu) "Некорректный адрес" else "Invalid address")
                    }
                }
            }
            Btn(tr("Выключить", "Disable"), null, primary = false) { disableConnect() }
        }
        if (System.getenv(DesktopConnectConfig.ENV_URL).orEmpty().isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            StatusLine(
                tr(
                    "Переменная окружения XMUSIC_CONNECT_URL задана и переопределяет адрес из профиля.",
                    "XMUSIC_CONNECT_URL is set and overrides the profile address.",
                ),
            )
        }
        connectNote?.let { note ->
            Spacer(Modifier.height(6.dp))
            StatusLine(note)
        }
        Spacer(Modifier.height(14.dp))

        if (!integration.hotkeys.isSupported) {
            CapabilityStatusRow(
                tr("Глобальные горячие клавиши", "Global hotkeys"),
                snapshot[FeatureKey.GLOBAL_HOTKEYS],
                testTag = "desktop-capability-GLOBAL_HOTKEYS",
            )
            Spacer(Modifier.height(6.dp))
        }
        CapabilityStatusRow(
            tr("Системный трей", "System tray"),
            snapshot[FeatureKey.SYSTEM_TRAY],
            testTag = "desktop-capability-SYSTEM_TRAY",
        )
        Spacer(Modifier.height(6.dp))
        CapabilityStatusRow(
            tr("Медиасессия ОС (SMTC)", "OS media session (SMTC)"),
            snapshot[FeatureKey.MEDIA_SESSION],
            testTag = "desktop-capability-MEDIA_SESSION",
        )
        CapabilityStatusRow(
            tr("Удержание сна при воспроизведении", "Sleep inhibition during playback"),
            snapshot[FeatureKey.SLEEP_INHIBIT],
            testTag = "desktop-capability-SLEEP_INHIBIT",
        )
    }
}
