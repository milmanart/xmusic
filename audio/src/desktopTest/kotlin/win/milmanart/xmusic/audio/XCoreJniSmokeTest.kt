package win.milmanart.xmusic.audio

import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Smoke gate for the desktop JNI bridge: loads the native xcore library, exercises the engine/track lifecycle
 * and checks that concurrent engine calls racing close() never use a destroyed native pointer.
 */
class XCoreJniSmokeTest {
    private fun requireNativeLibrary() {
        val rawDir = System.getProperty("xmusic.xcore.dir")?.trim()?.takeIf { it.isNotEmpty() }
            ?: fail(
                "xmusic.xcore.dir is not set: run from unified/ with " +
                    "`-PxcoreDir=native/xcore/build/windows-x64` (the root build forwards it to desktopTest)",
            )
        val os = System.getProperty("os.name").orEmpty()
        val libName = when {
            os.contains("Mac", ignoreCase = true) || os.contains("Darwin", ignoreCase = true) -> "libxcore.dylib"
            os.contains("Win", ignoreCase = true) -> "xcore.dll"
            else -> "libxcore.so"
        }
        val file = File(rawDir, libName)
        assertTrue(
            file.isFile,
            "xcore native library is missing at ${file.absolutePath}; build it with " +
                "native/xcore/scripts/build_windows.cmd or pass -PxcoreDir=<dir containing $libName>",
        )
    }

    @Test
    fun engineTrackLifecycleAndRecreation() {
        requireNativeLibrary()
        val engine = createAudioEngine()
        assertNotNull(engine)
        assertTrue(engine.version.isNotBlank(), "native version must be nonblank")

        val track = engine.createTrack(1_000_000L, 0L)
        assertTrue(track.id > 0L, "track id must be positive")
        val info = track.info()
        assertFalse(info.headerReady, "an empty track has no header yet")
        assertFalse(info.error)
        assertTrue(info.durationSamples >= 0L)
        assertTrue(info.contentLength >= 0L)

        engine.setVolume(0.5f)
        engine.setVocalOff(true)
        engine.setVocalOff(false)
        val status = engine.status()
        assertEquals(48_000, status.sampleRate)
        assertTrue(status.cursor >= 0L)
        assertTrue(status.framesPlayed >= 0L)
        assertTrue(status.underruns >= 0L)
        assertTrue(status.trackId >= 0L)
        assertTrue(status.outputLatencyMs >= -1)
        val event = engine.pollEvent()
        if (event != null) {
            assertTrue(event.trackId >= 0L)
        }

        track.release()
        track.release()  // idempotent
        assertFalse(track.info().headerReady)
        assertNull(track.nextFetch(1024))
        assertEquals(0, track.readBytes(0, ByteArray(16), 16))

        engine.close()
        engine.close()  // idempotent
        assertEquals(PlayState.STOPPED, engine.status().state)
        assertNull(engine.pollEvent())
        engine.setVolume(0.25f)
        engine.setVocalOff(true)
        engine.setNext(null)
        engine.setTrack(null, 0)

        val recreated = createAudioEngine()
        assertNotSame(engine, recreated, "createAudioEngine must return a fresh engine after close")
        assertTrue(recreated.version.isNotBlank())
        val second = recreated.createTrack(200_000L, 0L)
        assertTrue(second.id > 0L)
        second.release()
        recreated.close()
    }

    @Test
    fun concurrentEngineCallsRacingCloseAreSafe() {
        requireNativeLibrary()
        repeat(50) { round ->
            val engine = createAudioEngine()
            val track = engine.createTrack(1_000_000L, 0L)
            val start = CountDownLatch(1)
            val done = AtomicBoolean(false)
            val errors = Collections.synchronizedList(ArrayList<Throwable>())
            val workers = listOf("status", "volume", "events").map { kind ->
                Thread({
                    try {
                        start.await()
                        var i = 0
                        while (!done.get() || i < 100) {
                            when (kind) {
                                "status" -> engine.status()
                                "volume" -> {
                                    engine.setVolume((i % 100) / 100f)
                                    engine.setVocalOff(i % 2 == 0)
                                }
                                else -> engine.pollEvent()
                            }
                            i++
                            if (i > 50_000) break  // safety bound if close is slow
                        }
                    } catch (t: Throwable) {
                        errors.add(t)
                    }
                }, "xcore-smoke-$round-$kind")
            }
            workers.forEach { it.start() }
            start.countDown()
            engine.close()
            done.set(true)
            workers.forEach {
                it.join(5_000)
                assertFalse(it.isAlive, "worker ${it.name} hung during close stress round $round")
            }
            assertTrue(errors.isEmpty(), "round $round errors: ${errors.map { it.toString() }}")
            // Subsequent calls are safe no-ops on the closed instance.
            assertEquals(PlayState.STOPPED, engine.status().state)
            assertNull(engine.pollEvent())
            track.release()
        }
    }

    @Test
    fun concurrentTrackCallsRacingReleaseAreSafe() {
        requireNativeLibrary()
        repeat(30) { round ->
            val engine = createAudioEngine()
            val track = engine.createTrack(1_000_000L, 0L)
            val start = CountDownLatch(1)
            val done = AtomicBoolean(false)
            val errors = Collections.synchronizedList(ArrayList<Throwable>())
            val worker = Thread({
                try {
                    start.await()
                    var i = 0
                    while (!done.get() || i < 100) {
                        when (i % 4) {
                            0 -> track.info()
                            1 -> track.nextFetch(4096)
                            2 -> track.id
                            else -> track.readBytes(0, ByteArray(32), 32)
                        }
                        i++
                        if (i > 50_000) break
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }, "xcore-track-smoke-$round")
            worker.start()
            start.countDown()
            track.release()
            done.set(true)
            worker.join(5_000)
            assertFalse(worker.isAlive, "track worker hung during release stress round $round")
            assertTrue(errors.isEmpty(), "round $round errors: ${errors.map { it.toString() }}")
            engine.close()
        }
    }

    @Test
    fun mdxForwardInverseRoundTripShapesAndFiniteValues() {
        requireNativeLibrary()
        // Loading XCoreNative is triggered by createAudioEngine(); keep a live engine through the JNI calls.
        val engine = createAudioEngine()
        try {
            val specFloats = 4 * 2560 * 256
            val pcm = ShortArray(4_800 * 2) { idx ->
                val frame = idx / 2
                (4000.0 * kotlin.math.sin(2.0 * kotlin.math.PI * 440.0 * frame / 48_000.0)).toInt().toShort()
            }
            val spec = FloatArray(specFloats)
            assertTrue(XCoreNative.mdxForward(pcm, 4_800, spec), "mdxForward must accept a valid buffer")
            assertTrue(spec.all { it.isFinite() }, "forward spectrum must be finite")
            val out = ShortArray(4_800 * 2)
            assertTrue(XCoreNative.mdxInverse(spec, 1.0f, out, 4_800), "mdxInverse must accept a valid buffer")
            assertTrue(out.any { it != 0.toShort() }, "inverse output should contain signal energy")
            // Guard rejects undersized arrays instead of writing out of bounds.
            assertFalse(XCoreNative.mdxForward(pcm, 4_800, FloatArray(16)))
            assertFalse(XCoreNative.mdxInverse(FloatArray(16), 1.0f, out, 4_800))
        } finally {
            engine.close()
        }
    }
}
