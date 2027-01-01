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
 * Desktop playback settings: the 10-band FIR equalizer, plus output-device selection only in developer mode.
 * Playback always uses the OS/WASAPI system default output; normal users see no device picker.
 * Played only when a desktop host supplied [DesktopAudioUi] (never for the legacy null-desktop UI).
 */
@Composable
internal fun DesktopPlaybackControls(
    audio: DesktopAudioUi,
    capabilities: CapabilitySnapshot?,
    developerMode: Boolean = false,
) {
    val engineAvailable = capabilities == null || capabilityIsUsable(capabilities, FeatureKey.AUDIO_ENGINE)
    var refreshedOnce by remember { mutableStateOf(false) }
    // On a cold start AUDIO_ENGINE may still be Probing when the tab opens; refresh once it becomes usable.
    // The device picker is a developer diagnostic, so normal mode never enumerates or shows it.
    LaunchedEffect(engineAvailable, developerMode) {
        if (engineAvailable && developerMode && !refreshedOnce) {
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
    if (developerMode) DesktopOutputDeviceCard(audio)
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
