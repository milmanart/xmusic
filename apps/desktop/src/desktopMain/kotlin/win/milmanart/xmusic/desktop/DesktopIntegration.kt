package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.player.Progress
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.ui.canGoNext

/**
 * Data pushed to an OS media-session bridge (Windows SMTC, macOS Now Playing, Linux MPRIS).
 * Kept minimal and serialisable-free: platform adapters translate it later.
 */
data class MediaSessionState(
    val title: String = "",
    val artist: String = "",
    val playing: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val videoId: String = "",
    val artworkUrl: String? = null,
    val canNext: Boolean = true,
)

/**
 * System tray contract (Windows notification area / macOS status item). A working adapter installs an icon
 * whose menu can restore the window, toggle playback, skip to the next track and quit; close-to-tray is only
 * honoured by the host when [isInstalled] is true and the user preference allows it.
 */
interface TrayController {
    val isSupported: Boolean
    val isInstalled: Boolean
    fun install(
        onShow: () -> Unit,
        onQuit: () -> Unit,
        onTogglePlay: (() -> Unit)? = null,
        onNext: (() -> Unit)? = null,
        onPrev: (() -> Unit)? = null,
    ): Boolean
    /** Updates the tray tooltip with the current track/playback state (no-op when unsupported). */
    fun setTooltip(text: String) = Unit

    /** Updates the localized menu labels and Next availability without reinstalling the icon. */
    fun updateMenu(playing: Boolean, canNext: Boolean, lang: String) {}
    fun uninstall()
}

/**
 * OS-global hotkey contract (Windows `RegisterHotKey`, macOS event taps / Carbon hotkeys).
 * In-window shortcuts (Space, Ctrl+←/→, Ctrl+F, Esc) are handled separately by the Compose UI and are
 * not registered here.
 */
interface GlobalHotkeyManager {
    val isSupported: Boolean

    /** True only while the OS actually holds every requested hotkey registration. */
    val isActive: Boolean get() = false

    /** Human-readable technical reason of the last failed registration (null when none/disabled). */
    val failureReason: String? get() = null

    /** Combos the last registration attempt could not grab (best-effort; empty when all succeeded). */
    val failedCombos: List<String> get() = emptyList()

    fun register(bindings: Map<String, () -> Unit>): Boolean
    fun unregisterAll()
}

/** OS media-session contract (SMTC / Now Playing / MPRIS). */
interface MediaSessionBridge {
    val isSupported: Boolean

    /** Short adapter name shown in the capability row (e.g. `SMTC`). */
    val label: String get() = "media-session"

    /**
     * Binds the OS media buttons (play/pause/next/previous/seek) to player callbacks. Returns true when the binding
     * is active; bridges without buttons (tests, no-op) keep the default.
     */
    fun bindButtons(
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onNext: () -> Unit,
        onPrev: () -> Unit,
        onSeek: (Long) -> Unit,
    ): Boolean = true

    fun update(state: MediaSessionState)
    fun clear()
}

/** Prevents system sleep while audio is actively playing. */
interface SleepInhibitor {
    val isSupported: Boolean
    fun acquire(reason: String): Boolean
    fun release()
}

/** Suspend/resume notifications (Windows power broadcasts, macOS NSWorkspace notifications). */
interface PowerEventMonitor {
    /**
     * Running state of the monitor: true only while it is actually active after a successful [start], and false
     * before [start], after [stop] or when the platform adapter cannot run. Callers must not use this as a
     * readiness precondition for [start]; attempt [start] once and use its boolean result.
     */
    val isSupported: Boolean
    fun start(onSuspend: () -> Unit, onResume: () -> Unit): Boolean
    fun stop()
}

/** No-op tray: no OS calls, close always quits the app. */
object NoopTrayController : TrayController {
    override val isSupported: Boolean = false
    override val isInstalled: Boolean = false
    override fun install(
        onShow: () -> Unit,
        onQuit: () -> Unit,
        onTogglePlay: (() -> Unit)?,
        onNext: (() -> Unit)?,
        onPrev: (() -> Unit)?,
    ): Boolean = false
    override fun uninstall() = Unit
}

/** No-op global hotkeys: no OS calls are made. */
object NoopGlobalHotkeyManager : GlobalHotkeyManager {
    override val isSupported: Boolean = false
    override fun register(bindings: Map<String, () -> Unit>): Boolean = false
    override fun unregisterAll() = Unit
}

/** No-op media session bridge: no SMTC/Now Playing/MPRIS calls are made. */
object NoopMediaSessionBridge : MediaSessionBridge {
    override val isSupported: Boolean = false
    override fun update(state: MediaSessionState) = Unit
    override fun clear() = Unit
}

/** No-op sleep inhibitor: the system may sleep during playback. */
object NoopSleepInhibitor : SleepInhibitor {
    override val isSupported: Boolean = false
    override fun acquire(reason: String): Boolean = false
    override fun release() = Unit
}

/** No-op power-event monitor. */
object NoopPowerEventMonitor : PowerEventMonitor {
    override val isSupported: Boolean = false
    override fun start(onSuspend: () -> Unit, onResume: () -> Unit): Boolean = false
    override fun stop() = Unit
}

/**
 * Collection point for OS integration bridges of the desktop client.
 *
 * Bridges are independent seams: a platform adapter is activated only when it really works (tray installed,
 * hotkeys registered, native sleep call verified); everything else stays a no-op and is reported as
 * `Unavailable` with a stable [ReasonCode]. On Windows [forCurrentOs] uses real AWT tray, JNA `RegisterHotKey`,
 * JNA `SetThreadExecutionState`, JNA `WM_POWERBROADCAST` and the native `win_smtc.dll` SMTC adapter (the latter
 * falls back to an honest no-op when the DLL is absent or the WinRT session could not be created).
 */
class DesktopIntegration(
    val tray: TrayController = NoopTrayController,
    val hotkeys: GlobalHotkeyManager = NoopGlobalHotkeyManager,
    val mediaSession: MediaSessionBridge = NoopMediaSessionBridge,
    val sleepInhibitor: SleepInhibitor = NoopSleepInhibitor,
    val powerEvents: PowerEventMonitor = NoopPowerEventMonitor,
) {
    private val lock = Any()
    private var closed = false

    val isClosed: Boolean get() = synchronized(lock) { closed }

    /**
     * Releases every bridge (uninstalls tray, unregisters hotkeys, clears media session, releases the sleep
     * inhibitor, stops power monitoring and joins native worker threads). Idempotent and thread-safe; a failing
     * adapter never prevents the remaining bridges from closing.
     */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        runCatching { tray.uninstall() }
        runCatching { (tray as? AutoCloseable)?.close() }
        runCatching { hotkeys.unregisterAll() }
        runCatching { (hotkeys as? AutoCloseable)?.close() }
        runCatching { mediaSession.clear() }
        runCatching { (mediaSession as? AutoCloseable)?.close() }
        runCatching { sleepInhibitor.release() }
        runCatching { (sleepInhibitor as? AutoCloseable)?.close() }
        runCatching { powerEvents.stop() }
    }

    /** Honest capability states for the integration surfaces, derived from what each bridge really achieved. */
    fun capabilityStates(): Map<FeatureKey, FeatureState> {
        val ru = Lang.isRu
        fun msg(ruText: String, enText: String) = if (ru) ruText else enText

        val trayState: FeatureState = when {
            tray.isInstalled -> FeatureState.Ready("tray")
            tray.isSupported -> FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                msg(
                    "Значок в трее не установлен; закрытие окна завершает приложение",
                    "Tray icon is not installed; closing the window quits the app",
                ),
            )
            else -> FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                msg(
                    "Системный трей не подключён: окно закрывается с приложением",
                    "System tray adapter is not wired; closing the window quits the app",
                ),
            )
        }
        val hotkeysState: FeatureState = when {
            hotkeys.isActive -> {
                val nonMedia = hotkeys.failedCombos.filterNot { it.startsWith("Media", ignoreCase = true) }
                if (nonMedia.isNotEmpty()) {
                    FeatureState.Degraded(
                        ReasonCode.PROBE_FAILED,
                        tr("Заняты другим приложением: %s", "Already in use by another app: %s")
                            .format(nonMedia.joinToString(", ")),
                        fallbackDetail = "global-hotkeys",
                    )
                } else {
                    FeatureState.Ready("global-hotkeys")
                }
            }
            hotkeys.isSupported -> {
                val reason = hotkeys.failureReason
                FeatureState.Unavailable(
                    if (reason != null) ReasonCode.PROBE_FAILED else ReasonCode.DISABLED_BY_USER,
                    if (reason != null) {
                        msg(
                            "Глобальные горячие клавиши недоступны: $reason",
                            "Global hotkeys are unavailable: $reason",
                        )
                    } else {
                        msg(
                            "Глобальные горячие клавиши выключены",
                            "Global hotkeys are off",
                        )
                    },
                )
            }
            else -> FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                msg(
                    "Глобальные горячие клавиши не подключены; работают только сочетания внутри окна",
                    "OS-global hotkeys are not wired; only in-window shortcuts work",
                ),
            )
        }
        val mediaState: FeatureState = if (mediaSession.isSupported) {
            FeatureState.Ready(mediaSession.label)
        } else {
            FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                msg(
                    "Системная медиасессия (SMTC/Now Playing/MPRIS) не подключена",
                    "OS media session bridge (SMTC/Now Playing/MPRIS) is not wired",
                ),
            )
        }
        val sleepState: FeatureState = if (sleepInhibitor.isSupported) {
            FeatureState.Ready("sleep-inhibit")
        } else {
            FeatureState.Unavailable(
                ReasonCode.ADAPTER_NOT_WIRED,
                msg(
                    "Продление сна во время воспроизведения не подключено",
                    "Sleep inhibitor during playback is not wired",
                ),
            )
        }
        return linkedMapOf(
            FeatureKey.SYSTEM_TRAY to trayState,
            FeatureKey.GLOBAL_HOTKEYS to hotkeysState,
            FeatureKey.MEDIA_SESSION to mediaState,
            FeatureKey.SLEEP_INHIBIT to sleepState,
        )
    }

    companion object {
        /** All-no-op integration (tests, non-Windows platforms, smoke runs). */
        fun noop(): DesktopIntegration = DesktopIntegration()

        /**
         * Real OS adapters for the current platform. Windows gets the AWT tray, JNA RegisterHotKey, JNA
         * SetThreadExecutionState, the JNA WM_POWERBROADCAST monitor and the native win_smtc.dll media session.
         */
        fun forCurrentOs(os: DesktopOs = DesktopOs.current()): DesktopIntegration =
            if (os == DesktopOs.WINDOWS) {
                DesktopIntegration(
                    tray = AwtTrayController(),
                    hotkeys = WindowsGlobalHotkeys(),
                    mediaSession = WindowsSmtcBridge(),
                    sleepInhibitor = WindowsSleepInhibitor(),
                    powerEvents = WindowsPowerEvents(),
                )
            } else {
                noop()
            }
    }
}

/**
 * Maps player state to the OS media-session payload pushed to SMTC / Now Playing / MPRIS. Returns null when no
 * track is loaded (the bridge is cleared). The position is quantised to whole seconds so the system timeline updates
 * at most once per second instead of on every player tick. [PlayerUi.playing] alone is not enough: a paused or
 * not-yet-started track must report paused.
 */
fun mediaSessionState(ui: PlayerUi, progress: Progress): MediaSessionState? {
    if (ui.remoteDevice != null) return null
    val song = ui.current ?: return null
    val duration = when {
        progress.durationMs > 0L -> progress.durationMs
        song.durationMs > 0L -> song.durationMs
        else -> 0L
    }
    val position = progress.positionMs.coerceAtLeast(0L).let { if (duration > 0L) it.coerceAtMost(duration) else it }
    return MediaSessionState(
        title = song.title,
        artist = song.artistLine,
        playing = ui.playing && ui.wantPlay,
        positionMs = position / 1000L * 1000L,
        durationMs = duration,
        videoId = song.videoId,
        // Downloads-context playback never exposes a remote artwork URL to the OS media session.
        artworkUrl = if (ui.queueContext == "downloads") null else song.thumb,
        canNext = canGoNext(ui),
    )
}

/**
 * True only while local audio is really playing without a remote/connect mirror, an output-device error or a
 * loading/buffering state. The graph uses it to acquire the sleep inhibitor and releases it on pause, error,
 * takeover, buffering or shutdown. Never holds the display awake.
 */
fun shouldInhibitSleep(ui: PlayerUi, remoteActive: Boolean): Boolean =
    ui.playing && ui.wantPlay && ui.current != null &&
        ui.remoteDevice == null && ui.audioDeviceError == null &&
        ui.load == Load.Idle && !remoteActive
