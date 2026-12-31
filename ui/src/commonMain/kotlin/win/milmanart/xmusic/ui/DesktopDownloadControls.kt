package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.player.Downloads
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.SaveIssue
import win.milmanart.xmusic.tr

internal const val DESKTOP_DOWNLOAD_MIB: Long = 1_048_576L
internal const val DESKTOP_MIN_SMART_MIB: Int = 100
internal const val DESKTOP_MAX_SMART_MIB: Int = 10_240
internal const val DESKTOP_DEFAULT_SMART_MIB: Int = 500
internal val DESKTOP_SMART_PRESETS_MIB: List<Int> = listOf(500, 1024, 2048, 5120)

internal fun clampSmartTargetMiB(mib: Int): Int =
    mib.coerceIn(DESKTOP_MIN_SMART_MIB, DESKTOP_MAX_SMART_MIB)

internal fun smartTargetMiB(bytes: Long): Int =
    (bytes / DESKTOP_DOWNLOAD_MIB).coerceIn(
        DESKTOP_MIN_SMART_MIB.toLong(),
        DESKTOP_MAX_SMART_MIB.toLong(),
    ).toInt()

internal fun smartTargetBytes(mib: Int): Long = clampSmartTargetMiB(mib).toLong() * DESKTOP_DOWNLOAD_MIB

/** Binary storage units (MiB/GiB), never the streaming decimal MB/h unit. */
internal fun smartTargetLabel(mib: Int): String {
    val clamped = clampSmartTargetMiB(mib)
    return if (clamped % 1024 == 0) {
        tr("${clamped / 1024} ГиБ", "${clamped / 1024} GiB")
    } else {
        tr("$clamped МиБ", "$clamped MiB")
    }
}

internal fun folderCanClear(folder: DesktopFolderActions): Boolean =
    !folder.name.isNullOrBlank() || folder.status != FolderStatus.NONE

internal fun folderCanRescan(folder: DesktopFolderActions): Boolean =
    !folder.name.isNullOrBlank() &&
        folder.status != FolderStatus.NONE &&
        folder.status != FolderStatus.BLOCKED &&
        folder.status != FolderStatus.SCANNING

internal fun folderCanToggleFallback(folder: DesktopFolderActions): Boolean =
    !folder.name.isNullOrBlank() &&
        folder.status != FolderStatus.NONE &&
        folder.status != FolderStatus.BLOCKED

internal fun folderStatusLabel(status: FolderStatus): String = when (status) {
    FolderStatus.NONE -> tr("Папка не выбрана", "No folder selected")
    FolderStatus.SCANNING -> tr("Поиск файлов…", "Scanning…")
    FolderStatus.READY -> tr("Готово", "Ready")
    FolderStatus.PARTIAL -> tr("Поиск не завершён", "Scan incomplete")
    FolderStatus.UNAVAILABLE -> tr("Папка недоступна", "Folder unavailable")
    FolderStatus.BLOCKED -> tr("Папка заблокирована", "Folder blocked")
}

internal fun folderIssueLabel(issue: SaveIssue): String = when (issue) {
    SaveIssue.NO_MATCH -> tr("Файл не найден", "File not found")
    SaveIssue.AMBIGUOUS -> tr("Несколько совпадений", "Multiple matches")
    SaveIssue.UNSUPPORTED -> tr("Формат не поддерживается", "Unsupported format")
    SaveIssue.RUNTIME -> tr("Декодер недоступен", "Decoder unavailable")
    SaveIssue.INVALID -> tr("Файл повреждён или не подходит", "File is invalid")
    SaveIssue.SPACE -> tr("Недостаточно места", "Not enough space")
    SaveIssue.IO -> tr("Ошибка чтения или записи", "Read or write failed")
    SaveIssue.NETWORK -> tr("Ошибка сети", "Network error")
}

/** Longer-lived pending budget request so leaving/reopening Settings keeps reversal/supersession semantics. */
class DesktopDownloadBudgetState {
    var pendingRequestMib by mutableStateOf<Int?>(null)
}

/**
 * Desktop downloads settings: smart target in MiB/GiB (single commit on drag end) plus the music-folder section.
 * Rendered only when a desktop host supplies [DesktopUiBindings]; a null desktop keeps the legacy mobile card.
 */
@Composable
internal fun DesktopDownloadSettings(
    downloads: Downloads?,
    folder: DesktopFolderActions?,
    budgetState: DesktopDownloadBudgetState? = null,
) {
    if (downloads == null) {
        Card(tr("Сохранение песен", "Saved songs")) {
            StatusLine(tr("Загрузки недоступны на этом устройстве", "Downloads are unavailable on this device"))
        }
    } else {
        LaunchedEffect(downloads) { downloads.refreshStorage() }
        val offline = downloads.state.collectAsStateWithLifecycle().value
        val localBudget = remember(downloads) { DesktopDownloadBudgetState() }
        DesktopSmartDownloadsCard(downloads, offline, budgetState ?: localBudget)
    }
    if (folder != null) DesktopMusicFolderCard(folder)
}

@Composable
private fun DesktopSmartDownloadsCard(
    downloads: Downloads,
    offline: win.milmanart.xmusic.player.DownloadState,
    budgetState: DesktopDownloadBudgetState,
) {
    val x = LocalX.current
    val committedMib = smartTargetMiB(offline.maxBytes)
    var sliderMib by remember { mutableIntStateOf(committedMib) }
    var dragging by remember { mutableStateOf(false) }
    // Last request that has not yet reconciled with the authoritative store snapshot (delayed/rejected write).
    // It lives in [budgetState] so leaving/reopening the settings tab preserves reversal/supersession ordering.
    // The store snapshot is authoritative whenever the user is not dragging: delayed, rejected or superseded
    // writes always reconcile back to the committed value (and follow later external changes).
    LaunchedEffect(committedMib, dragging) {
        if (!dragging) sliderMib = committedMib
        val pending = budgetState.pendingRequestMib
        if (pending != null && smartTargetBytes(pending) == offline.maxBytes) budgetState.pendingRequestMib = null
    }
    fun commitTargetMiB(raw: Int) {
        val clamped = clampSmartTargetMiB(raw)
        val bytes = smartTargetBytes(clamped)
        val pending = budgetState.pendingRequestMib
        // Only a genuinely unchanged selection is a no-op; matching the still-committed value while a different
        // request is pending is a deliberate reversal and must supersede that pending write.
        val unchanged = bytes == offline.maxBytes && (pending == null || smartTargetBytes(pending) == bytes)
        if (unchanged) {
            if (!dragging) sliderMib = committedMib
            return
        }
        budgetState.pendingRequestMib = clamped
        Telemetry.log(
            "download_limit_set",
            source = "DOWNLOADS",
            payload = buildJsonObject {
                put("fromBytes", offline.maxBytes)
                put("toBytes", bytes)
            },
        )
        downloads.setMaxBytes(bytes)
    }
    val sliderColors = SliderDefaults.colors(
        thumbColor = x.primary,
        activeTrackColor = x.primary,
        inactiveTrackColor = x.surfaceContainerHigh,
        disabledThumbColor = x.outline,
        disabledActiveTrackColor = x.outline,
        disabledInactiveTrackColor = x.surfaceContainerHigh,
    )
    Card(tr("Сохранение песен", "Saved songs")) {
        SetRow(
            tr("Режим", "Mode"),
            tr(
                "Вручную — только выбранные вами треки. Умное — автоматически сохраняет любимые треки " +
                    "(4+ прослушивания за 30 дней; без прослушиваний за 30 дней удаляются автоматически) в пределах лимита.",
                "Manual — only tracks you save yourself. Smart — automatically keeps favourite tracks " +
                    "(4+ plays in 30 days; unplayed for 30 days are auto-removed) within the limit.",
            ),
        ) {
            Segment(listOf(false to tr("Вручную", "Manual"), true to tr("Умное", "Smart")), offline.smart) { on ->
                Telemetry.log(
                    "download_smart_toggle",
                    source = "DOWNLOADS",
                    label = if (on) "on" else "off",
                    payload = buildJsonObject {
                        put("from", offline.smart)
                        put("to", on)
                    },
                )
                downloads.smart(on)
            }
        }
        Spacer(Modifier.height(12.dp))
        SetRow(
            tr("Лимит умных загрузок", "Smart download limit"),
            tr(
                "Ручные загрузки ограничены только свободным местом на диске и никогда не удаляются умной очисткой.",
                "Manual downloads are limited only by free disk space and are never evicted by smart retention.",
            ),
        ) {
            Text(
                smartTargetLabel(sliderMib),
                style = t(14, FontWeight.SemiBold),
                modifier = Modifier.testTag("desktop-smart-target-value"),
            )
        }
        Spacer(Modifier.height(4.dp))
        Slider(
            value = sliderMib.toFloat(),
            onValueChange = { raw ->
                val next = clampSmartTargetMiB(raw.roundToInt())
                if (!dragging) dragging = true
                if (next != sliderMib) sliderMib = next
            },
            onValueChangeFinished = {
                dragging = false
                val requested = sliderMib
                commitTargetMiB(requested)
                // Reconcile to the authoritative store snapshot even if no key changes (rejected/write failure);
                // a synchronous or delayed acceptance will arrive as a new committedMib key change.
                sliderMib = committedMib
            },
            valueRange = DESKTOP_MIN_SMART_MIB.toFloat()..DESKTOP_MAX_SMART_MIB.toFloat(),
            steps = 0,
            colors = sliderColors,
            modifier = Modifier.fillMaxWidth().testTag("desktop-smart-target"),
        )
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(smartTargetLabel(DESKTOP_MIN_SMART_MIB), style = t(11, color = x.onSurfaceVariant))
            Text(smartTargetLabel(DESKTOP_MAX_SMART_MIB), style = t(11, color = x.onSurfaceVariant))
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DESKTOP_SMART_PRESETS_MIB.forEach { preset ->
                Btn(
                    smartTargetLabel(preset),
                    icon = null,
                    primary = smartTargetBytes(preset) == offline.maxBytes,
                    modifier = Modifier.testTag("smart-preset-$preset"),
                ) { commitTargetMiB(preset) }
            }
        }
        Spacer(Modifier.height(8.dp))
        val totalMb = offline.saved.sumOf { it.bytes } / DESKTOP_DOWNLOAD_MIB
        Text(
            tr(
                "Занято $totalMb МиБ · ${offline.saved.size} треков · свободно ${offline.availableBytes / DESKTOP_DOWNLOAD_MIB} МиБ",
                "$totalMb MiB used · ${offline.saved.size} tracks · ${offline.availableBytes / DESKTOP_DOWNLOAD_MIB} MiB free",
            ),
            style = t(12, color = x.onSurfaceVariant),
        )
        Text(
            tr(
                "Умные: ${offline.smartBytes / DESKTOP_DOWNLOAD_MIB} МиБ · Ручные: ${offline.manualBytes / DESKTOP_DOWNLOAD_MIB} МиБ " +
                    "(${offline.manualCount})",
                "Smart: ${offline.smartBytes / DESKTOP_DOWNLOAD_MIB} MiB · Manual: " +
                    "${offline.manualBytes / DESKTOP_DOWNLOAD_MIB} MiB (${offline.manualCount})",
            ),
            style = t(12, color = x.onSurfaceVariant),
        )
        Spacer(Modifier.height(8.dp))
        StatusLine(
            tr(
                "Треки сохраняются в памяти приложения и доступны без интернета. Ручные загрузки не удаляются автоматически.",
                "Tracks are saved inside app storage for offline playback. Manual downloads are never evicted automatically.",
            ),
        )
        offline.progress?.let { StatusLine(it) }
    }
}

@Composable
private fun DesktopMusicFolderCard(folder: DesktopFolderActions) {
    val x = LocalX.current
    val hasFolder = folderCanClear(folder)
    Card(tr("Папка музыки", "Music folder")) {
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(tr("Папка", "Folder"), style = t(12, color = x.onSurfaceVariant))
                Text(
                    folder.name ?: tr("Папка не выбрана", "No folder selected"),
                    style = t(15, FontWeight.SemiBold),
                    modifier = Modifier.testTag("desktop-folder-name"),
                )
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(tr("Статус", "Status"), style = t(12, color = x.onSurfaceVariant))
                Text(
                    folderStatusLabel(folder.status),
                    style = t(13, FontWeight.SemiBold),
                    modifier = Modifier.testTag("desktop-folder-status"),
                )
            }
        }
        when (folder.status) {
            FolderStatus.BLOCKED -> StatusLine(
                tr(
                    "Сохранённая настройка папки повреждена или недоступна. Выберите папку заново или отключите её.",
                    "The saved folder setting is corrupt or unavailable. Choose a folder again or disconnect it.",
                ),
            )
            FolderStatus.UNAVAILABLE -> StatusLine(
                tr(
                    "Папка недоступна: диск отключён или доступ запрещён. Уже сохранённые копии остаются доступны.",
                    "Folder is unavailable: the drive is unplugged or access was denied. Saved copies stay available.",
                ),
            )
            FolderStatus.PARTIAL -> StatusLine(
                tr(
                    "Поиск файлов не завершён: часть файлов пропущена. Можно повторить обновление.",
                    "Scan incomplete: some files were skipped. You can rescan.",
                ),
            )
            else -> Unit
        }
        if (folder.sessionOnly) {
            StatusLine(
                tr(
                    "Папка используется только в этом сеансе: сохранить настройку не удалось.",
                    "Folder is used for this session only: the setting could not be saved.",
                ),
            )
        } else {
            folder.notice?.takeIf { it.isNotBlank() }?.let { StatusLine(it) }
        }
        folder.issue?.let { issue ->
            StatusLine(tr("Последняя ошибка: ", "Last issue: ") + folderIssueLabel(issue))
        }
        Spacer(Modifier.height(8.dp))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Btn(
                if (hasFolder) tr("Сменить папку", "Change folder") else tr("Выбрать папку", "Choose folder"),
                icon = null,
                primary = !hasFolder,
                modifier = Modifier.testTag("desktop-folder-choose"),
            ) { folder.choose() }
            Btn(
                tr("Отключить папку", "Disconnect folder"),
                icon = null,
                primary = false,
                enabled = hasFolder,
                modifier = Modifier.testTag("desktop-folder-clear"),
            ) { folder.clear() }
            Btn(
                tr("Обновить", "Rescan"),
                icon = null,
                primary = false,
                enabled = folderCanRescan(folder),
                modifier = Modifier.testTag("desktop-folder-rescan"),
            ) { folder.rescan() }
        }
        if (folderCanToggleFallback(folder)) {
            Spacer(Modifier.height(8.dp))
            SetRow(
                tr(
                    "Скачивать из сети, если в папке нет подходящего файла",
                    "Download from the network if no suitable file is found",
                ),
                tr(
                    "Только по вашему явному согласию; при отключённом диске и ошибках доступа сеть не используется.",
                    "Only with your explicit consent; unavailable drives and access errors never use the network.",
                ),
            ) {
                val requestedFallback = folder.networkFallbackRequested || folder.networkFallback
                Segment(
                    listOf(false to tr("Выкл", "Off"), true to tr("Вкл", "On")),
                    requestedFallback,
                ) { on ->
                    // Forward every explicit selection to the ordered command owner. Filtering against the last
                    // composed state drops a rapid Off click made before an earlier On recomposes.
                    folder.setNetworkFallback(on)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        StatusLine(
            tr(
                "Файлы в папке копируются в хранилище приложения; оригиналы не изменяются.",
                "Files in the folder are copied into app storage; originals are never modified.",
            ),
        )
    }
}
