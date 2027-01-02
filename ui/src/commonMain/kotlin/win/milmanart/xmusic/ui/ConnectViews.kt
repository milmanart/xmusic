package win.milmanart.xmusic.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectException
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.Device
import win.milmanart.xmusic.connect.HistoryEntry
import win.milmanart.xmusic.connect.PairConfirmRequest
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.qr.QrScannerPreview
import win.milmanart.xmusic.qr.parsePairLinkCode
import win.milmanart.xmusic.qr.qrMatrix
import win.milmanart.xmusic.tr

/** Settings card for the Google account, connected devices, linking and sign-out. */
@Composable
fun ConnectSettingsCard(
    ui: ConnectUi,
    connect: ConnectClient,
    onGoogleSignIn: (suspend (nonce: String?) -> Result<String>)?,
    ytSignedIn: Boolean = false,
    onYouTubeSignIn: (() -> Unit)? = null,
    onYouTubeSignOut: (() -> Unit)? = null,
    onOpenLinkByQr: (() -> Unit)? = null,
    onOpenShareLinkQr: (() -> Unit)? = null,
    onSignIn: (() -> Unit)? = null,
    onSignOut: (suspend () -> Result<Unit>)? = null,
    onAccountDeletionDialogChange: ((Boolean) -> Unit)? = null,
    onToast: (String) -> Unit,
    focusHost: FocusHostUi = FocusHostUi(),
    developerMode: Boolean = false,
    onFocusHostToggle: ((Boolean) -> Unit)? = null,
    deviceName: String = "",
    onDeviceNameSave: ((String) -> Unit)? = null,
    onPlayHistory: ((String, String) -> Unit)? = null,
    onCopyText: ((String) -> Unit)? = null,
    capabilities: CapabilitySnapshot? = null,
    focusModuleOn: Boolean = true,
    desktopAccount: DesktopAccountUi? = null,
) {
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    val langRu = Lang.isRu
    val desktopMode = desktopAccount != null
    val capSnapshot = capabilities
    val signInState = capSnapshot?.get(FeatureKey.YOUTUBE_SIGN_IN)
    // Without a snapshot the card behaves exactly as before. With a snapshot, sign-in entry points disappear when
    // YOUTUBE_SIGN_IN is not usable/actionable; the account/sync callbacks themselves are never altered here.
    val guestMode = signInState != null && !capabilityIsInteractive(signInState)
    val connectUiAllowed = capabilityAllowsConnectUi(capSnapshot)
    val shortcuts = LocalShortcutState.current
    var busy by remember { mutableStateOf(false) }
    var editingName by remember(deviceName) { mutableStateOf(deviceName) }
    var showHistory by remember { mutableStateOf(false) }
    var historyItems by remember { mutableStateOf<List<HistoryEntry>?>(null) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    val latestDeletionDialogChange by rememberUpdatedState(onAccountDeletionDialogChange)
    LaunchedEffect(showDeleteConfirm) { latestDeletionDialogChange?.invoke(showDeleteConfirm) }
    DisposableEffect(Unit) { onDispose { latestDeletionDialogChange?.invoke(false) } }

    val who = ui.profileEmail?.takeIf { it.isNotBlank() } ?: ui.profileName?.takeIf { it.isNotBlank() }
    val anySigned = ui.linked || ytSignedIn
    val sortedDevices = ui.devices.sortedByDescending { it.online }
    val connectStatusText = when {
        ui.ready -> who?.let { tr("$it · синхронизация активна", "$it · device sync is active") }
            ?: tr("Синхронизация устройств активна", "Device sync is active")
        ui.linked -> who?.let { tr("$it · переподключение…", "$it · reconnecting…") }
            ?: tr("Нет связи с сервером — переподключение…", "No connection to the server — reconnecting…")
        else -> tr("Это устройство не привязано к синхронизации устройств", "This device is not linked to device sync")
    }

    val mobileSignOutAction: (suspend () -> Result<Unit>)? = if (desktopMode) null else {
        onSignOut ?: if (anySigned) {
            ({
                var failed = false
                try {
                    onYouTubeSignOut?.invoke()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    failed = true
                }
                try {
                    connect.signOut()
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    failed = true
                }
                if (failed || connect.ui.value.signOutPending) {
                    Result.failure(IllegalStateException("sign-out failed"))
                } else {
                    Result.success(Unit)
                }
            })
        } else null
    }
    Card(tr("Аккаунт", "Account")) {
        if (connectUiAllowed) {
            StatusLine(connectStatusText)
            if (ui.signOutPending) {
                Spacer(Modifier.height(6.dp))
                StatusLine(
                    if (ui.signOutPendingDurable) {
                        tr(
                            "Не удалось удалить сохранённый токен — выход повторится при следующем запуске",
                            "Saved credentials could not be removed — sign-out will be retried on the next launch",
                        )
                    } else {
                        tr(
                            "Не удалось удалить сохранённый токен и сохранить повторную попытку — удалите данные профиля вручную",
                            "Saved credentials could not be removed and the retry could not be saved — remove the saved profile credential manually",
                        )
                    },
                )
            }
            val linked = ui.linked
            val ready = ui.ready
            val fullySignedIn = linked && ready && (ytSignedIn || guestMode)
            val unifiedAction = onSignIn ?: onOpenLinkByQr
            val showUnifiedSignIn = unifiedAction != null && !fullySignedIn
            if (showUnifiedSignIn) {
                Spacer(Modifier.height(12.dp))
                Btn(
                    tr("Войти в Google аккаунт", "Sign in to Google account"),
                    XIcons.User,
                    primary = true,
                    enabled = !busy,
                    modifier = Modifier.testTag("account-signin"),
                ) { unifiedAction?.invoke() }
                val caption = when {
                    !linked && !desktopMode -> tr(
                        "Войдите через Google, чтобы подключить синхронизацию и перенести YouTube Music с другого устройства.",
                        "Sign in with Google to connect sync and bring YouTube Music from your other device.",
                    )
                    !linked -> tr(
                        "Войдите через Google, чтобы подключить YouTube Music и синхронизацию с другими устройствами.",
                        "Sign in with Google to connect YouTube Music and sync with your other devices.",
                    )
                    desktopMode -> tr(
                        "Войдите через Google, чтобы перенести YouTube Music с телефона или другого устройства.",
                        "Sign in with Google to bring YouTube Music from your phone or another device.",
                    )
                    else -> tr(
                        "Войдите через Google, чтобы перенести YouTube Music с другого устройства.",
                        "Sign in with Google to bring YouTube Music from your other device.",
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(caption, style = t(12, color = x.onSurfaceVariant))
            }
            // Manual QR/6-digit sharing stays reachable as a compatibility fallback once this device is signed in.
            if (!showUnifiedSignIn && linked && ready && onOpenShareLinkQr != null) {
                Spacer(Modifier.height(12.dp))
                Btn(
                    tr("Ручная привязка по QR", "Link manually by QR"),
                    null,
                    primary = false,
                    enabled = !busy,
                    modifier = Modifier.testTag("account-manual-qr"),
                ) { onOpenShareLinkQr?.invoke() }
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "Покажет QR-код и 6-значный код для ручного входа на другом устройстве.",
                        "Shows a QR code and a 6-digit code for manual sign-in on another device.",
                    ),
                    style = t(12, color = x.onSurfaceVariant),
                )
            }
            if (linked && !ready) {
                Spacer(Modifier.height(6.dp))
                Text(
                    tr("Сервер недоступен — приложение переподключается.", "Server is unreachable — reconnecting."),
                    style = t(12, color = x.onSurfaceVariant),
                )
            }
        }
        if (!desktopMode) {
            if (guestMode) {
                Spacer(Modifier.height(6.dp))
                StatusLine(guestModeStatusText(signInState ?: FeatureState.Unknown, langRu))
            }
        } else {
            // Desktop: the Connect account state lives above; the YouTube Music account lives in DesktopAccountControls.
            Spacer(Modifier.height(12.dp))
            val desktop = requireNotNull(desktopAccount)
            val notice = desktop.googleNotice?.takeIf { it.isNotBlank() }
            if (!ui.linked) {
                if (onGoogleSignIn == null) {
                    StatusLine(notice ?: tr("OAuth не настроен", "Google sign-in is not configured"))
                } else if (notice != null) {
                    Spacer(Modifier.height(6.dp))
                    StatusLine(notice)
                }
            } else if (notice != null) {
                Spacer(Modifier.height(6.dp))
                StatusLine(notice)
            }
            DesktopAccountControls(
                account = desktop,
                connectUi = ui,
                state = signInState ?: FeatureState.Unknown,
                onToast = onToast,
                onSignOut = onSignOut,
            )
        }
        val managementVisible = if (desktopMode) ui.linked else anySigned
        if (managementVisible) {
            Spacer(Modifier.height(10.dp))
            if (!desktopMode && mobileSignOutAction != null) {
                Btn(
                    tr("Выйти из аккаунта", "Sign out"),
                    null,
                    primary = false,
                    enabled = !busy,
                    modifier = Modifier.testTag("account-sign-out"),
                ) {
                    scope.launch {
                        busy = true
                        try {
                            Telemetry.log("sign_out", source = "CONNECT", payload = buildJsonObject {
                                put("linked", ui.linked)
                                put("ytSignedIn", ytSignedIn)
                            })
                            val result = try {
                                mobileSignOutAction()
                            } catch (ce: kotlinx.coroutines.CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                Result.failure(t)
                            }
                            when {
                                result.isSuccess -> onToast(tr("Вы вышли", "You're signed out"))
                                connect.ui.value.signOutPending -> onToast(
                                    if (connect.ui.value.signOutPendingDurable) {
                                        tr(
                                            "Вы вышли, но сохранённые данные не удалось удалить — повторим при следующем запуске",
                                            "You're signed out, but saved credentials could not be removed — we'll retry on next launch",
                                        )
                                    } else {
                                        tr(
                                            "Вы вышли, но сохранённые данные не удалось удалить и сохранить повторную попытку — удалите данные профиля вручную",
                                            "You're signed out, but saved credentials could not be removed or marked for retry — remove the saved profile credential manually",
                                        )
                                    },
                                )
                                else -> onToast(tr("Не удалось завершить выход", "Could not complete sign-out"))
                            }
                        } finally {
                            busy = false
                        }
                    }
                }
            }
            if (ui.linked && sortedDevices.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                Text(tr("Устройства", "Devices"), style = t(14, FontWeight.SemiBold))
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (d in sortedDevices) {
                        DeviceRow(
                            device = d,
                            isSelf = d.deviceId == ui.deviceId,
                            isFocusHost = d.deviceId == ui.host?.deviceId,
                            onSelect = {
                                if (d.online && !d.isActive && !busy) {
                                    scope.launch {
                                        busy = true
                                        try {
                                            Telemetry.log("connect_transfer", source = "CONNECT", label = "requested", payload = buildJsonObject {
                                                put("targetPlatform", d.platform)
                                                put("sameLan", d.sameLanHint)
                                            })
                                            connect.transfer(d.deviceId, play = true)
                                                .onSuccess {
                                                    Telemetry.log("connect_transfer_result", source = "CONNECT", label = "ok")
                                                }
                                                .onFailure {
                                                    Telemetry.log("connect_transfer_result", source = "CONNECT", label = "failed", payload = buildJsonObject {
                                                        put("error", connectErrorTag(it))
                                                    })
                                                    onToast(connectErrorText(it, langRu))
                                                }
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            },
                            onRevoke = if (d.deviceId != ui.deviceId) {
                                {
                                    scope.launch {
                                        Telemetry.log("device_revoke", source = "CONNECT", label = "requested")
                                        connect.revoke(d.deviceId)
                                    }
                                }
                            } else null,
                        )
                    }
                }
            }
            if (ui.linked && onDeviceNameSave != null) {
                Spacer(Modifier.height(12.dp))
                Text(tr("Имя устройства", "Device name"), style = t(13, color = x.onSurfaceVariant))
                Spacer(Modifier.height(6.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                            .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp)).padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (editingName.isEmpty()) Text(tr("Название этого устройства", "This device name"), style = t(14, color = x.outline))
                        BasicTextField(
                            value = editingName,
                            onValueChange = { if (it.length <= 64) editingName = it },
                            singleLine = true,
                            textStyle = t(14),
                            cursorBrush = SolidColor(x.primary),
                            modifier = Modifier.fillMaxWidth().trackTextInputFocus("device-name", shortcuts),
                        )
                    }
                    Btn(tr("Сохранить", "Save"), null, primary = false, enabled = !busy) {
                        onDeviceNameSave(editingName)
                        onToast(tr("Имя устройства сохранено", "Device name saved"))
                    }
                }
            }
            if (ui.linked && ui.ready) {
                Spacer(Modifier.height(10.dp))
                Btn(tr("История воспроизведения", "Playback history"), null, primary = false, enabled = !busy) {
                    showHistory = true
                    historyItems = null
                    scope.launch {
                        historyItems = connect.getHistory(50).getOrElse {
                            onToast(connectErrorText(it, langRu))
                            emptyList()
                        }
                    }
                }
                if (onGoogleSignIn != null) {
                    Spacer(Modifier.height(10.dp))
                    Btn(tr("Удалить данные синхронизации", "Delete sync data"), null, primary = false, enabled = !busy) {
                        showDeleteConfirm = true
                    }
                }
            }
        }
        if (showHistory) {
            HistoryDialog(
                items = historyItems,
                onPlay = { tid, title ->
                    showHistory = false
                    onPlayHistory?.invoke(tid, title)
                },
                onClose = { showHistory = false },
            )
        }
        if (showDeleteConfirm && onGoogleSignIn != null) {
            Dialog(onDismissRequest = { if (!busy) showDeleteConfirm = false }) {
                Column(
                    Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), x.glassFillStrong).padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(tr("Удалить данные синхронизации?", "Delete sync data?"), style = t(17, FontWeight.SemiBold))
                    Text(
                        tr("Очередь, история и список устройств будут удалены на сервере после подтверждения входа Google.",
                            "Queue, history and devices will be erased on the server after Google sign-in confirmation."),
                        style = t(13, color = x.onSurfaceVariant),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.weight(1f)) {
                            Btn(tr("Отмена", "Cancel"), null, primary = false, enabled = !busy) { showDeleteConfirm = false }
                        }
                        Box(Modifier.weight(1f)) {
                            Btn(tr("Удалить", "Delete"), null, primary = true, enabled = !busy) {
                                scope.launch {
                                    busy = true
                                    try {
                                        // Capture the original session before requesting the challenge or suspending in
                                        // the Google picker; a same-client replacement must never receive A's deletion.
                                        val deletion = connect.beginAccountDeletion().getOrThrow()
                                        val ch = connect.requestAuthChallenge("delete", deletion).getOrThrow()
                                        val tok = onGoogleSignIn(ch).getOrThrow()
                                        connect.deleteAccount(tok, ch, deletion).getOrThrow()
                                        Telemetry.log("delete_sync_data", source = "CONNECT", label = "ok")
                                        showDeleteConfirm = false
                                        onToast(tr("Данные синхронизации удалены", "Sync data deleted"))
                                    } catch (e: Throwable) {
                                        Telemetry.log("delete_sync_data", source = "CONNECT", label = "failed", payload = buildJsonObject {
                                            put("error", connectErrorTag(e))
                                        })
                                        val cancelled = e.message == tr("Вход отменён", "Sign-in cancelled")
                                        if (!cancelled) onToast(connectErrorText(e, langRu))
                                    } finally {
                                        busy = false
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        // The phone can compute the account's Focus for other devices (spec B4); only NPU phones show it, unless the
        // owner turned developer mode on to test the path on another device. An enabled wired host always keeps its
        // operable off switch; enabling is gated on module, Connect link and capability state.
        if (capSnapshot == null) {
            FocusHostControl(
                host = focusHost,
                state = null,
                onFocusHostToggle = onFocusHostToggle,
                moduleOn = true,
                developerMode = developerMode,
                connected = true,
                langRu = langRu,
                legacy = true,
            )
        } else {
            FocusHostControl(
                host = focusHost,
                state = capSnapshot[FeatureKey.FOCUS_HOST],
                onFocusHostToggle = onFocusHostToggle,
                moduleOn = focusModuleOn,
                developerMode = developerMode,
                connected = ui.linked && ui.ready,
                langRu = langRu,
                legacy = false,
            )
        }
    }
}

/**
 * Shared Focus-host switch for both the legacy null snapshot and registry branches.
 * A wired enabled host keeps a checked operable off switch even after losing support, module,
 * network or developer mode. Detailed host capability statuses are developer-mode diagnostics only.
 * Enabling is gated by [canToggleFocusHost].
 */
@Composable
internal fun FocusHostControl(
    host: FocusHostUi,
    state: FeatureState?,
    onFocusHostToggle: ((Boolean) -> Unit)?,
    moduleOn: Boolean,
    developerMode: Boolean,
    connected: Boolean,
    langRu: Boolean,
    legacy: Boolean,
) {
    val wired = onFocusHostToggle != null
    val canToggle = if (legacy) {
        wired && (host.enabled || host.supported || developerMode)
    } else {
        canToggleFocusHost(state, host, developerMode, wired, moduleOn, connected)
    }
    if (canToggle) {
        val other = host.otherHostName
        val sub = if (!host.enabled && other != null) {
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
                checked = host.enabled,
                onCheckedChange = { on -> onFocusHostToggle?.invoke(on) },
                enabled = true,
                modifier = Modifier.testTag("focus-host-switch"),
                colors = monochromeSwitchColors(),
            )
        }
        if (developerMode && !legacy && state != null && state !is FeatureState.Ready) {
            StatusLine(
                capabilityStatusText(localizedFocusCapabilityState(state, langRu), langRu),
            )
        }
    } else if (developerMode) {
        // Technical host status is developer diagnostics only; normal users see either a useful switch or nothing.
        Spacer(Modifier.height(4.dp))
        CapabilityStatusRow(
            tr("Хост Фокуса", "Focus host"),
            localizedFocusCapabilityState(state ?: FeatureState.Unknown, langRu),
            testTag = "capability-FOCUS_HOST",
        )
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
    player: Player,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
    onToast: (String) -> Unit,
) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val scope = rememberCoroutineScope()
    val playerUi by player.ui.collectAsStateWithLifecycle()
    val remoteName = playerUi.remoteDevice ?: ui.remoteDeviceName.takeIf { ui.remoteActive }
    val compact = LocalWindowLayout.current == WindowLayout.COMPACT
    val scrimInteraction = remember { MutableInteractionSource() }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = .45f))
            .clickable(interactionSource = scrimInteraction, indication = null, onClick = onClose),
        contentAlignment = if (compact) Alignment.BottomCenter else Alignment.Center,
    ) {
        val cardInteraction = remember { MutableInteractionSource() }
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp)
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
                                        Telemetry.log("connect_transfer", source = "CONNECT", label = "requested", payload = buildJsonObject {
                                            put("targetPlatform", d.platform)
                                            put("sameLan", d.sameLanHint)
                                        })
                                        connect.transfer(d.deviceId, play = true).fold(
                                            onSuccess = {
                                                Telemetry.log("connect_transfer_result", source = "CONNECT", label = "ok")
                                                onClose()
                                            },
                                            onFailure = {
                                                Telemetry.log("connect_transfer_result", source = "CONNECT", label = "failed", payload = buildJsonObject {
                                                    put("error", connectErrorTag(it))
                                                })
                                                onToast(connectErrorText(it, langRu))
                                            },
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
            if (remoteName != null) {
                Spacer(Modifier.height(12.dp))
                Text(
                    tr("Громкость · $remoteName", "Volume · $remoteName"),
                    style = t(13, FontWeight.SemiBold),
                )
                Spacer(Modifier.height(2.dp))
                VolumeRow(player)
            }
            Spacer(Modifier.height(14.dp))
            Btn(tr("Настройки", "Settings"), XIcons.Settings, primary = false) {
                onClose()
                onOpenSettings()
            }
        }
    }
}

/** What this phone's own YouTube session offer looks like right now (the desktop's `yt_sync_qr_state`). */
data class YtSyncOfferUi(
    val uri: String? = null,
    val remainingSec: Int = 0,
    val sent: Boolean = false,
    val done: Boolean = false,
    val error: String? = null,
    /** Host offer epoch; stale URI/done snapshots must never close a newer automatic prompt. */
    val generation: Long = 0L,
    /** Automatic link prompt id this offer belongs to; null for manual offers. */
    val linkId: String? = null,
    /** Six public prompt reference digits shown in `link.shown`; null until an offer exists. */
    val ref: String? = null,
)

/** Localized category for a host-provided sync-offer error code; raw text is never echoed into the UI. */
internal fun ytSyncOfferErrorText(error: String, langRu: Boolean): String {
    val code = error.trim().lowercase()
    return when (code) {
        "expired", "ttl", "timeout", "code_expired" ->
            if (langRu) "Код истёк" else "Code expired"
        "not_xmusic", "invalid_qr", "bad_uri", "invalid_uri", "bad_qr" ->
            if (langRu) "Это не QR-код xMusic" else "This is not an xMusic QR code"
        "not_linked", "unlinked" ->
            if (langRu) "Устройство не привязано" else "This device is not linked"
        "offline", "no_connection", "network", "service_unavailable" ->
            if (langRu) "Нет связи с сервером — попробуйте ещё раз" else "No connection to the server — try again"
        "not_signed_in", "signed_out", "no_session" ->
            if (langRu) "Сначала войдите в YouTube Music" else "Sign in to YouTube Music first"
        "save_failed", "receive_failed", "decrypt_failed", "failed" ->
            if (langRu) {
                "Не удалось получить сессию. Обновите код и повторите попытку"
            } else {
                "Could not receive the session. Refresh the code and try again"
            }
        "cancelled", "canceled" ->
            if (langRu) "Отменено" else "Cancelled"
        else -> if (langRu) {
            "Не удалось получить сессию. Обновите код и повторите попытку"
        } else {
            "Could not receive the session. Refresh the code and try again"
        }
    }
}

@Composable
fun PairConfirmDialog(req: PairConfirmRequest, onRespond: (Boolean) -> Unit) {
    val x = LocalX.current
    val sub = listOf(req.platform, req.ip).filter { it.isNotBlank() }.joinToString(" · ")
    Dialog(onDismissRequest = { onRespond(false) }) {
        Column(
            Modifier.fillMaxWidth().glass(RoundedCornerShape(22.dp), x.glassFillStrong).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(tr("Подтвердите вход", "Approve sign-in"), style = t(18, FontWeight.SemiBold))
            Text(req.deviceName, style = t(15, FontWeight.Medium))
            if (sub.isNotBlank()) Text(sub, style = t(12, color = x.onSurfaceVariant))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) { Btn(tr("Отклонить", "Deny"), null, primary = false) { onRespond(false) } }
                Box(Modifier.weight(1f)) { Btn(tr("Разрешить", "Allow"), null, primary = true) { onRespond(true) } }
            }
        }
    }
}

@Composable
private fun HistoryDialog(
    items: List<HistoryEntry>?,
    onPlay: (String, String) -> Unit,
    onClose: () -> Unit,
) {
    val x = LocalX.current
    Dialog(onDismissRequest = onClose) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 480.dp).glass(RoundedCornerShape(22.dp), x.glassFillStrong).padding(16.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(tr("История", "History"), style = t(18, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 36.dp, iconSize = 18.dp, onClick = onClose)
            }
            Spacer(Modifier.height(8.dp))
            when {
                items == null -> Text(tr("Загрузка…", "Loading…"), style = t(14, color = x.onSurfaceVariant))
                items.isEmpty() -> Text(tr("История пуста", "No history yet"), style = t(14, color = x.onSurfaceVariant))
                else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(items) { entry ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                                .clickable { onPlay(entry.trackId, entry.title) }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(entry.title, style = t(14, FontWeight.Medium), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (entry.positionMs > 0) {
                                    Text("${entry.positionMs / 1000}s", style = t(11, color = x.onSurfaceVariant))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}


@Composable
private fun monochromeSwitchColors() = LocalX.current.let { x ->
    SwitchDefaults.colors(
        checkedThumbColor = x.onPrimary,
        checkedTrackColor = x.primary,
        checkedBorderColor = x.primary,
        uncheckedThumbColor = x.outline,
        uncheckedTrackColor = x.surfaceContainerHigh,
        uncheckedBorderColor = x.outlineVariant,
        disabledCheckedThumbColor = x.onPrimary.copy(alpha = 0.6f),
        disabledCheckedTrackColor = x.outline,
        disabledUncheckedThumbColor = x.outlineVariant,
        disabledUncheckedTrackColor = x.surfaceContainer,
        disabledUncheckedBorderColor = x.outlineVariant,
    )
}

/** Stable, non-sensitive error tag for telemetry/diagnostics (protocol code or exception class). */
internal fun connectErrorTag(error: Throwable): String {
    val code = (error as? ConnectException)?.code
    return (code ?: error::class.simpleName ?: "error")
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        .take(64)
        .ifBlank { "error" }
}

/** Localized, user-safe Connect error text; broker messages are never echoed. */
internal fun connectErrorText(error: Throwable, langRu: Boolean): String {
    val tag = connectErrorTag(error)
    return when (tag) {
        "bad_code", "expired", "no_code" -> if (langRu) "Неверный или просроченный код" else "Invalid or expired code"
        "rate_limited", "too_many_attempts" -> if (langRu) "Слишком много попыток — попробуйте позже" else "Too many attempts — try again later"
        "timeout" -> if (langRu) "Сервер не ответил вовремя" else "The server did not respond in time"
        "offline", "disconnected", "network_error", "not_connected", "device_offline" ->
            if (langRu) "Нет связи с сервером" else "No connection to the server"
        "bad_token", "device_removed" -> if (langRu) "Устройство отвязано — привяжите его заново" else "This device was unlinked — link it again"
        "bad_google_token", "bad_challenge", "auth_failed" -> if (langRu) "Не удалось войти в аккаунт" else "Could not sign in to the account"
        "command_refused" -> if (langRu) "Другое устройство отклонило команду" else "The other device refused the command"
        "link_no_peer" -> if (langRu) "Нет других устройств в сети" else "No other devices are online"
        "link_no_compatible_peer" -> if (langRu) {
            "На других устройствах недоступен автоматический вход — используйте QR вручную"
        } else {
            "Automatic sign-in is unavailable on your other devices — use QR manually"
        }
        "link_unavailable" -> if (langRu) "На другом устройстве сейчас нельзя войти" else "Sign-in is unavailable on the other device right now"
        "link_busy" -> if (langRu) "Запрос на вход уже выполняется" else "A sign-in request is already in progress"
        "link_stale" -> if (langRu) "Запрос устарел — попробуйте ещё раз" else "The request expired — try again"
        "link_not_ready" -> if (langRu) "Не удалось подготовить запрос — попробуйте ещё раз" else "Could not prepare the request — try again"
        "link_declined" -> if (langRu) "Вход отклонён на другом устройстве" else "Sign-in was declined on the other device"
        "unsupported", "unknown_type" -> if (langRu) {
            "Автоматический вход недоступен на этом сервере — используйте QR вручную"
        } else {
            "Automatic sign-in is unavailable on this server — use QR manually"
        }
        "stale_session" -> if (langRu) "Сессия изменилась — попробуйте ещё раз" else "The session changed — try again"
        "denied", "pair_denied", "declined", "rejected", "pair_declined" ->
            if (langRu) "Запрос на привязку отклонён" else "Linking request was declined"
        else -> if (langRu) "Не удалось выполнить действие ($tag)" else "Action failed ($tag)"
    }
}
