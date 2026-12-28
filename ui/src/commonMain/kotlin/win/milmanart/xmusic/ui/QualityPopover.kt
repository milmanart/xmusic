package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.displayCodec
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.tr

/** Mode label shared by the desktop quality popover. */
internal fun qualityModeLabel(quality: Quality): String = when (quality) {
    Quality.AUTO -> tr("Авто", "Auto")
    Quality.HIGH -> tr("Высокое", "High")
    Quality.LOW -> tr("Экономия", "Data saver")
}

/** Exact desktop HIGH promise: Opus first, AAC only as fallback (never 141 over 251). */
internal fun desktopHighDescription(): String = tr("Лучший доступный Opus, иначе AAC", "Best available Opus, then AAC")

/** Description of the selected mode in desktop sound settings; legacy strings stay for desktop == null. */
internal fun desktopQualityInfo(quality: Quality): String = when (quality) {
    Quality.AUTO -> tr(
        "Подстраивается под интернет: на быстром — максимум, при медленном или затыках — легче, чтобы не прерывалось.",
        "Adapts to your connection: maximum on fast internet, lighter on slow or stuttering links so playback keeps going.",
    )
    Quality.HIGH -> desktopHighDescription()
    Quality.LOW -> tr(
        "Экономит трафик. В режиме фокуса звук из такого потока заметно проще.",
        "Saves data. In Focus mode this stream sounds noticeably simpler.",
    )
}

/** Available formats + notice supplied by the desktop host (already localized, trimmed and deduped). */
internal data class DesktopFormatCopy(val formats: List<String>, val notice: String?)

internal fun desktopFormatCopy(bindings: DesktopUiBindings?): DesktopFormatCopy? {
    bindings ?: return null
    val formats = bindings.formats.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    val notice = bindings.formatNotice?.trim()?.takeIf { it.isNotEmpty() }
    return if (formats.isEmpty() && notice == null) null else DesktopFormatCopy(formats, notice)
}

internal fun formatSampleRateLabel(hz: Int): String? {
    if (hz <= 0) return null
    val totalTenths = (hz + 50) / 100
    val whole = totalTenths / 10
    val frac = totalTenths % 10
    val number = if (frac == 0) "$whole" else "$whole${if (Lang.isRu) ',' else '.'}$frac"
    return if (Lang.isRu) "$number кГц" else "$number kHz"
}

internal fun formatSummaryText(format: AudioFormat): String = buildList {
    add(format.displayCodec)
    if (format.kbps > 0) add(if (Lang.isRu) "${format.kbps} кбит/с" else "${format.kbps} kbps")
    formatSampleRateLabel(format.sampleRateHz)?.let(::add)
}.joinToString(" · ")

internal fun formatUsageText(format: AudioFormat): String? =
    format.mbHour?.let { if (Lang.isRu) "≈ $it МБ/ч" else "≈ $it MB/h" }

internal fun accountEvidenceText(account: DesktopAccountUi): String = when {
    !account.signedIn -> tr("Вход не выполнен", "Signed out")
    account.premium == true -> tr("Premium подтверждён", "Premium confirmed")
    account.premium == false -> tr("Форматы Premium не найдены", "No Premium formats found")
    else -> tr("Premium не проверен", "Premium unknown")
}

/**
 * Stream-quality badge. Mobile/legacy hosts and loading/sign-in states keep the passive [QualityBadge];
 * desktop hosts get a focusable anchored menu observing the same live quality binding as Settings.
 */
@Composable
internal fun PlaybackQualityBadge(ui: PlayerUi, surface: String) {
    val x = LocalX.current
    val desktop = LocalDesktopPlaybackUi.current
    val details = ui.details
    val label = ui.badge ?: details?.let { d ->
        if (d.remote) null else formatSummaryText(d.actual)
    }
    if (label == null) return
    val passive = desktop == null || ui.load != Load.Idle
    if (passive) {
        QualityBadge(label, ui.premium)
        return
    }
    val bindings = desktop.bindings
    val density = LocalDensity.current
    val windowSize = LocalWindowInfo.current.containerSize
    val windowW = with(density) { windowSize.width.toDp() }
    val windowH = with(density) { windowSize.height.toDp() }
    val menuWidth = if (windowW > 0.dp) (windowW - 24.dp).coerceIn(220.dp, 300.dp) else 280.dp
    val menuMaxHeight = if (windowH > 0.dp) (windowH - 32.dp).coerceIn(180.dp, 460.dp) else 420.dp
    var expanded by remember(
        ui.current?.videoId,
        ui.index,
        bindings.account.sessionGeneration,
        ui.queueContext,
        ui.remoteDevice,
        details?.offline,
        details?.remote,
        surface,
        ui.load,
    ) { mutableStateOf(false) }
    Box {
        Box(
            Modifier.heightIn(min = 24.dp).widthIn(min = 28.dp)
                .clip(RoundedCornerShape(8.dp))
                .onPreviewKeyEvent { event ->
                    when {
                        event.type == KeyEventType.KeyDown &&
                            (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar) -> {
                            expanded = !expanded
                            true
                        }
                        event.type == KeyEventType.KeyUp &&
                            (event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Spacebar) -> true
                        event.type == KeyEventType.KeyDown && event.key == Key.Escape && expanded -> {
                            expanded = false
                            true
                        }
                        else -> false
                    }
                }
                .pressable(.94f, focusShape = RoundedCornerShape(8.dp), hoverHighlight = false) {
                    expanded = !expanded
                }
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = tr("Качество звука", "Audio quality")
                }
                .testTag("quality-badge"),
            contentAlignment = Alignment.Center,
        ) {
            QualityBadge(label, ui.premium)
        }
        if (expanded) {
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                containerColor = x.glassFillStrong,
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    Modifier.width(menuWidth).heightIn(max = menuMaxHeight).verticalScroll(rememberScrollState())
                        .onPreviewKeyEvent { event ->
                            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                                expanded = false
                                true
                            } else false
                        }
                        .testTag("quality-menu")
                        .padding(vertical = 4.dp),
                    verticalArrangement = Arrangement.spacedBy(1.dp),
                ) {
                    Text(
                        tr("Качество звука", "Audio quality"),
                        style = t(12, FontWeight.SemiBold, x.onSurfaceVariant, spacing = .04f),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    )
                    val current = details
                    if (current != null) {
                        val actual = current.actual
                        val streamPremium = actual.premium || (!current.offline && ui.premium)
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("quality-now"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                tr("Сейчас", "Playing"),
                                style = t(12, FontWeight.SemiBold, x.onSurfaceVariant),
                                modifier = Modifier.widthIn(min = 52.dp),
                            )
                            Text(
                                formatSummaryText(actual),
                                style = t(13, FontWeight.Medium, x.onSurface),
                                modifier = Modifier.weight(1f),
                            )
                            if (streamPremium) {
                                Text(
                                    "Premium",
                                    style = t(11, FontWeight.SemiBold, x.onSurfaceVariant),
                                    modifier = Modifier.testTag("quality-stream-premium"),
                                )
                            }
                        }
                        if (!current.offline) {
                            formatUsageText(actual)?.let { usage ->
                                Text(
                                    usage,
                                    style = t(12, color = x.onSurfaceVariant),
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 1.dp).testTag("quality-usage"),
                                )
                            }
                        }
                        if (!current.offline && !current.remote) {
                            current.best?.let { best ->
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("quality-best"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Text(
                                        tr("Лучшее из найденного", "Best found"),
                                        style = t(12, FontWeight.SemiBold, x.onSurfaceVariant),
                                        modifier = Modifier.widthIn(min = 52.dp),
                                    )
                                    Text(
                                        formatSummaryText(best),
                                        style = t(13, FontWeight.Medium, x.onSurface),
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (best.premium) {
                                        Text(
                                            "Premium",
                                            style = t(11, FontWeight.SemiBold, x.onSurfaceVariant),
                                        )
                                    }
                                }
                            }
                        }
                        if (current.offline) {
                            Text(
                                tr("Скачано", "Downloaded"),
                                style = t(12, FontWeight.Medium, x.onSurfaceVariant),
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp).testTag("quality-offline-note"),
                            )
                        }
                        if (current.remote) {
                            Text(
                                tr("На другом устройстве", "Playing on another device"),
                                style = t(12, FontWeight.Medium, x.onSurfaceVariant),
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp).testTag("quality-remote-note"),
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp).testTag("quality-account"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            tr("Аккаунт", "Account"),
                            style = t(12, FontWeight.SemiBold, x.onSurfaceVariant),
                            modifier = Modifier.widthIn(min = 52.dp),
                        )
                        Text(
                            accountEvidenceText(bindings.account),
                            style = t(12, color = x.onSurfaceVariant),
                            modifier = Modifier.weight(1f),
                        )
                    }
                    desktopFormatCopy(bindings)?.let { copy ->
                        if (copy.notice != null) {
                            Text(
                                copy.notice,
                                style = t(12, color = x.onSurfaceVariant),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp)
                                    .testTag("quality-format-notice"),
                            )
                        }
                        if (copy.formats.isNotEmpty()) {
                            FlowRow(
                                Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp)
                                    .testTag("quality-formats"),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(
                                    tr("Доступные форматы:", "Available formats:"),
                                    style = t(12, FontWeight.SemiBold, x.onSurfaceVariant),
                                )
                                copy.formats.forEach { format ->
                                    Text(
                                        format,
                                        style = t(12, color = x.onSurfaceVariant),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).height(1.dp)
                        .background(x.outlineVariant.copy(alpha = .45f)))
                    for (mode in listOf(Quality.AUTO, Quality.HIGH, Quality.LOW)) {
                        val selected = bindings.quality == mode
                        Column(
                            Modifier.fillMaxWidth()
                                .selectable(
                                    selected = selected,
                                    role = Role.RadioButton,
                                    onClick = {
                                        expanded = false
                                        if (mode != bindings.quality) bindings.onQualityChange(mode)
                                    },
                                )
                                .testTag("quality-mode-${mode.name}")
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(
                                    qualityModeLabel(mode),
                                    style = t(13, if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                        if (selected) x.primary else x.onSurface),
                                    modifier = Modifier.weight(1f),
                                )
                                if (selected) {
                                    Text("✓", style = t(13, FontWeight.SemiBold, x.primary))
                                }
                            }
                            if (mode == Quality.HIGH) {
                                Text(
                                    desktopHighDescription(),
                                    style = t(11, color = x.onSurfaceVariant),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.testTag("quality-mode-high-description"),
                                )
                            }
                        }
                    }
                    if (details?.offline == true) {
                        Text(
                            tr("Качество изменится для новых потоков", "Quality applies to new streams"),
                            style = t(11, color = x.onSurfaceVariant),
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp).testTag("quality-offline-mode-note"),
                        )
                    }
                    Box(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp).height(1.dp)
                        .background(x.outlineVariant.copy(alpha = .45f)))
                    Row(
                        Modifier.fillMaxWidth()
                            .pressable(.98f, focusShape = RoundedCornerShape(10.dp)) {
                                expanded = false
                                desktop.openSound()
                            }
                            .semantics { role = Role.Button }
                            .testTag("quality-open-settings")
                            .padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(XIcons.Settings, null, Modifier.size(18.dp), tint = x.onSurface)
                        Text(tr("Настройки звука", "Sound settings"), style = t(13, FontWeight.Medium, x.onSurface))
                    }
                }
            }
        }
    }
}
