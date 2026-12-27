package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.Prefs

/** The six user-configurable Windows global hotkey actions (R6), matching the legacy desktop client. */
enum class DesktopHotkeyAction(val prefKey: String, val defaultCombo: String) {
    PLAY_PAUSE("hotkeys.play_pause", ""),
    NEXT("hotkeys.next", ""),
    PREV("hotkeys.prev", ""),
    INSTRUMENTAL("hotkeys.instrumental", "Ctrl+Alt+V"),
    VOLUME_UP("hotkeys.volume_up", ""),
    VOLUME_DOWN("hotkeys.volume_down", ""),
}

const val PREF_HOTKEYS_MEDIA_KEYS = "hotkeys.media_keys"

/** Persisted desktop global-hotkey configuration. [bindings] always contains entries for all actions after [DesktopHotkeyPolicy.load]. */
data class DesktopHotkeyConfig(
    val enabled: Boolean = false,
    val mediaKeys: Boolean = true,
    val bindings: Map<DesktopHotkeyAction, String> =
        DesktopHotkeyAction.entries.associateWith { it.defaultCombo },
)

object DesktopHotkeyPolicy {
    /**
     * Loads the six hotkey combos and the media-key toggle from [prefs]. Legacy migration: a missing
     * `hotkeys.instrumental` key defaults to `Ctrl+Alt+V`; an explicitly stored empty string stays empty.
     * `hotkeys.media_keys` defaults to enabled when the key is absent.
     */
    fun load(prefs: Prefs): DesktopHotkeyConfig {
        val enabled = prefs.get("hotkeys.enabled") == "1"
        val mediaKeys = prefs.get(PREF_HOTKEYS_MEDIA_KEYS)?.trim()?.lowercase() != "0"
        val bindings = LinkedHashMap<DesktopHotkeyAction, String>()
        for (action in DesktopHotkeyAction.entries) {
            val stored = prefs.get(action.prefKey)
            bindings[action] = stored ?: action.defaultCombo
        }
        return DesktopHotkeyConfig(enabled = enabled, mediaKeys = mediaKeys, bindings = bindings)
    }

    /**
     * Drops unparseable combos (stored as empty), then removes case-insensitive duplicates: [preferredAction]
     * wins over any other action; without a preference the last edited action in iteration order wins. Losing
     * or invalid actions are cleared to `""`.
     */
    fun normalizeAndDedupe(
        bindings: Map<DesktopHotkeyAction, String>,
        preferredAction: DesktopHotkeyAction? = null,
    ): Map<DesktopHotkeyAction, String> {
        val valid = LinkedHashMap<DesktopHotkeyAction, String>()
        val result = LinkedHashMap<DesktopHotkeyAction, String>()
        for ((action, raw) in bindings) {
            result[action] = ""
            val combo = raw.trim()
            if (combo.isNotEmpty() && parseHotkey(combo) != null) valid[action] = combo
        }
        val winners = HashMap<String, DesktopHotkeyAction>()
        for ((action, combo) in valid) {
            val key = combo.lowercase()
            val previous = winners[key]
            when {
                previous == null -> winners[key] = action
                preferredAction == action -> winners[key] = action
                preferredAction == previous -> Unit // the preferred action keeps the combo
                else -> winners[key] = action // last edited action wins
            }
        }
        for ((action, combo) in valid) {
            if (winners[combo.lowercase()] == action) result[action] = combo
        }
        return result
    }

    /**
     * Builds the combo-to-callback map for [WindowsGlobalHotkeys.register]. When `config.mediaKeys` is true the
     * bare `MediaPlayPause`/`MediaNext`/`MediaPrev` keys are added unless the user explicitly bound the same combo
     * to one of the six actions.
     */
    fun buildRegistrationMap(
        config: DesktopHotkeyConfig,
        onToggle: () -> Unit,
        onNext: () -> Unit,
        onPrev: () -> Unit,
        onInstrumental: () -> Unit,
        onVolumeUp: () -> Unit,
        onVolumeDown: () -> Unit,
    ): Map<String, () -> Unit> {
        val bindings = normalizeAndDedupe(config.bindings)
        val out = LinkedHashMap<String, () -> Unit>()
        val occupied = HashSet<String>()
        for (action in DesktopHotkeyAction.entries) {
            val combo = bindings[action].orEmpty().trim()
            if (combo.isEmpty()) continue
            val key = combo.lowercase()
            if (!occupied.add(key)) continue
            val callback = when (action) {
                DesktopHotkeyAction.PLAY_PAUSE -> onToggle
                DesktopHotkeyAction.NEXT -> onNext
                DesktopHotkeyAction.PREV -> onPrev
                DesktopHotkeyAction.INSTRUMENTAL -> onInstrumental
                DesktopHotkeyAction.VOLUME_UP -> onVolumeUp
                DesktopHotkeyAction.VOLUME_DOWN -> onVolumeDown
            }
            out[combo] = callback
        }
        if (config.mediaKeys) {
            if ("mediaplaypause" !in occupied) out["MediaPlayPause"] = onToggle
            if ("medianext" !in occupied) out["MediaNext"] = onNext
            if ("mediaprev" !in occupied) out["MediaPrev"] = onPrev
        }
        return out
    }
}

/**
 * Thread-safe 150 ms debounce shared by the OS media session (SMTC) and Windows global media hotkeys so a single
 * hardware key press cannot fire `toggle`/`next`/`previous` twice.
 */
class MediaActionDeduplicator(
    private val windowMs: Long = 150L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val lock = Any()
    private val lastRunMs = HashMap<String, Long>()

    /** Returns true when [action] has not run within the last [windowMs] milliseconds. */
    fun shouldRun(action: String): Boolean = synchronized(lock) {
        val now = nowMs()
        val last = lastRunMs[action]
        if (last != null && now - last in 0 until windowMs) return@synchronized false
        lastRunMs[action] = now
        true
    }
}
