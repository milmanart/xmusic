package win.milmanart.xmusic.desktop.discord

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

interface DiscordMutex {
    /** Returns block() result when acquired within timeoutMs, or null when busy. */
    fun <T> withLock(name: String, timeoutMs: Long = 2000L, block: () -> T): T?
}

/** Process-local implementation for tests and non-Windows hosts. */
class InMemoryDiscordMutex : DiscordMutex {
    private val locks = ConcurrentHashMap<String, ReentrantLock>()
    override fun <T> withLock(name: String, timeoutMs: Long, block: () -> T): T? {
        val lock = locks.computeIfAbsent(name) { ReentrantLock() }
        if (!lock.tryLock(timeoutMs.coerceAtLeast(0L), TimeUnit.MILLISECONDS)) return null
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }
}

private interface DiscordMutexKernel32 : StdCallLibrary {
    fun CreateMutexW(attrs: Pointer?, initialOwner: Int, name: String): Pointer?
    fun WaitForSingleObject(handle: Pointer, ms: Int): Int
    fun ReleaseMutex(handle: Pointer): Int
    fun CloseHandle(handle: Pointer): Int

    companion object {
        val INSTANCE: DiscordMutexKernel32 by lazy {
            Native.load("kernel32", DiscordMutexKernel32::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

/** Cross-process Windows named mutex (`Local\...`). Falls back to in-memory on other hosts. */
class WindowsDiscordMutex : DiscordMutex {
    private val fallback = InMemoryDiscordMutex()
    override fun <T> withLock(name: String, timeoutMs: Long, block: () -> T): T? {
        if (!WindowsDiscordProbes.isWindows) return fallback.withLock(name, timeoutMs, block)
        val handle = try {
            DiscordMutexKernel32.INSTANCE.CreateMutexW(null, 0, name)
        } catch (_: Throwable) {
            return fallback.withLock(name, timeoutMs, block)
        }
        if (handle == null) return fallback.withLock(name, timeoutMs, block)
        try {
            val wait = DiscordMutexKernel32.INSTANCE.WaitForSingleObject(handle, timeoutMs.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt())
            if (wait != 0 && wait != 0x80) return null // WAIT_OBJECT_0 / WAIT_ABANDONED
            try {
                return block()
            } finally {
                DiscordMutexKernel32.INSTANCE.ReleaseMutex(handle)
            }
        } finally {
            DiscordMutexKernel32.INSTANCE.CloseHandle(handle)
        }
    }
}
