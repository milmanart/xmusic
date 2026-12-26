package win.milmanart.xmusic.ml

import kotlin.test.Test
import kotlin.test.assertEquals

class MlModuleTest {
    @Test
    fun contractVersionIsOne() {
        assertEquals(1, MlModule.CONTRACT_VERSION)
    }
}
