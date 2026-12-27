package win.milmanart.xmusic.desktop

import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Native lifetime, locking and teardown tests for [WindowsSmtcBridge] / `win_smtc.dll`.
 *
 * Native tests are serialized (one shared lock) and the fault latch is always released in `finally`.
 */
class WindowsSmtcLifetimeTest {
    private companion object {
        val nativeLock = Any()
    }

    private class BlockingSmtcCalls : SmtcCalls {
        val handle = 4242L
        val updateEntered = CountDownLatch(1)
        val releaseUpdate = CountDownLatch(1)
        val order = CopyOnWriteArrayList<String>()
        val updateCalls = AtomicInteger()
        val clearCalls = AtomicInteger()
        val buttonCalls = AtomicInteger()
        val destroyCalls = AtomicInteger()
        val usesAfterDestroy = AtomicInteger()
        val destroyed = AtomicBoolean(false)

        override fun create(callback: WindowsSmtcBridge): Long = handle

        override fun update(handle: Long, state: MediaSessionState): Boolean {
            if (handle != this.handle || destroyed.get()) usesAfterDestroy.incrementAndGet()
            updateCalls.incrementAndGet()
            order += "update-enter"
            updateEntered.countDown()
            releaseUpdate.await(5, TimeUnit.SECONDS)
            order += "update-exit"
            return true
        }

        override fun clear(handle: Long) {
            if (handle != this.handle || destroyed.get()) usesAfterDestroy.incrementAndGet()
            clearCalls.incrementAndGet()
            order += "clear"
        }

        override fun button(handle: Long, code: Int, value: Long) {
            if (handle != this.handle || destroyed.get()) usesAfterDestroy.incrementAndGet()
            buttonCalls.incrementAndGet()
            order += "button"
        }

        override fun destroy(handle: Long): Boolean {
            if (handle != this.handle) usesAfterDestroy.incrementAndGet()
            destroyCalls.incrementAndGet()
            destroyed.set(true)
            order += "destroy"
            return true
        }
    }

    @Test
    fun closeWaitsForEnteredUpdateThenInvalidatesOnce() {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return
        val calls = BlockingSmtcCalls()
        val bridge = WindowsSmtcBridge(calls)
        assertTrue(bridge.isSupported)
        val closeFinished = AtomicBoolean(false)

        val updateThread = Thread({
            bridge.update(MediaSessionState(title = "Blocked", artist = "Artist"))
        }, "smtc-blocked-update").apply { isDaemon = true; start() }
        assertTrue(calls.updateEntered.await(2, TimeUnit.SECONDS), "injected update must be entered")

        val clearThread = Thread({ bridge.clear() }, "smtc-race-clear").apply { isDaemon = true; start() }
        val buttonThread = Thread({ bridge.simulateButtonForTest(0) }, "smtc-race-button").apply { isDaemon = true; start() }
        val closeThread = Thread({
            bridge.close()
            closeFinished.set(true)
        }, "smtc-race-close").apply { isDaemon = true; start() }

        // close() must wait for the entered update because both use the same monitor.
        Thread.sleep(150)
        assertFalse(closeFinished.get(), "close must wait for the entered update to leave the monitor")
        assertEquals(0, calls.destroyCalls.get(), "destroy must not run while the update call is entered")

        calls.releaseUpdate.countDown()
        updateThread.join(2_000)
        clearThread.join(2_000)
        buttonThread.join(2_000)
        closeThread.join(2_000)
        assertFalse(updateThread.isAlive || clearThread.isAlive || buttonThread.isAlive || closeThread.isAlive)
        assertTrue(closeFinished.get())

        assertEquals(1, calls.destroyCalls.get(), "native destroy must be called exactly once")
        assertEquals(0, calls.usesAfterDestroy.get(), "no handle use may happen after destruction")
        val exitIndex = calls.order.indexOf("update-exit")
        val destroyIndex = calls.order.indexOf("destroy")
        assertTrue(exitIndex >= 0 && destroyIndex > exitIndex, "order was ${calls.order}")
        assertFalse(bridge.isSupported)
        assertTrue(bridge.teardownComplete)

        // Calls after close are ignored and never touch the consumed handle.
        val updatesBefore = calls.updateCalls.get()
        val clearsBefore = calls.clearCalls.get()
        val buttonsBefore = calls.buttonCalls.get()
        bridge.update(MediaSessionState(title = "Late", artist = "Artist"))
        bridge.clear()
        bridge.simulateButtonForTest(0)
        assertEquals(updatesBefore, calls.updateCalls.get())
        assertEquals(clearsBefore, calls.clearCalls.get())
        assertEquals(buttonsBefore, calls.buttonCalls.get())
        assertEquals(1, calls.destroyCalls.get(), "a consumed handle is never destroyed twice")
        bridge.close()
        assertTrue(bridge.teardownComplete)
    }

    private fun requireNativeOrSkip(): Boolean {
        if (DesktopOs.current() != DesktopOs.WINDOWS) return false
        val required = System.getProperty("xmusic.smtc.required") == "true"
        val dir = System.getProperty("xmusic.smtc.dir")?.trim()?.takeIf { it.isNotEmpty() }
        val dll = dir?.let { File(it, "win_smtc.dll") }
        val present = dll?.isFile == true
        if (required) {
            assertNotNull(dll, "xmusic.smtc.dir must be configured when native SMTC is required")
            assertTrue(dll.isFile, "required win_smtc.dll is missing at ${dll.absolutePath}")
        }
        if (!present && !required) {
            val loadable = runCatching { SmtcNative.ensureLoaded() }.isSuccess
            if (!loadable) return false // genuinely absent optional DLL
        }
        val loaded = runCatching { SmtcNative.ensureLoaded() }
        assertTrue(
            loaded.isSuccess,
            "win_smtc.dll must load when present/configured (${loaded.exceptionOrNull()?.let { it::class.simpleName }})",
        )
        return true
    }

    private fun liveForTest(): LongArray {
        val live = SmtcNative.nativeLiveForTest()
        assertNotNull(live, "nativeLiveForTest must return counters")
        assertEquals(5, live.size)
        return live
    }

    private fun awaitLive(expected: LongArray, timeoutMs: Long = 3_000L): LongArray {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var last = liveForTest()
        while (!last.contentEquals(expected) && System.nanoTime() < deadline) {
            Thread.sleep(10)
            last = liveForTest()
        }
        assertTrue(
            last.contentEquals(expected),
            "native resources did not return to baseline: expected ${expected.toList()} actual ${last.toList()}",
        )
        return last
    }

    private fun awaitApplied(bridge: WindowsSmtcBridge, timeoutMs: Long = 4_000L, predicate: (LongArray) -> Boolean): LongArray {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        var last = bridge.appliedForTest()
        while (!predicate(last) && System.nanoTime() < deadline) {
            Thread.sleep(10)
            last = bridge.appliedForTest()
        }
        assertTrue(predicate(last), "SMTC applied observation not reached: ${last.toList()}")
        return last
    }

    @Test
    fun blockedCallbackRetainsGlobalRefUntilDrain() {
        if (!requireNativeOrSkip()) return
        synchronized(nativeLock) {
            val baseline = LongArray(5)
            awaitLive(baseline, 3_000)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val bridge = WindowsSmtcBridge()
            try {
                assertTrue(bridge.isSupported, "native SMTC session must be created")
                assertTrue(
                    bridge.bindButtons(
                        onPlay = {
                            entered.countDown()
                            release.await(10, TimeUnit.SECONDS)
                        },
                        onPause = {},
                        onNext = {},
                        onPrev = {},
                        onSeek = {},
                    ),
                )
                bridge.simulateButtonForTest(0)
                assertTrue(entered.await(3, TimeUnit.SECONDS), "native button callback must enter the Kotlin handler")

                val during = liveForTest()
                assertTrue(during[0] >= 1, "worker must be live during callback: ${during.toList()}")
                assertTrue(during[1] >= 1, "global callback ref must be live during callback: ${during.toList()}")
                assertTrue(during[2] >= 1, "in-flight callback lease must be live during callback: ${during.toList()}")

                val startNs = System.nanoTime()
                bridge.close()
                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                assertTrue(elapsedMs >= 1_800L, "close must wait its bounded native destroy budget, was ${elapsedMs}ms")
                assertTrue(elapsedMs <= 3_000L, "close must stay bounded while a callback is blocked, was ${elapsedMs}ms")
                assertFalse(bridge.teardownComplete, "timed-out destroy must not claim completed teardown")

                val retained = liveForTest()
                assertTrue(retained[0] >= 1, "worker must be retained until the blocked callback drains: ${retained.toList()}")
                assertTrue(retained[1] >= 1, "global callback ref must be retained until drain: ${retained.toList()}")
                assertTrue(retained[2] >= 1, "callback lease must remain in flight until the handler returns: ${retained.toList()}")

                release.countDown()
                awaitLive(baseline, 3_000)
                assertEquals(0L, liveForTest()[1], "global callback ref must be deleted after drain")
                assertEquals(0L, liveForTest()[2], "in-flight leases must be zero after drain")
            } finally {
                release.countDown()
                runCatching { bridge.close() }
            }
            awaitLive(baseline, 3_000)
        }
    }

    private fun assertRestartWorks() {
        val bridge = WindowsSmtcBridge()
        try {
            assertTrue(bridge.isSupported, "a normal create must succeed after fault cleanup")
            bridge.update(
                MediaSessionState(
                    title = "Restart",
                    artist = "Artist",
                    playing = true,
                    positionMs = 1_000L,
                    durationMs = 10_000L,
                ),
            )
            awaitApplied(bridge) { it[0] == 1L && it[2] == 1L }
            bridge.clear()
            awaitApplied(bridge) { it[1] == 1L && it[2] == 0L }
        } finally {
            bridge.close()
        }
        assertTrue(bridge.teardownComplete)
        awaitLive(LongArray(5), 3_000)
    }

    @Test
    fun partialInitAndTimeoutReleaseEveryResource() {
        if (!requireNativeOrSkip()) return
        synchronized(nativeLock) {
            val baseline = LongArray(5)
            awaitLive(baseline, 3_000)
            try {
                // Stage 1: fail window creation after apartment + class registration.
                SmtcNative.nativeFaultForTest(1)
                val stage1 = WindowsSmtcBridge()
                assertFalse(stage1.isSupported, "fault stage 1 must fail create")
                assertTrue(stage1.teardownComplete)
                stage1.close()
                awaitLive(baseline, 3_000)
                assertRestartWorks()

                // Stage 2: fail second subscription registration after the first subscription succeeded.
                SmtcNative.nativeFaultForTest(2)
                val stage2 = WindowsSmtcBridge()
                assertFalse(stage2.isSupported, "fault stage 2 must fail create")
                assertTrue(stage2.teardownComplete)
                stage2.close()
                awaitLive(baseline, 3_000)
                assertRestartWorks()

                // Stage 3: stall init until release; create times out around 5 s without publishing an ID, and the
                // worker retains its state/global ref until released.
                SmtcNative.nativeFaultForTest(3)
                val t3 = System.nanoTime()
                val stage3 = WindowsSmtcBridge()
                val elapsed3Ms = (System.nanoTime() - t3) / 1_000_000L
                assertFalse(stage3.isSupported, "stalled create must time out and return no session")
                assertTrue(elapsed3Ms >= 4_500L, "create must wait the 5s deadline, was ${elapsed3Ms}ms")
                assertTrue(elapsed3Ms <= 6_500L, "create timeout must stay bounded, was ${elapsed3Ms}ms")
                val retained3 = liveForTest()
                assertTrue(retained3[0] >= 1 && retained3[1] >= 1, "timed-out create must retain worker/ref until released: ${retained3.toList()}")
                assertEquals(0L, retained3[3], "stalled init must not create a window: ${retained3.toList()}")
                assertEquals(0L, retained3[4], "stalled init must not subscribe handlers: ${retained3.toList()}")
                SmtcNative.nativeReleaseForTest()
                awaitLive(baseline, 3_000)
                assertRestartWorks()

                // Stage 4: stall teardown until release; destroy returns false after ~2 s and retains resources.
                SmtcNative.nativeFaultForTest(4)
                val stage4 = WindowsSmtcBridge()
                assertTrue(stage4.isSupported, "fault stage 4 create must succeed")
                val t4 = System.nanoTime()
                stage4.close()
                val elapsed4Ms = (System.nanoTime() - t4) / 1_000_000L
                assertTrue(elapsed4Ms >= 1_500L, "destroy must wait its 2s budget, was ${elapsed4Ms}ms")
                assertTrue(elapsed4Ms <= 3_000L, "destroy timeout must stay bounded, was ${elapsed4Ms}ms")
                assertFalse(stage4.teardownComplete, "timed-out destroy must not claim completed teardown")
                val retained4 = liveForTest()
                assertTrue(retained4[0] >= 1 && retained4[1] >= 1, "stalled teardown must retain worker and global ref: ${retained4.toList()}")
                assertTrue(retained4[3] >= 1 && retained4[4] >= 2, "stalled teardown must retain window and subscriptions: ${retained4.toList()}")
                SmtcNative.nativeReleaseForTest()
                awaitLive(baseline, 3_000)
                assertRestartWorks()
            } finally {
                SmtcNative.nativeFaultForTest(0)
                SmtcNative.nativeReleaseForTest()
            }
            awaitLive(baseline, 3_000)
        }
    }

    @Test
    fun repeatNativeCreateUpdateClose() {
        if (!requireNativeOrSkip()) return
        synchronized(nativeLock) {
            val baseline = LongArray(5)
            awaitLive(baseline, 3_000)
            repeat(100) { cycle ->
                val bridge = WindowsSmtcBridge()
                try {
                    assertTrue(bridge.isSupported, "cycle $cycle: create must succeed")
                    bridge.update(
                        MediaSessionState(
                            title = "Track $cycle",
                            artist = "Artist",
                            playing = cycle % 2 == 0,
                            positionMs = 1_000L * cycle,
                            durationMs = 120_000L,
                        ),
                    )
                    awaitApplied(bridge) { it[0] == 1L && it[2] == 1L }
                    bridge.clear()
                    awaitApplied(bridge) { it[1] == 1L && it[2] == 0L }
                } finally {
                    bridge.close()
                }
                assertTrue(bridge.teardownComplete, "cycle $cycle: teardown must complete")
                val live = liveForTest()
                assertTrue(live.contentEquals(baseline), "cycle $cycle leaked native resources: ${live.toList()}")
            }
        }
    }
}
