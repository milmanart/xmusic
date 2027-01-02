package win.milmanart.xmusic.desktop

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import win.milmanart.xmusic.Lang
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
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
    private val screenScale: () -> Double = ::defaultScreenScale,
    private val taskbarDark: () -> Boolean = ::isWindowsTaskbarDark,
    private val iconLoader: (Int, Boolean) -> Image? = ::loadTrayIconImage,
    private val refreshIntervalMs: Long = 2_000L,
) : TrayController, AutoCloseable {
    @Volatile private var icon: TrayIcon? = null
    @Volatile private var closed = false
    @Volatile private var playItem: MenuItem? = null
    @Volatile private var nextItem: MenuItem? = null
    @Volatile private var prevItem: MenuItem? = null
    private var activePixelSize = 0
    private var activeDarkTaskbar = true
    private var refreshExecutor: ScheduledExecutorService? = null

    override val isSupported: Boolean
        get() = runCatching { !GraphicsEnvironment.isHeadless() && SystemTray.isSupported() }.getOrDefault(false)

    override val isInstalled: Boolean get() = icon != null

    override fun install(
        onShow: () -> Unit,
        onQuit: () -> Unit,
        onTogglePlay: (() -> Unit)?,
        onNext: (() -> Unit)?,
        onPrev: (() -> Unit)?,
    ): Boolean {
        if (!isSupported) return false
        val task = Runnable {
            // Runs on the EDT: a concurrent close() may have set closed before this queued task executes.
            if (closed || icon != null) return@Runnable
            try {
                val pixelSize = trayIconPixelSize(screenScale())
                val dark = taskbarDark()
                val image = iconLoader(pixelSize, dark) ?: run {
                    xlog("desktop: tray icon image is missing")
                    return@Runnable
                }
                val tray = SystemTray.getSystemTray()
                // Windows SystemTray.trayIconSize is the logical 16x16 constant; the AWT peer renders into
                // round(16 * screenScale) physical pixels. Pass that exact pre-rendered ARGB size and keep
                // auto-size enabled so the peer's drawImage is 1:1 instead of resampling a 16 px bitmap.
                val created = TrayIcon(image, "xMusic").apply { isImageAutoSize = true }
                val menu = PopupMenu()
                val showItem = MenuItem(tr("Открыть xMusic", "Show xMusic"))
                showItem.addActionListener { runCatching { onShow() } }
                menu.add(showItem)
                val initialLabels = trayMenuLabels(playing = false, lang = Lang.current)
                var createdPlay: MenuItem? = null
                var createdNext: MenuItem? = null
                var createdPrev: MenuItem? = null
                if (onTogglePlay != null) {
                    val item = MenuItem(initialLabels.playPause)
                    item.addActionListener { runCatching { onTogglePlay() } }
                    menu.add(item)
                    createdPlay = item
                }
                if (onPrev != null) {
                    val item = MenuItem(initialLabels.prev)
                    item.addActionListener { runCatching { onPrev() } }
                    menu.add(item)
                    createdPrev = item
                }
                if (onNext != null) {
                    val item = MenuItem(initialLabels.next)
                    item.addActionListener { runCatching { onNext() } }
                    menu.add(item)
                    createdNext = item
                }
                menu.addSeparator()
                val quitItem = MenuItem(tr("Выйти из xMusic", "Quit xMusic"))
                quitItem.addActionListener { runCatching { onQuit() } }
                menu.add(quitItem)
                created.popupMenu = menu
                created.addActionListener { runCatching { onShow() } }
                tray.add(created)
                icon = created
                playItem = createdPlay
                nextItem = createdNext
                prevItem = createdPrev
                activePixelSize = pixelSize
                activeDarkTaskbar = dark
                xlog("desktop: tray icon ${pixelSize}px on ${if (dark) "dark" else "light"} taskbar")
                startRefreshMonitor()
            } catch (t: Throwable) {
                xlog("desktop: tray installation failed (${t::class.simpleName})")
                stopRefreshMonitor()
                icon?.let { current -> runCatching { SystemTray.getSystemTray().remove(current) } }
                icon = null
            }
        }
        if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
        return icon != null && !closed
    }

    override fun setTooltip(text: String) {
        val clean = text.trim().take(120)
        val task = Runnable { runCatching { icon?.toolTip = clean.ifEmpty { "xMusic" } } }
        if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
    }

    override fun updateMenu(playing: Boolean, canNext: Boolean, lang: String) {
        val task = Runnable {
            runCatching {
                val labels = trayMenuLabels(playing, lang)
                playItem?.label = labels.playPause
                nextItem?.let { item ->
                    item.label = labels.next
                    item.isEnabled = canNext
                }
                prevItem?.label = labels.prev
            }
        }
        if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
    }

    override fun uninstall() {
        val task = Runnable {
            stopRefreshMonitor()
            val current = icon
            icon = null
            playItem = null
            nextItem = null
            prevItem = null
            activePixelSize = 0
            if (current != null) runCatching { SystemTray.getSystemTray().remove(current) }
        }
        if (SwingUtilities.isEventDispatchThread()) task.run() else runCatching { SwingUtilities.invokeAndWait(task) }
    }

    override fun close() {
        closed = true
        uninstall()
    }

    /** Polls DPI scale and taskbar theme so the tray icon stays pixel-exact after Windows display/theme changes. */
    private fun startRefreshMonitor() {
        stopRefreshMonitor()
        if (refreshIntervalMs <= 0L) return
        val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "xmusic-tray-icon-refresh").apply { isDaemon = true }
        }
        executor.scheduleWithFixedDelay(
            { if (!closed) SwingUtilities.invokeLater { refreshIconIfNeeded() } },
            refreshIntervalMs,
            refreshIntervalMs,
            TimeUnit.MILLISECONDS,
        )
        refreshExecutor = executor
    }

    private fun stopRefreshMonitor() {
        refreshExecutor?.let { runCatching { it.shutdownNow() } }
        refreshExecutor = null
    }

    /** Runs on the EDT: swaps in the exact-size icon matching the current DPI scale and taskbar tone. */
    private fun refreshIconIfNeeded() {
        if (closed) return
        val current = icon ?: return
        val nextSize = trayIconPixelSize(screenScale())
        val nextDark = taskbarDark()
        if (nextSize == activePixelSize && nextDark == activeDarkTaskbar) return
        val nextImage = iconLoader(nextSize, nextDark) ?: return
        runCatching {
            current.image = nextImage
            activePixelSize = nextSize
            activeDarkTaskbar = nextDark
        }.onFailure { xlog("desktop: tray icon refresh failed (${it::class.simpleName})") }
    }
}

// ---- Sleep inhibitor -----------------------------------------------------------------------------------------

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
    private val opLock = Any()
    private val held = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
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
            val selfTestOk = Kernel32.INSTANCE.SetThreadExecutionState(ES_CONTINUOUS or ES_SYSTEM_REQUIRED) != 0 &&
                Kernel32.INSTANCE.SetThreadExecutionState(ES_CONTINUOUS) != 0
            nativeVerified = selfTestOk
            verified.countDown()
            if (!selfTestOk) return
            while (true) {
                val (op, future) = queue.take()
                when (op) {
                    Op.ACQUIRE -> future.complete(Kernel32.INSTANCE.SetThreadExecutionState(ES_CONTINUOUS or ES_SYSTEM_REQUIRED) != 0)
                    Op.RELEASE -> future.complete(Kernel32.INSTANCE.SetThreadExecutionState(ES_CONTINUOUS) != 0)
                    Op.STOP -> {
                        Kernel32.INSTANCE.SetThreadExecutionState(ES_CONTINUOUS)
                        future.complete(true)
                        return
                    }
                }
            }
        } catch (t: Throwable) {
            if (!closed.get()) xlog("desktop: sleep inhibitor thread stopped (${t::class.simpleName})")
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

    override fun acquire(reason: String): Boolean = synchronized(opLock) {
        if (!nativeVerified || closed.get()) return false
        val ok = request(Op.ACQUIRE)
        if (ok) held.set(true)
        ok
    }

    override fun release() {
        synchronized(opLock) {
            // Always reset ES_CONTINUOUS when the worker is alive, even if a racing acquire/release left held=false.
            if (!closed.get() && nativeVerified && worker.isAlive) request(Op.RELEASE)
            held.set(false)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        synchronized(opLock) {
            held.set(false)
            if (nativeVerified && worker.isAlive) request(Op.RELEASE)
            if (worker.isAlive) {
                val future = CompletableFuture<Boolean>()
                if (queue.offer(Op.STOP to future)) {
                    runCatching { future.get(1_000, TimeUnit.MILLISECONDS) }
                }
                runCatching { worker.join(1_500) }
            }
            nativeVerified = false
        }
    }

    private companion object {
        const val ES_CONTINUOUS = 0x80000000.toInt()
        const val ES_SYSTEM_REQUIRED = 0x00000001
    }
}

// ---- Global hotkeys ------------------------------------------------------------------------------------------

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
 * and a virtual-key code. A modifier is required for ordinary keys so plain typing keys are never stolen globally;
 * bare media keys (`MediaPlayPause`, `MediaNext`, `MediaPrev`, `MediaStop`) and function keys (`F1..F24`) are
 * allowed without modifiers.
 */
fun parseHotkey(combo: String): HotkeySpec? {
    val parts = combo.split('+').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
    if (parts.isEmpty()) return null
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
    if (mods == 0 && !isBareAllowedKey(code)) return null
    return HotkeySpec(mods, code)
}

/** Bare keys that are safe to register globally without a modifier: media keys and F1..F24. */
private fun isBareAllowedKey(vk: Int): Boolean = vk in 0xB0..0xB3 || vk in 0x70..0x87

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
    key == "esc" || key == "escape" -> 0x1B
    key == "backspace" -> 0x08
    key == "insert" -> 0x2D
    key == "delete" -> 0x2E
    key == "home" -> 0x24
    key == "end" -> 0x23
    key == "pageup" -> 0x21
    key == "pagedown" -> 0x22
    key == "pause" -> 0x13
    key == "mediaplaypause" -> 0xB3
    key == "medianext" -> 0xB0
    key == "mediaprev" -> 0xB1
    key == "mediastop" -> 0xB2
    key.length in 2..3 && key[0] == 'f' -> key.substring(1).toIntOrNull()?.takeIf { it in 1..24 }?.let { 0x6F + it }
    else -> null
}

/**
 * Windows global hotkeys via `RegisterHotKey(NULL, id, mods | MOD_NOREPEAT, vk)` on a dedicated message-loop
 * thread (uses jna-platform `User32`/`Kernel32`, stdcall/x64-correct `WinUser.MSG`).
 *
 * Registration is best-effort per combo: a refused combo (usually already taken by another app) is recorded in
 * [failedCombos] while the remaining combos stay registered. If no combo at all could be registered, [register]
 * returns false with [failureReason]; if only media keys were refused, [failureReason] stays null because the media
 * session bridge covers them. The message queue is created with `PeekMessage` before registration is reported ready,
 * each worker has its own cancel flag and only the still-current worker generation may reset shared state.
 * `WM_HOTKEY` dispatches to the local callback map; [unregisterAll] sets cancel, posts `WM_QUIT` to the owning
 * thread and joins it.
 */
class WindowsGlobalHotkeys : GlobalHotkeyManager, AutoCloseable {
    private val lock = Any()
    private val stateLock = Any()
    @Volatile private var active = false
    @Volatile private var failure: String? = null
    @Volatile private var failed: List<String> = emptyList()
    @Volatile private var thread: Thread? = null
    @Volatile private var threadId: Int = 0
    @Volatile private var workerCancel: AtomicBoolean? = null
    @Volatile private var generation: Long = 0L

    override val isSupported: Boolean get() = DesktopOs.current() == DesktopOs.WINDOWS
    override val isActive: Boolean get() = active
    override val failureReason: String? get() = failure
    override val failedCombos: List<String> get() = failed

    override fun register(bindings: Map<String, () -> Unit>): Boolean {
        if (!isSupported) return false
        synchronized(lock) {
            stopLocked()
            failure = null
            failed = emptyList()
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
            val gen: Long
            synchronized(stateLock) { gen = ++generation }
            val cancel = AtomicBoolean(false)
            val ready = CountDownLatch(1)
            val succeeded = AtomicBoolean(false)
            val failReason = AtomicReference<String?>(null)
            val refusedRef = AtomicReference<List<String>>(emptyList())
            val worker = Thread({
                val registered = LinkedHashMap<Int, () -> Unit>()
                val refused = ArrayList<String>()
                try {
                    // Force creation of this thread's Win32 message queue so PostThreadMessage(WM_QUIT) always works.
                    val msg = WinUser.MSG()
                    User32.INSTANCE.PeekMessage(msg, null, 0, 0, 0)
                    val tid = Kernel32.INSTANCE.GetCurrentThreadId()
                    synchronized(stateLock) { if (generation == gen) threadId = tid }
                    if (cancel.get()) {
                        ready.countDown()
                        return@Thread
                    }
                    for ((index, entry) in parsed.withIndex()) {
                        val id = index + 1
                        val spec = entry.first
                        val accepted = runCatching {
                            User32.INSTANCE.RegisterHotKey(null, id, spec.modifiers or MOD_NOREPEAT, spec.vk)
                        }.getOrDefault(false)
                        if (!accepted) {
                            refused.add(entry.third)
                            continue
                        }
                        registered[id] = entry.second
                    }
                    refusedRef.set(refused.toList())
                    if (registered.isEmpty()) {
                        failReason.set(
                            "shortcut is already in use or refused: ${refused.firstOrNull() ?: parsed.first().third}",
                        )
                        ready.countDown()
                        return@Thread
                    }
                    val refusedList = refused.toList()
                    val nonMedia = refusedList.filterNot { it.startsWith("Media", ignoreCase = true) }
                    val partialFailure = nonMedia.takeIf { it.isNotEmpty() }
                        ?.let { "shortcut is already in use or refused: ${it.joinToString(", ")}" }
                    val published = synchronized(stateLock) {
                        if (generation == gen && !cancel.get()) {
                            failed = refusedList
                            if (partialFailure != null) failure = partialFailure
                            active = true
                            true
                        } else false
                    }
                    if (!published) {
                        for (id in registered.keys) runCatching { User32.INSTANCE.UnregisterHotKey(null, id) }
                        ready.countDown()
                        return@Thread
                    }
                    succeeded.set(true)
                    ready.countDown()
                    while (!cancel.get()) {
                        val r = User32.INSTANCE.GetMessage(msg, null, 0, 0)
                        if (r <= 0) break
                        if (msg.message == WM_HOTKEY) {
                            registered[msg.wParam.toInt()]?.let { cb -> runCatching { cb() } }
                        } else {
                            User32.INSTANCE.TranslateMessage(msg)
                            User32.INSTANCE.DispatchMessage(msg)
                        }
                    }
                } catch (t: Throwable) {
                    refusedRef.set(refused.toList())
                    failReason.compareAndSet(null, "hotkey thread failed: ${t::class.simpleName}")
                    ready.countDown()
                } finally {
                    for (id in registered.keys) runCatching { User32.INSTANCE.UnregisterHotKey(null, id) }
                    synchronized(stateLock) {
                        if (generation == gen) {
                            active = false
                            threadId = 0
                            thread = null
                            workerCancel = null
                        }
                    }
                }
            }, "xmusic-global-hotkeys").apply { isDaemon = true }
            synchronized(stateLock) {
                workerCancel = cancel
                thread = worker
            }
            worker.start()
            ready.await(2_500, TimeUnit.MILLISECONDS)
            if (!succeeded.get()) {
                stopLocked()
                failed = refusedRef.get()
                failure = failReason.get() ?: "hotkey registration timed out"
                return false
            }
            return true
        }
    }

    override fun unregisterAll() {
        synchronized(lock) {
            stopLocked()
            failure = null
            failed = emptyList()
        }
    }

    override fun close() = unregisterAll()

    /**
     * Posts `WM_HOTKEY` for hotkey [id] to the live message-loop thread. Exercises the real dispatch path in
     * tests without synthesizing keyboard input; returns false when no loop is active.
     */
    internal fun postHotkeyForTest(id: Int): Boolean {
        val tid = threadId
        if (tid == 0 || !active) return false
        return try {
            User32.INSTANCE.PostThreadMessage(tid, WM_HOTKEY, WinDef.WPARAM(id.toLong()), WinDef.LPARAM(0L)) != 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun stopLocked() {
        val worker: Thread?
        val cancel: AtomicBoolean?
        val id: Int
        synchronized(stateLock) {
            generation++
            worker = thread
            cancel = workerCancel
            id = threadId
            thread = null
            workerCancel = null
            threadId = 0
            active = false
        }
        cancel?.set(true)
        if (worker != null && worker.isAlive) {
            if (id != 0) {
                for (attempt in 0 until 3) {
                    runCatching { User32.INSTANCE.PostThreadMessage(id, WM_QUIT, WinDef.WPARAM(0L), WinDef.LPARAM(0L)) }
                    runCatching { worker.join(300) }
                    if (!worker.isAlive) break
                }
            }
            if (worker.isAlive) runCatching { worker.join(700) }
            if (worker.isAlive) runCatching { worker.interrupt() }
        }
    }
}
