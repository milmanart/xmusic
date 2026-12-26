package win.milmanart.xmusic.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import win.milmanart.xmusic.tr

/**
 * Left navigation rail of the medium and expanded layouts:
 * - At >= 1120 dp ([wide] = true): 208 dp labelled sidebar with the `xMusic` brand mark and 14 sp labels.
 * - At 600..1119 dp ([wide] = false): 76 dp compact rail with the `x` mark and clean icons (no clipped text).
 *
 * Uses flat `.glass(..., x.glassFillSoft)` with a spring-animated vertical `rail-drop` pill behind the active
 * destination, matching the desktop `.rail.glass.soft` design language.
 */
@Composable
fun SideNavigationRail(
    active: Page,
    onGo: (Page) -> Unit,
    wide: Boolean = false,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val x = LocalX.current
    val items = listOf(
        Page.HOME to (XIcons.Home to tr("Главная", "Home")),
        Page.SEARCH to (XIcons.Search to tr("Поиск", "Search")),
        Page.LIBRARY to (XIcons.Library to tr("Библиотека", "Library")),
        Page.SETTINGS to (XIcons.Settings to tr("Настройки", "Settings")),
    )
    val railWidth by animateDpAsState(
        if (wide) WindowLayoutSpec.sideRailWideWidth else WindowLayoutSpec.sideRailWidth,
        soft(),
    )
    val itemHeight = if (wide) 46.dp else 48.dp
    val itemGap = 6.dp
    val step = itemHeight + itemGap
    val idx = items.indexOfFirst { it.first == active }.coerceAtLeast(0)
    val itemShape = RoundedCornerShape(16.dp)

    val lead = remember { spring<Dp>(dampingRatio = .8f, stiffness = 900f) }
    val trail = remember { spring<Dp>(dampingRatio = .75f, stiffness = 260f) }
    val pillTop = remember { Animatable(step * idx, Dp.VectorConverter) }
    val pillBottom = remember { Animatable(step * idx + itemHeight, Dp.VectorConverter) }

    LaunchedEffect(idx, itemHeight) {
        val t = step * idx
        val b = t + itemHeight
        val downward = t >= pillTop.value
        launch { pillTop.animateTo(t, if (downward) trail else lead) }
        launch { pillBottom.animateTo(b, if (downward) lead else trail) }
    }

    Box(
        modifier.width(railWidth).fillMaxHeight()
            .padding(start = 10.dp, top = 12.dp, bottom = 12.dp),
    ) {
        Column(
            Modifier.fillMaxHeight().fillMaxWidth()
                .glass(RoundedCornerShape(24.dp), x.glassFillSoft)
                .testTag("side-rail")
                .padding(horizontal = if (wide) 10.dp else 8.dp, vertical = 12.dp),
            horizontalAlignment = if (wide) Alignment.Start else Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.fillMaxWidth().height(36.dp)
                    .padding(horizontal = if (wide) 10.dp else 0.dp)
                    .testTag("side-rail-brand"),
                contentAlignment = if (wide) Alignment.CenterStart else Alignment.Center,
            ) {
                AnimatedContent(
                    targetState = wide,
                    transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(120)) },
                    label = "rail-brand",
                ) { isWide ->
                    Text(
                        if (isWide) "xMusic" else "x",
                        style = t(if (isWide) 19 else 21, FontWeight.Bold, x.onSurface, spacing = -.03f),
                        maxLines = 1,
                    )
                }
            }
            Spacer(Modifier.height(10.dp))

            Box(Modifier.fillMaxWidth()) {
                Box(
                    Modifier
                        .offset(y = pillTop.value)
                        .fillMaxWidth()
                        .height((pillBottom.value - pillTop.value).coerceAtLeast(itemHeight))
                        .clip(itemShape)
                        .background(x.secondaryContainer),
                )
                Column(
                    Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(itemGap),
                ) {
                    for ((page, iconLabel) in items) {
                        val (icon, label) = iconLabel
                        val on = page == active
                        val tint = if (on) x.onSecondaryContainer else x.onSurfaceVariant
                        val navModifier = Modifier
                            .fillMaxWidth()
                            .height(itemHeight)
                            .clip(itemShape)
                            .pressable(.96f, enabled = enabled, focusShape = itemShape, hoverHighlight = !on) { onGo(page) }
                            .semantics {
                                selected = on
                                role = Role.Tab
                                contentDescription = label
                            }
                            .testTag("side-nav-${page.name}")

                        if (wide) {
                            Row(
                                navModifier.padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Icon(icon, null, Modifier.size(22.dp), tint = tint)
                                Text(
                                    label,
                                    style = t(14, if (on) FontWeight.SemiBold else FontWeight.Medium, tint),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        } else {
                            Box(navModifier, contentAlignment = Alignment.Center) {
                                Icon(icon, null, Modifier.size(24.dp), tint = tint)
                            }
                        }
                    }
                }
            }
        }
    }
}
