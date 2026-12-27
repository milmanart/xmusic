package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.tr

/**
 * Recording state shared between the hotkey editor and [App]'s root key handler.
 * While a [target] is set the root handler consumes every key before `shortcutFor`; Escape cancels,
 * a modifier alone saves nothing, one non-repeat KeyDown is accepted and capture ends on key release.
 */
@Stable
internal class HotkeyRecorderState {
    var target by mutableStateOf<KeyActionUi?>(null)
        private set
    var awaitingRelease by mutableStateOf(false)
        private set
    var submitted by mutableStateOf(false)
        private set
    var invalid by mutableStateOf(false)
        private set
    var duplicateWith by mutableStateOf<KeyActionUi?>(null)
        private set
    var feedbackAction by mutableStateOf<KeyActionUi?>(null)
        private set
    var textFieldAction by mutableStateOf<KeyActionUi?>(null)
        private set
    private var capturedKey: Key? = null

    fun start(action: KeyActionUi) {
        target = action
        awaitingRelease = false
        submitted = false
        invalid = false
        duplicateWith = null
        feedbackAction = action
        capturedKey = null
    }

    fun cancel() {
        target = null
        awaitingRelease = false
        submitted = false
        invalid = false
        duplicateWith = null
        feedbackAction = null
        capturedKey = null
    }

    fun setTextFieldFocus(action: KeyActionUi, focused: Boolean) {
        if (focused) {
            textFieldAction = action
        } else if (textFieldAction == action) {
            textFieldAction = null
        }
    }

    internal fun clearInvalid() {
        invalid = false
    }

    internal fun markInvalid(action: KeyActionUi) {
        invalid = true
        feedbackAction = action
        submitted = false
    }

    internal fun markSubmitted(action: KeyActionUi, duplicateOf: KeyActionUi?) {
        submitted = true
        invalid = false
        duplicateWith = duplicateOf
        feedbackAction = action
    }

    internal fun markAwaitingRelease(key: Key) {
        capturedKey = key
        awaitingRelease = true
    }

    internal fun finishRelease() {
        awaitingRelease = false
        capturedKey = null
        if (submitted) {
            submitted = false
            target = null
        }
    }

    /** Safety net for a lost KeyUp (window focus loss, OS/global-hotkey interception): never stay stuck. */
    internal fun timeoutRelease() {
        if (awaitingRelease) finishRelease()
    }

    internal fun isCaptureKey(key: Key): Boolean = capturedKey == null || capturedKey == key
}

/** Upper bound for waiting on a KeyUp after a recorded shortcut was submitted or rejected. */
internal const val HOTKEY_RELEASE_TIMEOUT_MS = 1500L

/** Provided by App at the root so the hotkey editor and the key dispatcher share one capture state. */
internal val LocalHotkeyRecorder = staticCompositionLocalOf<HotkeyRecorderState?> { null }

/** Capability snapshot for the hotkey tab (FOCUS_LOCAL note next to Instrumental). */
internal val LocalDesktopCapabilities = staticCompositionLocalOf<CapabilitySnapshot?> { null }

private fun isModifierKey(key: Key): Boolean = when (key) {
    Key.ShiftLeft, Key.ShiftRight,
    Key.CtrlLeft, Key.CtrlRight,
    Key.AltLeft, Key.AltRight,
    Key.MetaLeft, Key.MetaRight,
    -> true
    else -> false
}

/**
 * Root-handler half of hotkey recording. Returns `null` when no action is being recorded, otherwise `true`
 * to consume the event (including KeyUp so a held key never triggers transport shortcuts and auto-repeat
 * cannot bind twice).
 */
internal fun HotkeyRecorderState.handleKeyEvent(event: KeyEvent, keys: DesktopKeysUi): Boolean? {
    val action = target ?: return null
    if (event.type == KeyEventType.KeyUp) {
        // Any key release ends the wait: Shift can be released before the character key, or a global combo
        // can be intercepted so the matching KeyUp never arrives.
        if (awaitingRelease) finishRelease()
        return true
    }
    if (event.type != KeyEventType.KeyDown) return true
    if (event.key == Key.Escape) {
        cancel()
        return true
    }
    if (awaitingRelease) {
        if (isModifierKey(event.key) || isCaptureKey(event.key)) return true
        if (submitted) {
            // Already bound: the missing KeyUp must not swallow every following key in the window.
            finishRelease()
            return true
        }
        // Rejected combo still recording: drop the old wait and treat this key as the next attempt.
        finishRelease()
    }
    if (keys.busy) return true
    if (isModifierKey(event.key)) return true
    clearInvalid()
    val combo = keys.keyName(event)?.trim()
    if (combo.isNullOrEmpty()) {
        markInvalid(action)
        markAwaitingRelease(event.key)
        return true
    }
    val duplicateOf = keys.bindings.entries
        .firstOrNull { it.key != action && it.value.trim().equals(combo, ignoreCase = true) }
        ?.key
    keys.onBind(action, combo)
    markSubmitted(action, duplicateOf)
    markAwaitingRelease(event.key)
    return true
}

internal fun keyActionTitle(action: KeyActionUi): String = when (action) {
    KeyActionUi.PLAY_PAUSE -> tr("Воспроизведение / пауза", "Play / pause")
    KeyActionUi.NEXT -> tr("Следующий трек", "Next track")
    KeyActionUi.PREV -> tr("Предыдущий трек", "Previous track")
    KeyActionUi.INSTRUMENTAL -> tr("Инструментал", "Instrumental")
    KeyActionUi.VOLUME_UP -> tr("Громче", "Volume up")
    KeyActionUi.VOLUME_DOWN -> tr("Тише", "Volume down")
}

@Composable
internal fun DesktopHotkeyControls(keys: DesktopKeysUi, state: FeatureState) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val recorder = LocalHotkeyRecorder.current
    val shortcuts = LocalShortcutState.current
    val capabilities = LocalDesktopCapabilities.current
    val editorFocus = remember { FocusRequester() }
    var editorHadFocus by remember { mutableStateOf(false) }
    DisposableEffect(recorder) {
        onDispose { recorder?.cancel() }
    }
    LaunchedEffect(recorder?.awaitingRelease, recorder?.target, recorder?.submitted) {
        if (recorder?.awaitingRelease == true) {
            delay(HOTKEY_RELEASE_TIMEOUT_MS)
            recorder.timeoutRelease()
        }
    }
    Card(tr("Горячие клавиши", "Hotkeys")) {
        Column(
            Modifier.fillMaxWidth()
                .onFocusChanged { focus ->
                    if (focus.hasFocus) {
                        editorHadFocus = true
                    } else {
                        if (editorHadFocus && recorder?.target != null) recorder?.cancel()
                        editorHadFocus = false
                    }
                }
                .focusRequester(editorFocus)
                .focusable(),
        ) {
            SetRow(
                title = tr("Глобальные горячие клавиши", "Global hotkeys"),
                sub = tr(
                    "Регистрировать назначенные сочетания, когда окно приложения не в фокусе",
                    "Register the assigned shortcuts while the app window is not focused",
                ),
            ) {
                Switch(
                    checked = keys.enabled,
                    onCheckedChange = { on -> if (!keys.busy) keys.onEnabled(on) },
                    enabled = !keys.busy,
                    modifier = Modifier.testTag("hotkey-enabled"),
                    colors = hotkeySwitchColors(),
                )
            }
            SetRow(
                title = tr("Медиаклавиши", "Media keys"),
                sub = tr(
                    "Добавлять стандартные клавиши Play/Pause, Next и Previous в глобальную карту. Системная медиасессия работает самостоятельно и не зависит от этих назначений.",
                    "Add the standard Play/Pause, Next and Previous keys to the global map. The system media session works independently of these bindings.",
                ),
            ) {
                Switch(
                    checked = keys.mediaKeys,
                    onCheckedChange = { on -> if (!keys.busy) keys.onMediaKeys(on) },
                    enabled = !keys.busy,
                    modifier = Modifier.testTag("hotkey-media-keys"),
                    colors = hotkeySwitchColors(),
                )
            }
            Spacer(Modifier.height(4.dp))
            CapabilityStatusRow(
                title = tr("Глобальные горячие клавиши", "Global hotkeys"),
                state = state,
                testTag = "capability-GLOBAL_HOTKEYS",
            )
            val failed = keys.failedCombos.filter { it.isNotBlank() }
            if (failed.isNotEmpty()) {
                Column(Modifier.padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    failed.forEach { combo ->
                        Text(
                            tr("Заняты другим приложением: $combo", "Already in use by another app: $combo"),
                            style = t(12, color = x.err),
                        )
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            for (action in KeyActionUi.entries) {
                val binding = keys.bindings[action].orEmpty()
                val recording = recorder?.target == action
                val feedback = recorder?.feedbackAction == action
                var manual by remember(action) { mutableStateOf(false) }
                Column(Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("hotkey-${action.name}")) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(keyActionTitle(action), style = t(14, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                        Text(
                            if (binding.isBlank()) tr("Не назначено", "Not assigned") else binding,
                            style = t(13, color = if (binding.isBlank()) x.onSurfaceVariant else x.onSurface),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.widthIn(max = 220.dp),
                        )
                    }
                    FlowRow(
                        Modifier.padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Btn(
                            text = tr("Нажмите сочетание", "Press a shortcut"),
                            icon = null,
                            primary = recording,
                            enabled = !keys.busy,
                            modifier = Modifier.testTag("hotkey-record-${action.name}")
                                .semantics { this.selected = recording },
                        ) {
                            if (!keys.busy && recorder != null) {
                                if (recorder.target == action) {
                                    recorder.cancel()
                                } else {
                                    // Focus the editor first so the focus transaction cannot look like a focus loss
                                    // after capture has already started.
                                    runCatching { editorFocus.requestFocus() }
                                    recorder.start(action)
                                }
                            }
                        }
                        Btn(
                            text = tr("Очистить", "Clear"),
                            icon = null,
                            primary = false,
                            enabled = !keys.busy && binding.isNotBlank(),
                            modifier = Modifier.testTag("hotkey-clear-${action.name}"),
                        ) {
                            if (!keys.busy) keys.onBind(action, "")
                        }
                        Btn(
                            text = tr("Ввести текстом", "Type shortcut"),
                            icon = null,
                            primary = false,
                            enabled = !keys.busy,
                            modifier = Modifier.testTag("hotkey-manual-${action.name}"),
                        ) {
                            manual = !manual
                            if (manual && recorder?.target == action) recorder?.cancel()
                        }
                    }
                    if (recording) {
                        Text(
                            tr("Нажмите сочетание", "Press a shortcut"),
                            style = t(12, FontWeight.Medium, x.primary),
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (feedback && recorder?.invalid == true) {
                        Text(
                            tr("Недопустимое сочетание", "Invalid shortcut"),
                            style = t(12, color = x.err),
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    if (feedback) {
                        recorder?.duplicateWith?.let { other ->
                            Text(
                                tr("Уже назначено для «${keyActionTitle(other)}»", "Already assigned to ${keyActionTitle(other)}"),
                                style = t(12, color = x.err),
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                    if (action == KeyActionUi.INSTRUMENTAL) {
                        val focusState = capabilities?.get(FeatureKey.FOCUS_LOCAL)
                        if (capabilities != null && !capabilityIsUsable(capabilities, FeatureKey.FOCUS_LOCAL)) {
                            CapabilityStatusRow(
                                title = tr("Фокус", "Focus"),
                                state = focusState ?: FeatureState.Unknown,
                                testTag = "capability-FOCUS_LOCAL",
                            )
                            Text(
                                tr(
                                    "Инструментал станет доступен после подключения Focus",
                                    "Instrumental will be available when Focus is connected",
                                ),
                                style = t(12, color = x.onSurfaceVariant),
                            )
                        }
                    }
                    if (manual) {
                        var text by remember(action) { mutableStateOf(binding) }
                        val duplicateOf = keys.bindings.entries.firstOrNull {
                            it.key != action && it.value.isNotBlank() &&
                                it.value.trim().equals(text.trim(), ignoreCase = true)
                        }?.key
                        DisposableEffect(action, recorder) {
                            onDispose { recorder?.setTextFieldFocus(action, false) }
                        }
                        BasicTextField(
                            value = text,
                            onValueChange = { if (!keys.busy) text = it.take(64) },
                            singleLine = true,
                            textStyle = t(14),
                            cursorBrush = SolidColor(x.primary),
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(x.surfaceContainer)
                                .trackTextInputFocus("hotkey-text-${action.name}", shortcuts)
                                .onFocusChanged { recorder?.setTextFieldFocus(action, it.isFocused) }
                                .onPreviewKeyEvent { event ->
                                    if (event.type == KeyEventType.KeyDown &&
                                        (event.key == Key.Enter || event.key == Key.NumPadEnter)
                                    ) {
                                        if (!keys.busy && text.isNotBlank()) {
                                            keys.onBind(action, text.trim())
                                            manual = false
                                        }
                                        true
                                    } else false
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp)
                                .testTag("hotkey-input-${action.name}"),
                        )
                        Row(
                            Modifier.padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Btn(
                                text = tr("Сохранить", "Save"),
                                icon = null,
                                primary = true,
                                enabled = !keys.busy && text.isNotBlank(),
                                modifier = Modifier.testTag("hotkey-save-${action.name}"),
                            ) {
                                if (!keys.busy) {
                                    keys.onBind(action, text.trim())
                                    manual = false
                                }
                            }
                            Btn(
                                text = tr("Отмена", "Cancel"),
                                icon = null,
                                primary = false,
                                enabled = !keys.busy,
                            ) { manual = false }
                        }
                        if (duplicateOf != null) {
                            Text(
                                tr(
                                    "Уже назначено для «${keyActionTitle(duplicateOf)}»",
                                    "Already assigned to ${keyActionTitle(duplicateOf)}",
                                ),
                                style = t(12, color = x.err),
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Btn(
                text = tr("Сбросить назначения", "Reset bindings"),
                icon = null,
                primary = false,
                enabled = !keys.busy,
                modifier = Modifier.testTag("hotkey-reset"),
            ) { if (!keys.busy) keys.onReset() }
        }
    }
}

@Composable
private fun hotkeySwitchColors() = LocalX.current.let { x ->
    SwitchDefaults.colors(
        checkedThumbColor = x.onPrimary,
        checkedTrackColor = x.primary,
        checkedBorderColor = x.primary,
        uncheckedThumbColor = x.outline,
        uncheckedTrackColor = x.surfaceContainerHigh,
        uncheckedBorderColor = x.outlineVariant,
        disabledCheckedThumbColor = x.onPrimary.copy(alpha = 0.6f),
        disabledCheckedTrackColor = x.outline,
        disabledUncheckedThumbColor = x.outlineVariant,
        disabledUncheckedTrackColor = x.surfaceContainer,
        disabledUncheckedBorderColor = x.outlineVariant,
    )
}
