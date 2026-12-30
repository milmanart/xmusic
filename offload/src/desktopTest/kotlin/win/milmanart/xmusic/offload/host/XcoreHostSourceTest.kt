package win.milmanart.xmusic.offload.host

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private class FakeHostTrackBridge : HostTrackBridge {
    var nextHandle = 42L
    var createThrows = false
    var feedResult = true
    var infoThrows = false
    var releaseThrows = false
    var releaseCount = 0
    var callsAfterRelease = 0
    var released = false
    val createCalls = ArrayList<Pair<Long, Long>>()
    val feedCalls = ArrayList<List<Any>>()
    val decodeCalls = ArrayList<Pair<Long, Long>>()
    val readCalls = ArrayList<Pair<Long, Int>>()
    val evictCalls = ArrayList<Pair<Long, Long>>()
    val infoValues = LongArray(11).also {
        it[0] = 1
        it[2] = 48_000
        it[3] = 2
        it[6] = 123_456
    }
    var decodeResult: ((Long, Long) -> Long) = { _, to -> to }
    var readResult = true
    var lastReadFirst: Long = 0
    var lastReadFrames: Int = 0

    private fun noteCall() {
        if (released) callsAfterRelease++
    }

    override fun create(contentLength: Long, initSize: Long): Long {
        noteCall()
        createCalls.add(contentLength to initSize)
        if (createThrows) throw IllegalStateException("native missing")
        return nextHandle
    }

    override fun feed(handle: Long, offset: Long, contentLength: Long, data: ByteArray, off: Int, len: Int): Boolean {
        noteCall()
        feedCalls.add(listOf(handle, offset, contentLength, data, off, len))
        return feedResult
    }

    override fun decode(handle: Long, from: Long, to: Long): Long {
        noteCall()
        decodeCalls.add(from to to)
        return decodeResult(from, to)
    }

    override fun read(handle: Long, first: Long, dst: ShortArray, frames: Int): Boolean {
        noteCall()
        readCalls.add(first to frames)
        lastReadFirst = first
        lastReadFrames = frames
        if (!readResult) return false
        for (i in 0 until frames) {
            dst[2 * i] = (i + 1).toShort()
            dst[2 * i + 1] = (-(i + 1)).toShort()
        }
        return true
    }

    override fun evict(handle: Long, keepFrom: Long, keepTo: Long) {
        noteCall()
        evictCalls.add(keepFrom to keepTo)
    }

    override fun info(handle: Long, out: LongArray) {
        noteCall()
        if (infoThrows) throw IllegalStateException("info failed")
        for (i in 0 until minOf(out.size, infoValues.size)) out[i] = infoValues[i]
    }

    override fun release(handle: Long) {
        noteCall()
        releaseCount++
        released = true
        if (releaseThrows) throw IllegalStateException("release failed")
    }
}

class XcoreHostSourceTest {
    @Test
    fun feedDecodeReadEvictInfoAndBounds() {
        val bridge = FakeHostTrackBridge()
        val source = XcoreHostSource(1_000, 200, bridge)
        assertEquals(listOf(1_000L to 200L), bridge.createCalls)
        assertTrue(source.headerReady)
        assertEquals(123_456L, source.durationSamples)

        val data = ByteArray(10) { it.toByte() }
        assertTrue(source.feed(offset = 10, data = data, off = 2, len = 5))
        assertEquals(1, bridge.feedCalls.size)
        assertEquals(listOf(42L, 10L, 1_000L, data, 2, 5), bridge.feedCalls.single())
        bridge.feedResult = false
        assertFalse(source.feed(offset = 10, data = data, off = 2, len = 5))

        // Out-of-range feeds never reach the bridge.
        val calls = bridge.feedCalls.size
        assertFalse(source.feed(offset = -1, data = data, off = 0, len = 1))
        assertFalse(source.feed(offset = 0, data = data, off = -1, len = 1))
        assertFalse(source.feed(offset = 0, data = data, off = 0, len = -1))
        assertFalse(source.feed(offset = 0, data = data, off = 8, len = 5))
        assertFalse(source.feed(offset = 0, data = data, off = Int.MAX_VALUE, len = 1))
        assertFalse(source.feed(offset = 1_001, data = data, off = 0, len = 0))
        assertFalse(source.feed(offset = 998, data = data, off = 0, len = 5))
        assertFalse(source.feed(offset = 0, data = data, off = 0, len = data.size + 1))
        assertEquals(calls, bridge.feedCalls.size)
        // Zero-length feed at the end is accepted without a native call.
        assertTrue(source.feed(offset = 1_000, data = data, off = 0, len = 0))
        assertEquals(calls, bridge.feedCalls.size)

        // Decode normalizes negative starts, forwards ranges and clamps bad results.
        assertEquals(100L, source.decode(from = 50, to = 100))
        assertEquals(listOf(50L to 100L), bridge.decodeCalls.last())
        assertEquals(100L, source.decode(from = -5, to = 100))
        assertEquals(listOf(0L to 100L), bridge.decodeCalls.last())
        val beforeDecode = bridge.decodeCalls.size
        assertEquals(5L, source.decode(from = 5, to = 5))
        assertEquals(7L, source.decode(from = 7, to = 5))
        assertEquals(beforeDecode, bridge.decodeCalls.size)
        bridge.decodeResult = { from, _ -> from - 10 }
        assertEquals(10L, source.decode(from = 10, to = 20))
        bridge.decodeResult = { _, to -> to + 100 }
        assertEquals(20L, source.decode(from = 10, to = 20))

        // Read: negative first is allowed (HostSource zeros outside [0,end) in native), bounds are checked here.
        val dst = ShortArray(6)
        assertTrue(source.read(first = -100, dst = dst, frames = 3))
        assertEquals(-100L, bridge.lastReadFirst)
        assertEquals(3, bridge.lastReadFrames)
        assertContentEquals(shortArrayOf(1.toShort(), (-1).toShort(), 2.toShort(), (-2).toShort(), 3.toShort(), (-3).toShort()), dst)
        bridge.readResult = false
        assertFalse(source.read(first = 0, dst = dst, frames = 3))
        val reads = bridge.readCalls.size
        assertFalse(source.read(first = 0, dst = dst, frames = 0))
        assertFalse(source.read(first = 0, dst = dst, frames = -1))
        assertFalse(source.read(first = 0, dst = ShortArray(5), frames = 3))
        assertFalse(source.read(first = 0, dst = dst, frames = Int.MAX_VALUE))
        assertEquals(reads, bridge.readCalls.size)

        source.evict(10, 20)
        assertEquals(listOf(10L to 20L), bridge.evictCalls)
        source.evict(-5, 20)
        assertEquals(2, bridge.evictCalls.size)

        bridge.infoThrows = true
        assertFalse(source.headerReady)
        assertEquals(0L, source.durationSamples)
        bridge.infoThrows = false
        assertTrue(source.headerReady)
        assertEquals(123_456L, source.durationSamples)
    }

    @Test
    fun nonPositiveContentSkipsCreateAndClampsInitSize() {
        val bridge = FakeHostTrackBridge()
        val zero = XcoreHostSource(0, 100, bridge)
        assertTrue(bridge.createCalls.isEmpty())
        assertFalse(zero.headerReady)
        assertEquals(0L, zero.durationSamples)
        assertFalse(zero.feed(0, ByteArray(1), 0, 1))
        assertEquals(4L, zero.decode(4, 10))
        assertEquals(0L, zero.decode(-1, 10))
        assertFalse(zero.read(0, ShortArray(2), 1))
        zero.evict(0, 1)
        zero.close()
        zero.close()
        assertEquals(0, bridge.releaseCount)
        assertEquals(0, bridge.evictCalls.size)

        val negativeInit = XcoreHostSource(500, -20, bridge)
        assertEquals(listOf(500L to 0L), bridge.createCalls)
        negativeInit.close()
        assertEquals(1, bridge.releaseCount)

        val failingCreate = FakeHostTrackBridge().apply { createThrows = true }
        val unavailable = XcoreHostSource(500, 10, failingCreate)
        assertFalse(unavailable.headerReady)
        assertFalse(unavailable.feed(0, ByteArray(1), 0, 1))
        assertEquals(3L, unavailable.decode(3, 10))
        assertFalse(unavailable.read(0, ShortArray(2), 1))
        unavailable.close()
        assertEquals(0, failingCreate.releaseCount)

        val zeroHandle = FakeHostTrackBridge().apply { nextHandle = 0L }
        val noHandle = XcoreHostSource(500, 10, zeroHandle)
        assertFalse(noHandle.headerReady)
        assertFalse(noHandle.feed(0, ByteArray(1), 0, 1))
        noHandle.close()
        assertEquals(0, zeroHandle.releaseCount)
    }

    @Test
    fun closeReleasesExactlyOnceAndLaterCallsAreNoOps() {
        val bridge = FakeHostTrackBridge()
        val source = XcoreHostSource(1_000, 10, bridge)
        assertTrue(source.feed(0, ByteArray(4), 0, 4))
        val feedCalls = bridge.feedCalls.size
        val decodeCalls = bridge.decodeCalls.size
        val readCalls = bridge.readCalls.size
        val evictCalls = bridge.evictCalls.size

        source.close()
        assertEquals(1, bridge.releaseCount)
        source.close()
        source.close()
        assertEquals(1, bridge.releaseCount)
        assertFalse(source.headerReady)
        assertEquals(0L, source.durationSamples)
        assertFalse(source.feed(0, ByteArray(4), 0, 4))
        assertEquals(5L, source.decode(5, 10))
        assertEquals(0L, source.decode(-2, 10))
        assertFalse(source.read(0, ShortArray(2), 1))
        source.evict(0, 1)
        assertEquals(feedCalls, bridge.feedCalls.size)
        assertEquals(decodeCalls, bridge.decodeCalls.size)
        assertEquals(readCalls, bridge.readCalls.size)
        assertEquals(evictCalls, bridge.evictCalls.size)
        assertEquals(0, bridge.callsAfterRelease)

        val throwingRelease = FakeHostTrackBridge().apply { releaseThrows = true }
        val source2 = XcoreHostSource(100, 0, throwingRelease)
        source2.close()
        source2.close()
        assertEquals(1, throwingRelease.releaseCount)
        assertFalse(source2.headerReady)
    }

    @Test
    fun concurrentCallsNeverTouchTheBridgeAfterRelease() {
        val bridge = FakeHostTrackBridge()
        val source = XcoreHostSource(100_000, 10, bridge)
        val threads = 4
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failures = AtomicInteger(0)
        val workers = ArrayList<Thread>()
        repeat(2) { index ->
            workers += Thread {
                try {
                    start.await()
                    val data = ByteArray(32)
                    for (i in 0 until 200) {
                        source.feed((i * 7).toLong(), data, 0, data.size)
                        source.decode(i.toLong(), i + 10L)
                        source.read(i.toLong(), ShortArray(8), 4)
                        if (i % 25 == 0) source.evict(i.toLong(), i + 100L)
                        if (i % 40 == 0) source.headerReady
                        if (i % 40 == 1) source.durationSamples
                    }
                } catch (_: Throwable) {
                    failures.incrementAndGet()
                } finally {
                    done.countDown()
                }
            }
        }
        workers += Thread {
            try {
                start.await()
                Thread.sleep(1)
                source.close()
                source.close()
            } catch (_: Throwable) {
                failures.incrementAndGet()
            } finally {
                done.countDown()
            }
        }
        workers += Thread {
            try {
                start.await()
                Thread.sleep(2)
                source.close()
            } catch (_: Throwable) {
                failures.incrementAndGet()
            } finally {
                done.countDown()
            }
        }
        workers.forEach { it.start() }
        start.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        workers.forEach { it.join(1_000) }
        assertEquals(0, failures.get())
        assertEquals(1, bridge.releaseCount)
        assertEquals(0, bridge.callsAfterRelease)
        assertFalse(source.feed(0, ByteArray(4), 0, 4))
    }

    @Test
    fun reflectiveBridgeDegradesHonestlyWhenClassIsAbsent() {
        val bridge = ReflectiveXCoreHostBridge("win.milmanart.xmusic.offload.DoesNotExistBridge")
        val source = XcoreHostSource(1_000, 10, bridge)
        assertFalse(source.headerReady)
        assertEquals(0L, source.durationSamples)
        assertFalse(source.feed(0, ByteArray(4), 0, 4))
        assertEquals(5L, source.decode(5, 10))
        assertEquals(0L, source.decode(-5, 10))
        assertFalse(source.read(0, ShortArray(2), 1))
        source.evict(0, 1)
        source.close()
        source.close()
    }

    @Test
    fun factoryCreatesWorkingHostSource() {
        val source = XcoreHostSourceFactory.create(0, 0)
        assertFalse(source.headerReady)
        source.close()
    }
}
