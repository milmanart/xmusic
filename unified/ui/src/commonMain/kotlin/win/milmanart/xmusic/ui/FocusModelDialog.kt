package win.milmanart.xmusic.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.offload.FocusOfferKind
import win.milmanart.xmusic.tr
import kotlin.math.max
import kotlin.math.round

/**
 * Asks the user before on-device Focus downloads a model: what it is for, where it runs (NPU or CPU) and how big it is.
 * Back / a tap outside is «Нет», as is the button; only «Да» starts the download.
 */
@Composable
fun FocusModelDialog(offer: FocusModelOffer, onAnswer: (Boolean) -> Unit) {
    val x = LocalX.current
    val mb = max(1L, round(offer.downloadBytes / 1_000_000.0).toLong())
    val chip = if (offer.chip.isBlank()) "" else " (${offer.chip})"
    val body = when (offer.kind) {
        FocusOfferKind.NPU -> tr(
            "Чтобы убирать голос прямо на телефоне, нужна нейросеть под ваш процессор$chip: около $mb МБ. " +
                "Она будет работать на NPU: быстро и почти без нагрева.",
            "To remove vocals right on the phone, Focus needs a neural network for your processor$chip: about $mb MB. " +
                "It will run on the NPU: fast and with little heat.",
        )
        FocusOfferKind.GPU -> tr(
            "Чтобы убирать голос прямо на телефоне, нужна нейросеть: около $mb МБ. Она будет работать на " +
                "видеоядре процессора$chip: быстрее, чем на обычных ядрах, но телефон может греться.",
            "To remove vocals right on the phone, Focus needs a neural network: about $mb MB. It will run on the " +
                "graphics cores of your processor$chip: faster than on the main cores, but the phone may get warm.",
        )
        FocusOfferKind.CPU -> tr(
            "Чтобы убирать голос прямо на телефоне, нужна нейросеть: около $mb МБ. NPU вашего процессора$chip " +
                "пока не поддерживается, поэтому она будет работать на обычном процессоре: телефон будет греться " +
                "и быстрее садиться.",
            "To remove vocals right on the phone, Focus needs a neural network: about $mb MB. The NPU of your " +
                "processor$chip is not supported yet, so it will run on the main CPU: the phone will get warm " +
                "and drain faster.",
        )
        FocusOfferKind.CPU_AFTER_NPU_FAIL -> tr(
            "Ускоритель (NPU или видеоядро) не запустился. Чтобы Фокус работал на обычном процессоре, нужна ещё одна нейросеть: около $mb МБ. " +
                "Телефон будет греться и быстрее садиться.",
            "The accelerator (NPU or GPU) did not start. To run Focus on the main CPU, another neural network is needed: about $mb MB. " +
                "The phone will get warm and drain faster.",
        )
    }
    val weakWarning = (offer.kind == FocusOfferKind.CPU || offer.kind == FocusOfferKind.CPU_AFTER_NPU_FAIL) && offer.weakCpu
    // A stray tap next to the dialog must not answer for the user: only the buttons and Back do.
    Dialog(onDismissRequest = { onAnswer(false) }, properties = DialogProperties(dismissOnClickOutside = false)) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 440.dp)
                .glass(RoundedCornerShape(22.dp), x.glassFillStrong).verticalScroll(rememberScrollState()).padding(16.dp),
        ) {
            Text(tr("Скачать модель для Фокуса?", "Download the Focus model?"), style = t(18, FontWeight.SemiBold))
            Spacer(Modifier.height(10.dp))
            Text(body, style = t(14))
            if (weakWarning) {
                Spacer(Modifier.height(10.dp))
                Text(
                    tr(
                        "Процессор слабый для этого: Фокус, скорее всего, будет отставать и прерываться. " +
                            "Всё равно скачать?",
                        "This processor is weak for it: Focus will likely lag and cut out. Download anyway?",
                    ),
                    style = t(14, color = x.err),
                )
            }
            Spacer(Modifier.height(10.dp))
            Text(
                tr(
                    "Если в той же сети включён ПК с xMusic, Фокус работает от него, и скачивать ничего не нужно.",
                    "If a PC with xMusic is on in the same network, Focus runs on it and nothing needs to be downloaded.",
                ),
                style = t(13, color = x.onSurfaceVariant),
            )
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Btn(tr("Нет", "No"), null, primary = false) { onAnswer(false) }
                Btn(tr("Да", "Yes"), null, primary = true) { onAnswer(true) }
            }
        }
    }
}

/**
 * The one-time question at install: connect the noise-cancelling module (Focus) or not. «Да» starts the background
 * probe that downloads the model for this processor, measures it and pins the one that holds real time.
 */
@Composable
fun FocusModuleDialog(onAnswer: (Boolean) -> Unit) {
    val x = LocalX.current
    Dialog(onDismissRequest = { onAnswer(false) }, properties = DialogProperties(dismissOnClickOutside = false)) {
        Column(
            Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), x.glassFillStrong).padding(16.dp),
        ) {
            Text(tr("Подключить шумоподавление?", "Enable noise cancelling?"), style = t(18, FontWeight.SemiBold))
            Spacer(Modifier.height(10.dp))
            Text(
                tr(
                    "Модуль убирает вокал из музыки прямо на телефоне. После ответа приложение в фоне скачает модель " +
                        "под ваш процессор, измерит скорость и закрепит ту, которая тянет в реальном времени.",
                    "The module removes vocals from music right on the phone. After your answer the app downloads the " +
                        "model for your processor in the background, measures its speed and pins the one that keeps " +
                        "up with real time.",
                ),
                style = t(14),
            )
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Btn(tr("Нет", "No"), null, primary = false) { onAnswer(false) }
                Btn(tr("Да", "Yes"), null, primary = true) { onAnswer(true) }
            }
        }
    }
}
