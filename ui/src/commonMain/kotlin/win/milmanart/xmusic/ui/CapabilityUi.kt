package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode

/**
 * UI policy for [CapabilitySnapshot] from `:base` (CapabilityRegistry).
 *
 * Rules:
 * - a `null` snapshot means "legacy caller" (Android app before the registry is wired): every helper says
 *   "available/interactive", so the UI behaves exactly as before;
 * - with a snapshot, ready/degraded/needs-consent features may offer their control, everything else only shows an
 *   honest status row with the reason — never a clickable switch that does nothing;
 * - the registry itself performs no actions: the UI never invents a consent/download callback.
 */

/** How a settings control should be rendered for a capability. */
enum class CapabilityControl { INTERACTIVE, STATUS_ONLY, HIDDEN }

/** True for states that can actually do something or ask the user for consent (Ready, Degraded, NeedsConsent). */
fun capabilityIsInteractive(state: FeatureState): Boolean = when (state) {
    is FeatureState.Ready, is FeatureState.Degraded, is FeatureState.NeedsConsent -> true
    FeatureState.Unknown, FeatureState.Probing, is FeatureState.Unavailable -> false
}

/** True only for states that can do useful work right now (Ready, Degraded). */
fun capabilityIsUsable(state: FeatureState): Boolean = state.isUsable

/** Legacy `null` snapshot keeps the pre-registry behaviour: available. */
fun capabilityIsUsable(snapshot: CapabilitySnapshot?, key: FeatureKey): Boolean =
    snapshot == null || snapshot[key].isUsable

/** Legacy `null` snapshot keeps the pre-registry behaviour: interactive. */
fun capabilityCanInteract(snapshot: CapabilitySnapshot?, key: FeatureKey): Boolean =
    snapshot == null || capabilityIsInteractive(snapshot[key])

/**
 * Whether the Connect settings/pairing surface must stay reachable.
 *
 * Connect is special among capabilities: `Unavailable(SIGN_IN_REQUIRED)` and `Unavailable(SERVICE_UNAVAILABLE)` are
 * states the user can resolve from the Connect card itself (enter a pairing code / retry reconnect / sign out
 * locally), so the card must render for configured-but-unlinked and temporarily offline sessions. Disabled, invalid
 * configuration and unwired platforms stay status-only.
 */
fun capabilityAllowsConnectUi(state: FeatureState): Boolean = when (state) {
    is FeatureState.Ready, is FeatureState.Degraded, is FeatureState.NeedsConsent -> true
    is FeatureState.Unavailable ->
        state.reasonCode == ReasonCode.SIGN_IN_REQUIRED || state.reasonCode == ReasonCode.SERVICE_UNAVAILABLE
    else -> false
}

/** Snapshot variant of [capabilityAllowsConnectUi] (`null` keeps legacy callers interactive). */
fun capabilityAllowsConnectUi(snapshot: CapabilitySnapshot?): Boolean =
    snapshot == null || capabilityAllowsConnectUi(snapshot[FeatureKey.CONNECT_SYNC])

/**
 * The Focus-host switch must stay clickable when the platform bridge reports host sharing as
 * `Unavailable(DISABLED_BY_USER)`: that is the state the switch itself changes. Unsupported/not-implemented
 * hosts stay status-only.
 */
fun capabilityAllowsFocusHostToggle(state: FeatureState): Boolean =
    capabilityIsInteractive(state) ||
        (state is FeatureState.Unavailable && state.reasonCode == ReasonCode.DISABLED_BY_USER)

/**
 * Whether the Focus setup/module switch can be offered: wired targets can always configure setup
 * (null/Unknown/Probing/interactive or a recoverable failure), while unwired, unsupported and
 * runtime-missing targets stay status-only.
 */
fun canConfigureFocus(state: FeatureState?, wired: Boolean): Boolean {
    if (!wired) return false
    return when (state) {
        null, FeatureState.Unknown, FeatureState.Probing -> true
        is FeatureState.Ready, is FeatureState.Degraded, is FeatureState.NeedsConsent -> true
        is FeatureState.Unavailable -> when (state.reasonCode) {
            ReasonCode.DISABLED_BY_USER,
            ReasonCode.MODEL_MISSING,
            ReasonCode.PROBE_FAILED,
            ReasonCode.ARTIFACT_CORRUPT,
            ReasonCode.BENCHMARK_PENDING,
            -> true
            else -> false
        }
    }
}

/**
 * Whether the Focus-host switch is operable. A wired host that is already enabled may always be
 * turned off; enabling is gated on module, Connect link readiness, support/developer mode and the
 * capability state. A null state keeps the legacy enable support.
 */
fun canToggleFocusHost(
    state: FeatureState?,
    host: FocusHostUi,
    developerMode: Boolean,
    wired: Boolean,
    moduleOn: Boolean,
    connected: Boolean,
): Boolean = wired && (
    host.enabled || (
        moduleOn && connected && (host.supported || developerMode) &&
            (state == null || capabilityAllowsFocusHostToggle(state))
    )
)

/**
 * Decides between an interactive control, a read-only status row and hiding the row.
 *
 * With a snapshot, an unavailable/probing/unknown feature is STATUS_ONLY even when it used to be shown; a
 * [callbackAvailable] = false always hides the control (no dead buttons).
 */
fun capabilityControlMode(
    snapshot: CapabilitySnapshot?,
    key: FeatureKey,
    legacyVisible: Boolean = true,
    callbackAvailable: Boolean = true,
    requireFullyReady: Boolean = false,
): CapabilityControl {
    if (!callbackAvailable) return CapabilityControl.HIDDEN
    if (snapshot == null) return if (legacyVisible) CapabilityControl.INTERACTIVE else CapabilityControl.HIDDEN
    val state = snapshot[key]
    val actionable = if (requireFullyReady) state is FeatureState.Ready else capabilityIsInteractive(state)
    return if (actionable) CapabilityControl.INTERACTIVE else CapabilityControl.STATUS_ONLY
}

/** Downloads tab/card exists only when offline downloads are usable (or when no snapshot is supplied). */
fun shouldShowDownloadsTab(snapshot: CapabilitySnapshot?): Boolean =
    snapshot == null || snapshot[FeatureKey.OFFLINE_DOWNLOADS].isUsable

/** Update banner and manual/auto checks exist only when updates are usable (or when no snapshot is supplied). */
fun shouldShowUpdates(snapshot: CapabilitySnapshot?): Boolean =
    snapshot == null || snapshot[FeatureKey.UPDATES].isUsable

/**
 * Equalizer DSP controls may only be interactive when the audio path is fully Ready; Degraded means the profile
 * may be stored but the DSP is not proven active, so it is status-only. Legacy `null` snapshot keeps old behaviour.
 */
fun equalizerDspActive(snapshot: CapabilitySnapshot?): Boolean =
    snapshot == null || snapshot[FeatureKey.EQUALIZER] is FeatureState.Ready

/** Short label of the state (the part before the reason). */
fun capabilityStatusLabel(state: FeatureState, langRu: Boolean): String = when (state) {
    FeatureState.Unknown -> if (langRu) "Не проверено" else "Not checked"
    FeatureState.Probing -> if (langRu) "Проверка…" else "Checking…"
    is FeatureState.Ready -> if (langRu) "Готово" else "Ready"
    is FeatureState.Degraded -> if (langRu) "Ограничено" else "Limited"
    is FeatureState.NeedsConsent -> if (langRu) "Нужно разрешение" else "Permission needed"
    is FeatureState.Unavailable -> if (langRu) "Недоступно" else "Unavailable"
}

/** Localized short explanation for a stable [ReasonCode]. */
fun capabilityReasonText(code: ReasonCode, langRu: Boolean): String = when (code) {
    ReasonCode.NOT_IMPLEMENTED -> if (langRu) "ещё не реализовано" else "not implemented yet"
    ReasonCode.ADAPTER_NOT_WIRED -> if (langRu) "системный адаптер ещё не подключён" else "platform adapter is not wired yet"
    ReasonCode.PLATFORM_UNSUPPORTED -> if (langRu) "не поддерживается на этой платформе" else "not supported on this platform"
    ReasonCode.HARDWARE_MISSING -> if (langRu) "нужное оборудование не найдено" else "required hardware was not found"
    ReasonCode.RUNTIME_MISSING -> if (langRu) "не хватает компонента среды выполнения" else "required runtime component is missing"
    ReasonCode.MODEL_MISSING -> if (langRu) "модель не установлена" else "model is not installed"
    ReasonCode.CONSENT_REQUIRED -> if (langRu) "нужно ваше разрешение" else "your permission is required"
    ReasonCode.DISABLED_BY_USER -> if (langRu) "выключено в настройках" else "turned off in settings"
    ReasonCode.DRIVER_INCOMPATIBLE -> if (langRu) "драйвер несовместим или устарел" else "driver is incompatible or outdated"
    ReasonCode.ABI_INCOMPATIBLE -> if (langRu) "несовместимая архитектура устройства" else "incompatible device architecture"
    ReasonCode.ARTIFACT_CORRUPT -> if (langRu) "файл модели повреждён" else "model file is corrupted"
    ReasonCode.PROBE_FAILED -> if (langRu) "не удалось проверить возможность" else "capability check failed"
    ReasonCode.IO_ERROR -> if (langRu) "ошибка чтения или записи" else "file or device I/O error"
    ReasonCode.BENCHMARK_PENDING -> if (langRu) "ещё не проверена скорость" else "speed check has not run yet"
    ReasonCode.SLOW_DEVICE -> if (langRu) "устройство слишком медленное для реального времени" else "device is too slow for real time"
    ReasonCode.PLACEMENT_UNVERIFIED -> if (langRu) "работа на ускорителе не подтверждена" else "accelerator placement is not verified yet"
    ReasonCode.FALLBACK_ACTIVE -> if (langRu) "работает упрощённый режим" else "running on a fallback path"
    ReasonCode.NETWORK_REQUIRED -> if (langRu) "нужна сеть" else "network connection is required"
    ReasonCode.SIGN_IN_REQUIRED -> if (langRu) "нужен вход в аккаунт" else "account sign-in is required"
    ReasonCode.SERVICE_UNAVAILABLE -> if (langRu) "сервис временно недоступен" else "service is temporarily unavailable"
    else -> if (langRu) "причина не указана" else "reason not specified"
}

/**
 * One-line localized status for a [FeatureState]: state label plus detail/message/summary when present, otherwise
 * the localized reason for its [ReasonCode]. Used by every capability row in Settings.
 */
fun capabilityStatusText(state: FeatureState, langRu: Boolean): String {
    val label = capabilityStatusLabel(state, langRu)
    return when (state) {
        FeatureState.Unknown, FeatureState.Probing -> label
        is FeatureState.Ready -> if (state.detail.isBlank()) label else "$label · ${state.detail}"
        is FeatureState.Degraded -> {
            val reason = state.message.ifBlank { capabilityReasonText(state.reasonCode, langRu) }
            val extra = state.fallbackDetail.takeIf { it.isNotBlank() && it != reason && it != state.message }
            if (extra != null) "$label: $reason ($extra)" else "$label: $reason"
        }
        is FeatureState.NeedsConsent -> {
            val detail = state.summary.takeIf { it.isNotBlank() } ?: capabilityReasonText(state.reasonCode, langRu)
            "$label: $detail"
        }
        is FeatureState.Unavailable -> {
            val reason = state.message.ifBlank { capabilityReasonText(state.reasonCode, langRu) }
            val action = state.actionLabel.takeIf { it.isNotBlank() }
            if (action != null) "$label: $reason · $action" else "$label: $reason"
        }
    }
}

/** Short guest-mode line for places where sign-in is unavailable (avoids duplicating "Unavailable:"). */
fun guestModeStatusText(state: FeatureState, langRu: Boolean): String {
    val prefix = if (langRu) "Гостевой режим" else "Guest mode"
    val detail = when (state) {
        is FeatureState.Unavailable -> state.message.ifBlank { capabilityReasonText(state.reasonCode, langRu) }
        is FeatureState.Degraded -> state.message.ifBlank { capabilityReasonText(state.reasonCode, langRu) }
        is FeatureState.NeedsConsent -> state.summary.ifBlank { capabilityReasonText(state.reasonCode, langRu) }
        else -> capabilityStatusText(state, langRu)
    }
    return "$prefix · $detail"
}

/**
 * The "About" line of Settings without the misleading "for Android" claim on desktop. [platformName] is
 * `Platform.name` ("android …" / "desktop …"); anything else gets a platform-neutral line.
 */
fun aboutClientLine(version: String, platformName: String, langRu: Boolean): String {
    val lower = platformName.lowercase()
    return when {
        lower.startsWith("android") ->
            if (langRu) "xMusic $version — открытый клиент YouTube Music для Android. Шрифт Onest (OFL)."
            else "xMusic $version — an open-source YouTube Music client for Android. Onest font (OFL)."
        lower.startsWith("desktop") ->
            if (langRu) "xMusic $version — открытый клиент YouTube Music для компьютера. Шрифт Onest (OFL)."
            else "xMusic $version — an open-source YouTube Music client for desktop. Onest font (OFL)."
        else ->
            if (langRu) "xMusic $version — открытый клиент YouTube Music. Шрифт Onest (OFL)."
            else "xMusic $version — an open-source YouTube Music client. Onest font (OFL)."
    }
}

/** Row labels of the Focus capability card in Settings. */
fun focusCapabilityTitle(key: FeatureKey, langRu: Boolean): String = when (key) {
    FeatureKey.FOCUS_LOCAL -> if (langRu) "Focus на устройстве" else "On-device Focus"
    FeatureKey.FOCUS_NPU -> if (langRu) "Ускорение NPU" else "NPU acceleration"
    FeatureKey.FOCUS_GPU -> if (langRu) "Ускорение GPU" else "GPU acceleration"
    FeatureKey.FOCUS_HOST -> if (langRu) "Хост Фокуса" else "Focus host"
    else -> key.name
}

/**
 * Localized display copy of a Focus capability state for developer diagnostics. Raw desktop host messages are
 * English-only internal details, so the visible summary comes from the stable [ReasonCode] instead.
 */
fun localizedFocusCapabilityState(state: FeatureState, langRu: Boolean): FeatureState = when (state) {
    is FeatureState.Unavailable -> state.copy(message = capabilityReasonText(state.reasonCode, langRu))
    is FeatureState.Degraded -> state.copy(message = capabilityReasonText(state.reasonCode, langRu))
    is FeatureState.NeedsConsent -> state.copy(summary = capabilityReasonText(ReasonCode.CONSENT_REQUIRED, langRu))
    else -> state
}

/**
 * Read-only status row: a title and the localized state/reason. Never clickable — an unavailable feature gets a
 * reason here instead of a fake switch.
 */
@Composable
fun CapabilityStatusRow(
    title: String,
    state: FeatureState,
    modifier: Modifier = Modifier,
    testTag: String? = null,
) {
    val x = LocalX.current
    val tagged = if (testTag != null) Modifier.testTag(testTag) else Modifier
    Column(modifier.fillMaxWidth().padding(vertical = 8.dp).then(tagged)) {
        Text(title, style = t(14, FontWeight.SemiBold))
        Text(
            capabilityStatusText(state, Lang.isRu),
            style = t(13, color = x.onSurfaceVariant),
            modifier = Modifier.padding(top = 3.dp),
        )
    }
}
