package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.xlog
import java.io.File

/**
 * JNI bindings to `win_smtc.dll` (native/win_smtc/src/win_smtc_jni.cpp, C++/WinRT). The class/package name must stay
 * `win.milmanart.xmusic.desktop.WindowsSmtcBridge` and the callback method `onButton(int, long)` so the JNI symbols
 * and method lookup resolve.
 *
 * Library lookup: `-Dxmusic.smtc.dir=<dir>` loads `win_smtc.dll` from that directory; otherwise
 * `System.loadLibrary("win_smtc")` is used.
 */
internal object SmtcNative {
    @Volatile private var loaded = false
    @Volatile private var loadError: Throwable? = null

    @Synchronized
    fun ensureLoaded() {
        if (loaded) return
        loadError?.let { throw it }
        try {
            val dir = System.getProperty("xmusic.smtc.dir")?.trim()?.takeIf { it.isNotEmpty() }
            if (dir != null) {
                val file = File(dir, "win_smtc.dll")
                System.load(file.absolutePath)
            } else {
                System.loadLibrary("win_smtc")
            }
            loaded = true
        } catch (t: Throwable) {
            loadError = t
            throw t
        }
    }

    external fun nativeCreate(callback: WindowsSmtcBridge): Long
    external fun nativeUpdate(
        handle: Long,
        title: String,
        artist: String,
        album: String,
        artwork: String,
        playing: Boolean,
        positionMs: Long,
        durationMs: Long,
        canNext: Boolean,
        canPrev: Boolean,
        canSeek: Boolean,
    ): Boolean
    external fun nativeClear(handle: Long)
    external fun nativeDestroy(handle: Long)
    external fun nativeInvokeButtonForTest(handle: Long, code: Int, value: Long)
}

/**
 * Windows System Media Transport Controls adapter (media flyout + hardware media keys).
 *
 * Construction creates the native WinRT session on its own STA thread (hidden window owned by that thread) and
 * subscribes to ButtonPressed / PlaybackPositionChangeRequested. [isSupported] is true only when that native session
 * really exists, so the capability registry never claims SMTC from a stub. [update]/[clear] only queue the latest
 * state to the STA thread; OS buttons call back into [onButton] on that thread and are forwarded to the handlers bound
 * by [bindButtons]. [close] tears the session down and joins the native thread.
 */
class WindowsSmtcBridge : MediaSessionBridge, AutoCloseable {
    private val lock = Any()
    @Volatile private var handle: Long = 0L
    @Volatile private var closed = false
    private val handlers = java.util.concurrent.atomic.AtomicReference<ButtonHandlers?>(null)
    private data class ButtonHandlers(
        val onPlay: () -> Unit,
        val onPause: () -> Unit,
        val onNext: () -> Unit,
        val onPrev: () -> Unit,
        val onSeek: (Long) -> Unit,
    )

    init {
        if (DesktopOs.current() == DesktopOs.WINDOWS) {
            val created = runCatching {
                SmtcNative.ensureLoaded()
                SmtcNative.nativeCreate(this)
            }
            val error = created.exceptionOrNull()
            if (error != null) {
                xlog("desktop: SMTC native library unavailable (${error::class.simpleName})")
            } else {
                val h = created.getOrDefault(0L)
                if (h != 0L) handle = h else xlog("desktop: SMTC session was not created")
            }
        }
    }

    override val isSupported: Boolean get() = handle != 0L && !closed

    override val label: String get() = "SMTC"

    override fun bindButtons(
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onNext: () -> Unit,
        onPrev: () -> Unit,
        onSeek: (Long) -> Unit,
    ): Boolean {
        if (!isSupported) return false
        handlers.set(ButtonHandlers(onPlay, onPause, onNext, onPrev, onSeek))
        return true
    }

    override fun update(state: MediaSessionState) {
        val h = handle
        if (h == 0L || closed) return
        if (state.title.isBlank() && state.artist.isBlank()) {
            clear()
            return
        }
        runCatching {
            SmtcNative.nativeUpdate(
                handle = h,
                title = state.title.take(300),
                artist = state.artist.take(300),
                album = "",
                artwork = state.artworkUrl?.takeIf { it.startsWith("http://") || it.startsWith("https://") }.orEmpty(),
                playing = state.playing,
                positionMs = state.positionMs,
                durationMs = state.durationMs,
                canNext = true,
                canPrev = true,
                canSeek = state.durationMs > 0L,
            )
        }.onFailure { xlog("desktop: SMTC update failed (${it::class.simpleName})") }
    }

    override fun clear() {
        val h = handle
        if (h == 0L || closed) return
        runCatching { SmtcNative.nativeClear(h) }
            .onFailure { xlog("desktop: SMTC clear failed (${it::class.simpleName})") }
    }

    /** Entry point for the native button handler (called on the SMTC STA thread). Codes: see win_smtc_jni.cpp. */
    @Suppress("unused")
    fun onButton(code: Int, value: Long) {
        val h = handlers.get() ?: return
        runCatching {
            when (code) {
                0 -> h.onPlay()
                1, 2 -> h.onPause()
                3 -> h.onNext()
                4 -> h.onPrev()
                5 -> if (value >= 0L) h.onSeek(value)
                // 6/7 (fast-forward/rewind) are not exposed by the player; ignored.
            }
        }.onFailure { xlog("desktop: SMTC button handler failed (${it::class.simpleName})") }
    }

    /** Test hook: invokes the native-to-Java button callback path synchronously with a synthetic button code. */
    internal fun simulateButtonForTest(code: Int, value: Long = 0L) {
        val h = handle
        if (h == 0L || closed) return
        runCatching { SmtcNative.nativeInvokeButtonForTest(h, code, value) }
            .onFailure { xlog("desktop: SMTC test button failed (${it::class.simpleName})") }
    }

    override fun close() {
        val h = synchronized(lock) {
            if (closed) return
            closed = true
            handlers.set(null)
            val current = handle
            handle = 0L
            current
        }
        if (h != 0L) {
            runCatching { SmtcNative.nativeDestroy(h) }
                .onFailure { xlog("desktop: SMTC destroy failed (${it::class.simpleName})") }
        }
    }
}
