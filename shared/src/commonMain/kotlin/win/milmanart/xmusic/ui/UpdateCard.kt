package win.milmanart.xmusic.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.update.State
import win.milmanart.xmusic.update.UpdateUi

/**
 * `.update.card`: the update waits (AVAILABLE / ERROR), is downloading (thin bar + percent) or installing.
 * Like the desktop's button, it is shown only while an update is in play — the caller hides it on IDLE.
 */
@Composable
fun UpdateCard(u: UpdateUi, onInstall: () -> Unit) {
    val x = LocalX.current
    Column(
        Modifier.fillMaxWidth().padding(bottom = 16.dp).glass(RoundedCornerShape(20.dp)).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            if (u.version.isNotEmpty()) tr("Доступна версия ${u.version}", "Version ${u.version} is available")
            else tr("Обновление xMusic", "xMusic update"),
            style = t(18, FontWeight.SemiBold),
        )
        // The release notes in the app's language only: no English notes means none in an English UI (no mixing).
        val notes = if (Lang.isRu) u.notes else u.notesEn
        if (notes.isNotBlank()) {
            Text(notes, style = t(14, color = x.onSurfaceVariant), maxLines = 6, overflow = TextOverflow.Ellipsis)
        }
        when (u.state) {
            State.DOWNLOADING -> {
                // `.bar`: thin track, primary fill.
                Box(
                    Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(999.dp)).background(x.surfaceContainerHigh),
                ) {
                    Box(
                        Modifier.fillMaxWidth(u.progress.coerceIn(0f, 1f)).height(6.dp)
                            .clip(RoundedCornerShape(999.dp)).background(x.primary),
                    )
                }
                Text(
                    tr(
                        "Загрузка… ${(u.progress.coerceIn(0f, 1f) * 100).toInt()} %",
                        "Downloading… ${(u.progress.coerceIn(0f, 1f) * 100).toInt()} %",
                    ),
                    style = t(13, color = x.onSurfaceVariant),
                )
            }
            State.INSTALLING -> Text(tr("Подготовка установки…", "Preparing install…"), style = t(13, color = x.onSurfaceVariant))
            State.PERMISSION -> {
                Text(u.error ?: tr(
                    "Разреши xMusic устанавливать обновления в настройках Android.",
                    "Allow xMusic to install updates in Android settings.",
                ), style = t(13, color = x.onSurfaceVariant))
                Btn(tr("Разрешить установку", "Allow install"), null, primary = true) { onInstall() }
            }
            State.CONFIRMATION -> {
                if (u.error != null) Text(u.error, style = t(13, color = x.err))
                Btn(tr("Подтвердить установку", "Confirm install"), null, primary = true) { onInstall() }
            }
            else -> {
                if (u.error != null) Text(u.error, style = t(13, color = x.err))
                Btn(tr("Обновить до ${u.version}", "Update to ${u.version}"), null, primary = true) { onInstall() }
            }
        }
    }
}

/** Nothing at all while idle; the card rises in on the lively spring when an update appears, and leaves quietly. */
@Composable
fun UpdateBanner(u: UpdateUi, onInstall: () -> Unit) {
    AnimatedVisibility(
        visible = u.state != State.IDLE,
        enter = fadeIn(lively()) + expandVertically(lively()),
        exit = fadeOut(tween(180)) + shrinkVertically(tween(180)),
    ) { UpdateCard(u, onInstall) }
}
