package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode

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
)

/**
 * System tray contract (Windows notification area / macOS status item). A future adapter can close the
 * window to tray and restore it via [install] callbacks; the no-op implementation reports unsupported.
 */
interface TrayController {
    val isSupported: Boolean
    val isInstalled: Boolean
    fun install(onShow: () -> Unit, onQuit: () -> Unit): Boolean
    fun uninstall()
}

/**
 * OS-global hotkey contract (Windows `RegisterHotKey`, macOS event taps / Carbon hotkeys).
 * In-window shortcuts (Space, Ctrl+←/→, Ctrl+F, Esc) are handled separately by the Compose UI and are
 * not registered here.
 */
interface GlobalHotkeyManager {
    val isSupported: Boolean
    fun register(bindings: Map<String, () -> Unit>): Boolean
    fun unregisterAll()
}

/** OS media-session contract (SMTC / Now Playing / MPRIS). */
interface MediaSessionBridge {
    val isSupported: Boolean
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
    val isSupported: Boolean
    fun start(onSuspend: () -> Unit, onResume: () -> Unit): Boolean
    fun stop()
}

/** No-op tray: no OS calls, close always quits the app. */
object NoopTrayController : TrayController {
    override val isSupported: Boolean = false
    override val isInstalled: Boolean = false
    override fun install(onShow: () -> Unit, onQuit: () -> Unit): Boolean = false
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
 * The interfaces above are the seams for future adapters (Windows tray + RegisterHotKey + SMTC,
 * macOS status item + Now Playing); in the first runnable desktop slice every bridge is the honest
 * no-op implementation: nothing is registered with the OS, no fake state is reported, and the
 * corresponding capabilities are published as `Unavailable(ADAPTER_NOT_WIRED, ...)`.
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
     * inhibitor, stops power monitoring). Idempotent and thread-safe; a failing adapter never prevents the
     * remaining bridges from closing.
     */
    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
        }
        runCatching { tray.uninstall() }
        runCatching { hotkeys.unregisterAll() }
        runCatching { mediaSession.clear() }
        runCatching { sleepInhibitor.release() }
        runCatching { powerEvents.stop() }
    }

    /** Honest capability states for the integration surfaces, derived from what each bridge really supports. */
    fun capabilityStates(): Map<FeatureKey, FeatureState> {
        val ru = Lang.isRu
        fun msg(ruText: String, enText: String) = if (ru) ruText else enText
        fun state(supported: Boolean, readyDetail: String, ruText: String, enText: String): FeatureState =
            if (supported) FeatureState.Ready(readyDetail)
            else FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED, msg(ruText, enText))
        return linkedMapOf(
            FeatureKey.SYSTEM_TRAY to state(
                tray.isSupported, "tray",
                "Системный трей не подключён: окно закрывает приложение",
                "System tray adapter is not wired; closing the window quits the app",
            ),
            FeatureKey.GLOBAL_HOTKEYS to state(
                hotkeys.isSupported, "global-hotkeys",
                "Глобальные горячие клавиши ОС не подключены; работают только сочетания внутри окна",
                "OS-global hotkeys are not wired; only in-window shortcuts work",
            ),
            FeatureKey.MEDIA_SESSION to state(
                mediaSession.isSupported, "media-session",
                "Системная медиасессия (SMTC/Now Playing/MPRIS) не подключена",
                "OS media session bridge (SMTC/Now Playing/MPRIS) is not wired",
            ),
            FeatureKey.SLEEP_INHIBIT to state(
                sleepInhibitor.isSupported, "sleep-inhibit",
                "Блокировка сна во время воспроизведения не подключена",
                "Sleep inhibitor during playback is not wired",
            ),
        )
    }

    companion object {
        /** All-no-op integration for the first desktop slice. */
        fun noop(): DesktopIntegration = DesktopIntegration()
    }
}
