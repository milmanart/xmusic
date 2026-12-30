package win.milmanart.xmusic.offload.host

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * Narrow bridge between the desktop [XcoreHostSource] and xcore's headless host-track functions
 * (`xc_host_track_*`). The production implementation adapts `win.milmanart.xmusic.audio.XCoreHostBridge` when the
 * desktop audio wrapper from Wave 4a-W is present; tests inject a fake. No audio module file is imported here, so
 * this package remains independent of the desktop bridge landing order.
 */
internal interface HostTrackBridge {
    fun create(contentLength: Long, initSize: Long): Long
    fun feed(handle: Long, offset: Long, contentLength: Long, data: ByteArray, off: Int, len: Int): Boolean
    fun decode(handle: Long, from: Long, to: Long): Long
    fun read(handle: Long, first: Long, dst: ShortArray, frames: Int): Boolean
    fun evict(handle: Long, keepFrom: Long, keepTo: Long)
    fun info(handle: Long, out: LongArray)
    fun release(handle: Long)
}

/**
 * Reflection adapter for `win.milmanart.xmusic.audio.XCoreHostBridge` (a Kotlin `object`, methods either static or
 * instance methods on `INSTANCE`). When the class or any method is absent, or a native call throws (for example a
 * missing xcore library), every operation degrades to an honest no-op/false/0 with handle `0`: the host source then
 * behaves as unavailable instead of crashing the JVM.
 */
internal class ReflectiveXCoreHostBridge(
    private val className: String = "win.milmanart.xmusic.audio.XCoreHostBridge",
) : HostTrackBridge {
    private class Api(val instance: Any?, val methods: Map<String, Method>)

    private val api: Api? by lazy { loadApi() }

    private fun loadApi(): Api? {
        return try {
            val clazz = Class.forName(className, true, ReflectiveXCoreHostBridge::class.java.classLoader)
            val instance = runCatching { clazz.getField("INSTANCE").get(null) }.getOrNull()
            val longType: Class<*> = java.lang.Long.TYPE
            val intType: Class<*> = java.lang.Integer.TYPE
            val specs: List<Pair<String, List<Class<*>>>> = listOf(
                "hostTrackCreate" to listOf(longType, longType),
                "feed" to listOf(longType, longType, longType, ByteArray::class.java, intType, intType),
                "decode" to listOf(longType, longType, longType),
                "read" to listOf(longType, longType, ShortArray::class.java, intType),
                "evict" to listOf(longType, longType, longType),
                "info" to listOf(longType, LongArray::class.java),
                "release" to listOf(longType),
            )
            val methods = LinkedHashMap<String, Method>()
            for ((name, params) in specs) {
                val method = clazz.getMethod(name, *params.toTypedArray())
                if (!Modifier.isStatic(method.modifiers) && instance == null) return null
                methods[name] = method
            }
            Api(instance, methods)
        } catch (_: Throwable) {
            null
        }
    }

    private fun invoke(name: String, vararg args: Any?): Any? {
        val current = api ?: return null
        val method = current.methods[name] ?: return null
        return runCatching {
            if (Modifier.isStatic(method.modifiers)) method.invoke(null, *args)
            else method.invoke(current.instance, *args)
        }.getOrNull()
    }

    override fun create(contentLength: Long, initSize: Long): Long =
        (invoke("hostTrackCreate", contentLength, initSize) as? Number)?.toLong() ?: 0L

    override fun feed(handle: Long, offset: Long, contentLength: Long, data: ByteArray, off: Int, len: Int): Boolean =
        (invoke("feed", handle, offset, contentLength, data, off, len) as? Boolean) ?: false

    override fun decode(handle: Long, from: Long, to: Long): Long =
        (invoke("decode", handle, from, to) as? Number)?.toLong() ?: from.coerceAtLeast(0L)

    override fun read(handle: Long, first: Long, dst: ShortArray, frames: Int): Boolean =
        (invoke("read", handle, first, dst, frames) as? Boolean) ?: false

    override fun evict(handle: Long, keepFrom: Long, keepTo: Long) {
        invoke("evict", handle, keepFrom, keepTo)
    }

    override fun info(handle: Long, out: LongArray) {
        if (out.size < 11) return
        invoke("info", handle, out)
    }

    override fun release(handle: Long) {
        invoke("release", handle)
    }
}

/**
 * Desktop [HostSource]: a headless xcore track (`xc_host_track_*`) fed with the client's compressed bytes.
 * Counterpart of the Android host source with the same thread-safety and release-once semantics:
 * every bridge call is serialized under one lock, [close] releases the track exactly once, and later calls become
 * no-ops that never touch a released handle. Bounds validation happens before any native call so bad offsets or
 * buffer lengths cannot overflow or reach native code.
 */
class XcoreHostSource internal constructor(
    contentLength: Long,
    initSize: Long,
    private val bridge: HostTrackBridge,
) : HostSource {
    private val lock = Any()
    private val contentLength = contentLength
    private var handle: Long = 0L
    private var closed = false

    constructor(contentLength: Long, initSize: Long) : this(contentLength, initSize, ReflectiveXCoreHostBridge())

    init {
        // initSize (byte offset of the first cluster) ends the EBML header + Cues region, which is what xcore
        // calls `index_end`.
        if (contentLength > 0) {
            val created = runCatching { bridge.create(contentLength, initSize.coerceAtLeast(0L)) }.getOrDefault(0L)
            handle = if (created > 0L) created else 0L
        }
    }

    override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Boolean {
        return synchronized(lock) {
            val h = handle
            if (h == 0L || closed) return@synchronized false
            if (offset < 0L || off < 0 || len < 0) return@synchronized false
            if (off > data.size - len) return@synchronized false
            if (offset > contentLength || len.toLong() > contentLength - offset) return@synchronized false
            if (len == 0) return@synchronized true
            runCatching { bridge.feed(h, offset, contentLength, data, off, len) }.getOrDefault(false)
        }
    }

    override fun decode(from: Long, to: Long): Long {
        return synchronized(lock) {
            val start = from.coerceAtLeast(0L)
            val h = handle
            if (h == 0L || closed || to <= start) return@synchronized start
            val result = runCatching { bridge.decode(h, start, to) }.getOrDefault(start)
            result.coerceIn(start, to)
        }
    }

    override fun read(first: Long, dst: ShortArray, frames: Int): Boolean {
        return synchronized(lock) {
            val h = handle
            if (h == 0L || closed) return@synchronized false
            if (frames <= 0 || frames > Int.MAX_VALUE / 2 || dst.size < frames * 2) return@synchronized false
            runCatching { bridge.read(h, first, dst, frames) }.getOrDefault(false)
        }
    }

    override fun evict(keepFrom: Long, keepTo: Long) {
        synchronized(lock) {
            val h = handle
            if (h == 0L || closed) return
            runCatching { bridge.evict(h, keepFrom, keepTo) }
        }
    }

    override val headerReady: Boolean get() = info()[0] != 0L

    override val durationSamples: Long get() = info()[6]

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            val h = handle
            handle = 0L
            if (h != 0L) runCatching { bridge.release(h) }
        }
    }

    /** trackInfo() packed by the bridge: [headerReady, error, sampleRate, channels, preSkip, clusters,
     * durationSamples, contentLength, bytesResident, pcmBytes, decodedUntil]. */
    private fun info(): LongArray {
        return synchronized(lock) {
            val h = handle
            if (h == 0L || closed) return@synchronized LongArray(11)
            val out = LongArray(11)
            runCatching { bridge.info(h, out) }.getOrDefault(Unit)
            out
        }
    }
}

/** The desktop [HostSourceFactory] for [FocusHostCore] (`shared/.../offload/host/`). */
object XcoreHostSourceFactory : HostSourceFactory {
    override fun create(contentLength: Long, initSize: Long): HostSource =
        XcoreHostSource(contentLength, initSize)
}
