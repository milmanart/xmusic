package win.milmanart.xmusic.desktop

import java.awt.AlphaComposite
import java.awt.GraphicsEnvironment
import java.awt.Image
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import javax.imageio.ImageIO
import kotlin.math.roundToInt

/**
 * Windows notification-area icon sizing and asset selection.
 *
 * AWT's Windows tray peer (`sun.awt.windows.WTrayIconPeer`) always renders the tray icon into a logical 16 dp
 * bitmap sized by the primary screen's default transform: `round(16 * scale)` physical pixels (16/20/24/28/32...
 * for 100/125/150/175/200% DPI). `SystemTray.getTrayIconSize()` reports only the logical 16x16 constant and
 * `TrayIcon.isImageAutoSize` then scales whatever image we hand it into that DPI-sized buffer. Supplying a
 * pre-rendered exact-pixel ARGB asset for the target size makes that draw 1:1 instead of blurring a 16 px bitmap
 * up at 125/150/200% scaling. The controller also polls for DPI/taskbar-theme changes and replaces the image.
 */
internal const val TRAY_ICON_BASE_PIXELS = 16

/** Pre-rendered exact pixel sizes for Windows 100%..400% scaling (20=125%, 24=150%, 32=200%, 64=400%). */
internal val TRAY_ICON_BUNDLED_SIZES: List<Int> = listOf(16, 20, 24, 28, 32, 36, 40, 48, 56, 64)

/** Mirrors `WTrayIconPeer` + `Region.clipScale(16, scale)` so the peer buffer and our asset agree exactly. */
internal fun trayIconPixelSize(scale: Double): Int {
    val safeScale = if (scale.isFinite() && scale > 0.0) scale else 1.0
    return (TRAY_ICON_BASE_PIXELS * safeScale).roundToInt().coerceIn(TRAY_ICON_BASE_PIXELS, 256)
}

/** Primary screen DPI scale as AWT sees it (same transform `WTrayIconPeer` uses); 1.0 if headless/unavailable. */
internal fun defaultScreenScale(): Double = runCatching {
    if (GraphicsEnvironment.isHeadless()) return@runCatching 1.0
    val transform = GraphicsEnvironment.getLocalGraphicsEnvironment()
        .defaultScreenDevice.defaultConfiguration.defaultTransform
    if (transform.scaleX.isFinite() && transform.scaleX > 0.0) transform.scaleX else 1.0
}.getOrDefault(1.0)

/** Parses the Windows `SystemUsesLightTheme` DWORD: taskbar is dark when the value is 0. */
internal fun systemTaskbarDarkFromValue(systemUsesLightTheme: Int?): Boolean? =
    systemUsesLightTheme?.let { it == 0 }

/** `tray-on-dark-*` = cream badge for a dark taskbar; `tray-on-light-*` = graphite badge for a light taskbar. */
internal fun trayIconResourceName(pixelSize: Int, darkTaskbar: Boolean): String =
    "tray/tray-on-${if (darkTaskbar) "dark" else "light"}-$pixelSize.png"

/** Selects the nearest bundled asset at or above the requested size; the loader then scales only for rare custom DPI. */
internal fun selectBundledTrayIconSize(requestedSize: Int, available: List<Int> = TRAY_ICON_BUNDLED_SIZES): Int {
    val target = requestedSize.coerceIn(TRAY_ICON_BASE_PIXELS, 256)
    return available.firstOrNull { it >= target } ?: available.last()
}

/**
 * Loads the pre-rendered tray icon for [pixelSize] and [darkTaskbar], normalized to an exact-size
 * `TYPE_INT_ARGB` bitmap. Standard Windows DPI sizes come straight from the bundled PNGs (1:1 copy, no
 * resampling); unusual custom scales fall back to a high-quality bicubic render at the exact target size.
 */
internal fun loadTrayIconImage(pixelSize: Int, darkTaskbar: Boolean): Image? = runCatching {
    val targetSize = pixelSize.coerceIn(TRAY_ICON_BASE_PIXELS, 256)
    val assetSize = selectBundledTrayIconSize(targetSize)
    val stream = AwtTrayController::class.java.classLoader
        ?.getResourceAsStream(trayIconResourceName(assetSize, darkTaskbar)) ?: return null
    val source = stream.use { ImageIO.read(it) } ?: return null
    val output = BufferedImage(targetSize, targetSize, BufferedImage.TYPE_INT_ARGB)
    val graphics = output.createGraphics()
    try {
        graphics.composite = AlphaComposite.Src
        if (source.width == targetSize && source.height == targetSize) {
            graphics.drawImage(source, 0, 0, null)
        } else {
            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            graphics.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            graphics.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            graphics.setRenderingHint(
                RenderingHints.KEY_ALPHA_INTERPOLATION,
                RenderingHints.VALUE_ALPHA_INTERPOLATION_QUALITY,
            )
            graphics.drawImage(source, 0, 0, targetSize, targetSize, null)
        }
    } finally {
        graphics.dispose()
    }
    output
}.getOrNull()
