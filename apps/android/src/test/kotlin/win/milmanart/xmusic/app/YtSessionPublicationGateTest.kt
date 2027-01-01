package win.milmanart.xmusic.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YtSessionPublicationGateTest {
    @Test
    fun stale401AcrossReplacementLoginPreservesNewerRamAndDiskSession() = runBlocking {
        var generation = 1L
        var ramCookie: String? = "SAPISID=old; __Secure-3PAPISID=old"
        var diskCookie: String? = ramCookie
        var epoch = 0L
        val saveEntered = CountDownLatch(1)
        val releaseSave = CountDownLatch(1)
        var blockSave = true
        val gate = YtSessionPublicationGate(
            catalogGeneration = { generation },
            currentEpoch = { epoch },
            currentCookie = { diskCookie },
            setCookie = { cookie ->
                ramCookie = cookie
                generation += 1
            },
            persistSave = { raw ->
                if (blockSave) {
                    blockSave = false
                    saveEntered.countDown()
                    check(releaseSave.await(10, TimeUnit.SECONDS)) { "test save release gate timed out" }
                }
                diskCookie = raw
                true
            },
            persistClear = {
                diskCookie = null
                true
            },
            recoveryRequired = { false },
            sanitize = { it },
            onEpochPublished = { epoch += 1 },
        )
        val oldGeneration = generation
        val saveResult = CompletableDeferred<YtSessionSaveResult>()
        val saveThread = thread { saveResult.complete(gate.save("SAPISID=new; __Secure-3PAPISID=new")) }
        assertTrue(saveEntered.await(10, TimeUnit.SECONDS), "replacement login should hold publication lock")
        val clearResult = CompletableDeferred<Boolean?>()
        val clearStarted = CountDownLatch(1)
        val clearThread = thread {
            clearStarted.countDown()
            clearResult.complete(gate.clearForUnauthorized(oldGeneration))
        }
        assertTrue(clearStarted.await(5, TimeUnit.SECONDS), "old 401 clear thread must start")
        val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (clearThread.state != Thread.State.BLOCKED && clearThread.isAlive && System.nanoTime() < blockedDeadline) {
            Thread.yield()
        }
        assertEquals(Thread.State.BLOCKED, clearThread.state, "old 401 clear must wait on the publication lock")
        assertFalse(clearResult.isCompleted, "old 401 clear must wait for serialized login publication")
        releaseSave.countDown()
        assertIs<YtSessionSaveResult.Saved>(withTimeout(5_000) { saveResult.await() })
        assertNull(withTimeout(5_000) { clearResult.await() }, "stale generation clear must be ignored")
        assertEquals("SAPISID=new; __Secure-3PAPISID=new", ramCookie, "newer RAM session must survive")
        assertEquals("SAPISID=new; __Secure-3PAPISID=new", diskCookie, "newer disk session must survive")
        assertTrue(epoch >= 1)
        saveThread.join(5_000)
        assertFalse(saveThread.isAlive, "save thread must finish after release")
        clearThread.join(5_000)
        assertFalse(clearThread.isAlive, "clear thread must finish after publication")

        // A current-generation 401 still clears both layers, while a subsequent stale one is ignored.
        val current = generation
        assertTrue(gate.clearForUnauthorized(current) == true)
        assertNull(ramCookie)
        assertNull(diskCookie)
        assertNull(gate.clearForUnauthorized(current))
    }

    @Test
    fun generationBoundCookieSnapshotNeverExposesReplacementLoginBeforeEpochPublication() = runBlocking {
        var epoch = 1L
        var generation = 1L
        var ramCookie: String? = "A"
        var diskCookie: String? = "A"
        val persistEntered = CountDownLatch(1)
        val releasePersist = CountDownLatch(1)
        val gate = YtSessionPublicationGate(
            catalogGeneration = { generation },
            currentEpoch = { epoch },
            currentCookie = { diskCookie },
            setCookie = { cookie ->
                ramCookie = cookie
                generation += 1
            },
            persistSave = { raw ->
                diskCookie = raw
                persistEntered.countDown()
                check(releasePersist.await(10, TimeUnit.SECONDS)) { "replacement persist gate timed out" }
                true
            },
            persistClear = {
                diskCookie = null
                true
            },
            recoveryRequired = { false },
            sanitize = { it },
            onEpochPublished = { epoch += 1 },
        )
        val offerA = assertNotNull(gate.cookieSnapshot())
        assertEquals(1L, offerA.epoch)
        assertEquals("A", offerA.cookie)

        val saveResult = CompletableDeferred<YtSessionSaveResult>()
        val saveThread = thread { saveResult.complete(gate.save("B")) }
        assertTrue(persistEntered.await(5, TimeUnit.SECONDS), "replacement login must reach durable save")
        assertEquals("B", diskCookie, "durable replacement cookie is written before epoch publication")
        assertEquals(1L, epoch, "epoch still names A while replacement login is mid-publication")

        val oldEpochRead = CompletableDeferred<String?>()
        val readStarted = CountDownLatch(1)
        val readThread = thread {
            readStarted.countDown()
            oldEpochRead.complete(gate.cookieForEpoch(1L))
        }
        assertTrue(readStarted.await(5, TimeUnit.SECONDS))
        val blockedDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (readThread.state != Thread.State.BLOCKED && readThread.isAlive && System.nanoTime() < blockedDeadline) {
            Thread.yield()
        }
        assertEquals(Thread.State.BLOCKED, readThread.state, "old offer cookie read must wait for publication lock")
        assertFalse(oldEpochRead.isCompleted, "old epoch must not read the durable replacement cookie early")
        releasePersist.countDown()
        assertIs<YtSessionSaveResult.Saved>(withTimeout(5_000) { saveResult.await() })
        assertNull(
            withTimeout(5_000) { oldEpochRead.await() },
            "offer epoch A must not receive replacement login B after publication",
        )
        assertEquals(2L, epoch)
        assertEquals("B", ramCookie)
        assertEquals("B", diskCookie)
        assertNull(gate.cookieForEpoch(1L))
        assertEquals("B", gate.cookieForEpoch(2L))
        val offerB = assertNotNull(gate.cookieSnapshot())
        assertEquals(2L, offerB.epoch)
        assertEquals("B", offerB.cookie)
        saveThread.join(5_000)
        readThread.join(5_000)
        assertFalse(saveThread.isAlive)
        assertFalse(readThread.isAlive)
    }
    @Test
    fun qrSaveAtEpochRejectsStaleSessionWithoutMutatingPublishedState() {
        var epoch = 5L
        var diskCookie: String? = "OLD"
        var ramCookie: String? = "OLD"
        var sanitizedCalls = 0
        val gate = YtSessionPublicationGate(
            catalogGeneration = { 1L },
            currentEpoch = { epoch },
            currentCookie = { diskCookie },
            setCookie = { ramCookie = it },
            persistSave = { raw ->
                diskCookie = raw
                true
            },
            persistClear = {
                diskCookie = null
                true
            },
            recoveryRequired = { false },
            sanitize = {
                sanitizedCalls++
                it
            },
            onEpochPublished = { epoch += 1 },
        )
        // A login/logout advanced the epoch while the QR receiver awaited the sender's sealed response.
        epoch = 6L
        assertNull(gate.saveAtEpoch("NEW", 5L))
        assertEquals("OLD", diskCookie)
        assertEquals("OLD", ramCookie)
        assertEquals(6L, epoch)
        assertEquals(0, sanitizedCalls)
        assertNull(gate.cookieForEpoch(5L))

        // Current epoch is accepted atomically and publishes the new cookie + epoch.
        assertIs<YtSessionSaveResult.Saved>(gate.saveAtEpoch("NEW", 6L))
        assertEquals("NEW", diskCookie)
        assertEquals("NEW", ramCookie)
        assertEquals(7L, epoch)
        assertEquals(1, sanitizedCalls)
        assertEquals("NEW", gate.cookieForEpoch(7L))
    }

}
