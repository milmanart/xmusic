package win.milmanart.xmusic.desktop

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinUser
import win.milmanart.xmusic.xlog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Windows suspend/resume monitor backed by a hidden top-level window and `WM_POWERBROADCAST` broadcasts.
 *
 * The window class, hidden window and message loop live on one dedicated thread (Win32 queues are per-thread).
 * Message-only windows (`HWND_MESSAGE`) do not receive broadcasts, so the window is a normal top-level window with
 * style 0 that is never shown. `PBT_APMSUSPEND` maps to `onSuspend`; `PBT_APMRESUMEAUTOMATIC`,
 * `PBT_APMRESUMESUSPEND` and `PBT_APMRESUMECRITICAL` map to `onResume`. Per-start debouncing collapses only
 * consecutive equivalent events within [DEBOUNCE_MS] (Windows commonly sends RESUME_AUTOMATIC followed by
 * RESUME_SUSPEND); an opposite event is always delivered and a restart starts with a fresh debounce state.
 * Callbacks run on the message-loop thread and must not block; the graph handlers only enqueue player/Connect work.
 *
 * [isSupported] is the running state: true on Windows only while the monitor loop is actually running after
 * [start] succeeded, false before start, after [stop] and when the hidden window/class could not be created or the
 * loop did not become ready in time. Callers attempt [start] once instead of preflighting [isSupported].
 */
class WindowsPowerEvents(
    private val os: DesktopOs = DesktopOs.current(),
) : PowerEventMonitor, AutoCloseable {
    private val lock = Any()
    private val stateLock = Any()
    @Volatile private var running = false
    @Volatile private var windowHandle: WinDef.HWND? = null
    @Volatile private var threadId: Int = 0
    @Volatile private var thread: Thread? = null
    @Volatile private var workerCancel: AtomicBoolean? = null
    @Volatile private var generation: Long = 0L

    /** True only while the hidden window and message loop are running after a successful [start]. */
    override val isSupported: Boolean get() = running

    override fun start(onSuspend: () -> Unit, onResume: () -> Unit): Boolean {
        if (os != DesktopOs.WINDOWS) return false
        synchronized(lock) {
            stopLocked()
            val gen: Long
            synchronized(stateLock) { gen = ++generation }
            val cancel = AtomicBoolean(false)
            val ready = CountDownLatch(1)
            val ok = AtomicBoolean(false)
            val id = instanceCounter.incrementAndGet()
            val className = "xMusicPowerEvents$id"
            val createdHwnd = AtomicReference<WinDef.HWND?>(null)
            // One debounce state per start: a restarted monitor accepts its first broadcast immediately.
            val debounce = PowerDebounce()
            val worker = Thread({
                val hInstance = Kernel32.INSTANCE.GetModuleHandle(null)
                // Captured per worker: an old loop can never call callbacks of a newer start().
                val proc = WinUser.WindowProc { hwnd, msg, wParam, lParam ->
                    try {
                        onWindowMessage(hwnd, msg, wParam, lParam, onSuspend, onResume, debounce)
                    } catch (_: Throwable) {
                        runCatching { User32.INSTANCE.DefWindowProc(hwnd, msg, wParam, lParam) }.getOrNull()
                            ?: WinDef.LRESULT(0)
                    }
                }
                var registered = false
                try {
                    val wc = WinUser.WNDCLASSEX().apply {
                        cbSize = size()
                        style = 0
                        lpfnWndProc = proc
                        cbClsExtra = 0
                        cbWndExtra = 0
                        this.hInstance = hInstance
                        lpszClassName = className
                    }
                    val atom = User32.INSTANCE.RegisterClassEx(wc)
                    if (atom == null || atom.toInt() == 0) {
                        ready.countDown()
                        return@Thread
                    }
                    registered = true
                    // Hidden top-level window (style 0, never shown, no parent) so system broadcasts reach it.
                    val hwnd = User32.INSTANCE.CreateWindowEx(
                        0,
                        className,
                        "xMusicPowerEvents",
                        0,
                        0,
                        0,
                        0,
                        0,
                        null,
                        null,
                        hInstance,
                        null,
                    )
                    if (hwnd == null) {
                        ready.countDown()
                        return@Thread
                    }
                    createdHwnd.set(hwnd)
                    val tid = Kernel32.INSTANCE.GetCurrentThreadId()
                    synchronized(stateLock) {
                        if (generation == gen) {
                            windowHandle = hwnd
                            threadId = tid
                        }
                    }
                    if (cancel.get()) {
                        User32.INSTANCE.DestroyWindow(hwnd)
                        ready.countDown()
                        return@Thread
                    }
                    ok.set(true)
                    ready.countDown()
                    val msg = WinUser.MSG()
                    while (!cancel.get()) {
                        val r = User32.INSTANCE.GetMessage(msg, null, 0, 0)
                        if (r <= 0) break
                        User32.INSTANCE.TranslateMessage(msg)
                        User32.INSTANCE.DispatchMessage(msg)
                    }
                } catch (t: Throwable) {
                    xlog("desktop: power events thread stopped (${t::class.simpleName})")
                    ready.countDown()
                } finally {
                    val hwnd = createdHwnd.get()
                    if (hwnd != null) runCatching { User32.INSTANCE.DestroyWindow(hwnd) }
                    if (registered) runCatching { User32.INSTANCE.UnregisterClass(className, hInstance) }
                    // Keep the callback alive until the window class is gone, then let GC reclaim it.
                    runCatching { java.lang.ref.Reference.reachabilityFence(proc) }
                    synchronized(stateLock) {
                        if (generation == gen) {
                            running = false
                            windowHandle = null
                            threadId = 0
                            thread = null
                            workerCancel = null
                        }
                    }
                }
            }, "xmusic-power-events").apply { isDaemon = true }
            synchronized(stateLock) {
                workerCancel = cancel
                thread = worker
            }
            worker.start()
            ready.await(2_500, TimeUnit.MILLISECONDS)
            if (!ok.get()) {
                cancel.set(true)
                runCatching { worker.join(1_000) }
                return false
            }
            synchronized(stateLock) {
                if (generation == gen && ok.get()) {
                    running = true
                    return true
                }
            }
            stopLocked()
            return false
        }
    }

    private fun onWindowMessage(
        hwnd: WinDef.HWND,
        msg: Int,
        wParam: WinDef.WPARAM,
        lParam: WinDef.LPARAM,
        onSuspend: () -> Unit,
        onResume: () -> Unit,
        debounce: PowerDebounce,
    ): WinDef.LRESULT =
        when (msg) {
            WM_POWERBROADCAST -> {
                val event = wParam.toInt()
                val now = System.nanoTime() / 1_000_000L
                if (debounce.accept(event, now)) {
                    when (event) {
                        PBT_APMSUSPEND -> runCatching { onSuspend() }
                        PBT_APMRESUMEAUTOMATIC, PBT_APMRESUMESUSPEND, PBT_APMRESUMECRITICAL ->
                            runCatching { onResume() }
                    }
                }
                WinDef.LRESULT(1)
            }
            WM_CLOSE -> {
                User32.INSTANCE.DestroyWindow(hwnd)
                WinDef.LRESULT(0)
            }
            WM_DESTROY -> {
                User32.INSTANCE.PostQuitMessage(0)
                WinDef.LRESULT(0)
            }
            else -> User32.INSTANCE.DefWindowProc(hwnd, msg, wParam, lParam)
        }

    override fun stop() {
        synchronized(lock) { stopLocked() }
    }

    override fun close() = stop()

    private fun stopLocked() {
        val worker: Thread?
        val cancel: AtomicBoolean?
        val id: Int
        val hwnd: WinDef.HWND?
        synchronized(stateLock) {
            generation++
            worker = thread
            cancel = workerCancel
            id = threadId
            hwnd = windowHandle
            thread = null
            workerCancel = null
            threadId = 0
            windowHandle = null
            running = false
        }
        cancel?.set(true)
        if (worker != null && worker.isAlive) {
            if (hwnd != null) runCatching { User32.INSTANCE.PostMessage(hwnd, WM_CLOSE, WinDef.WPARAM(0L), WinDef.LPARAM(0L)) }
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

    /**
     * Per-start debounce state evaluated on the window thread. Suspend and all three resume codes normalize to two
     * kinds. Only consecutive equivalent events within [DEBOUNCE_MS] are collapsed: the first event, an opposite
     * kind, or the same kind at least [DEBOUNCE_MS] after the last accepted event are accepted. Rejected events
     * leave the kind and timestamp untouched; unknown codes are ignored.
     */
    internal class PowerDebounce {
        private var lastKind: Int = KIND_NONE
        private var lastAcceptedAt: Long = 0L

        fun accept(code: Int, nowMs: Long): Boolean {
            val kind = when (code) {
                WindowsPowerEvents.PBT_APMSUSPEND -> KIND_SUSPEND
                WindowsPowerEvents.PBT_APMRESUMEAUTOMATIC,
                WindowsPowerEvents.PBT_APMRESUMESUSPEND,
                WindowsPowerEvents.PBT_APMRESUMECRITICAL -> KIND_RESUME
                else -> return false
            }
            if (lastKind == KIND_NONE || kind != lastKind || nowMs - lastAcceptedAt >= WindowsPowerEvents.DEBOUNCE_MS) {
                lastKind = kind
                lastAcceptedAt = nowMs
                return true
            }
            return false
        }
    }

    /**
     * Posts a synthetic `WM_POWERBROADCAST` with [wParam] (`PBT_APMSUSPEND` / `PBT_APMRESUMEAUTOMATIC` / ...) to the
     * hidden window. Exercises the real window-proc dispatch path in tests without suspending the machine.
     */
    internal fun postPowerBroadcastForTest(wParam: Int): Boolean {
        val hwnd = windowHandle ?: return false
        if (!running) return false
        return runCatching {
            User32.INSTANCE.PostMessage(hwnd, WM_POWERBROADCAST, WinDef.WPARAM(wParam.toLong()), WinDef.LPARAM(0L))
            true
        }.getOrDefault(false)
    }

    companion object {
        const val WM_POWERBROADCAST = 0x0218
        const val WM_CLOSE = 0x0010
        const val WM_DESTROY = 0x0002
        const val WM_QUIT = 0x0012
        const val PBT_APMSUSPEND = 0x0004
        const val PBT_APMRESUMECRITICAL = 0x0006
        const val PBT_APMRESUMESUSPEND = 0x0007
        const val PBT_APMRESUMEAUTOMATIC = 0x0012
        const val DEBOUNCE_MS = 1_000L
        private const val KIND_NONE = -1
        private const val KIND_SUSPEND = 0
        private const val KIND_RESUME = 1
        private val instanceCounter = AtomicLong(0L)
    }
}

/** Top-level alias so `PowerDebounce()` is also usable without the enclosing class qualifier. */
internal typealias PowerDebounce = WindowsPowerEvents.PowerDebounce
