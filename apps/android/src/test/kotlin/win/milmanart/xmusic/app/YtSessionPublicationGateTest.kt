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
            setCookie = { cookie ->
                ramCookie = cookie
                generation += 1
            },
            persistSave = { raw ->
                if (blockSave) {
                    blockSave = false
                    saveEntered.countDown()
                    releaseSave.await(10, TimeUnit.SECONDS)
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
        val clearThread = thread { clearResult.complete(gate.clearForUnauthorized(oldGeneration)) }
        Thread.sleep(80)
        assertFalse(clearResult.isCompleted, "old 401 clear must wait for serialized login publication")
        releaseSave.countDown()
        assertIs<YtSessionSaveResult.Saved>(withTimeout(5_000) { saveResult.await() })
        assertNull(withTimeout(5_000) { clearResult.await() }, "stale generation clear must be ignored")
        assertEquals("SAPISID=new; __Secure-3PAPISID=new", ramCookie, "newer RAM session must survive")
        assertEquals("SAPISID=new; __Secure-3PAPISID=new", diskCookie, "newer disk session must survive")
        assertTrue(epoch >= 1)
        saveThread.join(5_000)
        clearThread.join(5_000)

        // A current-generation 401 still clears both layers, while a subsequent stale one is ignored.
        val current = generation
        assertTrue(gate.clearForUnauthorized(current) == true)
        assertNull(ramCookie)
        assertNull(diskCookie)
        assertNull(gate.clearForUnauthorized(current))
    }
}
