package win.milmanart.xmusic.ui

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import org.jetbrains.compose.resources.Font
import win.milmanart.xmusic.res.Res
import win.milmanart.xmusic.res.onest_bold
import win.milmanart.xmusic.res.onest_medium
import win.milmanart.xmusic.res.onest_regular
import win.milmanart.xmusic.res.onest_semibold

/** The desktop's design tokens, one to one (xmusic/ui/app.css :root and :root.dark). Monochrome; red only for errors. */
@Immutable
data class XColors(
    val dark: Boolean,
    val bg: Color,
    val surface: Color,
    val surfaceContainer: Color,
    val surfaceContainerHigh: Color,
    val onSurface: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val outlineVariant: Color,
    val primary: Color,
    val onPrimary: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val err: Color,
    val errContainer: Color,
    val glassFill: Color,
    val glassFillStrong: Color,
    val glassFillSoft: Color,
    val glassEdge: Color,
    val glassRim: Color,
    val tonalFill: Color,
)

private fun rgba(r: Int, g: Int, b: Int, a: Float) = Color(r, g, b, (a * 255 + 0.5f).toInt())

val LightX = XColors(
    dark = false,
    bg = Color(0xFFEEEEEE), surface = Color(0xFFFFFFFF),
    surfaceContainer = rgba(0, 0, 0, .05f), surfaceContainerHigh = rgba(0, 0, 0, .085f),
    onSurface = Color(0xFF161616), onSurfaceVariant = Color(0xFF4D4D4D), outline = Color(0xFF7A7A7A),
    outlineVariant = Color(0xFFC9C9C9), primary = Color(0xFF161616), onPrimary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDCDCDC), onSecondaryContainer = Color(0xFF161616),
    err = Color(0xFFB3261E), errContainer = Color(0xFFF9DEDC),
    glassFill = rgba(255, 255, 255, .72f), glassFillStrong = Color(0xFFFFFFFF), glassFillSoft = rgba(255, 255, 255, .52f),
    glassEdge = rgba(255, 255, 255, .60f), glassRim = rgba(255, 255, 255, .25f), tonalFill = rgba(220, 220, 220, .85f),
)

val DarkX = XColors(
    dark = true,
    bg = Color(0xFF0B0B0B), surface = Color(0xFF1A1A1A),
    surfaceContainer = rgba(255, 255, 255, .05f), surfaceContainerHigh = rgba(255, 255, 255, .09f),
    onSurface = Color(0xFFEDEDED), onSurfaceVariant = Color(0xFFB3B3B3), outline = Color(0xFF8C8C8C),
    outlineVariant = Color(0xFF3A3A3A), primary = Color(0xFFEDEDED), onPrimary = Color(0xFF111111),
    secondaryContainer = Color(0xFF333333), onSecondaryContainer = Color(0xFFEDEDED),
    err = Color(0xFFF2B8B5), errContainer = rgba(140, 29, 24, .78f),
    glassFill = rgba(30, 30, 30, .66f), glassFillStrong = Color(0xFF222222), glassFillSoft = rgba(24, 24, 24, .48f),
    glassEdge = rgba(255, 255, 255, .07f), glassRim = rgba(255, 255, 255, .05f), tonalFill = rgba(58, 58, 58, .66f),
)

val LocalX = staticCompositionLocalOf { DarkX }
val LocalFont = staticCompositionLocalOf<FontFamily> { FontFamily.Default }

/** The desktop's springs: --spring-lively (bouncy, 560 ms) and --spring-soft (520 ms). */
fun <T> lively() = spring<T>(dampingRatio = 0.55f, stiffness = 420f)
fun <T> soft() = spring<T>(dampingRatio = 0.85f, stiffness = Spring.StiffnessMediumLow)

@Composable
fun onest(): FontFamily = FontFamily(
    Font(Res.font.onest_regular, FontWeight.Normal),
    Font(Res.font.onest_medium, FontWeight.Medium),
    Font(Res.font.onest_semibold, FontWeight.SemiBold),
    Font(Res.font.onest_bold, FontWeight.Bold),
)

/** Body text of the desktop: Onest 14/1.45. */
@Composable
fun t(size: Int = 14, weight: FontWeight = FontWeight.Normal, color: Color = LocalX.current.onSurface, spacing: Float = 0f) =
    TextStyle(fontFamily = LocalFont.current, fontSize = size.sp, fontWeight = weight, color = color,
        lineHeight = (size * 1.45f).sp, letterSpacing = (size * spacing).sp)

/** Material3 typography wired to Onest so DropdownMenu, Dialog and other M3 surfaces match xMusic. */
fun xTypography(font: FontFamily): Typography {
    val base = Typography()
    return base.copy(
        displayLarge = base.displayLarge.copy(fontFamily = font),
        displayMedium = base.displayMedium.copy(fontFamily = font),
        displaySmall = base.displaySmall.copy(fontFamily = font),
        headlineLarge = base.headlineLarge.copy(fontFamily = font),
        headlineMedium = base.headlineMedium.copy(fontFamily = font),
        headlineSmall = base.headlineSmall.copy(fontFamily = font),
        titleLarge = base.titleLarge.copy(fontFamily = font),
        titleMedium = base.titleMedium.copy(fontFamily = font),
        titleSmall = base.titleSmall.copy(fontFamily = font),
        bodyLarge = base.bodyLarge.copy(fontFamily = font),
        bodyMedium = base.bodyMedium.copy(fontFamily = font),
        bodySmall = base.bodySmall.copy(fontFamily = font),
        labelLarge = base.labelLarge.copy(fontFamily = font),
        labelMedium = base.labelMedium.copy(fontFamily = font),
        labelSmall = base.labelSmall.copy(fontFamily = font),
    )
}

/** theme: "system" | "light" | "dark" (Settings → Тема, as on the PC). */
@Composable
fun XTheme(theme: String, content: @Composable () -> Unit) {
    val dark = when (theme) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }
    val x = if (dark) DarkX else LightX
    val font = onest()
    val scheme = if (dark) darkColorScheme(primary = x.primary, onPrimary = x.onPrimary, background = x.bg, surface = x.surface,
        onSurface = x.onSurface, error = x.err)
    else lightColorScheme(primary = x.primary, onPrimary = x.onPrimary, background = x.bg, surface = x.surface,
        onSurface = x.onSurface, error = x.err)
    CompositionLocalProvider(LocalX provides x, LocalFont provides font) {
        MaterialTheme(colorScheme = scheme, typography = xTypography(font), content = content)
    }
}
