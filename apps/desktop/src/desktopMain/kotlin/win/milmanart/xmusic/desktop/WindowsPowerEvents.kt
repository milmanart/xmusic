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
 * `PBT_APMRESUMESUSPEND` and `PBT_APMRESUMECRITICAL` map to `onResume`. Bursts of the same event kind within
 * [DEBOUNCE_MS] are collapsed (Windows commonly sends RESUME_AUTOMATIC followed by RESUME_SUSPEND). Callbacks run on
 * the message-loop thread and must not block; the graph handlers only enqueue player/Connect work.
 *
 * [isSupported] is true on Windows only after a hidden window was really created; [start] returns false when the
 * window/class could not be created or the loop did not become ready in time.
 */
class WindowsPowerEvents(
    private val os: DesktopOs = DesktopOs.current(),
) : PowerEventMonitor, AutoCloseable {
    private val lock = Any()
    private val stateLock = Any()
    @Volatile private var running = false
    @Volatile private var supported = false
    @Volatile private var windowHandle: WinDef.HWND? = null
    @Volatile private var threadId: Int = 0
    @Volatile private var thread: Thread? = null
    @Volatile private var workerCancel: AtomicBoolean? = null
    @Volatile private var generation: Long = 0L

    override val isSupported: Boolean get() = supported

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
            val lastSuspendAt = AtomicLong(Long.MIN_VALUE / 2)
            val lastResumeAt = AtomicLong(Long.MIN_VALUE / 2)
            val worker = Thread({
                val hInstance = Kernel32.INSTANCE.GetModuleHandle(null)
                // Captured per worker: an old loop can never call callbacks of a newer start().
                val proc = WinUser.WindowProc { hwnd, msg, wParam, lParam ->
                    try {
                        onWindowMessage(hwnd, msg, wParam, lParam, onSuspend, onResume, lastSuspendAt, lastResumeAt)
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
                            supported = false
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
                    supported = true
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
        lastSuspendAt: AtomicLong,
        lastResumeAt: AtomicLong,
    ): WinDef.LRESULT =
        when (msg) {
            WM_POWERBROADCAST -> {
                val event = wParam.toInt()
                val now = System.nanoTime() / 1_000_000L
                when (event) {
                    PBT_APMSUSPEND -> {
                        val prev = lastSuspendAt.getAndSet(now)
                        if (now - prev >= DEBOUNCE_MS) runCatching { onSuspend() }
                    }
                    PBT_APMRESUMEAUTOMATIC, PBT_APMRESUMESUSPEND, PBT_APMRESUMECRITICAL -> {
                        val prev = lastResumeAt.getAndSet(now)
                        if (now - prev >= DEBOUNCE_MS) runCatching { onResume() }
                    }
                    else -> Unit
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
            supported = false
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
        private val instanceCounter = AtomicLong(0L)
    }
}
