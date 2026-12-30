package win.milmanart.xmusic.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.player.Progress
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.roundToLong

// ---- bounded worker protocol (mirrors native/win_video/src/protocol.h) -------------------------------------------

internal const val VIDEO_PROTOCOL_VERSION = 1
internal const val VIDEO_HEADER_SIZE = 13
internal const val VIDEO_MAX_CONTROL_PAYLOAD = 128 * 1024
internal const val VIDEO_MAX_FRAME_PAYLOAD = 8 * 1024 * 1024
internal const val VIDEO_MAX_FRAME_DIMENSION = 4096
internal const val VIDEO_MAX_OUTPUT_FRAME_BYTES = 2048 * 1024
internal const val VIDEO_MAX_URL_LENGTH = 8192
internal const val VIDEO_MAX_USER_AGENT_LENGTH = 1024
internal const val VIDEO_CAP_DECODE = 1

internal enum class VideoMsg(val code: Int) {
    HELLO(0x01),
    OPEN(0x02),
    PLAY(0x03),
    PAUSE(0x04),
    SEEK(0x05),
    SET_RATE(0x06),
    PING(0x07),
    CLOSE(0x08),
    HELLO_ACK(0x81),
    OPENED(0x82),
    OK(0x83),
    PONG(0x84),
    ERROR(0x85),
    FRAME(0x86),
    ENDED(0x87);

    companion object {
        fun fromCode(code: Int): VideoMsg? = entries.firstOrNull { it.code == code }
    }
}

internal data class VideoWireMessage(val type: VideoMsg, val reqId: Int, val payload: ByteArray)

internal class VideoProtocolException(message: String) : Exception(message)

internal class ProtoWriter {
    private var buffer = ByteArray(64)
    private var size = 0

    private fun ensure(extra: Int) {
        if (size + extra <= buffer.size) return
        var next = buffer.size
        while (next < size + extra) next = maxOf(next * 2, size + extra)
        buffer = buffer.copyOf(next)
    }

    fun u8(value: Int) {
        ensure(1)
        buffer[size++] = (value and 0xff).toByte()
    }

    fun u16(value: Int) {
        ensure(2)
        buffer[size++] = (value and 0xff).toByte()
        buffer[size++] = ((value ushr 8) and 0xff).toByte()
    }

    fun u32(value: Int) {
        ensure(4)
        buffer[size++] = (value and 0xff).toByte()
        buffer[size++] = ((value ushr 8) and 0xff).toByte()
        buffer[size++] = ((value ushr 16) and 0xff).toByte()
        buffer[size++] = ((value ushr 24) and 0xff).toByte()
    }

    fun u64(value: Long) {
        ensure(8)
        for (i in 0 until 8) buffer[size++] = ((value ushr (8 * i)) and 0xffL).toByte()
    }

    fun bytes(data: ByteArray, offset: Int = 0, length: Int = data.size - offset) {
        ensure(length)
        data.copyInto(buffer, size, offset, offset + length)
        size += length
    }

    fun string16(value: String): Boolean {
        val encoded = value.toByteArray(Charsets.UTF_8)
        if (encoded.size > 0xffff) return false
        u16(encoded.size)
        bytes(encoded)
        return true
    }

    fun toByteArray(): ByteArray = buffer.copyOf(size)
}

internal class ProtoReader(private val data: ByteArray, private var pos: Int = 0) {
    var ok = true
        private set

    val remaining: Int get() = if (ok) data.size - pos else 0

    private fun need(n: Int): Boolean {
        if (!ok || n < 0 || data.size - pos < n) {
            ok = false
            return false
        }
        return true
    }

    fun u8(): Int {
        if (!need(1)) return 0
        return data[pos++].toInt() and 0xff
    }

    fun u16(): Int {
        if (!need(2)) return 0
        val v = (data[pos].toInt() and 0xff) or ((data[pos + 1].toInt() and 0xff) shl 8)
        pos += 2
        return v
    }

    fun u32(): Int {
        if (!need(4)) return 0
        val v = (data[pos].toInt() and 0xff) or
            ((data[pos + 1].toInt() and 0xff) shl 8) or
            ((data[pos + 2].toInt() and 0xff) shl 16) or
            ((data[pos + 3].toInt() and 0xff) shl 24)
        pos += 4
        return v
    }

    fun u64(): Long {
        if (!need(8)) return 0
        var v = 0L
        for (i in 0 until 8) v = v or ((data[pos + i].toLong() and 0xffL) shl (8 * i))
        pos += 8
        return v
    }

    fun i32(): Int = u32()

    fun i64(): Long = u64()

    fun string16(maxLen: Int): String? {
        val len = u16()
        if (!ok || len > maxLen || !need(len)) {
            ok = false
            return null
        }
        val s = String(data, pos, len, Charsets.UTF_8)
        pos += len
        return s
    }

    fun atEnd(): Boolean = ok && pos == data.size
}

internal object VideoProtocol {
    fun maxPayloadFor(type: VideoMsg): Int =
        if (type == VideoMsg.FRAME) VIDEO_MAX_FRAME_PAYLOAD else VIDEO_MAX_CONTROL_PAYLOAD

    fun encodeMessage(type: VideoMsg, reqId: Int, payload: ByteArray): ByteArray {
        require(payload.size <= maxPayloadFor(type)) { "payload too large" }
        val out = ByteArray(VIDEO_HEADER_SIZE + payload.size)
        out[0] = 'X'.code.toByte()
        out[1] = 'M'.code.toByte()
        out[2] = 'V'.code.toByte()
        out[3] = '1'.code.toByte()
        out[4] = type.code.toByte()
        writeLe32(out, 5, reqId)
        writeLe32(out, 9, payload.size)
        payload.copyInto(out, VIDEO_HEADER_SIZE)
        return out
    }

    fun encodeHello(version: Int, flags: Int): ByteArray =
        ProtoWriter().apply { u32(version); u32(flags) }.toByteArray()

    fun encodeOpen(url: String, userAgent: String): ByteArray {
        val w = ProtoWriter()
        check(w.string16(url)) { "url too long" }
        check(w.string16(userAgent)) { "user agent too long" }
        return w.toByteArray()
    }

    fun encodeSeek(ms: Long): ByteArray = ProtoWriter().apply { u64(ms) }.toByteArray()

    fun encodeRate(milli: Int): ByteArray = ProtoWriter().apply { u32(milli) }.toByteArray()

    data class HelloAck(val version: Int, val caps: Int, val backend: Int)
    data class Opened(val width: Int, val height: Int, val durationMs: Long, val backend: Int)

    fun decodeHelloAck(payload: ByteArray): HelloAck? {
        val r = ProtoReader(payload)
        val version = r.u32()
        val caps = r.u32()
        val backend = r.u16()
        r.u16()
        return if (r.ok && r.atEnd()) HelloAck(version, caps, backend) else null
    }

    fun decodeOpened(payload: ByteArray): Opened? {
        val r = ProtoReader(payload)
        val width = r.u32()
        val height = r.u32()
        val duration = r.u64()
        val backend = r.u16()
        r.u16()
        return if (r.ok && r.atEnd()) Opened(width, height, duration, backend) else null
    }

    fun decodeError(payload: ByteArray): Pair<Int, String>? {
        val r = ProtoReader(payload)
        val code = r.i32()
        val message = r.string16(512) ?: return null
        return if (r.ok && r.atEnd()) code to message else null
    }

    fun decodeFrame(payload: ByteArray): ClipFrame? {
        if (payload.size < 28) return null
        val r = ProtoReader(payload)
        val epoch = r.u32()
        val pts = r.u64()
        val width = r.u32()
        val height = r.u32()
        val format = r.u32()
        val stride = r.u32()
        if (!r.ok || format != 1) return null
        if (width <= 0 || height <= 0 || width > VIDEO_MAX_FRAME_DIMENSION || height > VIDEO_MAX_FRAME_DIMENSION) return null
        if (stride != width * 4) return null
        val byteCount = stride.toLong() * height.toLong()
        if (byteCount <= 0L || byteCount > VIDEO_MAX_OUTPUT_FRAME_BYTES.toLong()) return null
        if (byteCount > Int.MAX_VALUE.toLong()) return null
        if (payload.size.toLong() != 28L + byteCount) return null
        val pixels = payload.copyOfRange(28, 28 + byteCount.toInt())
        return ClipFrame(epoch, pts, width, height, stride, pixels)
    }

    /** Reads one framed message; null on clean EOF. Throws [VideoProtocolException] on any malformed/oversized frame. */
    fun readMessage(input: InputStream): VideoWireMessage? {
        val header = ByteArray(VIDEO_HEADER_SIZE)
        val first = readFully(input, header, 0, 4)
        if (first == 0) return null
        if (first != 4) throw VideoProtocolException("truncated header")
        if (header[0] != 'X'.code.toByte() || header[1] != 'M'.code.toByte() ||
            header[2] != 'V'.code.toByte() || header[3] != '1'.code.toByte()
        ) {
            throw VideoProtocolException("bad magic")
        }
        if (readFully(input, header, 4, VIDEO_HEADER_SIZE - 4) != VIDEO_HEADER_SIZE - 4) {
            throw VideoProtocolException("truncated header")
        }
        val type = VideoMsg.fromCode(header[4].toInt() and 0xff) ?: throw VideoProtocolException("unknown message")
        val reqId = readLe32(header, 5)
        val length = readLe32(header, 9)
        if (length < 0 || length > maxPayloadFor(type)) throw VideoProtocolException("payload too large")
        val payload = ByteArray(length)
        if (length > 0 && readFully(input, payload, 0, length) != length) {
            throw VideoProtocolException("truncated payload")
        }
        return VideoWireMessage(type, reqId, payload)
    }

    private fun readFully(input: InputStream, buffer: ByteArray, offset: Int, length: Int): Int {
        var total = 0
        while (total < length) {
            val n = try {
                input.read(buffer, offset + total, length - total)
            } catch (e: java.io.IOException) {
                if (total == 0) throw e else throw VideoProtocolException("truncated payload")
            }
            if (n < 0) break
            if (n == 0) continue
            total += n
        }
        return total
    }

    private fun writeLe32(out: ByteArray, offset: Int, value: Int) {
        out[offset] = (value and 0xff).toByte()
        out[offset + 1] = ((value ushr 8) and 0xff).toByte()
        out[offset + 2] = ((value ushr 16) and 0xff).toByte()
        out[offset + 3] = ((value ushr 24) and 0xff).toByte()
    }

    private fun readLe32(data: ByteArray, offset: Int): Int =
        (data[offset].toInt() and 0xff) or
            ((data[offset + 1].toInt() and 0xff) shl 8) or
            ((data[offset + 2].toInt() and 0xff) shl 16) or
            ((data[offset + 3].toInt() and 0xff) shl 24)
}

internal fun isValidClipRequestForClient(url: String, userAgent: String): Boolean {
    if (url.length !in 1..VIDEO_MAX_URL_LENGTH || !url.startsWith("https://")) return false
    for (c in url) if (c.code <= 0x20 || c.code >= 0x7f || c == '\\') return false
    val authorityEnd = url.indexOfAny(charArrayOf('/', '?', '#'), startIndex = 8).let { if (it < 0) url.length else it }
    val authority = url.substring(8, authorityEnd)
    if (authority.isEmpty() || '@' in authority || '[' in authority || ']' in authority) return false
    if (userAgent.length !in 1..VIDEO_MAX_USER_AGENT_LENGTH) return false
    for (c in userAgent) if (c.code < 0x20 || c.code == 0x7f) return false
    return true
}

// ---- pure synchronization policy ---------------------------------------------------------------------------------

internal data class ClipSyncConfig(
    val seekThresholdMs: Long = 600,
    val pausedToleranceMs: Long = 50,
    val inSyncMs: Long = 30,
    val speedGain: Double = 1.5,
    val minSpeed: Double = 0.8,
    val maxSpeed: Double = 1.25,
    val initialLeadMs: Long = 250,
    val minLeadMs: Long = 50,
    val maxLeadMs: Long = 1000,
    val maxExtrapolateMs: Long = 1500,
    val endGuardMs: Long = 50,
    val lateFrameMs: Long = 250,
    val clipExtrapolateMs: Long = 250,
)

internal enum class FrameDisposition { ACCEPTED, STALE_EPOCH, LATE, OUT_OF_ORDER }

internal data class ClipSyncDecision(
    val heardMs: Long,
    val seekToMs: Long? = null,
    val wantPlaying: Boolean = false,
    val rate: Double = 1.0,
    val showVideo: Boolean = false,
    val explicitSeek: Boolean = false,
)

/**
 * Muted clip sync: audible position = engine position minus output latency (and any extra EQ delay), advanced by
 * the time since progress was read. Small drift is pulled in by playback rate; large drift or an explicit seek is
 * corrected by a seek aimed ahead by the learned lead; stale epochs/out-of-order/late frames are rejected.
 */
internal class ClipSyncPolicy(private val config: ClipSyncConfig = ClipSyncConfig()) {
    var leadMs: Double = config.initialLeadMs.toDouble()
        private set
    var seeking: Boolean = false
        private set
    var appliedRate: Double = 1.0
        private set
    var lastAppliedSeekRevision: Long? = null
        private set
    var latestEpoch: Int = -1
        private set
    var lastAcceptedPtsMs: Long? = null
        private set

    private var seekStartedAtMs: Long = 0
    private var seekWasRunning: Boolean = false
    private var seekBaseEpoch: Int = -1
    private var lastProgressPositionMs: Long? = null
    private var shown: Boolean = false

    fun reset() {
        leadMs = config.initialLeadMs.toDouble()
        seeking = false
        appliedRate = 1.0
        lastAppliedSeekRevision = null
        latestEpoch = -1
        lastAcceptedPtsMs = null
        seekStartedAtMs = 0
        seekWasRunning = false
        seekBaseEpoch = -1
        lastProgressPositionMs = null
        shown = false
    }

    fun heardPositionMs(progress: Progress, playing: Boolean, nowMs: Long, eqDelayMs: Int = 0): Long {
        val since = if (playing && progress.atMs > 0) {
            (nowMs - progress.atMs).coerceIn(0L, config.maxExtrapolateMs)
        } else {
            0L
        }
        val latency = progress.latencyMs.coerceAtLeast(0).toLong() + eqDelayMs.coerceAtLeast(0).toLong()
        return (progress.positionMs - latency + since).coerceAtLeast(0)
    }

    fun estimateClipPosition(
        framePtsMs: Long?,
        frameAtMs: Long,
        nowMs: Long,
        playing: Boolean,
        rate: Double = appliedRate,
    ): Long? {
        if (framePtsMs == null) return null
        if (!playing) return framePtsMs
        val elapsed = (nowMs - frameAtMs).coerceIn(0L, config.clipExtrapolateMs)
        return framePtsMs + (elapsed * rate).roundToLong()
    }

    fun onFrame(
        epoch: Int,
        ptsMs: Long,
        nowMs: Long,
        heardMs: Long,
        playing: Boolean,
    ): FrameDisposition {
        if (seeking && epoch <= seekBaseEpoch) return FrameDisposition.STALE_EPOCH
        if (epoch < latestEpoch) return FrameDisposition.STALE_EPOCH
        if (epoch > latestEpoch) {
            latestEpoch = epoch
            lastAcceptedPtsMs = null
        }
        if (playing && ptsMs < heardMs - config.lateFrameMs) return FrameDisposition.LATE
        val previous = lastAcceptedPtsMs
        if (previous != null && ptsMs <= previous) return FrameDisposition.OUT_OF_ORDER
        lastAcceptedPtsMs = ptsMs
        if (seeking && epoch > seekBaseEpoch) {
            if (seekWasRunning && nowMs >= seekStartedAtMs) {
                val landed = (nowMs - seekStartedAtMs).toDouble()
                leadMs = ((leadMs + landed) / 2.0).coerceIn(config.minLeadMs.toDouble(), config.maxLeadMs.toDouble())
            }
            seeking = false
            seekStartedAtMs = 0
            seekWasRunning = false
        }
        return FrameDisposition.ACCEPTED
    }

    fun decide(
        progress: Progress,
        playing: Boolean,
        nowMs: Long,
        clipPositionMs: Long?,
        clipDurationMs: Long,
        eqDelayMs: Int = 0,
    ): ClipSyncDecision {
        val heard = heardPositionMs(progress, playing, nowMs, eqDelayMs)
        val revisionChanged = lastAppliedSeekRevision != null && progress.seekRevision != lastAppliedSeekRevision
        val positionJumped = lastProgressPositionMs != null && progress.positionMs + 500 < lastProgressPositionMs!!
        val explicitSeek = revisionChanged || positionJumped
        if (lastAppliedSeekRevision == null || revisionChanged) lastAppliedSeekRevision = progress.seekRevision
        lastProgressPositionMs = progress.positionMs

        if (clipDurationMs > 0L && heard >= clipDurationMs) {
            seeking = false
            shown = false
            appliedRate = 1.0
            return ClipSyncDecision(heard, seekToMs = null, wantPlaying = false, rate = 1.0,
                showVideo = false, explicitSeek = explicitSeek)
        }
        if (clipPositionMs == null) {
            return ClipSyncDecision(heard, seekToMs = null, wantPlaying = playing, rate = 1.0,
                showVideo = false, explicitSeek = explicitSeek)
        }
        if (!playing) {
            appliedRate = 1.0
            leadMs = config.initialLeadMs.toDouble()
            if (seeking) {
                return ClipSyncDecision(heard, seekToMs = null, wantPlaying = false, rate = 1.0,
                    showVideo = shown, explicitSeek = explicitSeek)
            }
            if (explicitSeek || abs(clipPositionMs - heard) > config.pausedToleranceMs) {
                seeking = true
                seekStartedAtMs = 0
                seekWasRunning = false
                seekBaseEpoch = latestEpoch
                return ClipSyncDecision(heard, seekToMs = heard, wantPlaying = false, rate = 1.0,
                    showVideo = shown, explicitSeek = explicitSeek)
            }
            shown = true
            return ClipSyncDecision(heard, seekToMs = null, wantPlaying = false, rate = 1.0,
                showVideo = true, explicitSeek = explicitSeek)
        }
        if (seeking) {
            return ClipSyncDecision(heard, seekToMs = null, wantPlaying = true, rate = 1.0,
                showVideo = shown, explicitSeek = explicitSeek)
        }
        val ahead = clipPositionMs - heard
        if (abs(ahead) > config.seekThresholdMs || (explicitSeek && abs(ahead) > config.pausedToleranceMs)) {
            val aimed = heard + leadMs.roundToLong()
            val target = if (clipDurationMs > 0L) {
                aimed.coerceIn(0L, maxOf(0L, clipDurationMs - config.endGuardMs))
            } else {
                aimed.coerceAtLeast(0L)
            }
            seeking = true
            seekStartedAtMs = nowMs
            seekWasRunning = true
            seekBaseEpoch = latestEpoch
            appliedRate = 1.0
            return ClipSyncDecision(heard, seekToMs = target, wantPlaying = true, rate = 1.0,
                showVideo = shown, explicitSeek = explicitSeek)
        }
        val rate = if (abs(ahead) <= config.inSyncMs) {
            1.0
        } else {
            (1.0 - ahead.toDouble() / 1000.0 * config.speedGain).coerceIn(config.minSpeed, config.maxSpeed)
        }
        appliedRate = rate
        shown = true
        return ClipSyncDecision(heard, seekToMs = null, wantPlaying = true, rate = rate,
            showVideo = true, explicitSeek = explicitSeek)
    }
}

// ---- frame/session model -----------------------------------------------------------------------------------------

internal class ClipFrame(
    val epoch: Int,
    val ptsMs: Long,
    val width: Int,
    val height: Int,
    val stride: Int,
    val pixels: ByteArray,
)

internal data class ClipSessionState(
    val opened: Boolean = false,
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val durationMs: Long = 0,
    val frame: ClipFrame? = null,
    val ended: Boolean = false,
    val error: String? = null,
)

internal interface ClipSession {
    val state: StateFlow<ClipSessionState>
    suspend fun open(): Boolean
    fun play()
    fun pause()
    fun seek(ms: Long)
    fun setRate(rate: Double)
    fun close()
}

internal class UnavailableClipSession(message: String = "video runtime unavailable") : ClipSession {
    private val _state = MutableStateFlow(ClipSessionState(error = message))
    override val state: StateFlow<ClipSessionState> = _state
    override suspend fun open(): Boolean = false
    override fun play() = Unit
    override fun pause() = Unit
    override fun seek(ms: Long) = Unit
    override fun setRate(rate: Double) = Unit
    override fun close() = Unit
}

internal class ClipSurfaceDeps(
    val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    val createSession: (TrackClip) -> ClipSession = { clip -> DesktopVideoRuntime.newSession(clip) },
    /** Extra EQ delay beyond [Progress.latencyMs] (xcore already includes EQ group delay in output latency). */
    val eqDelayMs: Int = 0,
)

internal val DefaultClipSurfaceDeps = ClipSurfaceDeps()

/** Spawns xmusic-video-worker.exe and speaks the bounded worker protocol. */
internal class WorkerClipSession(
    private val clip: TrackClip,
    private val executable: Path?,
) : ClipSession {
    private val _state = MutableStateFlow(ClipSessionState())
    override val state: StateFlow<ClipSessionState> = _state
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<VideoWireMessage?>>()
    private val nextReq = AtomicInteger(1)
    private val writeLock = Any()
    private val commandExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "xmusic-video-command").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    @Volatile private var process: Process? = null
    @Volatile private var output: OutputStream? = null

    override suspend fun open(): Boolean = withContext(Dispatchers.IO) {
        if (closed) return@withContext false
        val exe = executable
        if (exe == null) {
            setError("video runtime unavailable")
            return@withContext false
        }
        if (!isValidClipRequestForClient(clip.url, clip.userAgent)) {
            setError("invalid clip request")
            return@withContext false
        }
        val started = try {
            ProcessBuilder(exe.toString(), "--idle-ms=600000")
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        } catch (_: Throwable) {
            setError("video worker unavailable")
            return@withContext false
        }
        synchronized(writeLock) {
            if (closed) {
                started.destroyForcibly()
                return@withContext false
            }
            process = started
            output = started.outputStream
        }
        Thread({ readLoop(started) }, "xmusic-video-reader").apply {
            isDaemon = true
            start()
        }
        val hello = try {
            request(VideoMsg.HELLO, VideoProtocol.encodeHello(VIDEO_PROTOCOL_VERSION, 0), 3000)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val helloOk = hello?.type == VideoMsg.HELLO_ACK &&
            VideoProtocol.decodeHelloAck(hello.payload)?.let { it.version == VIDEO_PROTOCOL_VERSION && (it.caps and VIDEO_CAP_DECODE) != 0 } == true
        if (!helloOk || closed) {
            setError("video runtime unavailable")
            cleanupProcess()
            return@withContext false
        }
        val openMsg = try {
            request(VideoMsg.OPEN, VideoProtocol.encodeOpen(clip.url, clip.userAgent), 25000)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        if (openMsg?.type != VideoMsg.OPENED || closed) {
            setError("clip unavailable")
            cleanupProcess()
            return@withContext false
        }
        val opened = VideoProtocol.decodeOpened(openMsg.payload)
        if (opened == null || opened.width <= 0 || opened.height <= 0) {
            setError("clip unavailable")
            cleanupProcess()
            return@withContext false
        }
        _state.update {
            it.copy(opened = true, videoWidth = opened.width, videoHeight = opened.height, durationMs = opened.durationMs)
        }
        true
    }

    override fun play() = fire(VideoMsg.PLAY, ByteArray(0))
    override fun pause() = fire(VideoMsg.PAUSE, ByteArray(0))
    override fun seek(ms: Long) = fire(VideoMsg.SEEK, VideoProtocol.encodeSeek(ms.coerceAtLeast(0)))
    override fun setRate(rate: Double) {
        val milli = (rate * 1000.0).roundToInt().coerceIn(250, 4000)
        fire(VideoMsg.SET_RATE, VideoProtocol.encodeRate(milli))
    }

    override fun close() {
        if (closed) return
        closed = true
        for ((_, waiter) in pending) waiter.complete(null)
        pending.clear()
        val proc = process
        val out = output
        if (proc != null) {
            val closeId = nextReq.getAndIncrement()
            runCatching {
                synchronized(writeLock) {
                    out?.write(VideoProtocol.encodeMessage(VideoMsg.CLOSE, closeId, ByteArray(0)))
                    out?.flush()
                }
            }
            try {
                commandExecutor.execute {
                    runCatching {
                        if (!proc.waitFor(350, TimeUnit.MILLISECONDS)) {
                            proc.destroy()
                            if (!proc.waitFor(250, TimeUnit.MILLISECONDS)) proc.destroyForcibly()
                        }
                    }
                    runCatching { proc.outputStream.close() }
                    runCatching { proc.inputStream.close() }
                }
            } catch (_: RejectedExecutionException) {
            }
        }
        commandExecutor.shutdown()
    }

    private suspend fun request(type: VideoMsg, payload: ByteArray, timeoutMs: Long): VideoWireMessage? {
        val id = nextReq.getAndIncrement()
        val deferred = CompletableDeferred<VideoWireMessage?>()
        pending[id] = deferred
        try {
            if (!writeRaw(VideoProtocol.encodeMessage(type, id, payload))) {
                pending.remove(id)
                return null
            }
            return withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pending.remove(id)
        }
    }

    private fun fire(type: VideoMsg, payload: ByteArray) {
        if (closed) return
        val bytes = VideoProtocol.encodeMessage(type, nextReq.getAndIncrement(), payload)
        try {
            commandExecutor.execute {
                if (closed) return@execute
                if (!writeRaw(bytes) && !closed) setError("video worker write failed")
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun writeRaw(bytes: ByteArray): Boolean = synchronized(writeLock) {
        val out = output ?: return false
        return try {
            out.write(bytes)
            out.flush()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun readLoop(proc: Process) {
        try {
            val input = proc.inputStream
            while (!closed) {
                val message = VideoProtocol.readMessage(input) ?: break
                when (message.type) {
                    VideoMsg.HELLO_ACK, VideoMsg.OPENED, VideoMsg.OK, VideoMsg.PONG, VideoMsg.ERROR -> {
                        val waiter = pending.remove(message.reqId)
                        if (waiter != null) {
                            waiter.complete(message)
                        } else if (message.type == VideoMsg.ERROR && message.reqId == 0) {
                            setError("clip playback failed")
                        }
                    }
                    VideoMsg.FRAME -> {
                        val frame = VideoProtocol.decodeFrame(message.payload)
                        if (frame == null) {
                            setError("invalid video frame")
                        } else {
                            _state.update { it.copy(frame = frame, ended = false) }
                        }
                    }
                    VideoMsg.ENDED -> _state.update { it.copy(ended = true) }
                    else -> Unit
                }
            }
        } catch (_: VideoProtocolException) {
            setError("video protocol error")
        } catch (_: Throwable) {
            setError("video worker stopped")
        } finally {
            if (!closed) setError("video worker stopped")
            for ((_, waiter) in pending) waiter.complete(null)
            pending.clear()
        }
    }

    private fun setError(message: String) {
        if (closed) return
        if (_state.value.error == null) _state.update { it.copy(error = message, ended = true) }
    }

    private fun cleanupProcess() {
        val proc = process ?: return
        val out = output
        runCatching { out?.close() }
        runCatching { proc.inputStream.close() }
        runCatching {
            if (!proc.waitFor(300, TimeUnit.MILLISECONDS)) {
                proc.destroy()
                if (!proc.waitFor(200, TimeUnit.MILLISECONDS)) proc.destroyForcibly()
            }
        }
        process = null
        output = null
        commandExecutor.shutdown()
    }
}

internal fun decodeBgraToImageBitmap(frame: ClipFrame): ImageBitmap? {
    val w = frame.width
    val h = frame.height
    if (w <= 0 || h <= 0 || w > VIDEO_MAX_FRAME_DIMENSION || h > VIDEO_MAX_FRAME_DIMENSION) return null
    if (frame.stride < w * 4) return null
    val needed = frame.stride.toLong() * h.toLong()
    if (needed <= 0L || needed > frame.pixels.size.toLong()) return null
    if (needed > VIDEO_MAX_OUTPUT_FRAME_BYTES.toLong()) return null
    return try {
        val image = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val data = (image.raster.dataBuffer as DataBufferInt).data
        var si = 0
        var di = 0
        for (y in 0 until h) {
            si = y * frame.stride
            for (x in 0 until w) {
                val b = frame.pixels[si].toInt() and 0xff
                val g = frame.pixels[si + 1].toInt() and 0xff
                val r = frame.pixels[si + 2].toInt() and 0xff
                val a = frame.pixels[si + 3].toInt() and 0xff
                data[di++] = (a shl 24) or (r shl 16) or (g shl 8) or b
                si += 4
            }
        }
        image.toComposeImageBitmap()
    } catch (_: Throwable) {
        null
    }
}

/** Worker handshake probe; never used from Compose previews/tests because runtime checks the OS and path first. */
internal fun probeVideoWorker(executable: Path, timeoutMs: Long = 2500): Boolean {
    var proc: Process? = null
    val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "xmusic-video-probe").apply { isDaemon = true }
    }
    return try {
        val started = ProcessBuilder(executable.toString(), "--probe")
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        proc = started
        val out = started.outputStream
        val input = started.inputStream
        out.write(VideoProtocol.encodeMessage(VideoMsg.HELLO, 1, VideoProtocol.encodeHello(VIDEO_PROTOCOL_VERSION, 0)))
        out.flush()
        val future = executor.submit<VideoWireMessage?> { VideoProtocol.readMessage(input) }
        val reply = future.get(timeoutMs, TimeUnit.MILLISECONDS)
        val ok = reply?.type == VideoMsg.HELLO_ACK &&
            VideoProtocol.decodeHelloAck(reply.payload)?.let { it.version == VIDEO_PROTOCOL_VERSION && (it.caps and VIDEO_CAP_DECODE) != 0 } == true
        runCatching {
            out.write(VideoProtocol.encodeMessage(VideoMsg.CLOSE, 2, ByteArray(0)))
            out.flush()
        }
        ok
    } catch (_: Throwable) {
        false
    } finally {
        executor.shutdownNow()
        runCatching { proc?.outputStream?.close() }
        runCatching { proc?.inputStream?.close() }
        if (proc != null) {
            runCatching {
                if (!proc.waitFor(300, TimeUnit.MILLISECONDS)) {
                    proc.destroy()
                    if (!proc.waitFor(200, TimeUnit.MILLISECONDS)) proc.destroyForcibly()
                }
            }
        }
    }
}

@Composable
internal fun DesktopClipSurface(
    clip: TrackClip,
    progress: StateFlow<Progress>,
    playing: Boolean,
    modifier: Modifier,
    onUnavailable: () -> Unit,
    deps: ClipSurfaceDeps = DefaultClipSurfaceDeps,
) {
    val session = remember(clip, deps) {
        runCatching { deps.createSession(clip) }.getOrNull()
    }
    val fallbackState = remember(session) {
        MutableStateFlow(ClipSessionState(error = if (session == null) "video runtime unavailable" else null))
    }
    val stateFlow = session?.state ?: fallbackState
    val sessionState by stateFlow.collectAsState()
    val progressValue by progress.collectAsState()
    val latestProgress by rememberUpdatedState(progressValue)
    val latestPlaying by rememberUpdatedState(playing)
    val latestOnUnavailable by rememberUpdatedState(onUnavailable)

    val policy = remember(session) { ClipSyncPolicy() }
    var bitmap by remember(session) { mutableStateOf<ImageBitmap?>(null) }
    var shown by remember(session) { mutableStateOf(false) }
    var reportedUnavailable by remember(session) { mutableStateOf(false) }
    var lastFramePts by remember(session) { mutableStateOf<Long?>(null) }
    var lastFrameAtMs by remember(session) { mutableLongStateOf(0L) }
    var sentPlaying by remember(session) { mutableStateOf(false) }
    var sentRate by remember(session) { mutableStateOf(1.0) }

    fun reportUnavailable() {
        if (reportedUnavailable) return
        reportedUnavailable = true
        bitmap = null
        shown = false
        latestOnUnavailable()
    }

    DisposableEffect(session) {
        onDispose { session?.close() }
    }

    LaunchedEffect(session, sessionState.error) {
        if (sessionState.error != null) reportUnavailable()
    }

    LaunchedEffect(session, clip, deps) {
        if (session == null) {
            reportUnavailable()
            return@LaunchedEffect
        }
        val opened = try {
            session.open()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
        if (!opened) {
            reportUnavailable()
            return@LaunchedEffect
        }
        while (isActive) {
            val st = session.state.value
            if (st.error != null) break
            val now = deps.clock()
            val p = latestProgress
            val playingNow = latestPlaying
            val clipPos = policy.estimateClipPosition(
                lastFramePts, lastFrameAtMs, now, playingNow, policy.appliedRate,
            )
            val decision = policy.decide(
                p, playingNow, now, clipPos, st.durationMs, deps.eqDelayMs,
            )
            if (decision.wantPlaying && abs(decision.rate - sentRate) >= 0.01) {
                session.setRate(decision.rate)
                sentRate = decision.rate
            }
            if (decision.seekToMs != null) session.seek(decision.seekToMs)
            if (decision.wantPlaying != sentPlaying) {
                if (decision.wantPlaying) {
                    session.play()
                } else {
                    session.pause()
                    if (sentRate != 1.0) {
                        session.setRate(1.0)
                        sentRate = 1.0
                    }
                }
                sentPlaying = decision.wantPlaying
            }
            shown = decision.showVideo && st.error == null
            delay(33)
        }
    }

    val frame = sessionState.frame
    LaunchedEffect(session, frame) {
        if (session == null || frame == null) return@LaunchedEffect
        if (session.state.value.error != null) return@LaunchedEffect
        if (frame.width <= 0 || frame.height <= 0 || frame.stride != frame.width * 4) return@LaunchedEffect
        val expected = frame.stride.toLong() * frame.height.toLong()
        if (expected > 0L && expected <= VIDEO_MAX_OUTPUT_FRAME_BYTES.toLong() && frame.pixels.size.toLong() == expected) {
            val now = deps.clock()
            val p = latestProgress
            val playingNow = latestPlaying
            val heard = policy.heardPositionMs(p, playingNow, now, deps.eqDelayMs)
            if (policy.onFrame(frame.epoch, frame.ptsMs, now, heard, playingNow) == FrameDisposition.ACCEPTED) {
                // Keep the sync clock on the latest accepted frame even if its bitmap decode is superseded.
                lastFramePts = frame.ptsMs
                lastFrameAtMs = now
                val decoded = withContext(Dispatchers.Default) { decodeBgraToImageBitmap(frame) }
                val current = session.state.value
                if (decoded != null && !current.ended && current.error == null) {
                    bitmap = decoded
                }
            }
        }
    }

    val visible = bitmap != null && shown && sessionState.error == null && !sessionState.ended
    Box(modifier) {
        if (visible) {
            Image(
                bitmap = bitmap!!,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().testTag("clip-video"),
            )
        }
    }
}
