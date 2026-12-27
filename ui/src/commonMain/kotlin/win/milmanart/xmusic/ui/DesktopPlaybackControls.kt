package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.audio.AudioOutputDevice
import win.milmanart.xmusic.audio.dsp.EqBands
import win.milmanart.xmusic.audio.dsp.EqPresets
import win.milmanart.xmusic.audio.dsp.EqProfile
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.tr
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Desktop playback settings: output device and the 10-band FIR equalizer as independent blocks.
 * Played only when a desktop host supplied [DesktopAudioUi] (never for the legacy null-desktop UI).
 */
@Composable
internal fun DesktopPlaybackControls(audio: DesktopAudioUi, capabilities: CapabilitySnapshot?) {
    val engineAvailable = capabilities == null || capabilityIsUsable(capabilities, FeatureKey.AUDIO_ENGINE)
    var refreshedOnce by remember { mutableStateOf(false) }
    // On a cold start AUDIO_ENGINE may still be Probing when the tab opens; refresh once it becomes usable.
    LaunchedEffect(engineAvailable) {
        if (engineAvailable && !refreshedOnce) {
            refreshedOnce = true
            audio.onRefreshDevices?.invoke()
        }
    }
    if (!engineAvailable) {
        Card(tr("Аудиодвижок", "Audio engine")) {
            CapabilityStatusRow(
                title = tr("Движок воспроизведения", "Playback engine"),
                state = capabilities?.get(FeatureKey.AUDIO_ENGINE) ?: FeatureState.Unknown,
                testTag = "capability-AUDIO_ENGINE",
            )
        }
        return
    }
    DesktopOutputDeviceCard(audio)
    DesktopEqualizerCard(audio, capabilities)
}

@Composable
private fun DesktopOutputDeviceCard(audio: DesktopAudioUi) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val devices = remember(audio.outputDevices) {
        val seen = HashSet<String>()
        audio.outputDevices.filter { it.id.isNotBlank() && seen.add(it.id) }
    }
    val canSelect = audio.onSelectOutputDevice != null && !audio.deviceBusy
    Card(tr("Устройство вывода", "Output device")) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DesktopDeviceRow(
                name = tr("По умолчанию в системе", "System default"),
                selected = audio.selectedOutputDeviceId == null,
                isSystemDefault = false,
                enabled = canSelect,
            ) { audio.onSelectOutputDevice?.invoke(null) }
            devices.forEach { device ->
                DesktopDeviceRow(
                    name = device.name,
                    selected = audio.selectedOutputDeviceId == device.id,
                    isSystemDefault = device.isDefault,
                    enabled = canSelect,
                ) { audio.onSelectOutputDevice?.invoke(device.id) }
            }
        }
        if (devices.isEmpty()) {
            StatusLine(tr("Устройства вывода не найдены", "No output devices found"))
        }
        if (audio.onRefreshDevices != null) {
            Spacer(Modifier.height(8.dp))
            Btn(
                text = tr("Обновить список", "Refresh devices"),
                icon = XIcons.Refresh,
                primary = false,
                modifier = Modifier.testTag("desktop-device-refresh"),
            ) { audio.onRefreshDevices?.invoke() }
        }
        audio.deviceNotice?.takeIf { it.isNotBlank() }?.let { notice ->
            Spacer(Modifier.height(4.dp))
            Text(notice, style = t(12, color = x.err))
        }
    }
}

@Composable
private fun DesktopDeviceRow(
    name: String,
    selected: Boolean,
    isSystemDefault: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val x = LocalX.current
    val shape = RoundedCornerShape(12.dp)
    val bg = if (selected) x.secondaryContainer else x.surfaceContainer
    val fg = if (selected) x.onSecondaryContainer else x.onSurface
    Row(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(bg)
            .pressable(.99f, enabled = enabled, focusShape = shape, onClick = onClick)
            .semantics {
                role = Role.RadioButton
                this.selected = selected
            }
            .testTag("desktop-device")
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(16.dp).clip(CircleShape).border(1.dp, if (selected) x.primary else x.outline, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(x.primary))
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = t(14, if (selected) FontWeight.SemiBold else FontWeight.Normal, fg),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (isSystemDefault) {
                // A device reported as the OS default is marked separately from the selected id above.
                Text(
                    "· " + tr("По умолчанию в системе", "System default"),
                    style = t(11, color = x.onSurfaceVariant),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DesktopEqualizerCard(audio: DesktopAudioUi, capabilities: CapabilitySnapshot?) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val eqState = capabilities?.get(FeatureKey.EQUALIZER) ?: FeatureState.Unknown
    val eqActive = audio.onEqProfileChange != null &&
        capabilities != null &&
        equalizerDspActive(capabilities) &&
        capabilityIsUsable(capabilities, FeatureKey.AUDIO_ENGINE)
    Card(tr("Эквалайзер", "Equalizer")) {
        if (!eqActive) {
            CapabilityStatusRow(
                title = tr("10-полосный эквалайзер", "10-band equalizer"),
                state = eqState,
                testTag = "capability-EQUALIZER",
            )
            audio.onRetryEq?.let { retry ->
                Spacer(Modifier.height(8.dp))
                Btn(
                    text = tr("Повторить проверку", "Retry check"),
                    icon = null,
                    primary = false,
                    modifier = Modifier.testTag("eq-retry"),
                    onClick = retry,
                )
            }
            return@Card
        }
        // Draft profile shows slider moves immediately; the host coalesces/persists (up to 120 ms) and may emit
        // an older profile while the drag is still in progress. Ignore external updates during the drag and
        // while waiting for the host to echo back our own last local value, otherwise the thumb jumps back.
        var draft by remember { mutableStateOf(audio.eqProfile) }
        var dragging by remember { mutableStateOf(false) }
        var awaitingHost by remember { mutableStateOf<EqProfile?>(null) }
        LaunchedEffect(audio.eqProfile, dragging) {
            val expected = awaitingHost
            when {
                dragging -> Unit
                expected != null && audio.eqProfile == expected -> {
                    awaitingHost = null
                    draft = audio.eqProfile
                }
                expected != null -> Unit
                else -> draft = audio.eqProfile
            }
        }
        fun applyLocal(next: EqProfile) {
            draft = next
            awaitingHost = next
            audio.onEqProfileChange?.invoke(next)
        }
        val sliderColors = SliderDefaults.colors(
            thumbColor = x.primary,
            activeTrackColor = x.primary,
            inactiveTrackColor = x.surfaceContainerHigh,
            disabledThumbColor = x.outline,
            disabledActiveTrackColor = x.outline,
            disabledInactiveTrackColor = x.surfaceContainerHigh,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EqPresets.all.forEach { preset ->
                val selected = draft.effectivePresetId == preset.id
                Btn(
                    text = preset.title(langRu),
                    icon = null,
                    primary = selected,
                    modifier = Modifier.testTag("eq-preset-${preset.id}"),
                ) { applyLocal(draft.withPreset(preset.id)) }
            }
            Btn(
                text = tr("Свой", "Custom"),
                icon = null,
                primary = draft.isCustom,
                modifier = Modifier.testTag("eq-preset-${EqPresets.CUSTOM}"),
            ) { applyLocal(draft.withPreset(EqPresets.CUSTOM)) }
        }
        Spacer(Modifier.height(8.dp))
        Btn(
            text = tr("Сбросить", "Reset"),
            icon = null,
            primary = false,
            modifier = Modifier.testTag("eq-reset"),
        ) {
            // Flat bypasses the sound but keeps the remembered Custom curve in the same profile value.
            applyLocal(draft.withPreset(EqPresets.FLAT))
        }
        Spacer(Modifier.height(8.dp))
        EqBands.bands.forEach { band ->
            val index = band.index
            val gain = draft.gainsDb.getOrElse(index) { 0.0 }.coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
            Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        EqBands.label(index, langRu),
                        style = t(12, FontWeight.SemiBold),
                        modifier = Modifier.width(34.dp),
                    )
                    Slider(
                        value = gain.toFloat(),
                        onValueChange = { raw ->
                            val stepped = ((raw * 10f).roundToInt() / 10f).toDouble()
                                .coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
                            if (!dragging) dragging = true
                            val current = draft.gainsDb.getOrElse(index) { 0.0 }
                                .coerceIn(-EqBands.MAX_DB, EqBands.MAX_DB)
                            // No-op contact at the current stepped value must not turn a preset into Custom.
                            if (stepped != current) {
                                applyLocal(draft.withBandGain(index, stepped))
                            }
                        },
                        onValueChangeFinished = { dragging = false },
                        valueRange = (-EqBands.MAX_DB.toFloat())..EqBands.MAX_DB.toFloat(),
                        colors = sliderColors,
                        modifier = Modifier.weight(1f).testTag("eq-band-$index"),
                    )
                    Text(
                        formatEqDb(gain, langRu),
                        style = t(12, color = x.onSurfaceVariant),
                        modifier = Modifier.width(58.dp),
                    )
                }
            }
        }
    }
}

private fun formatEqDb(value: Double, langRu: Boolean): String {
    val tenths = (value * 10.0).roundToInt()
    val sign = if (tenths > 0) "+" else if (tenths < 0) "-" else ""
    val absTenths = abs(tenths)
    val unit = if (langRu) "дБ" else "dB"
    return "$sign${absTenths / 10}.${absTenths % 10} $unit"
}
