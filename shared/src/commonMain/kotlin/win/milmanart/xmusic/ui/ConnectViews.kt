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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.Device
import win.milmanart.xmusic.tr

/** Settings card for the Google account, connected devices, transfer and sign-out. */
@Composable
fun ConnectSettingsCard(
    ui: ConnectUi,
    connect: ConnectClient,
    onGoogleSignIn: (suspend () -> Result<String>)?,
    ytSignedIn: Boolean = false,
    onYouTubeSignIn: (() -> Unit)? = null,
    onYouTubeSignOut: (() -> Unit)? = null,
    onQrYouTubeSync: (suspend () -> Result<Unit>)? = null,
    onOpenQrSync: (() -> Unit)? = null,
    onToast: (String) -> Unit,
    focusHost: FocusHostUi = FocusHostUi(),
    developerMode: Boolean = false,
    onFocusHostToggle: ((Boolean) -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    val who = ui.profileEmail?.takeIf { it.isNotBlank() } ?: ui.profileName?.takeIf { it.isNotBlank() }
    val signedIn = ytSignedIn && ui.linked
    val anySigned = ui.linked || ytSignedIn
    val onlineDevices = ui.devices.filter { it.online }
    val statusText = when {
        !anySigned -> tr(
            "Войдите через Google для рекомендаций YouTube Music, библиотеки и синхронизации устройств",
            "Sign in with Google for YouTube Music recommendations, your library and device sync",
        )
        !ytSignedIn && ui.linked -> "${who ?: tr("Аккаунт Google", "Google account")} · " + tr(
            "отсканируйте QR на ПК или войдите в браузере для YouTube Music",
            "scan the QR code on your PC or sign in through the browser for YouTube Music",
        )
        ui.ready -> who ?: tr("Аккаунт Google", "Google account")
        ui.error != null -> tr("Синхронизация устройств временно недоступна", "Device sync is temporarily unavailable")
        ui.linked -> if (who != null) "$who · ${tr("переподключение…", "reconnecting…")}"
            else tr("Нет связи с сервером — переподключение…", "No connection to the server — reconnecting…")
        else -> tr("YouTube Music подключён", "YouTube Music connected")
    }

    Card(tr("Аккаунт", "Account")) {
        StatusLine(statusText)
        if (!ytSignedIn && !ui.linked) {
            if (onYouTubeSignIn != null) {
                Spacer(Modifier.height(14.dp))
                Btn(tr("Войти через Google", "Sign in with Google"), XIcons.User, primary = true, enabled = !busy) { onYouTubeSignIn() }
            }
            if (onGoogleSignIn != null && onQrYouTubeSync != null && onOpenQrSync != null) {
                Spacer(Modifier.height(10.dp))
                Btn(tr("Быстрый вход (аккаунт + QR)", "Quick sign-in (account + QR)"), null, primary = onYouTubeSignIn == null, enabled = !busy) {
                    scope.launch {
                        busy = true
                        try {
                            onGoogleSignIn().fold(
                                onSuccess = { idTok ->
                                    connect.signInGoogle(idTok).fold(
                                        onSuccess = { onOpenQrSync() },
                                        onFailure = { onToast(it.message ?: tr("Ошибка входа", "Sign-in error")) },
                                    )
                                },
                                onFailure = { err ->
                                    val msg = err.message ?: tr("Ошибка входа", "Sign-in error")
                                    if (msg != tr("Вход отменён", "Sign-in cancelled")) onToast(msg)
                                },
                            )
                        } finally {
                            busy = false
                        }
                    }
                }
            }
        } else if (ui.linked && !ytSignedIn) {
            if (onOpenQrSync != null) {
                Spacer(Modifier.height(14.dp))
                Btn(tr("Сканировать QR с ПК", "Scan QR from PC"), null, primary = true, enabled = !busy) { onOpenQrSync() }
            }
            if (onYouTubeSignIn != null) {
                Spacer(Modifier.height(10.dp))
                Btn(tr("Войти в браузере", "Sign in via browser"), XIcons.User, primary = onOpenQrSync == null, enabled = !busy) { onYouTubeSignIn() }
            }
        } else if (!ui.linked && onGoogleSignIn != null) {
            Spacer(Modifier.height(14.dp))
            Btn(tr("Войти через Google", "Sign in with Google"), XIcons.User, primary = true, enabled = !busy) {
                scope.launch {
                    busy = true
                    try {
                        onGoogleSignIn().fold(
                            onSuccess = { idTok ->
                                connect.signInGoogle(idTok).fold(
                                    onSuccess = { onToast(tr("Вы вошли", "You're signed in")) },
                                    onFailure = { onToast(it.message ?: tr("Ошибка входа", "Sign-in error")) },
                                )
                            },
                            onFailure = { err ->
                                val msg = err.message ?: tr("Ошибка входа", "Sign-in error")
                                if (msg != tr("Вход отменён", "Sign-in cancelled")) onToast(msg)
                            },
                        )
                    } finally {
                        busy = false
                    }
                }
            }
        }
        if (anySigned) {
            Spacer(Modifier.height(10.dp))
            Btn(tr("Выйти", "Sign out"), null, primary = false, enabled = !busy) {
                scope.launch {
                    busy = true
                    try {
                        if (ui.linked) connect.signOut()
                        onYouTubeSignOut?.invoke()
                        onToast(tr("Вы вышли", "You're signed out"))
                    } finally {
                        busy = false
                    }
                }
            }
            if (ui.linked && onlineDevices.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(tr("Устройства", "Devices"), style = t(14, FontWeight.SemiBold))
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (d in onlineDevices) {
                        DeviceRow(
                            device = d,
                            isSelf = d.deviceId == ui.deviceId,
                            isFocusHost = d.deviceId == ui.host?.deviceId,
                            onSelect = {
                                if (d.online && !d.isActive && !busy) {
                                    scope.launch {
                                        busy = true
                                        try {
                                            connect.transfer(d.deviceId, play = true)
                                                .onFailure { onToast(it.message ?: tr("Не удалось переключить", "Couldn't switch device")) }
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
        // The phone can compute the account's Focus for other devices (spec B4); only NPU phones show it, unless the
        // owner turned developer mode on to test the path on another device.
        if (focusHost.supported || developerMode) {
            val other = focusHost.otherHostName
            val sub = if (!focusHost.enabled && other != null) {
                tr(
                    "Сейчас хост «$other». Включите здесь, и там он выключится",
                    "The host is now \"$other\". Turn it on here and it turns off there",
                )
            } else {
                tr(
                    "Считать минус для телефонов в этой Wi-Fi сети. Хост у аккаунта один",
                    "Compute the instrumental for phones on this Wi-Fi network. An account has one host",
                )
            }
            Spacer(Modifier.height(4.dp))
            SetRow(tr("Хост Фокуса", "Focus host"), sub) {
                Switch(
                    checked = focusHost.enabled,
                    onCheckedChange = { on -> onFocusHostToggle?.invoke(on) },
                    enabled = onFocusHostToggle != null,
                )
            }
        }
    }
}

@Composable
private fun DeviceRow(
    device: Device,
    isSelf: Boolean,
    isFocusHost: Boolean = false,
    onSelect: () -> Unit,
    onRevoke: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val shape = RoundedCornerShape(14.dp)
    val sub = buildList {
        add(device.platform)
        add(if (device.online) tr("в сети", "online") else tr("не в сети", "offline"))
        if (device.isActive) add(tr("сейчас играет", "playing now"))
        else if (device.sameLanHint && !isSelf) add(tr("та же сеть", "same network"))
        if (isFocusHost) add(tr("хост Фокуса", "Focus host"))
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
                device.name + if (isSelf) tr(" (это)", " (this device)") else "",
                style = t(14, FontWeight.SemiBold, if (device.online) x.onSurface else x.onSurfaceVariant),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(sub, style = t(12, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onRevoke != null) {
            IconBtn(XIcons.Close, tr("Отвязать", "Unlink"), size = 40.dp, iconSize = 18.dp, onClick = onRevoke)
        }
    }
}

/** Compact status line. The device picker owns transfers. */
@Composable
fun RemotePlaybackLabel(deviceName: String, onOpenDevices: () -> Unit, modifier: Modifier = Modifier) {
    val x = LocalX.current
    Row(
        modifier.clickable(onClick = onOpenDevices).padding(vertical = 1.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(XIcons.Devices, null, Modifier.size(13.dp), tint = x.onSurfaceVariant)
        Text(tr("Играет на $deviceName", "Playing on $deviceName"), style = t(11, color = x.onSurfaceVariant),
            maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                Text(tr("Устройства", "Devices"), style = t(18, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 44.dp, iconSize = 20.dp, onClick = onClose)
            }
            Spacer(Modifier.height(10.dp))
            val onlineDevices = ui.devices.filter { it.online }
            if (onlineDevices.isEmpty()) {
                Text(tr("Нет устройств в сети", "No devices online"), style = t(14, color = x.onSurfaceVariant),
                    modifier = Modifier.padding(vertical = 12.dp))
            } else {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (d in onlineDevices) {
                        DeviceRow(
                            device = d,
                            isSelf = d.deviceId == ui.deviceId,
                            isFocusHost = d.deviceId == ui.host?.deviceId,
                            onSelect = {
                                if (d.online && !d.isActive) {
                                    scope.launch {
                                        connect.transfer(d.deviceId, play = true).fold(
                                            onSuccess = { onClose() },
                                            onFailure = { onToast(it.message ?: tr("Не удалось переключить", "Couldn't switch device")) },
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
            Btn(tr("Настройки", "Settings"), XIcons.Settings, primary = false) {
                onClose()
                onOpenSettings()
            }
        }
    }
}

/** Bottom sheet shown right after 1-tap Google account selection to pull YouTube Music via PC QR code. */
@Composable
fun YtSyncSheet(
    autoLaunch: Boolean,
    onQrSync: suspend () -> Result<Unit>,
    onBrowserSignIn: (() -> Unit)?,
    onClose: () -> Unit,
    onToast: (String) -> Unit,
) {
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }

    suspend fun runScan() {
        if (busy) return
        busy = true
        try {
            onQrSync().fold(
                onSuccess = {
                    onToast(tr("YouTube Music подключён", "YouTube Music connected"))
                    onClose()
                },
                onFailure = { err ->
                    val msg = err.message ?: tr("Не удалось прочитать QR", "Couldn't read the QR code")
                    if (msg != tr("Сканирование отменено", "Scan cancelled")) onToast(msg)
                },
            )
        } finally {
            busy = false
        }
    }

    LaunchedEffect(autoLaunch) {
        if (autoLaunch) runScan()
    }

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
                Text(tr("Подключить YouTube Music", "Connect YouTube Music"), style = t(18, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 44.dp, iconSize = 20.dp, onClick = onClose)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                tr(
                    "Откройте xMusic на ПК → Настройки → Показать QR и наведите камеру, чтобы не вводить пароль",
                    "Open xMusic on your PC → Settings → Show QR, then point the camera at it to skip the password",
                ),
                style = t(13, color = x.onSurfaceVariant),
            )
            Spacer(Modifier.height(14.dp))
            Btn(if (busy) tr("Синхронизация…", "Syncing…") else tr("Сканировать QR с ПК", "Scan QR from PC"), null, primary = true, enabled = !busy) {
                scope.launch { runScan() }
            }
            if (onBrowserSignIn != null) {
                Spacer(Modifier.height(10.dp))
                Btn(tr("Войти в браузере", "Sign in via browser"), XIcons.User, primary = false, enabled = !busy) {
                    onBrowserSignIn()
                }
            }
            Spacer(Modifier.height(10.dp))
            Btn(tr("Позже", "Later"), null, primary = false, enabled = !busy) {
                onClose()
            }
        }
    }
}
