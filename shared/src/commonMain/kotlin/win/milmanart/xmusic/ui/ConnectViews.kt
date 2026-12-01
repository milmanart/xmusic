package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.Device

/** Settings card for xMusic Connect: Google sign-in / 6-digit pair code, device list, transfer & unlink. */
@Composable
fun ConnectSettingsCard(
    ui: ConnectUi,
    connect: ConnectClient,
    onGoogleSignIn: (suspend () -> Result<String>)?,
    onToast: (String) -> Unit,
) {
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }

    val statusText = when {
        !ui.linked -> "Не подключено — войдите через Google или введите 6-значный код с ПК"
        ui.ready -> buildString {
            append("Подключено")
            val who = ui.profileEmail?.takeIf { it.isNotBlank() } ?: ui.profileName?.takeIf { it.isNotBlank() }
            if (who != null) append(" · ").append(who)
        }
        ui.error != null -> ui.error
        else -> "Нет связи с сервером — переподключение…"
    }

    Card("xMusic Connect") {
        StatusLine(statusText)
        if (!ui.linked) {
            if (onGoogleSignIn != null) {
                Spacer(Modifier.height(14.dp))
                Btn("Войти через Google", XIcons.User, primary = true, enabled = !busy) {
                    scope.launch {
                        busy = true
                        try {
                            onGoogleSignIn().fold(
                                onSuccess = { idTok ->
                                    connect.signInGoogle(idTok).fold(
                                        onSuccess = { onToast("Connect подключён") },
                                        onFailure = { onToast(it.message ?: "Ошибка Connect") },
                                    )
                                },
                                onFailure = { err ->
                                    val msg = err.message ?: "Ошибка входа"
                                    if (msg != "Вход отменён") onToast(msg)
                                },
                            )
                        } finally {
                            busy = false
                        }
                    }
                }
            }
            SetRow("Подключить по коду", "Введите 6-значный код из настроек xMusic на ПК") {
                fun submitPair() {
                    if (code.length != 6 || busy) return
                    focus.clearFocus()
                    keyboard?.hide()
                    scope.launch {
                        busy = true
                        try {
                            connect.pair(code).fold(
                                onSuccess = {
                                    code = ""
                                    onToast("Устройство подключено")
                                },
                                onFailure = { onToast(it.message ?: "Неверный код") },
                            )
                        } finally {
                            busy = false
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    val shape = RoundedCornerShape(999.dp)
                    Box(
                        Modifier.weight(1f).height(46.dp)
                            .clip(shape).background(x.surfaceContainer)
                            .border(1.dp, if (focused) x.primary else x.outlineVariant, shape)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (code.isEmpty()) Text("Код из 6 цифр", style = t(15, color = x.outline), maxLines = 1)
                        BasicTextField(
                            value = code,
                            onValueChange = { raw -> code = raw.filter { it.isDigit() }.take(6) },
                            singleLine = true,
                            textStyle = t(16, FontWeight.SemiBold),
                            cursorBrush = SolidColor(x.primary),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = { submitPair() }),
                            modifier = Modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused }.testTag("pair-code-input"),
                        )
                    }
                    Btn("Подключить", null, primary = false, enabled = code.length == 6 && !busy) { submitPair() }
                }
            }
        } else {
            SetRow("Добавить устройство", "Код действует 5 минут") {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Btn("Код для ПК", null, primary = false, enabled = ui.ready && !busy) {
                        scope.launch {
                            busy = true
                            try {
                                connect.createPairCode().onFailure { onToast(it.message ?: "Не удалось создать код") }
                            } finally {
                                busy = false
                            }
                        }
                    }
                    Btn("Выйти", null, primary = false, enabled = !busy) {
                        scope.launch {
                            busy = true
                            try {
                                connect.signOut()
                                onToast("Отключено от Connect")
                            } finally {
                                busy = false
                            }
                        }
                    }
                }
            }
            val pairCode = ui.pairCode
            if (pairCode != null) {
                Box(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp)
                        .clip(RoundedCornerShape(16.dp)).background(x.surfaceContainerHigh).padding(vertical = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(pairCode, style = t(28, FontWeight.Bold, x.onSurface, spacing = .14f))
                }
            }
            if (ui.devices.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text("Устройства", style = t(14, FontWeight.SemiBold))
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (d in ui.devices) {
                        DeviceRow(
                            device = d,
                            isSelf = d.deviceId == ui.deviceId,
                            onSelect = {
                                if (d.online && !d.isActive && !busy) {
                                    scope.launch {
                                        busy = true
                                        try {
                                            connect.transfer(d.deviceId, play = true)
                                                .onFailure { onToast(it.message ?: "Не удалось переключить") }
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            },
                            onRevoke = if (d.deviceId != ui.deviceId) {
                                { scope.launch { connect.revoke(d.deviceId) } }
                            } else null,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(
    device: Device,
    isSelf: Boolean,
    onSelect: () -> Unit,
    onRevoke: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val shape = RoundedCornerShape(14.dp)
    val sub = buildList {
        add(device.platform)
        add(if (device.online) "в сети" else "не в сети")
        if (device.isActive) add("сейчас играет")
        else if (device.sameLanHint && !isSelf) add("та же сеть")
    }.joinToString(" · ")

    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp)
            .clip(shape)
            .background(x.surfaceContainer)
            .then(if (device.isActive) Modifier.border(1.5.dp, x.primary, shape) else Modifier)
            .then(if (device.online && !device.isActive) Modifier.clickable(onClick = onSelect) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(8.dp).clip(CircleShape)
                .background(if (device.online) x.primary else x.outlineVariant),
        )
        Column(Modifier.weight(1f)) {
            Text(
                device.name + if (isSelf) " (это)" else "",
                style = t(14, FontWeight.SemiBold, if (device.online) x.onSurface else x.onSurfaceVariant),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(sub, style = t(12, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onRevoke != null) {
            IconBtn(XIcons.Close, "Отвязать", size = 40.dp, iconSize = 18.dp, onClick = onRevoke)
        }
    }
}

/** Compact monochrome banner above the player bar while controlling another Connect device. */
@Composable
fun RemoteBanner(
    deviceName: String,
    canSwitchHere: Boolean,
    onSwitchHere: () -> Unit,
    onOpenDevices: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val x = LocalX.current
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier.fillMaxWidth().heightIn(min = 40.dp)
            .glass(shape, x.glassFillStrong)
            .clickable(onClick = onOpenDevices)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(XIcons.Devices, null, Modifier.size(18.dp), tint = x.primary)
        Text("Играет на $deviceName", style = t(13, FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        if (canSwitchHere) {
            Box(
                Modifier.clip(RoundedCornerShape(999.dp)).background(x.tonalFill)
                    .pressable(.95f, onClick = onSwitchHere)
                    .padding(horizontal = 12.dp, vertical = 6.dp),
            ) {
                Text("Сюда", style = t(12, FontWeight.SemiBold, x.onSecondaryContainer))
            }
        }
    }
}

/** Bottom device picker sheet for switching active playback between Connect devices. */
@Composable
fun DevicesSheet(
    ui: ConnectUi,
    connect: ConnectClient,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
    onToast: (String) -> Unit,
) {
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    val scrimInteraction = remember { MutableInteractionSource() }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = .45f))
            .clickable(interactionSource = scrimInteraction, indication = null, onClick = onClose),
        contentAlignment = Alignment.BottomCenter,
    ) {
        val cardInteraction = remember { MutableInteractionSource() }
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp)
                .glass(RoundedCornerShape(24.dp), x.glassFillStrong)
                .clickable(interactionSource = cardInteraction, indication = null) {}
                .padding(18.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Устройства Connect", style = t(18, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                IconBtn(XIcons.Close, "Закрыть", size = 44.dp, iconSize = 20.dp, onClick = onClose)
            }
            Spacer(Modifier.height(10.dp))
            if (ui.devices.isEmpty()) {
                Text("Нет подключённых устройств", style = t(14, color = x.onSurfaceVariant),
                    modifier = Modifier.padding(vertical = 12.dp))
            } else {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (d in ui.devices) {
                        DeviceRow(
                            device = d,
                            isSelf = d.deviceId == ui.deviceId,
                            onSelect = {
                                if (d.online && !d.isActive) {
                                    scope.launch {
                                        connect.transfer(d.deviceId, play = true).fold(
                                            onSuccess = { onClose() },
                                            onFailure = { onToast(it.message ?: "Не удалось переключить") },
                                        )
                                    }
                                } else if (d.isActive) {
                                    onClose()
                                }
                            },
                        )
                    }
                }
            }
            Spacer(Modifier.height(14.dp))
            Btn("Настройки Connect", XIcons.Settings, primary = false) {
                onClose()
                onOpenSettings()
            }
        }
    }
}
