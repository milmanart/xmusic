package win.milmanart.xmusic.offload.host

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.offload.FakeAnswerer
import win.milmanart.xmusic.offload.LinkState
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AnswererHostLinkTest {
    @Test
    fun adaptsFlowsStateAndSendSide() = runBlocking {
        val answerer = FakeAnswerer()
        val link = AnswererHostLink(answerer)
        assertEquals(LinkState.NEW, link.state.value)
        assertContentEquals(byteArrayOf(1, 2), withTimeout(1_000) { link.xaIn.first() })
        assertEquals("ctl", withTimeout(1_000) { link.xcIn.first() })
        answerer.xaBuffered = 4096L
        assertEquals(4096L, link.xaBuffered)
        assertTrue(link.sendXa(byteArrayOf(3, 4)))
        assertTrue(link.sendXc("ctl"))
        assertContentEquals(byteArrayOf(3, 4), answerer.sentXa.single())
        assertEquals("ctl", answerer.sentXc.single())
    }

    @Test
    fun closeIsIdempotentAndCalledOnce() {
        val answerer = FakeAnswerer()
        val link = AnswererHostLink(answerer)
        link.close()
        link.close()
        link.close()
        assertEquals(1, answerer.closeCalls)
        // The link still delegates send calls; the answerer itself owns its closed state.
        assertEquals(1, answerer.closeCalls)
    }
}
