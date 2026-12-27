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
 * Covers the desktop-specific surfaces that are intentionally opt-in:
 * - Connect broker address (validated, saved to `prefs.json`; endpoint changes apply after a restart);
 * - OS-global hotkeys (`hotkeys.enabled`, registered immediately on IO, conflicts reported and rolled back);
 * - close-to-tray (only offered when the tray icon is really installed).
 *
 * Capability rows for the OS bridges are always shown so an unavailable surface explains its reason instead of
 * offering a dead switch. Disk writes and native hotkey registration run on `Dispatchers.IO`, never on the EDT.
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
    var hotkeysBusy by remember { mutableStateOf(false) }
    var hotkeyError by remember { mutableStateOf<String?>(null) }
    var closeToTray by remember { mutableStateOf(prefs.get(PREF_CLOSE_TO_TRAY) == "1") }
    val hotkeysActive = snapshot[FeatureKey.GLOBAL_HOTKEYS] is FeatureState.Ready

    fun toggleHotkeys(on: Boolean) {
        if (hotkeysBusy) return
        hotkeysBusy = true
        hotkeyError = null
        scope.launch {
            val error = withContext(Dispatchers.IO) {
                if (!on) {
                    prefs.put(PREF_HOTKEYS_ENABLED, null)
                    integration.hotkeys.unregisterAll()
                    null
                } else {
                    val ok = integration.hotkeys.register(
                        DESKTOP_HOTKEYS.mapValues { (_, action) -> action(graph.player) },
                    )
                    if (ok) {
                        prefs.put(PREF_HOTKEYS_ENABLED, "1")
                        null
                    } else {
                        prefs.put(PREF_HOTKEYS_ENABLED, null)
                        integration.hotkeys.failureReason ?: "registration failed"
                    }
                }
            }
            hotkeyError = error
            hotkeysBusy = false
            graph.refreshIntegrationCapabilities()
        }
    }

    Card(tr("Компьютер", "Desktop")) {
        // ---- Connect broker (opt-in; endpoint changes take effect after restart) ----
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
                Text("wss://broker.example/v1/ws", style = t(14, color = x.outline))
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
            Btn(tr("Выключить", "Disable"), null, primary = false) {
                scope.launch {
                    withContext(Dispatchers.IO) { prefs.put(DesktopConnectConfig.PREF_ENABLED, "0") }
                    connectNote = if (langRu) "Сохранено. Перезапустите xMusic, чтобы отключить синхронизацию."
                    else "Saved. Restart xMusic to turn device sync off."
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

        // ---- Global hotkeys (opt-in; no dead switch when unavailable; state is derived from capabilities) ----
        val switchColors = SwitchDefaults.colors(
            checkedThumbColor = x.bg,
            checkedTrackColor = x.primary,
            uncheckedThumbColor = x.outline,
            uncheckedTrackColor = x.surfaceContainerHigh,
            uncheckedBorderColor = x.outlineVariant,
        )
        if (integration.hotkeys.isSupported) {
            SetRow(
                tr("Глобальные горячие клавиши", "Global hotkeys"),
                tr(
                    "Ctrl+Alt+Пробел — плей/пауза, Ctrl+Alt+←/→ — предыдущий/следующий трек",
                    "Ctrl+Alt+Space — play/pause, Ctrl+Alt+←/→ — previous/next track",
                ),
            ) {
                Switch(
                    checked = hotkeysActive,
                    enabled = !hotkeysBusy,
                    onCheckedChange = { on -> toggleHotkeys(on) },
                    colors = switchColors,
                )
            }
            hotkeyError?.let { reason ->
                Spacer(Modifier.height(4.dp))
                StatusLine(tr("Не удалось зарегистрировать: $reason", "Could not register: $reason"))
            }
            if (!hotkeysActive) {
                Spacer(Modifier.height(4.dp))
                CapabilityStatusRow(
                    tr("Состояние горячих клавиш", "Hotkey status"),
                    snapshot[FeatureKey.GLOBAL_HOTKEYS],
                    testTag = "desktop-capability-GLOBAL_HOTKEYS",
                )
            }
        } else {
            CapabilityStatusRow(
                tr("Глобальные горячие клавиши", "Global hotkeys"),
                snapshot[FeatureKey.GLOBAL_HOTKEYS],
                testTag = "desktop-capability-GLOBAL_HOTKEYS",
            )
        }
        Spacer(Modifier.height(6.dp))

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
                                prefs.put(PREF_CLOSE_TO_TRAY, if (on) "1" else null)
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
}

private const val PREF_HOTKEYS_ENABLED = "hotkeys.enabled"
private const val PREF_CLOSE_TO_TRAY = "ui.closeToTray"

/** Default global shortcuts (also used by Main at startup when `hotkeys.enabled=1`). */
internal val DESKTOP_HOTKEYS: Map<String, (win.milmanart.xmusic.player.Player) -> () -> Unit> = linkedMapOf(
    "Ctrl+Alt+Space" to { p -> { p.toggle() } },
    "Ctrl+Alt+Right" to { p -> { p.next() } },
    "Ctrl+Alt+Left" to { p -> { p.prev() } },
)
