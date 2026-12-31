package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Ordered, graph-owned folder-command queue. UI callbacks enqueue synchronously (never blocking on disk/settings
 * I/O); the graph owns execution independently from Compose, and shutdown drains accepted commands before it
 * starts rejecting folder submissions.
 */
internal class DesktopFolderCommandQueue {
    private val lock = Any()
    private val orderMutex = Mutex()
    private val pending = ArrayDeque<() -> Unit>()
    private var closed = false
    private var waiter: CompletableDeferred<Unit>? = null

    fun enqueue(command: () -> Unit): Boolean = synchronized(lock) {
        if (closed) return false
        pending.addLast(command)
        wakeLocked()
        true
    }

    fun isClosed(): Boolean = synchronized(lock) { closed }

    fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            wakeLocked()
        }
    }

    /** Executes currently pending commands in FIFO order; new enqueues may still wake [drain]. */
    suspend fun drainPendingUntilEmpty(execute: suspend (() -> Unit) -> Unit) {
        while (true) {
            var progressed = false
            orderMutex.withLock {
                val command = synchronized(lock) { pending.removeFirstOrNull() }
                if (command != null) {
                    progressed = true
                    execute(command)
                }
            }
            if (!progressed) return
        }
    }

    /** Persistent consumer loop until the queue is closed and fully drained. */
    suspend fun drain(execute: suspend (() -> Unit) -> Unit) {
        while (true) {
            var progressed = false
            orderMutex.withLock {
                val command = synchronized(lock) { pending.removeFirstOrNull() }
                if (command != null) {
                    progressed = true
                    execute(command)
                }
            }
            if (progressed) continue
            if (isClosed()) return
            awaitSignal()
        }
    }

    private fun wakeLocked() {
        val current = waiter
        waiter = null
        current?.complete(Unit)
    }

    private suspend fun awaitSignal() {
        val signal = synchronized(lock) {
            if (pending.isNotEmpty() || closed) return
            CompletableDeferred<Unit>().also { waiter = it }
        }
        signal.await()
    }
}
