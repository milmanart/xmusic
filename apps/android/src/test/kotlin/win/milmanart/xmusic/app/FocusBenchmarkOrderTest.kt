package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals

/** The one-time Focus benchmark must cover every vendor, not only Qualcomm QNN. */
class FocusBenchmarkOrderTest {
    @Test
    fun qualcommWithQnnTriesNpuThenHybridThenGpuThenCpu() {
        assertEquals(
            listOf(
                LocalFocusEngine.PIN_U16U8,
                LocalFocusEngine.PIN_HTP_FP16,
                LocalFocusEngine.PIN_HYBRID,
                LocalFocusEngine.PIN_LITE_GPU,
                LocalFocusEngine.PIN_CPU,
            ),
            LocalFocusEngine.benchmarkOrder(
                vendor = SocVendor.QUALCOMM,
                qnnAvailable = true,
                liteAvailable = true,
                mediatekNpu = false,
            ),
        )
    }

    @Test
    fun qualcommWithoutQnnSkipsQnnCandidates() {
        assertEquals(
            listOf(LocalFocusEngine.PIN_LITE_GPU, LocalFocusEngine.PIN_CPU),
            LocalFocusEngine.benchmarkOrder(
                vendor = SocVendor.QUALCOMM,
                qnnAvailable = false,
                liteAvailable = true,
                mediatekNpu = false,
            ),
        )
    }

    @Test
    fun mediatekWithNpuTriesNpuThenGpuThenCpu() {
        assertEquals(
            listOf(
                LocalFocusEngine.PIN_LITE_NPU,
                LocalFocusEngine.PIN_LITE_GPU,
                LocalFocusEngine.PIN_CPU,
            ),
            LocalFocusEngine.benchmarkOrder(
                vendor = SocVendor.MEDIATEK,
                qnnAvailable = true,
                liteAvailable = true,
                mediatekNpu = true,
            ),
        )
    }

    @Test
    fun mediatekWithoutNpuListsOnlyGpuThenCpu() {
        assertEquals(
            listOf(LocalFocusEngine.PIN_LITE_GPU, LocalFocusEngine.PIN_CPU),
            LocalFocusEngine.benchmarkOrder(
                vendor = SocVendor.MEDIATEK,
                qnnAvailable = true,
                liteAvailable = true,
                mediatekNpu = false,
            ),
        )
    }

    @Test
    fun tensorExynosAndOtherUseLiteRtGpuThenCpu() {
        for (vendor in listOf(SocVendor.GOOGLE, SocVendor.SAMSUNG, SocVendor.OTHER)) {
            assertEquals(
                listOf(LocalFocusEngine.PIN_LITE_GPU, LocalFocusEngine.PIN_CPU),
                LocalFocusEngine.benchmarkOrder(
                    vendor = vendor,
                    qnnAvailable = true,
                    liteAvailable = true,
                    mediatekNpu = false,
                ),
                "vendor=$vendor",
            )
        }
    }

    @Test
    fun noLiteRtLeavesCpuOnly() {
        for (vendor in SocVendor.entries) {
            assertEquals(
                listOf(LocalFocusEngine.PIN_CPU),
                LocalFocusEngine.benchmarkOrder(
                    vendor = vendor,
                    qnnAvailable = false,
                    liteAvailable = false,
                    mediatekNpu = true,
                ),
                "vendor=$vendor",
            )
        }
    }
}
