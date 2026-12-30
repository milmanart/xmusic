package win.milmanart.xmusic.ui

import win.milmanart.xmusic.connect.ConnectException
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ErrorTextSafetyTest {
    @Test
    fun connectAndQrErrorTextNeverEchoRawExceptionOrPeerMessages() {
        val marker = "SYNTH_SECRET_MARKER_77f1"
        val brokerText = ConnectException("bad_code", "broker said $marker")
        assertFalse(marker in connectErrorText(brokerText, langRu = true))
        assertFalse(marker in connectErrorText(brokerText, langRu = false))
        assertFalse(marker in connectErrorTag(brokerText))

        val unknown = ConnectException("weird_code", "broker said $marker")
        assertFalse(marker in connectErrorText(unknown, langRu = true))
        assertFalse(marker in connectErrorText(unknown, langRu = false))

        val generic = IllegalStateException("provider error $marker")
        assertFalse(marker in connectErrorText(generic, langRu = true))
        assertFalse(marker in connectErrorText(generic, langRu = false))

        assertFalse(marker in ytSyncOfferErrorText("raw peer error $marker", langRu = true))
        assertFalse(marker in ytSyncOfferErrorText("raw peer error $marker", langRu = false))
        assertTrue(ytSyncOfferErrorText("expired", langRu = false).isNotBlank())
    }
}
