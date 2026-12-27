package win.milmanart.xmusic.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.Btn
import win.milmanart.xmusic.ui.CapabilityStatusRow
import win.milmanart.xmusic.ui.Card
import win.milmanart.xmusic.ui.LocalX
import win.milmanart.xmusic.ui.SetRow
import win.milmanart.xmusic.ui.StatusLine
import win.milmanart.xmusic.ui.t

/**
 * Desktop-only settings card rendered inside the shared Settings page.
 *
 * Covers the desktop-specific surfaces that are intentionally opt-in:
 * - Connect broker address (validated, saved to `prefs.json`; endpoint changes apply after a restart);
 * - OS-global hotkeys (`hotkeys.enabled`, registered immediately, conflicts reported and rolled back);
 * - close-to-tray (only offered when the tray icon is really installed).
 *
 * Capability rows for the OS bridges are always shown so an unavailable surface explains its reason instead of
 * offering a dead switch.
 */
@Composable
fun DesktopSettingsCard(graph: DesktopGraph) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val prefs = graph.prefs
    val snapshot by graph.capabilities.snapshot.collectAsStateWithLifecycle()
    val integration = graph.integration

    var brokerUrl by remember { mutableStateOf(prefs.get(DesktopConnectConfig.PREF_URL).orEmpty()) }
    var connectNote by remember { mutableStateOf<String?>(null) }
    var hotkeysOn by remember { mutableStateOf(integration.hotkeys.isActive) }
    var hotkeyError by remember { mutableStateOf<String?>(null) }
    var closeToTray by remember { mutableStateOf(prefs.get(PREF_CLOSE_TO_TRAY) == "1") }

    fun toggleHotkeys(on: Boolean) {
        hotkeyError = null
        if (!on) {
            prefs.put(PREF_HOTKEYS_ENABLED, null)
            integration.hotkeys.unregisterAll()
            hotkeysOn = false
            graph.refreshIntegrationCapabilities()
            return
        }
        val ok = integration.hotkeys.register(DESKTOP_HOTKEYS.mapValues { (_, action) -> action(graph.player) })
        if (ok) {
            prefs.put(PREF_HOTKEYS_ENABLED, "1")
            hotkeysOn = true
        } else {
            hotkeysOn = false
            prefs.put(PREF_HOTKEYS_ENABLED, null)
            hotkeyError = integration.hotkeys.failureReason
        }
        graph.refreshIntegrationCapabilities()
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
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Btn(tr("Сохранить и включить", "Save and enable"), null, primary = true) {
                val check = DesktopConnectConfig.validateUrl(brokerUrl)
                if (check is UrlCheck.Valid) {
                    prefs.put(DesktopConnectConfig.PREF_URL, check.url)
                    prefs.put(DesktopConnectConfig.PREF_ENABLED, "1")
                    brokerUrl = check.url
                    connectNote = if (langRu) "Сохранено. Перезапустите xMusic, чтобы применить адрес."
                    else "Saved. Restart xMusic to apply the broker address."
                } else {
                    val problem = (check as UrlCheck.Invalid).problem
                    val state = connectCapabilityState(DesktopConnectConfig.Invalid(problem), null, false)
                    connectNote = (state as? win.milmanart.xmusic.capability.FeatureState.Unavailable)?.message
                        ?: (if (langRu) "Некорректный адрес" else "Invalid address")
                }
            }
            Btn(tr("Выключить", "Disable"), null, primary = false) {
                prefs.put(DesktopConnectConfig.PREF_ENABLED, "0")
                connectNote = if (langRu) "Сохранено. Перезапустите xMusic, чтобы отключить синхронизацию."
                else "Saved. Restart xMusic to turn device sync off."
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

        // ---- Global hotkeys (opt-in; no dead switch when unavailable) ----
        if (integration.hotkeys.isSupported) {
            SetRow(
                tr("Глобальные горячие клавиши", "Global hotkeys"),
                tr(
                    "Ctrl+Alt+Пробел — плей/пауза, Ctrl+Alt+←/→ — предыдущий/следующий трек",
                    "Ctrl+Alt+Space — play/pause, Ctrl+Alt+←/→ — previous/next track",
                ),
            ) {
                Switch(
                    checked = hotkeysOn && integration.hotkeys.isActive,
                    onCheckedChange = { on -> toggleHotkeys(on) },
                )
            }
            hotkeyError?.let { reason ->
                Spacer(Modifier.height(4.dp))
                StatusLine(
                    tr("Не удалось зарегистрировать: $reason", "Could not register: $reason"),
                )
            }
            if (!integration.hotkeys.isActive) {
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
                        prefs.put(PREF_CLOSE_TO_TRAY, if (on) "1" else null)
                    },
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
