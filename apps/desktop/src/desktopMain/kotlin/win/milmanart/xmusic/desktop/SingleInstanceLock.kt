package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.xlog
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single-instance guard for the desktop client, scoped to the isolated profile directory.
 *
 * The first process holds an OS file lock on `<profile>/app.lock` and listens on a loopback activation socket
 * whose port is written to `<profile>/instance.port`. A second launch fails to take the lock, sends `show` to the
 * running instance (so its main window is restored from tray) and exits without creating a second graph, avoiding
 * concurrent access to `prefs.json`, `downloads/index.json`, DPAPI files and global `RegisterHotKey` ids.
 */
class SingleInstanceLock(private val profileDir: Path) : AutoCloseable {
    private val lockFile: Path = profileDir.resolve(LOCK_FILE)
    private val portFile: Path = profileDir.resolve(PORT_FILE)
    private val closed = AtomicBoolean(false)
    private var channel: FileChannel? = null
    private var fileLock: FileLock? = null
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    @Volatile private var activateHandler: (() -> Unit)? = null
    @Volatile private var pendingActivate = false

    /**
     * Tries to become the primary instance. Returns true when this process owns the lock; returns false (after
     * signalling the running instance) when another process already owns it.
     */
    fun tryAcquire(): Boolean {
        if (closed.get()) return false
        try {
            Files.createDirectories(profileDir)
            val ch = FileChannel.open(
                lockFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
            )
            val acquired = try {
                ch.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            } catch (_: IOException) {
                null
            }
            if (acquired == null) {
                runCatching { ch.close() }
                signalExisting()
                return false
            }
            channel = ch
            fileLock = acquired
            startListener()
            return true
        } catch (t: Throwable) {
            xlog("desktop: single-instance lock failed (${t::class.simpleName}); continuing without it")
            runCatching { fileLock?.release() }
            runCatching { channel?.close() }
            fileLock = null
            channel = null
            return true
        }
    }

    /** Installs the callback that restores/focuses the window; runs immediately if a signal arrived earlier. */
    fun setActivateHandler(handler: (() -> Unit)?) {
        activateHandler = handler
        if (handler != null && pendingActivate) {
            pendingActivate = false
            runCatching { handler() }
        }
    }

    private fun startListener() {
        val socket = try {
            ServerSocket(0, 16, InetAddress.getLoopbackAddress())
        } catch (t: Throwable) {
            xlog("desktop: instance activation socket unavailable (${t::class.simpleName})")
            return
        }
        server = socket
        writePortFile(socket.localPort)
        val thread = Thread({
            while (!closed.get() && !socket.isClosed) {
                try {
                    socket.accept().use { client ->
                        client.soTimeout = 500
                        val line = client.getInputStream().bufferedReader(Charsets.UTF_8).readLine()?.trim()
                        if (line == "show") requestActivate()
                    }
                } catch (_: Throwable) {
                    if (closed.get() || socket.isClosed) break
                }
            }
        }, "xmusic-single-instance").apply {
            isDaemon = true
            start()
        }
        acceptThread = thread
    }

    private fun requestActivate() {
        val handler = activateHandler
        if (handler != null) {
            runCatching { handler() }
                .onFailure { xlog("desktop: activation handler failed (${it::class.simpleName})") }
        } else {
            // A second launch may race the first window creation; remember it and replay once the window is ready.
            pendingActivate = true
        }
    }

    private fun writePortFile(port: Int) {
        try {
            val tmp = profileDir.resolve("$PORT_FILE.${ProcessHandle.current().pid()}.tmp")
            Files.writeString(tmp, port.toString())
            Files.move(tmp, portFile, StandardCopyOption.REPLACE_EXISTING)
        } catch (t: Throwable) {
            xlog("desktop: cannot write instance port file (${t::class.simpleName})")
        }
    }

    private fun signalExisting() {
        val port = runCatching { Files.readString(portFile).trim().toIntOrNull() }.getOrNull() ?: return
        if (port <= 0 || port > 65535) return
        runCatching {
            Socket(InetAddress.getLoopbackAddress(), port).use { socket ->
                socket.soTimeout = 750
                socket.getOutputStream().write("show\n".toByteArray(Charsets.UTF_8))
                socket.getOutputStream().flush()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        activateHandler = null
        runCatching { server?.close() }
        server = null
        runCatching { acceptThread?.join(500) }
        acceptThread = null
        runCatching { Files.deleteIfExists(portFile) }
        runCatching { fileLock?.release() }
        runCatching { channel?.close() }
        fileLock = null
        channel = null
    }

    companion object {
        const val LOCK_FILE = "app.lock"
        const val PORT_FILE = "instance.port"
    }
}
