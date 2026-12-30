package win.milmanart.xmusic.desktop

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SingleInstanceLockTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-single-instance-test-")

    private fun deleteRecursively(dir: Path) {
        // Delete manually without ever traversing links/reparse points.
        fun deleteTree(path: Path) {
            if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
            if (!DesktopPathSafety.isLinkOrReparsePoint(path)) {
                val attrs = runCatching {
                    Files.readAttributes(
                        path,
                        java.nio.file.attribute.BasicFileAttributes::class.java,
                        java.nio.file.LinkOption.NOFOLLOW_LINKS,
                    )
                }.getOrNull()
                if (attrs?.isDirectory == true) {
                    runCatching {
                        Files.newDirectoryStream(path).use { stream -> stream.toList() }
                    }.getOrDefault(emptyList()).forEach { deleteTree(it) }
                }
            }
            runCatching { Files.deleteIfExists(path) }
        }
        deleteTree(dir)
    }

    private fun portFile(dir: Path): Path = dir.resolve(SingleInstanceLock.PORT_FILE)

    @Test
    fun secondInstanceSignalsTheFirstAndDoesNotAcquire() {
        val dir = tempDir()
        val first = SingleInstanceLock(dir)
        val second = SingleInstanceLock(dir)
        val third = SingleInstanceLock(dir)
        val fourth = SingleInstanceLock(dir)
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
            val thirdLatch = CountDownLatch(1)
            val thirdActivated = AtomicInteger()
            first.setActivateHandler {
                thirdActivated.incrementAndGet()
                thirdLatch.countDown()
            }
            assertFalse(third.tryAcquire())
            assertTrue(thirdLatch.await(3, TimeUnit.SECONDS), "third attempt must signal the owner")
            assertEquals(1, thirdActivated.get())

            first.close()
            assertTrue(third.tryAcquire(), "lock is free after the first instance closes")
            val portBeforeLoserClose = Files.readAllBytes(portFile(dir))
            assertTrue(portBeforeLoserClose.isNotEmpty())
            val fourthLatch = CountDownLatch(1)
            val fourthActivated = AtomicInteger()
            third.setActivateHandler {
                fourthActivated.incrementAndGet()
                fourthLatch.countDown()
            }
            // Closing an already-losing instance after another owner acquired must not remove that owner's port.
            second.close()
            assertContentEquals(
                portBeforeLoserClose,
                Files.readAllBytes(portFile(dir)),
                "loser close must leave the current owner's port bytes intact",
            )
            assertFalse(fourth.tryAcquire(), "a fourth instance must contend with the current owner")
            assertTrue(fourthLatch.await(3, TimeUnit.SECONDS), "fourth activation must reach the current owner")
            assertEquals(1, fourthActivated.get())
            assertContentEquals(portBeforeLoserClose, Files.readAllBytes(portFile(dir)))
        } finally {
            first.close()
            second.close()
            third.close()
            fourth.close()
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

    @Test
    fun loserCloseKeepsOwnerPortAndActivation() {
        val dir = tempDir()
        val owner = SingleInstanceLock(dir)
        val loser = SingleInstanceLock(dir)
        val another = SingleInstanceLock(dir)
        try {
            assertTrue(owner.tryAcquire())
            val portBytes = Files.readAllBytes(portFile(dir))
            val initial = String(portBytes, Charsets.UTF_8).trim()
            assertTrue(initial.isNotEmpty())

            assertFalse(loser.tryAcquire())
            loser.close()
            assertContentEquals(
                portBytes,
                Files.readAllBytes(portFile(dir)),
                "immediate losing close must not touch the owner's port",
            )

            val replayLatch = CountDownLatch(1)
            val shown = AtomicInteger()
            owner.setActivateHandler {
                shown.incrementAndGet()
                replayLatch.countDown()
            }
            assertTrue(replayLatch.await(3, TimeUnit.SECONDS), "owner must still receive the losing activation")
            assertEquals(1, shown.get())

            val secondLatch = CountDownLatch(1)
            owner.setActivateHandler {
                shown.incrementAndGet()
                secondLatch.countDown()
            }
            assertFalse(another.tryAcquire())
            assertTrue(secondLatch.await(3, TimeUnit.SECONDS), "owner must receive another instance activation")
            assertEquals(2, shown.get())
            assertTrue(Files.exists(portFile(dir)))
            assertContentEquals(portBytes, Files.readAllBytes(portFile(dir)))
        } finally {
            owner.close()
            loser.close()
            another.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun losingUnclosedInstanceCanTryAgain() {
        val dir = tempDir()
        val first = SingleInstanceLock(dir)
        val retrying = SingleInstanceLock(dir)
        try {
            assertTrue(first.tryAcquire())
            assertFalse(retrying.tryAcquire())
            assertFalse(retrying.tryAcquire(), "retry while the owner holds the lock still contends")
            first.close()
            assertTrue(retrying.tryAcquire(), "a losing, unclosed object must be able to acquire after the owner closes")
            val latch = CountDownLatch(1)
            retrying.setActivateHandler { latch.countDown() }
            val contender = SingleInstanceLock(dir)
            try {
                assertFalse(contender.tryAcquire())
                assertTrue(latch.await(3, TimeUnit.SECONDS))
            } finally {
                contender.close()
            }
        } finally {
            first.close()
            retrying.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun installRacingShowReplaysExactlyOnce() {
        val dir = tempDir()
        try {
            repeat(100) { iteration ->
                val first = SingleInstanceLock(dir)
                val second = SingleInstanceLock(dir)
                try {
                    assertTrue(first.tryAcquire(), "iteration $iteration: first must acquire")
                    val shown = AtomicInteger()
                    val delivered = CountDownLatch(1)
                    val barrier = CyclicBarrier(2)
                    val installer = Thread({
                        barrier.await()
                        first.setActivateHandler {
                            shown.incrementAndGet()
                            delivered.countDown()
                        }
                    }, "install-handler-$iteration")
                    val signaler = Thread({
                        barrier.await()
                        second.tryAcquire()
                    }, "signal-show-$iteration")
                    installer.start()
                    signaler.start()
                    installer.join(5_000)
                    signaler.join(5_000)
                    assertFalse(installer.isAlive, "iteration $iteration: installer thread stuck")
                    assertFalse(signaler.isAlive, "iteration $iteration: signaler thread stuck")
                    assertTrue(delivered.await(3, TimeUnit.SECONDS), "iteration $iteration: activation was lost")
                    // Allow an erroneous second delivery to surface before asserting exactly once.
                    Thread.sleep(5)
                    assertEquals(1, shown.get(), "iteration $iteration: activation must be delivered exactly once")
                } finally {
                    second.close()
                    first.close()
                }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun afterUpdateWaitsForOldProcessLockReleaseThenAcquiresAndActivates() {
        val dir = tempDir()
        val owner = SingleInstanceLock(dir)
        val sleeps = AtomicInteger()
        val waiter = SingleInstanceLock(
            dir,
            afterUpdate = true,
            waitTimeoutMs = 5_000L,
            pollIntervalMs = 10L,
            sleeper = { ms ->
                Thread.sleep(ms)
                if (sleeps.incrementAndGet() == 2) owner.close()
            },
        )
        val contender = SingleInstanceLock(dir)
        try {
            assertEquals(60_000L, SingleInstanceLock.AFTER_UPDATE_WAIT_MS)
            assertEquals(500L, SingleInstanceLock.AFTER_UPDATE_POLL_MS)
            assertTrue(owner.tryAcquire())
            assertTrue(
                waiter.tryAcquire(),
                "--after-update mode must wait for the previous process lock release instead of exiting",
            )
            assertEquals(2, sleeps.get())
            assertTrue(Files.isRegularFile(portFile(dir)), "new owner publishes its activation port")

            // Second-instance activation still works against the after-update owner.
            val latch = CountDownLatch(1)
            val activated = AtomicInteger()
            waiter.setActivateHandler {
                activated.incrementAndGet()
                latch.countDown()
            }
            assertFalse(contender.tryAcquire(), "normal second instance still loses immediately")
            assertTrue(latch.await(3, TimeUnit.SECONDS), "second instance must activate the new owner")
            assertEquals(1, activated.get())
        } finally {
            contender.close()
            waiter.close()
            owner.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun afterUpdateTimesOutBySignallingExistingOwnerAndReturningFalse() {
        val dir = tempDir()
        val owner = SingleInstanceLock(dir)
        val sleeps = AtomicInteger()
        val waiter = SingleInstanceLock(
            dir,
            afterUpdate = true,
            waitTimeoutMs = 100L,
            pollIntervalMs = 50L,
            sleeper = {
                sleeps.incrementAndGet()
                Unit
            },
        )
        try {
            assertTrue(owner.tryAcquire())
            val portBytes = Files.readAllBytes(portFile(dir))
            val latch = CountDownLatch(1)
            val activated = AtomicInteger()
            owner.setActivateHandler {
                activated.incrementAndGet()
                latch.countDown()
            }
            assertFalse(waiter.tryAcquire(), "timed-out after-update wait must not acquire the owner's lock")
            assertEquals(2, sleeps.get(), "100 ms / 50 ms poll interval = two bounded wait steps")
            assertTrue(latch.await(3, TimeUnit.SECONDS), "timeout signals the running instance (second-instance activation)")
            assertEquals(1, activated.get())
            assertContentEquals(portBytes, Files.readAllBytes(portFile(dir)), "loser must leave owner port untouched")
        } finally {
            waiter.close()
            owner.close()
            deleteRecursively(dir)
        }
    }

    @Test
    fun lockOpenFailureNeverBecomesPrimary() {
        val base = tempDir()
        val profilePath = base.resolve("profile-is-a-file")
        Files.writeString(profilePath, "not a directory")
        val lock = SingleInstanceLock(profilePath)
        try {
            assertFailsWith<IOException> { lock.tryAcquire() }
            assertTrue(Files.isRegularFile(profilePath))
            assertEquals("not a directory", Files.readString(profilePath))
            val names = Files.list(base).use { stream -> stream.map { it.fileName.toString() }.sorted().toList() }
            assertEquals(listOf("profile-is-a-file"), names, "lock open failure must not create listener/port files")
        } finally {
            lock.close()
            deleteRecursively(base)
        }
    }

    @Test
    fun failedPortPublishReleasesLock() {
        val dir = tempDir()
        val failing = SingleInstanceLock(dir) { _, _ ->
            throw IOException("simulated port publish failure")
        }
        try {
            assertFailsWith<IOException> { failing.tryAcquire() }
            assertFalse(Files.exists(portFile(dir)), "failed publication must not leave an instance port file")
            val names = Files.list(dir).use { stream -> stream.map { it.fileName.toString() }.toList() }
            assertFalse(names.any { it.endsWith(".tmp") }, "failed publication must clean its temp file: $names")

            val next = SingleInstanceLock(dir)
            try {
                assertTrue(next.tryAcquire(), "failed port publication must release the profile lock for the next owner")
                val ownerPort = Files.readAllBytes(portFile(dir))
                assertTrue(ownerPort.isNotEmpty())
                failing.close()
                assertContentEquals(ownerPort, Files.readAllBytes(portFile(dir)))
            } finally {
                next.close()
            }
        } finally {
            failing.close()
            deleteRecursively(dir)
        }
    }
}
