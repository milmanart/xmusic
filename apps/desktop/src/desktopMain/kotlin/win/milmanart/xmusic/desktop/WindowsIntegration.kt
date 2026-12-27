package win.milmanart.xmusic.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.MenuItem
import java.awt.PopupMenu
import java.awt.SystemTray
import java.awt.TrayIcon
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.imageio.ImageIO
import javax.swing.SwingUtilities

// ---- System tray ---------------------------------------------------------------------------------------------

/**
 * Windows notification-area icon backed by `java.awt.SystemTray` (no native AWT calls off the EDT).
 *
 * The icon is installed only when the OS tray really exists and a non-null image is available; [isInstalled]
 * reflects the real OS state, so the capability registry never claims a tray that was not installed. The menu
 * restores the window, toggles playback, skips to the next track and quits; double-click/click restores too.
 */
class AwtTrayController(
    private val iconImage: () -> Image? = { loadTrayImage() },
) : TrayController, AutoCloseable {
    @Volatile private var icon: TrayIcon? = null

    override val isSupported: Boolean
        get() = runCatching { !GraphicsEnvironment.isHeadless() && SystemTray.isSupported() }.getOrDefault(false)

    override val isInstalled: Boolean get() = icon != null

    override fun install(
        onShow: () -> Unit,
        onQuit: () -> Unit,
        onTogglePlay: (() -> Unit)?,
        onNext: (() -> Unit)?,
    ): Boolean {
        if (!isSupported) return false
        val task = Runnable {
            if (icon != null) return@Runnable
            try {
                val image = iconImage() ?: run {
                    xlog("desktop: tray icon image is missing")
                    return@Runnable
                }
                val tray = SystemTray.getSystemTray()
                val size = tray.trayIconSize
                val w = size.width.coerceAtLeast(16)
                val h = size.height.coerceAtLeast(16)
                val scaled = image.getScaledInstance(w, h, Image.SCALE_SMOOTH)
                val created = TrayIcon(scaled, "xMusic").apply { isImageAutoSize = true }
                val menu = PopupMenu()
                val showItem = MenuItem(tr("Открыть xMusic", "Show xMusic"))
                showItem.addActionListener { runCatching { onShow() } }
                menu.add(showItem)
                if (onTogglePlay != null) {
                    val item = MenuItem(tr("Воспроизведение / пауза", "Play / pause"))
                    item.addActionListener { runCatching { onTogglePlay() } }
                    menu.add(item)
                }
                if (onNext != null) {
                    val item = MenuItem(tr("Следующий трек", "Next track"))
                    item.addActionListener { runCatching { onNext() } }
                    menu.add(item)
                }
                menu.addSeparator()
                val quitItem = MenuItem(tr("Выйти из xMusic", "Quit xMusic"))
                quitItem.addActionListener { runCatching { onQuit() } }
                menu.add(quitItem)
                created.popupMenu = menu
                created.addActionListener { runCatching { onShow() } }
                tray.add(created)
                icon = created
            } catch (t: Throwable) {
                xlog("desktop: tray installation failed (${t::class.simpleName})")
                icon?.let { current -> runCatching { SystemTray.getSystemTray().remove(current) } }
                icon = null
            }
        }
        if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
        return icon != null
    }

    override fun uninstall() {
        val current = icon ?: return
        icon = null
        val task = Runnable { runCatching { SystemTray.getSystemTray().remove(current) } }
        if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
    }

    override fun close() = uninstall()
}

private fun loadTrayImage(): Image? = runCatching {
    val stream = AwtTrayController::class.java.classLoader?.getResourceAsStream("xmusic-logo.png") ?: return null
    stream.use { ImageIO.read(it) }
}.getOrNull()

// ---- Sleep inhibitor -----------------------------------------------------------------------------------------

/** JNA mapping of the kernel32 calls used for sleep inhibition and thread ids. */
interface Kernel32ExecState : Library {
    fun SetThreadExecutionState(esFlags: Int): Int
    fun GetCurrentThreadId(): Int
    fun GetLastError(): Int
}

/**
 * Windows sleep inhibitor based on `SetThreadExecutionState`.
 *
 * `ES_CONTINUOUS` state is per-thread, so every call runs on one dedicated native thread: a short self-test on
 * startup acquires and immediately releases, then [acquire]/[release] are queued to that same thread. Only
 * `ES_SYSTEM_REQUIRED` is used (never `ES_DISPLAY_REQUIRED`, the screen may still turn off). [isSupported] is true
 * only after the real Win32 call returned nonzero, so the capability is never claimed from a stub.
 */
class WindowsSleepInhibitor : SleepInhibitor, AutoCloseable {
    private enum class Op { ACQUIRE, RELEASE, STOP }

    private val queue = LinkedBlockingQueue<Pair<Op, CompletableFuture<Boolean>>>()
    private val held = AtomicBoolean(false)
    @Volatile private var closed = false
    @Volatile private var nativeVerified = false
    private val verified = CountDownLatch(1)
    private val worker: Thread

    init {
        worker = if (DesktopOs.current() == DesktopOs.WINDOWS) {
            Thread({ nativeLoop() }, "xmusic-sleep-inhibit").apply {
                isDaemon = true
                start()
            }
        } else {
            Thread({}, "xmusic-sleep-inhibit-disabled")
        }
        // Wait briefly for the native self-test so isSupported is stable right after construction.
        if (worker.isAlive) runCatching { verified.await(1_500, TimeUnit.MILLISECONDS) }
    }

    override val isSupported: Boolean get() = nativeVerified

    private fun nativeLoop() {
        try {
            val kernel32 = Native.load("kernel32", Kernel32ExecState::class.java)
            val selfTestOk = kernel32.SetThreadExecutionState(ES_CONTINUOUS or ES_SYSTEM_REQUIRED) != 0 &&
                kernel32.SetThreadExecutionState(ES_CONTINUOUS) != 0
            nativeVerified = selfTestOk
            verified.countDown()
            if (!selfTestOk) return
            while (true) {
                val (op, future) = queue.take()
                when (op) {
                    Op.ACQUIRE -> future.complete(kernel32.SetThreadExecutionState(ES_CONTINUOUS or ES_SYSTEM_REQUIRED) != 0)
                    Op.RELEASE -> future.complete(kernel32.SetThreadExecutionState(ES_CONTINUOUS) != 0)
                    Op.STOP -> {
                        kernel32.SetThreadExecutionState(ES_CONTINUOUS)
                        future.complete(true)
                        return
                    }
                }
            }
        } catch (t: Throwable) {
            if (!closed) xlog("desktop: sleep inhibitor thread stopped (${t::class.simpleName})")
        } finally {
            nativeVerified = false
            verified.countDown()
        }
    }

    private fun request(op: Op, timeoutMs: Long = 1_500L): Boolean {
        val future = CompletableFuture<Boolean>()
        if (!queue.offer(op to future)) return false
        return runCatching { future.get(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
    }

    override fun acquire(reason: String): Boolean {
        if (!nativeVerified || closed) return false
        val ok = request(Op.ACQUIRE)
        if (ok) held.set(true)
        return ok
    }

    override fun release() {
        if (held.getAndSet(false) && !closed && nativeVerified) request(Op.RELEASE)
    }

    override fun close() {
        if (closed) return
        val wasHeld = held.getAndSet(false)
        if (wasHeld && nativeVerified) request(Op.RELEASE)
        closed = true
        if (worker.isAlive) {
            val future = CompletableFuture<Boolean>()
            queue.offer(Op.STOP to future)
            runCatching { future.get(1_000, TimeUnit.MILLISECONDS) }
            runCatching { worker.join(1_500) }
        }
        nativeVerified = false
    }

    private companion object {
        const val ES_CONTINUOUS = 0x80000000.toInt()
        const val ES_SYSTEM_REQUIRED = 0x00000001
    }
}

// ---- Global hotkeys ------------------------------------------------------------------------------------------

/** JNA mapping of the Win32 message-queue API needed by RegisterHotKey (thread-owned hotkeys). */
interface User32Hotkeys : Library {
    fun RegisterHotKey(hWnd: Pointer?, id: Int, fsModifiers: Int, vk: Int): Boolean
    fun UnregisterHotKey(hWnd: Pointer?, id: Int): Boolean
    fun GetMessageW(lpMsg: WinMsg, hWnd: Pointer?, wMsgFilterMin: Int, wMsgFilterMax: Int): Int
    fun TranslateMessage(lpMsg: WinMsg): Boolean
    fun DispatchMessageW(lpMsg: WinMsg): Pointer?
    fun PostThreadMessageW(idThread: Int, msg: Int, wParam: Long, lParam: Long): Boolean
}

/** Win32 `MSG` layout (x64 alignment handled by JNA's default structure alignment). */
@Structure.FieldOrder("hwnd", "message", "wParam", "lParam", "time", "ptX", "ptY", "lPrivate")
class WinMsg : Structure() {
    @JvmField var hwnd: Pointer? = null
    @JvmField var message: Int = 0
    @JvmField var wParam: Long = 0
    @JvmField var lParam: Long = 0
    @JvmField var time: Int = 0
    @JvmField var ptX: Int = 0
    @JvmField var ptY: Int = 0
    @JvmField var lPrivate: Int = 0
}

/** Parsed modifier/VK pair of one hotkey combo. */
data class HotkeySpec(val modifiers: Int, val vk: Int)

private const val MOD_ALT = 0x0001
private const val MOD_CONTROL = 0x0002
private const val MOD_SHIFT = 0x0004
private const val MOD_WIN = 0x0008
private const val MOD_NOREPEAT = 0x4000
private const val WM_HOTKEY = 0x0312
private const val WM_QUIT = 0x0012

/**
 * Parses a combo like `Ctrl+Alt+Space` / `Ctrl+Alt+Shift+F9` / `Ctrl+Alt+MediaPlayPause` into Win32 modifiers
 * and a virtual-key code. At least one modifier is required so plain typing keys are never stolen globally.
 */
fun parseHotkey(combo: String): HotkeySpec? {
    val parts = combo.split('+').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    if (parts.size < 2) return null
    var mods = 0
    var vk: Int? = null
    for (part in parts) {
        when (part) {
            "ctrl", "control" -> mods = mods or MOD_CONTROL
            "alt" -> mods = mods or MOD_ALT
            "shift" -> mods = mods or MOD_SHIFT
            "win", "meta", "super" -> mods = mods or MOD_WIN
            else -> {
                if (vk != null) return null
                vk = vkCode(part) ?: return null
            }
        }
    }
    val code = vk ?: return null
    if (mods == 0) return null
    return HotkeySpec(mods, code)
}

private fun vkCode(key: String): Int? = when {
    key.length == 1 && key[0] in 'a'..'z' -> key[0].uppercaseChar().code
    key.length == 1 && key[0] in '0'..'9' -> key[0].code
    key == "space" -> 0x20
    key == "left" -> 0x25
    key == "up" -> 0x26
    key == "right" -> 0x27
    key == "down" -> 0x28
    key == "enter" -> 0x0D
    key == "tab" -> 0x09
    key == "mediaplaypause" -> 0xB3
    key == "medianext" -> 0xB0
    key == "mediaprev" -> 0xB1
    key == "mediastop" -> 0xB2
    key.length in 2..3 && key[0] == 'f' -> key.substring(1).toIntOrNull()?.takeIf { it in 1..24 }?.let { 0x6F + it }
    else -> null
}

/**
 * Windows global hotkeys via `RegisterHotKey(NULL, id, mods | MOD_NOREPEAT, vk)` on a dedicated message-loop
 * thread. Registration is all-or-nothing: if one combo is refused (usually already taken by another app), every
 * previously registered id is unregistered and [register] returns false with [failureReason]. The message loop
 * stays on the registering thread (required by Win32); `WM_HOTKEY` dispatches to the callback map, and
 * [unregisterAll] posts `WM_QUIT` to that same thread and joins it.
 */
class WindowsGlobalHotkeys : GlobalHotkeyManager, AutoCloseable {
    private val lock = Any()
    @Volatile private var active = false
    @Volatile private var failure: String? = null
    @Volatile private var thread: Thread? = null
    @Volatile private var threadId: Int = 0
    @Volatile private var callbacks: Map<Int, () -> Unit> = emptyMap()

    override val isSupported: Boolean get() = DesktopOs.current() == DesktopOs.WINDOWS
    override val isActive: Boolean get() = active
    override val failureReason: String? get() = failure

    override fun register(bindings: Map<String, () -> Unit>): Boolean {
        if (!isSupported) return false
        synchronized(lock) {
            stopLocked()
            failure = null
            if (bindings.isEmpty()) {
                failure = "no shortcuts configured"
                return false
            }
            val parsed = ArrayList<Triple<HotkeySpec, () -> Unit, String>>()
            for ((combo, callback) in bindings) {
                val spec = parseHotkey(combo)
                if (spec == null) {
                    failure = "unsupported shortcut: $combo"
                    return false
                }
                parsed.add(Triple(spec, callback, combo))
            }
            val ready = CountDownLatch(1)
            val succeeded = AtomicBoolean(false)
            val failReason = AtomicReference<String?>(null)
            val worker = Thread({
                try {
                    val user32 = Native.load("user32", User32Hotkeys::class.java)
                    val kernel32 = Native.load("kernel32", Kernel32ExecState::class.java)
                    threadId = kernel32.GetCurrentThreadId()
                    val registered = LinkedHashMap<Int, () -> Unit>()
                    var ok = true
                    for ((index, entry) in parsed.withIndex()) {
                        val id = index + 1
                        val spec = entry.first
                        val accepted = runCatching {
                            user32.RegisterHotKey(null, id, spec.modifiers or MOD_NOREPEAT, spec.vk)
                        }.getOrDefault(false)
                        if (!accepted) {
                            ok = false
                            failReason.set("shortcut is already in use or refused: ${entry.third}")
                            break
                        }
                        registered[id] = entry.second
                    }
                    if (!ok) {
                        for (id in registered.keys) runCatching { user32.UnregisterHotKey(null, id) }
                        ready.countDown()
                        return@Thread
                    }
                    callbacks = registered.toMap()
                    active = true
                    succeeded.set(true)
                    ready.countDown()
                    val msg = WinMsg()
                    try {
                        while (true) {
                            val r = user32.GetMessageW(msg, null, 0, 0)
                            if (r <= 0) break
                            if (msg.message == WM_HOTKEY) {
                                callbacks[msg.wParam.toInt()]?.let { cb -> runCatching { cb() } }
                            } else {
                                user32.TranslateMessage(msg)
                                user32.DispatchMessageW(msg)
                            }
                        }
                    } catch (_: Throwable) {
                    } finally {
                        for (id in callbacks.keys) runCatching { user32.UnregisterHotKey(null, id) }
                    }
                } catch (t: Throwable) {
                    failReason.compareAndSet(null, "hotkey thread failed: ${t::class.simpleName}")
                } finally {
                    ready.countDown()
                    callbacks = emptyMap()
                    active = false
                    threadId = 0
                }
            }, "xmusic-global-hotkeys").apply {
                isDaemon = true
                start()
            }
            thread = worker
            ready.await(2_500, TimeUnit.MILLISECONDS)
            if (!succeeded.get()) {
                failure = failReason.get() ?: "hotkey registration timed out"
                stopLocked()
                return false
            }
            return true
        }
    }

    override fun unregisterAll() {
        synchronized(lock) { stopLocked() }
    }

    override fun close() = unregisterAll()

    /**
     * Posts `WM_HOTKEY` for hotkey [id] to the live message-loop thread. Exercises the real dispatch path in
     * tests without synthesizing keyboard input; returns false when no loop is active.
     */
    internal fun postHotkeyForTest(id: Int): Boolean {
        val tid = threadId
        if (tid == 0 || !active) return false
        return runCatching {
            Native.load("user32", User32Hotkeys::class.java).PostThreadMessageW(tid, WM_HOTKEY, id.toLong(), 0)
        }.getOrDefault(false)
    }

    private fun stopLocked() {
        val worker = thread
        val id = threadId
        thread = null
        if (worker != null && worker.isAlive && id != 0) {
            runCatching { Native.load("user32", User32Hotkeys::class.java).PostThreadMessageW(id, WM_QUIT, 0, 0) }
            runCatching { worker.join(1_500) }
        } else if (worker != null && worker.isAlive) {
            runCatching { worker.join(300) }
        }
        if (worker != null && worker.isAlive) runCatching { worker.interrupt() }
        callbacks = emptyMap()
        active = false
    }
}
