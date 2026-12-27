package win.milmanart.xmusic.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingleInstanceLockTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-single-instance-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @Test
    fun secondInstanceSignalsTheFirstAndDoesNotAcquire() {
        val dir = tempDir()
        val first = SingleInstanceLock(dir)
        val second = SingleInstanceLock(dir)
        val third = SingleInstanceLock(dir)
        try {
            assertTrue(first.tryAcquire(), "first instance must acquire the profile lock")
            val activated = AtomicInteger()
            val latch = CountDownLatch(1)
            first.setActivateHandler {
                activated.incrementAndGet()
                latch.countDown()
            }

            assertFalse(second.tryAcquire(), "second instance must not acquire the lock")
            assertTrue(latch.await(3, TimeUnit.SECONDS), "second instance must signal the first to show its window")
            assertEquals(1, activated.get())

            // A fresh lock object in the same process still cannot double-acquire while the first owns it.
            assertFalse(third.tryAcquire())
            assertTrue(latch.await(1, TimeUnit.SECONDS) || activated.get() >= 1)

            first.close()
            assertTrue(third.tryAcquire(), "lock is free after the first instance closes")
            third.setActivateHandler { activated.incrementAndGet() }
            second.close()
        } finally {
            first.close()
            second.close()
            third.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun activationRequestedBeforeHandlerIsReplayedWhenWindowIsReady() {
        val dir = tempDir()
        val first = SingleInstanceLock(dir)
        val second = SingleInstanceLock(dir)
        try {
            assertTrue(first.tryAcquire())
            // No handler yet (window still being created): the request is remembered and replayed on registration.
            assertFalse(second.tryAcquire())
            Thread.sleep(150)
            var shown = 0
            first.setActivateHandler { shown++ }
            val deadline = System.nanoTime() + 2_000_000_000L
            while (shown == 0 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(1, shown, "pending activation must run once the handler is installed")
        } finally {
            first.close()
            second.close()
            deleteRecursively(dir)
        }
    }
}
