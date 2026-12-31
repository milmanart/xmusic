package win.milmanart.xmusic.desktop

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext

/**
 * Ordered production folder-command channel. UI callbacks enqueue synchronously (never blocking on disk/settings
 * I/O); a single consumer drains commands in click order off the Compose UI thread.
 */
internal class DesktopFolderCommandQueue {
    private val channel = Channel<() -> Unit>(Channel.UNLIMITED)

    fun enqueue(command: () -> Unit): Boolean = channel.trySend(command).isSuccess

    suspend fun drain() {
        for (command in channel) {
            withContext(Dispatchers.IO) {
                runCatching { command() }
            }
        }
    }

    fun close() {
        channel.close()
    }
}
