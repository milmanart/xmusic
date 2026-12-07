package win.milmanart.xmusic.ui

import android.media.MediaDataSource
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * The clip's bytes for MediaPlayer, fetched in bounded `&range=a-b` pieces.
 *
 * googlevideo serves one open-ended request (what MediaPlayer sends itself) at about the clip's own bitrate
 * (measured 0.13 MB/s), so the clip took 10+ s to start and then stalled; bounded pieces come at full speed
 * (measured 15.6 MB/s). Blocks of [BLOCK] bytes, the next [READ_AHEAD] fetched ahead, at most [MAX_BLOCKS] kept.
 */
internal class ChunkedClipSource(
    private val url: String,
    private val userAgent: String,
) : MediaDataSource() {
    private val pool: ExecutorService = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "clip-fetch").apply { isDaemon = true }
    }
    private val blocks = LinkedHashMap<Long, Future<ByteArray>>(16, 0.75f, true)
    @Volatile private var closed = false
    @Volatile private var total: Long = queryParam("clen")?.toLongOrNull() ?: -1L

    init {
        block(0)  // start the first piece while MediaPlayer is still being set up
    }

    override fun getSize(): Long {
        if (total < 0) block(0).get(TIMEOUT_S, TimeUnit.SECONDS)  // the first answer's Content-Range gives it
        return total
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (closed) return -1
        val length = getSize()
        if (position >= length) return -1
        var done = 0
        while (done < size && position + done < length) {
            val at = position + done
            val index = at / BLOCK
            val data = try {
                block(index).get(TIMEOUT_S, TimeUnit.SECONDS)
            } catch (e: Exception) {
                synchronized(blocks) { blocks.remove(index) }  // a later read retries this piece
                if (done > 0) return done
                throw IOException("clip piece $index unavailable", e)
            }
            for (ahead in 1..READ_AHEAD) if ((index + ahead) * BLOCK < length) block(index + ahead)
            val inBlock = (at - index * BLOCK).toInt()
            if (inBlock >= data.size) break
            val n = minOf(size - done, data.size - inBlock)
            System.arraycopy(data, inBlock, buffer, offset + done, n)
            done += n
        }
        return if (done == 0) -1 else done
    }

    private fun block(index: Long): Future<ByteArray> = synchronized(blocks) {
        blocks[index] ?: pool.submit<ByteArray> { fetch(index) }.also {
            blocks[index] = it
            while (blocks.size > MAX_BLOCKS) blocks.remove(blocks.keys.first())?.cancel(true)
        }
    }

    private fun fetch(index: Long): ByteArray {
        val start = index * BLOCK
        val end = if (total > 0) minOf(total, start + BLOCK) - 1 else start + BLOCK - 1
        var last: Exception? = null
        repeat(ATTEMPTS) {
            if (closed) throw IOException("closed")
            val connection = URL("$url&range=$start-$end").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.setRequestProperty("User-Agent", userAgent)
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("HTTP $code")
                if (total < 0) {
                    total = connection.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        ?: throw IOException("no clip length")
                }
                val data = connection.inputStream.use { it.readBytes() }
                if (data.isEmpty()) throw IOException("empty piece")
                return data
            } catch (e: Exception) {
                last = e
            } finally {
                connection.disconnect()
            }
        }
        throw IOException("clip piece $index failed", last)
    }

    private fun queryParam(name: String): String? =
        url.substringAfter('?', "").split('&').firstOrNull { it.startsWith("$name=") }?.substringAfter('=')

    override fun close() {
        closed = true
        synchronized(blocks) {
            blocks.values.forEach { it.cancel(true) }
            blocks.clear()
        }
        pool.shutdownNow()
    }

    private companion object {
        const val BLOCK = 1L shl 20
        const val READ_AHEAD = 3
        const val MAX_BLOCKS = 24
        const val ATTEMPTS = 2
        const val TIMEOUT_S = 30L
    }
}
