package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.tr

/**
 * Left navigation rail of the medium and expanded layouts: the same four destinations as the phone's bottom
 * [Rail], with the same icons and glass style, laid out vertically. It uses the flat `.glass()` treatment (no Haze
 * blur): the rail sits on a solid window background, a live blur behind it would only cost frames on resize.
 *
 * [active] is the rail's logical page: when the user is on an artist/album page (COLLECTION) the caller passes the
 * origin tab, so HOME/SEARCH/LIBRARY/SETTINGS stays highlighted.
 */
@Composable
fun SideNavigationRail(
    active: Page,
    onGo: (Page) -> Unit,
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
    Box(
        modifier.width(WindowLayoutSpec.sideRailWidth).fillMaxHeight()
            .padding(start = 10.dp, top = 12.dp, bottom = 12.dp),
    ) {
        Column(
            Modifier.fillMaxHeight().glass(RoundedCornerShape(28.dp), x.glassFill).testTag("side-rail")
                .padding(horizontal = 6.dp, vertical = 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for ((page, iconLabel) in items) {
                val (icon, label) = iconLabel
                val on = page == active
                Column(
                    Modifier.fillMaxWidth().height(58.dp).clip(RoundedCornerShape(20.dp))
                        .background(if (on) x.secondaryContainer else Color.Transparent)
                        .pressable(.94f, enabled = enabled) { onGo(page) }
                        .semantics {
                            selected = on
                            role = Role.Tab
                            contentDescription = label
                        }
                        .testTag("side-nav-${page.name}"),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Icon(
                        icon, null, Modifier.size(24.dp),
                        tint = if (on) x.onSecondaryContainer else x.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        label,
                        style = t(10, FontWeight.SemiBold, if (on) x.onSecondaryContainer else x.onSurfaceVariant),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}
