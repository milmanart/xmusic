package win.milmanart.xmusic.desktop

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.DesktopKeysUi
import win.milmanart.xmusic.ui.KeyActionUi
import win.milmanart.xmusic.xlog
import java.awt.event.KeyEvent as AwtKeyEvent

internal fun DesktopHotkeyAction.toUiAction(): KeyActionUi = when (this) {
    DesktopHotkeyAction.PLAY_PAUSE -> KeyActionUi.PLAY_PAUSE
    DesktopHotkeyAction.NEXT -> KeyActionUi.NEXT
    DesktopHotkeyAction.PREV -> KeyActionUi.PREV
    DesktopHotkeyAction.INSTRUMENTAL -> KeyActionUi.INSTRUMENTAL
    DesktopHotkeyAction.VOLUME_UP -> KeyActionUi.VOLUME_UP
    DesktopHotkeyAction.VOLUME_DOWN -> KeyActionUi.VOLUME_DOWN
}

internal fun KeyActionUi.toHotkeyAction(): DesktopHotkeyAction = when (this) {
    KeyActionUi.PLAY_PAUSE -> DesktopHotkeyAction.PLAY_PAUSE
    KeyActionUi.NEXT -> DesktopHotkeyAction.NEXT
    KeyActionUi.PREV -> DesktopHotkeyAction.PREV
    KeyActionUi.INSTRUMENTAL -> DesktopHotkeyAction.INSTRUMENTAL
    KeyActionUi.VOLUME_UP -> DesktopHotkeyAction.VOLUME_UP
    KeyActionUi.VOLUME_DOWN -> DesktopHotkeyAction.VOLUME_DOWN
}

private const val MOD_ALT = 0x0001
private const val MOD_CONTROL = 0x0002
private const val MOD_SHIFT = 0x0004
private const val MOD_WIN = 0x0008

private fun awtKeyEventOf(event: KeyEvent): AwtKeyEvent? {
    val raw: Any? = event.nativeKeyEvent
    if (raw is AwtKeyEvent) return raw
    if (raw == null) return null
    return runCatching {
        val native = raw.javaClass.methods
            .firstOrNull { it.name == "getNativeEvent" && it.parameterCount == 0 }
            ?.invoke(raw)
        native as? AwtKeyEvent
    }.getOrNull()
}

private fun vkToken(vk: Int): String? = when (vk) {
    in AwtKeyEvent.VK_A..AwtKeyEvent.VK_Z -> ('A' + (vk - AwtKeyEvent.VK_A)).toString()
    in AwtKeyEvent.VK_0..AwtKeyEvent.VK_9 -> ('0' + (vk - AwtKeyEvent.VK_0)).toString()
    AwtKeyEvent.VK_SPACE -> "Space"
    AwtKeyEvent.VK_LEFT -> "Left"
    AwtKeyEvent.VK_UP -> "Up"
    AwtKeyEvent.VK_RIGHT -> "Right"
    AwtKeyEvent.VK_DOWN -> "Down"
    AwtKeyEvent.VK_ENTER -> "Enter"
    AwtKeyEvent.VK_TAB -> "Tab"
    AwtKeyEvent.VK_ESCAPE -> "Esc"
    AwtKeyEvent.VK_BACK_SPACE -> "Backspace"
    AwtKeyEvent.VK_INSERT -> "Insert"
    AwtKeyEvent.VK_DELETE -> "Delete"
    AwtKeyEvent.VK_HOME -> "Home"
    AwtKeyEvent.VK_END -> "End"
    AwtKeyEvent.VK_PAGE_UP -> "PageUp"
    AwtKeyEvent.VK_PAGE_DOWN -> "PageDown"
    AwtKeyEvent.VK_PAUSE -> "Pause"
    0xB3 -> "MediaPlayPause"
    0xB0 -> "MediaNext"
    0xB1 -> "MediaPrev"
    0xB2 -> "MediaStop"
    in AwtKeyEvent.VK_F1..AwtKeyEvent.VK_F24 -> "F${vk - AwtKeyEvent.VK_F1 + 1}"
    else -> null
}

private fun vkTokenForParsedVk(vk: Int): String? = when (vk) {
    in 0x41..0x5A -> ('A' + (vk - 0x41)).toString()
    in 0x30..0x39 -> ('0' + (vk - 0x30)).toString()
    0x20 -> "Space"
    0x25 -> "Left"
    0x26 -> "Up"
    0x27 -> "Right"
    0x28 -> "Down"
    0x0D -> "Enter"
    0x09 -> "Tab"
    0x1B -> "Esc"
    0x08 -> "Backspace"
    0x2D -> "Insert"
    0x2E -> "Delete"
    0x24 -> "Home"
    0x23 -> "End"
    0x21 -> "PageUp"
    0x22 -> "PageDown"
    0x13 -> "Pause"
    0xB3 -> "MediaPlayPause"
    0xB0 -> "MediaNext"
    0xB1 -> "MediaPrev"
    0xB2 -> "MediaStop"
    in 0x70..0x87 -> "F${vk - 0x70 + 1}"
    else -> null
}

/** Canonical string in fixed modifier order `Ctrl+Alt+Shift+Win+Key`, accepted by [parseHotkey]. */
internal fun canonicalHotkey(combo: String): String? {
    val spec = parseHotkey(combo) ?: return null
    val key = vkTokenForParsedVk(spec.vk) ?: return null
    val parts = ArrayList<String>(5)
    if (spec.modifiers and MOD_CONTROL != 0) parts.add("Ctrl")
    if (spec.modifiers and MOD_ALT != 0) parts.add("Alt")
    if (spec.modifiers and MOD_SHIFT != 0) parts.add("Shift")
    if (spec.modifiers and MOD_WIN != 0) parts.add("Win")
    parts.add(key)
    return parts.joinToString("+")
}

/** Maps a Compose key event to its full canonical combo using AWT physical key codes, or null when unsupported. */
internal fun desktopHotkeyKeyName(event: KeyEvent): String? {
    val awt = awtKeyEventOf(event) ?: return null
    // A lone modifier is not a shortcut and saves nothing.
    when (awt.keyCode) {
        AwtKeyEvent.VK_CONTROL, AwtKeyEvent.VK_ALT, AwtKeyEvent.VK_SHIFT, AwtKeyEvent.VK_META,
        AwtKeyEvent.VK_WINDOWS, AwtKeyEvent.VK_ALT_GRAPH,
        -> return null
    }
    val token = vkToken(awt.keyCode) ?: return null
    val parts = ArrayList<String>(5)
    if (event.isCtrlPressed) parts.add("Ctrl")
    if (event.isAltPressed) parts.add("Alt")
    if (event.isShiftPressed) parts.add("Shift")
    if (event.isMetaPressed) parts.add("Win")
    parts.add(token)
    val combo = parts.joinToString("+")
    // Validate with the same policy parser (plain typing keys and unsupported keys are rejected).
    return if (parseHotkey(combo) != null) combo else null
}

/**
 * Single owner of the six configurable global shortcuts, optional media keys, persistence and OS registration.
 * User edits and registration run serialized on IO; shutdown cancels pending work and leaves no registration.
 */
internal class DesktopHotkeyController(
    private val prefs: FilePrefs,
    private val integration: DesktopIntegration,
    private val scope: CoroutineScope,
    private val focusAvailable: () -> Boolean = { false },
    private val onToggle: () -> Unit = {},
    private val onNext: () -> Unit = {},
    private val onPrev: () -> Unit = {},
    private val onInstrumental: () -> Unit = {},
    private val onVolumeUp: () -> Unit = {},
    private val onVolumeDown: () -> Unit = {},
    private val onAutoToggle: () -> Unit = onToggle,
    private val onAutoNext: () -> Unit = onNext,
    private val onAutoPrev: () -> Unit = onPrev,
    private val loadFromPrefs: Boolean = true,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val stateLock = Any()
    private var config: DesktopHotkeyConfig = loadInitialConfig()
    private var busy = false
    private var started = false
    private var outcomeKnown = false
    private var noAvailableBindings = false
    private var failedCombos: List<String> = emptyList()

    private val _keysUi = MutableStateFlow<DesktopKeysUi>(buildKeysUi())
    val keysUi: StateFlow<DesktopKeysUi> = _keysUi.asStateFlow()

    @Volatile var onNotice: ((String) -> Unit)? = null
    @Volatile var refreshCapabilities: (() -> Unit)? = null

    private val ops = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    @Volatile private var closed = false
    private val workerJob: Job = scope.launch(ioDispatcher) {
        for (op in ops) {
            try {
                op()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                xlog("desktop: hotkey operation failed (${t::class.simpleName})")
            }
        }
    }

    private fun loadInitialConfig(): DesktopHotkeyConfig {
        if (!loadFromPrefs) {
            return DesktopHotkeyConfig(enabled = false, mediaKeys = true)
        }
        val allSixAbsent = DesktopHotkeyAction.entries.all { prefs.get(it.prefKey) == null }
        val mediaAbsent = prefs.get(PREF_HOTKEYS_MEDIA_KEYS) == null
        val enabledExplicit = prefs.get(PREF_HOTKEYS_ENABLED) == "1"
        if (allSixAbsent && mediaAbsent && enabledExplicit) {
            // Legacy opt-in profile used three fixed combos; migrate them once and fill the rest from W1-D defaults.
            val migrated = linkedMapOf<String, String?>(
                PREF_HOTKEYS_ENABLED to "1",
                PREF_HOTKEYS_MEDIA_KEYS to "1",
                DesktopHotkeyAction.PLAY_PAUSE.prefKey to "Ctrl+Alt+Space",
                DesktopHotkeyAction.NEXT.prefKey to "Ctrl+Alt+Right",
                DesktopHotkeyAction.PREV.prefKey to "Ctrl+Alt+Left",
                DesktopHotkeyAction.INSTRUMENTAL.prefKey to "Ctrl+Alt+V",
                DesktopHotkeyAction.VOLUME_UP.prefKey to "",
                DesktopHotkeyAction.VOLUME_DOWN.prefKey to "",
            )
            prefs.putBatch(migrated)
        }
        return DesktopHotkeyPolicy.load(prefs)
    }

    private fun buildKeysUi(): DesktopKeysUi = synchronized(stateLock) {
        keysUiSnapshotLocked()
    }

    private fun keysUiSnapshotLocked(): DesktopKeysUi = DesktopKeysUi(
        enabled = config.enabled,
        mediaKeys = config.mediaKeys,
        bindings = DesktopHotkeyAction.entries.associate { action ->
            action.toUiAction() to config.bindings[action].orEmpty()
        },
        busy = busy,
        failedCombos = failedCombos,
        keyName = ::desktopHotkeyKeyName,
        onEnabled = ::setEnabled,
        onMediaKeys = ::setMediaKeys,
        onBind = { action, combo -> bind(action.toHotkeyAction(), combo) },
        onReset = ::resetBindings,
    )

    private fun publishState() {
        val snapshot = synchronized(stateLock) { keysUiSnapshotLocked() }
        _keysUi.value = snapshot
    }

    private fun persistConfig(cfg: DesktopHotkeyConfig): Boolean {
        val changes = LinkedHashMap<String, String?>()
        changes[PREF_HOTKEYS_ENABLED] = if (cfg.enabled) "1" else "0"
        changes[PREF_HOTKEYS_MEDIA_KEYS] = if (cfg.mediaKeys) "1" else "0"
        for (action in DesktopHotkeyAction.entries) {
            changes[action.prefKey] = cfg.bindings[action].orEmpty()
        }
        return prefs.putBatch(changes)
    }

    private data class RegistrationOutcome(
        val failedCombos: List<String>,
        val noAvailable: Boolean,
        val notice: String?,
    )

    private fun registerOnWorker(cfg: DesktopHotkeyConfig, allowUnregisterWhenDisabled: Boolean): RegistrationOutcome {
        val manager = integration.hotkeys
        if (!manager.isSupported) return RegistrationOutcome(emptyList(), false, null)
        if (!cfg.enabled) {
            if (allowUnregisterWhenDisabled) runCatching { manager.unregisterAll() }
            return RegistrationOutcome(emptyList(), false, null)
        }
        val focusOn = runCatching { focusAvailable() }.getOrDefault(false)
        val derived = cfg.bindings.mapValues { (action, combo) ->
            if (action == DesktopHotkeyAction.INSTRUMENTAL && !focusOn) "" else combo
        }
        val regConfig = cfg.copy(bindings = derived)
        val explicitMap = DesktopHotkeyPolicy.buildRegistrationMap(
            regConfig.copy(mediaKeys = false),
            onToggle = onToggle,
            onNext = onNext,
            onPrev = onPrev,
            onInstrumental = onInstrumental,
            onVolumeUp = onVolumeUp,
            onVolumeDown = onVolumeDown,
        )
        val registration = LinkedHashMap<String, () -> Unit>(explicitMap)
        val autoMediaKeys = LinkedHashSet<String>()
        if (regConfig.mediaKeys) {
            val occupied = explicitMap.keys.map { it.lowercase() }.toSet()
            if ("mediaplaypause" !in occupied) {
                registration["MediaPlayPause"] = onAutoToggle
                autoMediaKeys += "MediaPlayPause"
            }
            if ("medianext" !in occupied) {
                registration["MediaNext"] = onAutoNext
                autoMediaKeys += "MediaNext"
            }
            if ("mediaprev" !in occupied) {
                registration["MediaPrev"] = onAutoPrev
                autoMediaKeys += "MediaPrev"
            }
        }
        if (registration.isEmpty()) {
            runCatching { manager.unregisterAll() }
            return RegistrationOutcome(
                failedCombos = emptyList(),
                noAvailable = true,
                notice = tr("Нет доступных назначений", "No available bindings"),
            )
        }
        val ok = runCatching { manager.register(registration) }.getOrDefault(false)
        if (closed) {
            runCatching { manager.unregisterAll() }
            return RegistrationOutcome(emptyList(), false, null)
        }
        val failed = manager.failedCombos
        // Only automatically added media keys are silent; an explicit user binding (even a media key) is ordinary.
        val nonMedia = failed.filterNot { combo ->
            autoMediaKeys.any { it.equals(combo.trim(), ignoreCase = true) }
        }
        val notice = if (nonMedia.isNotEmpty()) {
            tr("Заняты другим приложением: %s", "Already in use by another app: %s").format(nonMedia.joinToString(", "))
        } else {
            null
        }
        if (!ok && failed.isEmpty() && manager.failureReason == null) {
            // Complete refusal without an explicit failed list still leaves the capability non-Ready.
        }
        return RegistrationOutcome(failedCombos = failed, noAvailable = false, notice = notice)
    }

    private fun enqueueEdit(edit: (DesktopHotkeyConfig) -> DesktopHotkeyConfig) {
        synchronized(stateLock) {
            if (closed || busy) return
            busy = true
        }
        publishState()
        val sent = ops.trySend {
            var next: DesktopHotkeyConfig? = null
            var outcome: RegistrationOutcome? = null
            try {
                synchronized(stateLock) {
                    if (!closed) {
                        val updated = edit(config)
                        config = updated
                        next = updated
                    }
                }
                val target = next
                if (target != null) {
                    persistConfig(target)
                    outcome = registerOnWorker(target, allowUnregisterWhenDisabled = true)
                }
            } finally {
                var notice: String? = null
                synchronized(stateLock) {
                    if (!closed) {
                        if (next != null && outcome != null) {
                            val resolved = outcome
                            failedCombos = resolved.failedCombos
                            noAvailableBindings = resolved.noAvailable
                            outcomeKnown = true
                            notice = resolved.notice
                        }
                        busy = false
                    }
                }
                publishState()
                notice?.let { msg -> runCatching { onNotice?.invoke(msg) } }
                runCatching { refreshCapabilities?.invoke() }
            }
        }.isSuccess
        if (!sent) {
            synchronized(stateLock) { busy = false }
            publishState()
        }
    }

    fun setEnabled(on: Boolean) {
        enqueueEdit { it.copy(enabled = on) }
    }

    fun setMediaKeys(on: Boolean) {
        enqueueEdit { it.copy(mediaKeys = on) }
    }

    fun bind(action: DesktopHotkeyAction, combo: String) {
        val raw = combo.trim()
        val canonical = if (raw.isEmpty()) "" else (canonicalHotkey(raw) ?: return)
        enqueueEdit { current ->
            val updated = LinkedHashMap(current.bindings)
            updated[action] = canonical
            val normalized = DesktopHotkeyPolicy.normalizeAndDedupe(updated, preferredAction = action)
            current.copy(bindings = normalized)
        }
    }

    fun resetBindings() {
        enqueueEdit { current ->
            current.copy(bindings = DesktopHotkeyAction.entries.associateWith { it.defaultCombo })
        }
    }

    /**
     * Re-evaluates the Focus-gated instrumental binding after local/host Focus readiness changes. A no-op edit keeps
     * the persisted configuration unchanged and never clears a user binding: only the effective registration map is
     * rebuilt (conflict-safe via [DesktopHotkeyPolicy.buildRegistrationMap]).
     */
    fun refreshBindings() {
        if (closed) return
        if (!started) return
        enqueueEdit { it }
    }

    /** Applies the loaded configuration once at graph startup (outside smoke). */
    fun start() {
        val shouldRegister: Boolean
        synchronized(stateLock) {
            if (closed || started) return
            started = true
            shouldRegister = config.enabled && integration.hotkeys.isSupported
            if (shouldRegister) busy = true else outcomeKnown = true
        }
        publishState()
        if (!shouldRegister) {
            runCatching { refreshCapabilities?.invoke() }
            return
        }
        val sent = ops.trySend {
            var outcome: RegistrationOutcome? = null
            try {
                val cfg = synchronized(stateLock) { config }
                outcome = registerOnWorker(cfg, allowUnregisterWhenDisabled = false)
            } finally {
                synchronized(stateLock) {
                    if (!closed) {
                        outcome?.let {
                            failedCombos = it.failedCombos
                            noAvailableBindings = it.noAvailable
                            outcomeKnown = true
                        }
                        busy = false
                    }
                }
                publishState()
                outcome?.notice?.let { msg -> runCatching { onNotice?.invoke(msg) } }
                runCatching { refreshCapabilities?.invoke() }
            }
        }.isSuccess
        if (!sent) {
            synchronized(stateLock) { busy = false; outcomeKnown = true }
            publishState()
        }
    }

    /** Suspends until all currently queued controller operations finish (tests). */
    internal suspend fun awaitIdle() {
        if (closed) return
        val done = CompletableDeferred<Unit>()
        val sent = ops.trySend { done.complete(Unit) }.isSuccess
        if (!sent) {
            done.complete(Unit)
            return
        }
        done.await()
    }

    /**
     * Adjusts the integration-provided GLOBAL_HOTKEYS state so an empty enabled map or disabled intent is reported
     * honestly while never overriding a real externally observed registration.
     */
    fun adjustCapability(integrationState: FeatureState): FeatureState {
        val manager = integration.hotkeys
        if (!manager.isSupported) {
            return FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                tr("Глобальные горячие клавиши недоступны на этой платформе", "Global hotkeys are unavailable on this platform"),
            )
        }
        if (integrationState is FeatureState.Ready || integrationState is FeatureState.Degraded) {
            return integrationState
        }
        val (enabled, known, noAvailable, failed, pending) = synchronized(stateLock) {
            Five(config.enabled, outcomeKnown, noAvailableBindings, failedCombos, busy)
        }
        if (!enabled) {
            return FeatureState.Unavailable(
                ReasonCode.DISABLED_BY_USER,
                tr("Глобальные горячие клавиши выключены", "Global hotkeys are off"),
            )
        }
        if (pending && !known) return FeatureState.Probing
        if (noAvailable) {
            return FeatureState.Unavailable(
                ReasonCode.PROBE_FAILED,
                tr("Нет доступных назначений", "No available bindings"),
            )
        }
        if (failed.isNotEmpty()) {
            return FeatureState.Unavailable(
                ReasonCode.PROBE_FAILED,
                tr("Заняты другим приложением: %s", "Already in use by another app: %s").format(failed.joinToString(", ")),
            )
        }
        if (integrationState is FeatureState.Unavailable && integrationState.reasonCode == ReasonCode.DISABLED_BY_USER) {
            return FeatureState.Unavailable(
                ReasonCode.PROBE_FAILED,
                tr("Не удалось зарегистрировать глобальные горячие клавиши", "Could not register global hotkeys"),
            )
        }
        return integrationState
    }

    private data class Five(
        val enabled: Boolean,
        val known: Boolean,
        val noAvailable: Boolean,
        val failed: List<String>,
        val pending: Boolean,
    )

    /** Stops accepting edits, cancels pending registration and unregisters every owned shortcut. */
    suspend fun stopAndJoin() {
        val first = synchronized(stateLock) {
            if (closed) false else {
                closed = true
                busy = false
                true
            }
        }
        if (!first) {
            withTimeoutOrNull(JOIN_TIMEOUT_MS) { workerJob.join() }
            return
        }
        ops.close()
        workerJob.cancel()
        withContext(NonCancellable) {
            // Smoke/never-loaded instances never touched the OS hotkey manager.
            if (loadFromPrefs) runCatching { integration.hotkeys.unregisterAll() }
            withTimeoutOrNull(JOIN_TIMEOUT_MS) { workerJob.join() }
        }
    }

    companion object {
        const val PREF_HOTKEYS_ENABLED = "hotkeys.enabled"
        const val PREF_HOTKEYS_MEDIA_KEYS = "hotkeys.media_keys"
        private const val JOIN_TIMEOUT_MS = 900L
    }
}
