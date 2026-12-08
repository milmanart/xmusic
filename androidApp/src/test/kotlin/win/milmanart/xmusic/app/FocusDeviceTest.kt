package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Spec W3, AC6: the vendor/label/htp-arch/weak-CPU tables. */
class FocusDeviceTest {
    @Test
    fun qualcommSnapdragonFromSocManufacturer() {
        assertEquals(
            SocVendor.QUALCOMM,
            FocusDevice.vendorOf("QTI", "SM8550", "", "kalama"),
        )
        assertEquals("Snapdragon SM8550", FocusDevice.labelOf(SocVendor.QUALCOMM, "SM8550", "kalama"))
        // "Qualcomm" spelled out, and the model prefixes that are not SM.
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("Qualcomm", "", "", ""))
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "SDM845", "", ""))
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "QCM6490", "", ""))
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "QCS6490", "", ""))
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "SC7180", "", ""))
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "SXR2130", "", ""))
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "", "", "qcom,sm8550"))
    }

    @Test
    fun mediatekFromManufacturerOrMtPrefix() {
        assertEquals(SocVendor.MEDIATEK, FocusDevice.vendorOf("Mediatek", "MT6985", "", ""))
        assertEquals("MediaTek MT6985", FocusDevice.labelOf(SocVendor.MEDIATEK, "MT6985", ""))
        assertEquals(SocVendor.MEDIATEK, FocusDevice.vendorOf("", "MT6877V", "", ""))
        assertEquals(SocVendor.MEDIATEK, FocusDevice.vendorOf("", "", "mt6833", ""))
        assertEquals(SocVendor.MEDIATEK, FocusDevice.vendorOf("", "", "", "MT6989"))
    }

    @Test
    fun googleTensor() {
        assertEquals(SocVendor.GOOGLE, FocusDevice.vendorOf("Google", "Tensor G3", "", ""))
        assertEquals("Google Tensor", FocusDevice.labelOf(SocVendor.GOOGLE, "Tensor G3", "zuma"))
        assertEquals(SocVendor.GOOGLE, FocusDevice.vendorOf("", "Tensor G2", "", ""))
        assertEquals(SocVendor.GOOGLE, FocusDevice.vendorOf("", "", "gs201", ""))
        assertEquals(SocVendor.GOOGLE, FocusDevice.vendorOf("", "", "zumapro", ""))
        assertEquals(SocVendor.GOOGLE, FocusDevice.vendorOf("", "", "", "laguna"))
    }

    @Test
    fun samsungExynos() {
        assertEquals(SocVendor.SAMSUNG, FocusDevice.vendorOf("Samsung", "s5e9945", "", ""))
        assertEquals("Exynos s5e9945", FocusDevice.labelOf(SocVendor.SAMSUNG, "s5e9945", ""))
        assertEquals(SocVendor.SAMSUNG, FocusDevice.vendorOf("", "exynos2200", "", ""))
        assertEquals(SocVendor.SAMSUNG, FocusDevice.vendorOf("", "", "universal9830", ""))
    }

    @Test
    fun qualcommFromPlatformNameOnly() {
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "", "kalama", ""))
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "", "taro", ""))
        assertEquals("Snapdragon kalama", FocusDevice.labelOf(SocVendor.QUALCOMM, "", "kalama"))
        // The case-insensitive table entry.
        assertEquals(SocVendor.QUALCOMM, FocusDevice.vendorOf("", "", "KALAMA", ""))
    }

    @Test
    fun unknownIsOtherWithNoEmptyParentheses() {
        assertEquals(SocVendor.OTHER, FocusDevice.vendorOf("", "", "", ""))
        assertEquals("", FocusDevice.labelOf(SocVendor.OTHER, "", ""))
        assertEquals("rk3588", FocusDevice.labelOf(SocVendor.OTHER, "rk3588", "rockchip"))
        assertEquals("rockchip", FocusDevice.labelOf(SocVendor.OTHER, "", "rockchip"))
        // Unknown answers never claim a Hexagon generation.
        assertNull(FocusDevice.htpArchFor(""))
        assertNull(FocusDevice.htpArchFor("rk3588"))
    }

    @Test
    fun htpArchIsAPrefixMatchOnTheUppercaseModel() {
        assertEquals(68, FocusDevice.htpArchFor("SM8350"))
        assertEquals(68, FocusDevice.htpArchFor("SM7325"))
        assertEquals(69, FocusDevice.htpArchFor("SM8450"))
        assertEquals(69, FocusDevice.htpArchFor("SM8475"))
        assertEquals(69, FocusDevice.htpArchFor("SM7475"))
        assertEquals(73, FocusDevice.htpArchFor("SM8550-AB"))
        assertEquals(73, FocusDevice.htpArchFor("sm8550"))
        assertEquals(73, FocusDevice.htpArchFor("SM8635"))
        assertEquals(73, FocusDevice.htpArchFor("SM7675"))
        assertEquals(75, FocusDevice.htpArchFor("SM8650-AC"))
        assertEquals(79, FocusDevice.htpArchFor("SM8750"))
        assertEquals(81, FocusDevice.htpArchFor("SM8850"))
        assertNull(FocusDevice.htpArchFor("SM6375"))
        assertNull(FocusDevice.htpArchFor("MT6985"))
    }

    @Test
    fun weakCpuRules() {
        assertTrue(FocusDevice.isWeak(cores = 7, maxFreqMhz = 2800, ramMb = 8192))
        assertTrue(FocusDevice.isWeak(cores = 8, maxFreqMhz = 2599, ramMb = 8192))
        assertTrue(FocusDevice.isWeak(cores = 8, maxFreqMhz = 2800, ramMb = 4499))
        assertFalse(FocusDevice.isWeak(cores = 8, maxFreqMhz = 2600, ramMb = 4500))
        // Unknown values (0) never make a phone weak on their own.
        assertFalse(FocusDevice.isWeak(cores = 0, maxFreqMhz = 0, ramMb = 0))
        assertFalse(FocusDevice.isWeak(cores = 8, maxFreqMhz = 0, ramMb = 6000))
        assertFalse(FocusDevice.isWeak(cores = 8, maxFreqMhz = 3000, ramMb = 0))
        assertFalse(FocusDevice(vendor = SocVendor.OTHER, socModel = "", label = "", htpArch = null,
            cores = 8, maxFreqMhz = 2600, ramMb = 6000).weakCpu)
        assertTrue(FocusDevice(vendor = SocVendor.OTHER, socModel = "", label = "", htpArch = null,
            cores = 4, maxFreqMhz = 2600, ramMb = 6000).weakCpu)
    }

    @Test
    fun maxFreqTakesTheHighestReadableValueInMhz() {
        assertEquals(2802, parseMaxFreqMhz(listOf("2802000")))
        assertEquals(2802, parseMaxFreqMhz(listOf("1804800", "2802000", "2611200")))
        assertEquals(1804, parseMaxFreqMhz(listOf("1804800  ", "\n1708800\n")))
        // 0 when nothing parses: no cpufreq files, junk, zeros or negatives.
        assertEquals(0, parseMaxFreqMhz(emptyList()))
        assertEquals(0, parseMaxFreqMhz(listOf("", "n/a", "-1", "0")))
        assertEquals(3000, parseMaxFreqMhz(listOf("3000000")))
        assertEquals(1500, parseMaxFreqMhz(listOf("1500567")))
    }
}
