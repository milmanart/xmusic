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
        Text(if (u.version.isNotEmpty()) "Доступна версия ${u.version}" else "Обновление xMusic",
            style = t(18, FontWeight.SemiBold))
        if (u.notes.isNotBlank()) {
            Text(u.notes, style = t(14, color = x.onSurfaceVariant), maxLines = 6, overflow = TextOverflow.Ellipsis)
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
                Text("Загрузка… ${(u.progress.coerceIn(0f, 1f) * 100).toInt()} %",
                    style = t(13, color = x.onSurfaceVariant))
            }
            State.INSTALLING -> Text("Подготовка установки…", style = t(13, color = x.onSurfaceVariant))
            State.PERMISSION -> {
                Text(u.error ?: "Разреши xMusic устанавливать обновления в настройках Android.",
                    style = t(13, color = x.onSurfaceVariant))
                Btn("Разрешить установку", null, primary = true) { onInstall() }
            }
            State.CONFIRMATION -> {
                if (u.error != null) Text(u.error, style = t(13, color = x.err))
                Btn("Подтвердить установку", null, primary = true) { onInstall() }
            }
            else -> {
                if (u.error != null) Text(u.error, style = t(13, color = x.err))
                Btn("Обновить до ${u.version}", null, primary = true) { onInstall() }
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
