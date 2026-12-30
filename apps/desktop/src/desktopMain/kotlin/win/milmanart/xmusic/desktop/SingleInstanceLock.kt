package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.xlog
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

/**
 * Single-instance guard for the desktop client, scoped to the isolated profile directory.
 *
 * The owner holds an OS file lock on `<profile>/app.lock`, listens on a loopback activation socket and atomically
 * publishes its port to `<profile>/instance.port` (unique sibling temp file + atomic move). A second launch fails
 * to take the lock, signals `show` to the running instance outside the lifecycle monitor and returns `false`; only
 * lock contention is reported that way. Directory, lock-open, lock-acquisition, listener and port-publication
 * failures unwind every acquired resource and throw, so the caller never starts an unguarded graph.
 *
 * Closing is idempotent. Only the instance that still owns a valid lock removes a port file that still contains
 * its own published port, and it does so before releasing the lock/channel. Closing a loser never touches the port
 * file, allowing a losing, unclosed instance to retry acquisition.
 */
class SingleInstanceLock internal constructor(
    private val profileDir: Path,
    private val publishPortAtomically: (Path, Path) -> Unit,
) : AutoCloseable {
    constructor(profileDir: Path) : this(profileDir, ::atomicReplacePort)

    constructor(profileDir: Path, afterUpdate: Boolean) : this(profileDir, ::atomicReplacePort) {
        this.awaitRelease = afterUpdate
    }

    internal constructor(
        profileDir: Path,
        afterUpdate: Boolean,
        waitTimeoutMs: Long,
        pollIntervalMs: Long,
        sleeper: (Long) -> Unit,
    ) : this(profileDir, ::atomicReplacePort) {
        this.awaitRelease = afterUpdate
        this.waitTimeoutMs = waitTimeoutMs
        this.pollIntervalMs = pollIntervalMs
        this.sleeper = sleeper
    }

    private var awaitRelease: Boolean = false
    private var waitTimeoutMs: Long = AFTER_UPDATE_WAIT_MS
    private var pollIntervalMs: Long = AFTER_UPDATE_POLL_MS
    private var sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) }

    private val lockFile: Path = profileDir.resolve(LOCK_FILE)
    private val portFile: Path = profileDir.resolve(PORT_FILE)
    private val monitor = Any()
    @Volatile private var closed = false
    private var channel: FileChannel? = null
    private var fileLock: FileLock? = null
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var publishedPort: Int? = null
    private var activateHandler: (() -> Unit)? = null
    private var pendingActivate = false

    /**
     * Tries to become the primary instance. Returns true only when this object owns a valid [FileLock]. Returns
     * false after signalling the running instance when another process/object owns the profile lock. In
     * `--after-update` mode ([awaitRelease]) a contended lock is retried every [pollIntervalMs] for up to
     * [waitTimeoutMs] while the previous process exits, and the existing instance is signalled only if the wait
     * times out. Any I/O or publication failure unwinds acquired resources and throws.
     */
    fun tryAcquire(): Boolean {
        val maxWaitSteps = if (pollIntervalMs <= 0L) 0L else {
            ((waitTimeoutMs.coerceAtLeast(0L) + pollIntervalMs - 1L) / pollIntervalMs).coerceAtLeast(0L)
        }
        var waitedSteps = 0L
        while (true) {
            var signal = false
            var acquired = false
            var contended = false
            synchronized(monitor) {
                if (closed) return false
                if (hasValidOwnedLockLocked()) return true
                if (channel != null || fileLock != null) {
                    runCatching { fileLock?.release() }
                    fileLock = null
                    runCatching { channel?.close() }
                    channel = null
                    publishedPort = null
                }

                var opened: FileChannel? = null
                try {
                    Files.createDirectories(profileDir)
                    val ch = FileChannel.open(
                        lockFile,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                    )
                    opened = ch
                    val lock: FileLock? = try {
                        ch.tryLock()
                    } catch (_: OverlappingFileLockException) {
                        null
                    }
                    if (lock == null) {
                        runCatching { ch.close() }
                        opened = null
                        if (awaitRelease) contended = true else signal = true
                    } else {
                        if (!lock.isValid || !ch.isOpen) {
                            runCatching { lock.release() }
                            throw IOException("acquired instance lock is not valid")
                        }
                        channel = ch
                        fileLock = lock
                        opened = null
                        startListenerLocked()
                        acquired = true
                    }
                } catch (t: Throwable) {
                    if (channel != null || fileLock != null || server != null || publishedPort != null) {
                        unwindAcquiredLocked()
                    } else {
                        runCatching { opened?.close() }
                    }
                    throw t
                }
            }
            if (acquired) return true
            if (signal) {
                signalExisting()
                return false
            }
            if (contended) {
                if (closed) return false
                if (waitedSteps >= maxWaitSteps) {
                    signalExisting()
                    return false
                }
                try {
                    sleeper(pollIntervalMs)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    signalExisting()
                    return false
                }
                waitedSteps++
                continue
            }
            return false
        }
    }

    /** Installs the callback that restores/focuses the window; runs once immediately if a signal arrived earlier. */
    fun setActivateHandler(handler: (() -> Unit)?) {
        var replay: (() -> Unit)? = null
        synchronized(monitor) {
            if (closed) {
                activateHandler = null
                pendingActivate = false
            } else {
                activateHandler = handler
                if (handler != null && pendingActivate) {
                    pendingActivate = false
                    replay = handler
                }
            }
        }
        val captured = replay
        if (captured != null) invokeHandler(captured)
    }

    private fun hasValidOwnedLockLocked(): Boolean {
        val lock = fileLock ?: return false
        val ch = channel ?: return false
        return lock.isValid && ch.isOpen
    }

    private fun startListenerLocked() {
        val socket = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        server = socket
        try {
            writePortFileLocked(socket.localPort)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            if (server === socket) server = null
            throw t
        }
        val thread = Thread({
            while (!closed && !socket.isClosed) {
                try {
                    socket.accept().use { client ->
                        client.soTimeout = CLIENT_READ_TIMEOUT_MS
                        val line = client.getInputStream().bufferedReader(Charsets.UTF_8).readLine()?.trim()
                        if (line == "show") requestActivate()
                    }
                } catch (_: Throwable) {
                    if (closed || socket.isClosed) break
                }
            }
        }, "xmusic-single-instance").apply {
            isDaemon = true
        }
        acceptThread = thread
        try {
            thread.start()
        } catch (t: Throwable) {
            acceptThread = null
            throw t
        }
    }

    private fun writePortFileLocked(port: Int) {
        var tmp: Path? = null
        try {
            val created = Files.createTempFile(profileDir, ".$PORT_FILE.", ".tmp")
            tmp = created
            Files.writeString(created, port.toString(), StandardCharsets.UTF_8)
            publishPortAtomically(created, portFile)
            tmp = null
            publishedPort = port
        } catch (t: Throwable) {
            if (t is IOException) throw t
            throw IOException("cannot publish instance port", t)
        } finally {
            val leftover = tmp
            if (leftover != null) runCatching { Files.deleteIfExists(leftover) }
        }
    }

    private fun requestActivate() {
        var handler: (() -> Unit)? = null
        synchronized(monitor) {
            if (closed) return
            val installed = activateHandler
            if (installed != null) {
                handler = installed
            } else {
                // A second launch may race the first window creation; replay once the handler is installed.
                pendingActivate = true
            }
        }
        val captured = handler
        if (captured != null) invokeHandler(captured)
    }

    private fun invokeHandler(handler: () -> Unit) {
        runCatching { handler() }
            .onFailure { xlog("desktop: activation handler failed (${it::class.simpleName})") }
    }

    private fun signalExisting() {
        repeat(SIGNAL_ATTEMPTS) { attempt ->
            val port = readPublishedPort()
            if (port != null && sendShow(port)) return
            if (attempt < SIGNAL_ATTEMPTS - 1) {
                try {
                    Thread.sleep(SIGNAL_RETRY_DELAY_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }

    private fun readPublishedPort(): Int? {
        return try {
            if (!Files.isRegularFile(portFile)) return null
            if (Files.size(portFile) > MAX_PORT_FILE_BYTES) return null
            val port = Files.readString(portFile, StandardCharsets.UTF_8).trim().toIntOrNull() ?: return null
            if (port in 1..65535) port else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun sendShow(port: Int): Boolean {
        return try {
            Socket().use { socket ->
                socket.soTimeout = SIGNAL_TIMEOUT_MS
                socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), port), SIGNAL_TIMEOUT_MS)
                val output = socket.getOutputStream()
                output.write("show\n".toByteArray(StandardCharsets.UTF_8))
                output.flush()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun unwindAcquiredLocked() {
        val thread = acceptThread
        acceptThread = null
        val srv = server
        server = null
        runCatching { srv?.close() }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(CLOSE_JOIN_TIMEOUT_MS) }
        }
        deleteOwnedPortLocked()
        val lock = fileLock
        fileLock = null
        runCatching { lock?.release() }
        val ch = channel
        channel = null
        runCatching { ch?.close() }
        publishedPort = null
    }

    private fun deleteOwnedPortLocked() {
        val port = publishedPort ?: return
        if (!hasValidOwnedLockLocked()) return
        try {
            if (!Files.isRegularFile(portFile, LinkOption.NOFOLLOW_LINKS)) return
            if (Files.size(portFile) > MAX_PORT_FILE_BYTES) return
            val text = Files.readString(portFile, StandardCharsets.UTF_8).trim()
            if (text == port.toString()) Files.deleteIfExists(portFile)
        } catch (_: Throwable) {
            // Best effort only; the port file stays untouched when ownership cannot be proven.
        }
    }

    override fun close() {
        synchronized(monitor) {
            if (closed) return
            closed = true
            activateHandler = null
            pendingActivate = false
            val srv = server
            server = null
            runCatching { srv?.close() }
            val thread = acceptThread
            acceptThread = null
            if (thread != null && thread !== Thread.currentThread()) {
                runCatching { thread.join(CLOSE_JOIN_TIMEOUT_MS) }
            }
            deleteOwnedPortLocked()
            val lock = fileLock
            fileLock = null
            runCatching { lock?.release() }
            val ch = channel
            channel = null
            runCatching { ch?.close() }
            publishedPort = null
        }
    }

    companion object {
        const val LOCK_FILE = "app.lock"
        const val PORT_FILE = "instance.port"
        const val AFTER_UPDATE_WAIT_MS = 60_000L
        const val AFTER_UPDATE_POLL_MS = 500L

        private const val CLIENT_READ_TIMEOUT_MS = 500
        private const val CLOSE_JOIN_TIMEOUT_MS = 500L
        private const val SIGNAL_TIMEOUT_MS = 500
        private const val SIGNAL_ATTEMPTS = 5
        private const val SIGNAL_RETRY_DELAY_MS = 50L
        private const val MAX_PORT_FILE_BYTES = 32L

        private fun atomicReplacePort(source: Path, target: Path) {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
    }
}
