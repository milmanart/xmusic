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
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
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
import win.milmanart.xmusic.ui.SetRow
import win.milmanart.xmusic.ui.StatusLine
import win.milmanart.xmusic.ui.t
import win.milmanart.xmusic.ui.trackTextInputFocus

/**
 * Desktop-only settings card rendered inside the shared Settings page.
 *
 * Covers the desktop-specific surfaces:
 * - Connect broker address (the Windows release image has a built-in default; a custom/local override is optional
 *   and validated, saved to `prefs.json`, endpoint changes apply after a restart);
 * - close-to-tray (release default on, explicit opt-out persisted; only offered when the tray icon is installed);
 * - status-only rows for unsupported OS bridges (the global hotkey editor lives in the Hotkeys tab and is owned by
 *   [DesktopHotkeyController] in the graph).
 *
 * Capability rows for unsupported bridges are shown so an unavailable surface explains its reason instead of
 * offering a dead switch. Disk writes run on `Dispatchers.IO`, never on the EDT.
 */
@Composable
fun DesktopSettingsCard(graph: DesktopGraph) {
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
    val connectConfigured = connectConfig is DesktopConnectConfig.Configured
    val effectiveBrokerUrl = (connectConfig as? DesktopConnectConfig.Configured)?.url
    val builtInBrokerUrl = if (graph.releaseMode) DesktopReleaseDefaults.RELEASE_CONNECT_BROKER_URL else null
    var showBrokerEditor by remember(connectConfig) { mutableStateOf(!connectConfigured) }
    var closeToTray by remember { mutableStateOf(graph.isCloseToTrayEnabled()) }

    fun disableConnect() {
        scope.launch {
            withContext(Dispatchers.IO) { prefs.put(DesktopConnectConfig.PREF_ENABLED, "0") }
            connectNote = if (langRu) "Сохранено. Перезапустите xMusic, чтобы отключить синхронизацию."
            else "Saved. Restart xMusic to turn device sync off."
        }
    }

    Card(tr("Компьютер", "Desktop")) {
        // ---- Connect broker (release default built in; custom/local override optional) ----
        CapabilityStatusRow(
            tr("Синхронизация устройств (Connect)", "Device sync (Connect)"),
            snapshot[FeatureKey.CONNECT_SYNC],
            testTag = "desktop-capability-CONNECT_SYNC",
        )
        Spacer(Modifier.height(6.dp))
        if (connectConfigured && !showBrokerEditor && effectiveBrokerUrl != null) {
            val usingBuiltIn = prefs.get(DesktopConnectConfig.PREF_URL).isNullOrBlank()
            Text(
                if (usingBuiltIn) {
                    tr("Используется встроенный брокер: $effectiveBrokerUrl", "Using the built-in broker: $effectiveBrokerUrl")
                } else {
                    tr("Текущий адрес брокера: $effectiveBrokerUrl", "Current broker address: $effectiveBrokerUrl")
                },
                style = t(13, color = x.onSurfaceVariant),
            )
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Btn(
                    tr("Другой адрес брокера", "Use another broker"),
                    null,
                    primary = false,
                    modifier = Modifier.testTag("desktop-connect-override"),
                ) { showBrokerEditor = true }
                Btn(tr("Выключить", "Disable"), null, primary = false) { disableConnect() }
            }
        } else {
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
                if (connectConfigured) {
                    Btn(tr("Отмена", "Cancel"), null, primary = false) {
                        brokerUrl = prefs.get(DesktopConnectConfig.PREF_URL).orEmpty()
                        connectNote = null
                        showBrokerEditor = false
                    }
                } else {
                    Btn(tr("Выключить", "Disable"), null, primary = false) { disableConnect() }
                }
            }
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

        // ---- Global hotkeys: status-only here; the editor lives in the Hotkeys tab supplied by the UI contract ----
        val switchColors = SwitchDefaults.colors(
            checkedThumbColor = x.bg,
            checkedTrackColor = x.primary,
            uncheckedThumbColor = x.outline,
            uncheckedTrackColor = x.surfaceContainerHigh,
            uncheckedBorderColor = x.outlineVariant,
        )
        if (!integration.hotkeys.isSupported) {
            CapabilityStatusRow(
                tr("Глобальные горячие клавиши", "Global hotkeys"),
                snapshot[FeatureKey.GLOBAL_HOTKEYS],
                testTag = "desktop-capability-GLOBAL_HOTKEYS",
            )
            Spacer(Modifier.height(6.dp))
        }

        // ---- Close to tray ----
        val tray = integration.tray
        if (tray.isSupported) {
            SetRow(
                tr("Сворачивать в трей при закрытии", "Close to system tray"),
                if (tray.isInstalled) tr("Окно скрывается, музыка продолжает играть", "The window hides and music keeps playing")
                else tr("Значок в трее не установлен — закрытие окна завершает приложение", "Tray icon is not installed — closing the window quits the app"),
            ) {
                Switch(
                    checked = closeToTray && tray.isInstalled,
                    enabled = tray.isInstalled,
                    onCheckedChange = { on ->
                        closeToTray = on
                        scope.launch {
                            withContext(Dispatchers.IO) {
                                // Persist explicit "0"/"1": an absent key follows the Windows release default (on).
                                prefs.put(DesktopReleaseDefaults.PREF_CLOSE_TO_TRAY, if (on) "1" else "0")
                            }
                        }
                    },
                    colors = switchColors,
                )
            }
            if (!tray.isInstalled) {
                Spacer(Modifier.height(4.dp))
                CapabilityStatusRow(
                    tr("Системный трей", "System tray"),
                    snapshot[FeatureKey.SYSTEM_TRAY],
                    testTag = "desktop-capability-SYSTEM_TRAY",
                )
            }
        } else {
            CapabilityStatusRow(
                tr("Системный трей", "System tray"),
                snapshot[FeatureKey.SYSTEM_TRAY],
                testTag = "desktop-capability-SYSTEM_TRAY",
            )
        }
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
    Spacer(Modifier.height(14.dp))
    // Collapsible Discord section (opt-in RPC, filters, checkout); status stays local to the desktop card.
    DesktopDiscordCard(graph)
}
