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
            val candidates = linkedSetOf<File>()
            System.getProperty("xmusic.smtc.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates += File(it) }
            System.getProperty("compose.application.resources.dir")?.trim()?.takeIf { it.isNotEmpty() }?.let {
                candidates += File(it)
            }
            val codeDir = runCatching {
                val location = SmtcNative::class.java.protectionDomain?.codeSource?.location ?: return@runCatching null
                val file = File(location.toURI())
                if (file.isFile) file.parentFile else file
            }.getOrNull()
            if (codeDir != null) {
                candidates += codeDir
                candidates += File(codeDir, "resources")
                codeDir.parentFile?.let { candidates += File(it, "resources") }
            }
            candidates += File("native/win_smtc/build/windows-x64")
            candidates += File("../native/win_smtc/build/windows-x64")
            val tried = mutableListOf<String>()
            for (dir in candidates) {
                val file = File(dir, "win_smtc.dll")
                tried += file.absolutePath
                if (!file.isFile) continue
                System.load(file.absolutePath)
                loaded = true
                return
            }
            try {
                System.loadLibrary("win_smtc")
            } catch (t: Throwable) {
                throw IllegalStateException(
                    "win_smtc: failed to load native library (tried: ${tried.joinToString(", ")})",
                    t,
                )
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
    external fun nativeDestroy(handle: Long): Boolean
    external fun nativeInvokeButtonForTest(handle: Long, code: Int, value: Long)
    external fun nativeAppliedForTest(handle: Long): LongArray
    external fun nativeLiveForTest(): LongArray
    external fun nativeFaultForTest(stage: Int)
    external fun nativeReleaseForTest()
}

/**
 * Injectable seam over the native SMTC calls so the bridge lifetime/locking rules can be tested without the DLL.
 */
internal interface SmtcCalls {
    fun create(callback: WindowsSmtcBridge): Long
    fun update(handle: Long, state: MediaSessionState): Boolean
    fun clear(handle: Long)
    fun button(handle: Long, code: Int, value: Long)
    fun destroy(handle: Long): Boolean
}

/** Production implementation forwarding to the JNI entry points in `win_smtc.dll`. */
internal object SmtcJniCalls : SmtcCalls {
    override fun create(callback: WindowsSmtcBridge): Long {
        SmtcNative.ensureLoaded()
        return SmtcNative.nativeCreate(callback)
    }

    override fun update(handle: Long, state: MediaSessionState): Boolean {
        val artwork = state.artworkUrl
            ?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
            .orEmpty()
        return SmtcNative.nativeUpdate(
            handle = handle,
            title = state.title.take(300),
            artist = state.artist.take(300),
            album = "",
            artwork = artwork,
            playing = state.playing,
            positionMs = state.positionMs,
            durationMs = state.durationMs,
            canNext = state.canNext,
            canPrev = true,
            canSeek = state.durationMs > 0L,
        )
    }

    override fun clear(handle: Long) {
        SmtcNative.nativeClear(handle)
    }

    override fun button(handle: Long, code: Int, value: Long) {
        SmtcNative.nativeInvokeButtonForTest(handle, code, value)
    }

    override fun destroy(handle: Long): Boolean = SmtcNative.nativeDestroy(handle)
}

/**
 * Windows System Media Transport Controls adapter (media flyout + hardware media keys).
 *
 * Construction creates the native WinRT session on its own STA worker thread (hidden window owned by that thread) and
 * subscribes to ButtonPressed / PlaybackPositionChangeRequested. [isSupported] is true only while that native
 * session really exists and has not failed, so the capability registry never claims SMTC from a stub.
 *
 * All handle reads, closed/unsupported checks and short non-blocking JNI enqueue/query calls run under the same
 * monitor as [close]. [close] clears the handlers, takes and zeros the handle under that monitor, releases it, and
 * calls the native destroy exactly once outside the monitor (bounded wait inside native code). A callback snapshots
 * the handlers under the monitor and invokes them outside every lock. [update]/[clear] only queue the latest state
 * to the native worker; OS buttons call back into [onButton] from a native thread and are forwarded to the handlers
 * bound by [bindButtons].
 */
class WindowsSmtcBridge internal constructor(
    private val calls: SmtcCalls,
) : MediaSessionBridge, AutoCloseable {
    constructor() : this(SmtcJniCalls)

    private val lock = Any()
    private var handle: Long = 0L
    private var closed = false
    private var failed = false
    private var handlers: ButtonHandlers? = null
    private var teardownFinished = false
    private var teardownOk = true

    private data class ButtonHandlers(
        val onPlay: () -> Unit,
        val onPause: () -> Unit,
        val onNext: () -> Unit,
        val onPrev: () -> Unit,
        val onSeek: (Long) -> Unit,
    )

    init {
        if (DesktopOs.current() == DesktopOs.WINDOWS) {
            val created = runCatching { calls.create(this) }
            val error = created.exceptionOrNull()
            if (error != null) {
                xlog("desktop: SMTC native library unavailable (${error::class.simpleName})")
            } else {
                val h = created.getOrDefault(0L)
                if (h != 0L) handle = h else xlog("desktop: SMTC session was not created")
            }
        }
    }

    override val isSupported: Boolean
        get() = synchronized(lock) { handle != 0L && !closed && !failed }

    /** True when no native session remains: never created, fully destroyed, or not yet closed with a live handle. */
    internal val teardownComplete: Boolean
        get() = synchronized(lock) {
            if (closed) teardownFinished && teardownOk else handle == 0L
        }

    override val label: String get() = "SMTC"

    override fun bindButtons(
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onNext: () -> Unit,
        onPrev: () -> Unit,
        onSeek: (Long) -> Unit,
    ): Boolean = synchronized(lock) {
        if (handle == 0L || closed || failed) return false
        handlers = ButtonHandlers(onPlay, onPause, onNext, onPrev, onSeek)
        true
    }

    override fun update(state: MediaSessionState) {
        if (state.title.isBlank() && state.artist.isBlank()) {
            clear()
            return
        }
        synchronized(lock) {
            val h = handle
            if (h == 0L || closed || failed) return
            val result = runCatching { calls.update(h, state) }
            result.onSuccess { ok ->
                if (!ok) {
                    failed = true
                    xlog("desktop: SMTC update rejected")
                }
            }.onFailure { error ->
                failed = true
                xlog("desktop: SMTC update failed (${error::class.simpleName})")
            }
        }
    }

    override fun clear() {
        synchronized(lock) {
            val h = handle
            if (h == 0L || closed || failed) return
            runCatching { calls.clear(h) }.onFailure { error ->
                failed = true
                xlog("desktop: SMTC clear failed (${error::class.simpleName})")
            }
        }
    }

    /** Entry point for the native button handler (called from a native worker/delegate thread). */
    @Suppress("unused")
    fun onButton(code: Int, value: Long) {
        val h = synchronized(lock) { if (closed || failed) null else handlers } ?: return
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

    /** Test hook: enqueues a synthetic button code on the native worker FIFO (never invokes Java directly). */
    internal fun simulateButtonForTest(code: Int, value: Long = 0L) {
        synchronized(lock) {
            val h = handle
            if (h == 0L || closed || failed) return
            runCatching { calls.button(h, code, value) }.onFailure { error ->
                failed = true
                xlog("desktop: SMTC test button failed (${error::class.simpleName})")
            }
        }
    }

    /** Test hook: worker-side observations [successfulApplyCount, clearCount, enabled01, hasThumbnail01, callbackCount]. */
    internal fun appliedForTest(): LongArray = synchronized(lock) {
        val h = handle
        if (h == 0L || closed || failed) LongArray(5)
        else runCatching { SmtcNative.nativeAppliedForTest(h) }.getOrDefault(LongArray(5))
    }

    override fun close() {
        val h = synchronized(lock) {
            if (closed) return
            closed = true
            handlers = null
            val current = handle
            handle = 0L
            current
        }
        var ok = true
        if (h != 0L) {
            ok = runCatching { calls.destroy(h) }.getOrElse { error ->
                xlog("desktop: SMTC destroy failed (${error::class.simpleName})")
                false
            }
            if (!ok) xlog("desktop: SMTC teardown timed out")
        }
        synchronized(lock) {
            teardownOk = ok
            teardownFinished = true
        }
    }
}
