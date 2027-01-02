package win.milmanart.xmusic.desktop

import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TrayIconTest {
    private fun repoRoot(): Path {
        var current: Path? = Paths.get("").toAbsolutePath().normalize()
        while (current != null) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) return current
            current = current.parent
        }
        error("repository root (settings.gradle.kts) not found from ${Paths.get("").toAbsolutePath()}")
    }

    @Test
    fun pixelSizeMatchesAwtWindowsTrayPeerForStandardDpiScales() {
        assertEquals(16, trayIconPixelSize(1.0))
        assertEquals(20, trayIconPixelSize(1.25))
        assertEquals(24, trayIconPixelSize(1.5))
        assertEquals(28, trayIconPixelSize(1.75))
        assertEquals(32, trayIconPixelSize(2.0))
        assertEquals(36, trayIconPixelSize(2.25))
        assertEquals(40, trayIconPixelSize(2.5))
        assertEquals(48, trayIconPixelSize(3.0))
        assertEquals(56, trayIconPixelSize(3.5))
        assertEquals(64, trayIconPixelSize(4.0))
        assertEquals(16, trayIconPixelSize(0.0), "invalid scale falls back to 100%")
        assertEquals(16, trayIconPixelSize(Double.NaN), "non-finite scale falls back to 100%")
        assertTrue(defaultScreenScale() > 0.0)
    }

    @Test
    fun bundledTrayAssetsExistAtExactSizesForBothTaskbarTones() {
        val required = listOf(16, 20, 24, 32, 48, 64)
        assertTrue(TRAY_ICON_BUNDLED_SIZES.containsAll(required))
        for (darkTaskbar in listOf(true, false)) {
            for (size in TRAY_ICON_BUNDLED_SIZES) {
                val resource = trayIconResourceName(size, darkTaskbar)
                assertNotNull(
                    AwtTrayController::class.java.classLoader?.getResource(resource),
                    "missing bundled tray resource: $resource",
                )
                val image = assertNotNull(loadTrayIconImage(size, darkTaskbar), "failed to load $resource") as BufferedImage
                assertEquals(size, image.width, "$resource width")
                assertEquals(size, image.height, "$resource height")
                assertEquals(0, image.getRGB(0, 0) ushr 24, "$resource corner must stay transparent")
            }
        }
        // Custom non-standard scaling still yields the exact requested pixel size (nearest bundled master + bicubic).
        val custom = assertNotNull(loadTrayIconImage(18, true)) as BufferedImage
        assertEquals(18, custom.width)
        assertEquals(18, custom.height)
        assertEquals(20, selectBundledTrayIconSize(18))
        assertEquals(64, selectBundledTrayIconSize(128))
    }

    @Test
    fun trayAssetsKeepStrongLightDarkContrastOnBothTaskbars() {
        for (size in listOf(16, 24, 32, 64)) {
            for (darkTaskbar in listOf(true, false)) {
                val image = assertNotNull(loadTrayIconImage(size, darkTaskbar)) as BufferedImage
                var opaque = 0
                var light = 0
                var dark = 0
                for (y in 0 until image.height) {
                    for (x in 0 until image.width) {
                        val argb = image.getRGB(x, y)
                        val alpha = argb ushr 24
                        if (alpha < 16) continue
                        opaque++
                        val r = (argb ushr 16) and 0xFF
                        val g = (argb ushr 8) and 0xFF
                        val b = argb and 0xFF
                        val luminance = (r * 299 + g * 587 + b * 114) / 1000
                        if (luminance >= 200) light++
                        if (luminance <= 60) dark++
                    }
                }
                assertTrue(opaque > size * size / 4, "tray icon $size is unexpectedly sparse")
                assertTrue(light >= size / 2, "missing light badge/play pixels in $size ($darkTaskbar)")
                assertTrue(dark >= size / 2, "missing dark badge/play pixels in $size ($darkTaskbar)")
            }
        }
    }

    @Test
    fun taskbarThemeValueAndResourceNamingAreExplicit() {
        assertEquals(true, systemTaskbarDarkFromValue(0))
        assertEquals(false, systemTaskbarDarkFromValue(1))
        assertNull(systemTaskbarDarkFromValue(null))
        assertEquals("tray/tray-on-dark-20.png", trayIconResourceName(20, darkTaskbar = true))
        assertEquals("tray/tray-on-light-20.png", trayIconResourceName(20, darkTaskbar = false))
    }

    @Test
    fun packagingIconsContainAllRequiredSizesAndMatchWizardCopy() {
        val root = repoRoot()
        val appIcon = root.resolve("packaging/windows/xmusic.ico")
        val wizardIcon = root.resolve("packaging/windows/wizard/assets/xmusic.ico")
        val appBytes = Files.readAllBytes(appIcon)
        val wizardBytes = Files.readAllBytes(wizardIcon)
        assertTrue(appBytes.contentEquals(wizardBytes), "installer and wizard icons must stay identical")

        fun readU16(offset: Int): Int = (appBytes[offset].toInt() and 0xFF) or ((appBytes[offset + 1].toInt() and 0xFF) shl 8)
        fun readU32(offset: Int): Int = (appBytes[offset].toInt() and 0xFF) or
            ((appBytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((appBytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((appBytes[offset + 3].toInt() and 0xFF) shl 24)
        fun readU32Be(offset: Int): Int = ((appBytes[offset].toInt() and 0xFF) shl 24) or
            ((appBytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((appBytes[offset + 2].toInt() and 0xFF) shl 8) or
            (appBytes[offset + 3].toInt() and 0xFF)

        assertEquals(0, readU16(0))
        assertEquals(1, readU16(2))
        val count = readU16(4)
        val sizes = HashSet<Int>()
        for (i in 0 until count) {
            val offset = 6 + i * 16
            val widthByte = appBytes[offset].toInt() and 0xFF
            val heightByte = appBytes[offset + 1].toInt() and 0xFF
            val size = if (widthByte == 0) 256 else widthByte
            assertEquals(size, if (heightByte == 0) 256 else heightByte, "ICO entry must be square")
            val bytes = readU32(offset + 8)
            val dataOffset = readU32(offset + 12)
            assertTrue(bytes >= 24 && dataOffset + bytes <= appBytes.size, "ICO entry bounds")
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
            assertTrue(
                appBytes.copyOfRange(dataOffset, dataOffset + 8).contentEquals(png),
                "ICO entry $size must be PNG-compressed",
            )
            val pngWidth = readU32Be(dataOffset + 16)
            val pngHeight = readU32Be(dataOffset + 20)
            assertEquals(size, pngWidth)
            assertEquals(size, pngHeight)
            sizes += size
        }
        for (required in listOf(16, 20, 24, 28, 32, 36, 40, 48, 56, 64, 96, 128, 256)) {
            assertTrue(required in sizes, "xmusic.ico missing ${required}px entry")
        }
    }
}
