package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.FeatureSchemaV1
import win.milmanart.xmusic.personalization.FeatureSchemaV2
import win.milmanart.xmusic.personalization.ShadowMetrics
import win.milmanart.xmusic.tr

@Composable
fun PersonalizationSettingsCard(
    historyEnabled: Boolean,
    onHistoryToggle: (Boolean) -> Unit,
    onEraseHistory: () -> Unit,
    onExportBackup: (() -> Unit)? = null,
    onImportBackup: (() -> Unit)? = null,
    onExportActionLog: (() -> Unit)? = null,
) {
    var confirmErase by remember { mutableStateOf(false) }
    Card(tr("Персонализация", "Personalization")) {
        SetRow(
            tr("История рекомендаций", "Recommendation history"),
            tr("Предпочтения настроений синхронизируются с аккаунтом Connect; диагностические логи загружаются на Connect и удаляются вместе с историей",
                "Mood preferences sync with your linked Connect account; diagnostic logs are uploaded to Connect and deleted with your history"),
        ) {
            Segment(listOf(false to tr("Выкл", "Off"), true to tr("Вкл", "On")), historyEnabled, onHistoryToggle)
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onExportBackup != null) {
                Btn(tr("Экспорт копии", "Export backup"), null, primary = false, onClick = onExportBackup)
            }
            if (onImportBackup != null) {
                Btn(tr("Восстановить", "Restore"), null, primary = false, onClick = onImportBackup)
            }
        }
        if (onExportActionLog != null) {
            Spacer(Modifier.height(10.dp))
            Btn(tr("Экспорт логов (JSONL)", "Export action logs (JSONL)"), null, primary = false, onClick = onExportActionLog)
        }
        Spacer(Modifier.height(10.dp))
        Btn(tr("Очистить историю", "Erase history"), null, primary = false) { confirmErase = true }
    }
    if (confirmErase) {
        AlertDialog(
            onDismissRequest = { confirmErase = false },
            title = { Text(tr("Очистить историю?", "Erase history?")) },
            text = {
                Text(tr("Все локальные события, оценки, обучающие примеры и веса теневой модели будут удалены.",
                    "All local events, labels, training examples and shadow model weights will be deleted."))
            },
            confirmButton = {
                TextButton(onClick = { confirmErase = false; onEraseHistory() }) {
                    Text(tr("Очистить", "Erase"))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmErase = false }) {
                    Text(tr("Отмена", "Cancel"))
                }
            },
        )
    }
}

@Composable
fun ModelsDevCard(
    metrics: ShadowMetrics,
    dataGeneration: Long,
    lastSnapshot: ContextSnapshot?,
) {
    val x = LocalX.current
    Card(tr("Модели (тень)", "Models (shadow)")) {
        StatusLine(
            "schema=${FeatureSchemaV2.VERSION} (${FeatureSchemaV2.SCHEMA_HASH.take(8)}) · v1 (${FeatureSchemaV1.SCHEMA_HASH.take(8)}) · gen=$dataGeneration\n" +
                "hist n=${fmt2(metrics.historyEffectiveN)} · cmp n=${fmt2(metrics.effectiveN)} · unmatched=${fmt2(metrics.unmatchedEffectiveN)} · span=${fmt2(metrics.spanDays)}d\n" +
                "examples=${metrics.trainingExamples} (n=${fmt2(metrics.examplesEffectiveN)}, covered=${fmt2(metrics.coveredExamplesEffectiveN)}) · cov=${fmt2(metrics.candidateCoverage)}\n" +
                "α applied=${fmt2(metrics.appliedAlpha)} · α recommended=${fmt2(metrics.recommendedAlpha)} (${metrics.gateReason})\n" +
                "preferred=${metrics.preferredModel} · logloss R/L/M=${fmt2(metrics.rulesLogLoss)}/${fmt2(metrics.linearLogLoss)}/${fmt2(metrics.nnLogLoss)}\n" +
                "hit@1 R/L/M=${fmt2(metrics.rulesHitAt1)}/${fmt2(metrics.linearHitAt1)}/${fmt2(metrics.nnHitAt1)} · served=${fmt2(metrics.servedHitAt1)} (loss ${fmt2(metrics.servedLogLoss)}) · " +
                "organic/prompted=${fmt2(metrics.organicEffectiveN)}/${fmt2(metrics.promptedEffectiveN)}\n" +
                "ece=${fmt2(metrics.ece)} (rules ${fmt2(metrics.rulesEce)}) · win=${fmt2(metrics.window1Improvement)}/${fmt2(metrics.window2Improvement)} · " +
                "cov_win=${fmt2(metrics.coverageWindow1)}/${fmt2(metrics.coverageWindow2)} · imp=${fmt2(metrics.impressionRate)} · " +
                "ci_low=${metrics.ciLower?.let { fmt2(it) } ?: "n/a"}",
        )
        if (lastSnapshot != null) {
            Spacer(Modifier.height(6.dp))
            Text(
                "ctx: ${lastSnapshot.localHour}h ${if (lastSnapshot.isWeekend) "WE" else "WD"} · pose=${lastSnapshot.pose} · " +
                    "light=${lastSnapshot.lightBucket} · route=${lastSnapshot.audioRoute} · dnd=${lastSnapshot.dnd} · chg=${lastSnapshot.charging}",
                style = t(11, color = x.onSurfaceVariant),
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            tr("Диагностика и обучение идут автоматически и записываются в журнал.",
                "Diagnostics and training run automatically and are written to the log."),
            style = t(11, color = x.onSurfaceVariant),
        )
    }
}

@Composable
fun BackupPasswordDialog(
    isExport: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    val x = LocalX.current
    var pwText by remember(isExport) { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (isExport) tr("Пароль для копии", "Backup password") else tr("Пароль от копии", "Backup password"))
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tr("Минимум 4 символа", "At least 4 characters"), style = t(12, color = x.onSurfaceVariant))
                Box(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(x.surfaceContainer)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    BasicTextField(
                        value = pwText,
                        onValueChange = { pwText = it },
                        singleLine = true,
                        textStyle = t(14, color = x.onSurface),
                        cursorBrush = SolidColor(x.primary),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(enabled = pwText.length >= 4, onClick = { onConfirm(pwText) }) {
                Text(tr("Продолжить", "Continue"))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("Отмена", "Cancel")) }
        },
    )
}

private fun fmt2(v: Double): String {
    val scaled = kotlin.math.round(v * 100.0).toInt()
    val sign = if (scaled < 0) "-" else ""
    val a = kotlin.math.abs(scaled)
    return "$sign${a / 100}.${(a % 100).toString().padStart(2, '0')}"
}
