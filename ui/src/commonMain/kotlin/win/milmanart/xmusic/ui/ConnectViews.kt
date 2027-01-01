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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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

/** Settings card for the Google account, connected devices, transfer and sign-out. */
@Composable
fun ConnectSettingsCard(
    ui: ConnectUi,
    connect: ConnectClient,
    onGoogleSignIn: (suspend (nonce: String?) -> Result<String>)?,
    ytSignedIn: Boolean = false,
    onYouTubeSignIn: (() -> Unit)? = null,
    onYouTubeSignOut: (() -> Unit)? = null,
    onQrYouTubeSync: (suspend () -> Result<Unit>)? = null,
    onOpenQrSync: (() -> Unit)? = null,
    onToast: (String) -> Unit,
    focusHost: FocusHostUi = FocusHostUi(),
    developerMode: Boolean = false,
    onFocusHostToggle: ((Boolean) -> Unit)? = null,
    deviceName: String = "",
    onDeviceNameSave: ((String) -> Unit)? = null,
    onPlayHistory: ((String, String) -> Unit)? = null,
    onOpenYtSyncQr: (() -> Unit)? = null,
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
    var showLinkDialog by remember { mutableStateOf(false) }
    var showPairDialog by remember { mutableStateOf(false) }
    var inviteBusy by remember { mutableStateOf(false) }
    var pairNowMs by remember { mutableStateOf(connect.serverNowMs()) }
    LaunchedEffect(ui.pairCode) {
        if (ui.pairCode != null) showPairDialog = true else showPairDialog = false
    }
    LaunchedEffect(ui.pairCode, ui.pairExpiresTs) {
        if (ui.pairCode != null && ui.pairExpiresTs != null) {
            while (true) {
                pairNowMs = connect.serverNowMs()
                delay(1_000)
            }
        }
    }

    fun requestPairCode() {
        if (inviteBusy) return
        inviteBusy = true
        scope.launch {
            try {
                Telemetry.log("connect_pair_create", source = "CONNECT", label = "attempt")
                connect.createPairCode().fold(
                    onSuccess = {
                        Telemetry.log("connect_pair_create", source = "CONNECT", label = "ok")
                        showPairDialog = true
                    },
                    onFailure = { err ->
                        Telemetry.log("connect_pair_create", source = "CONNECT", label = "failed", payload = buildJsonObject {
                            put("code", connectErrorTag(err))
                        })
                        onToast(connectErrorText(err, langRu))
                    },
                )
            } finally {
                inviteBusy = false
            }
        }
    }

    val who = ui.profileEmail?.takeIf { it.isNotBlank() } ?: ui.profileName?.takeIf { it.isNotBlank() }
    val signedIn = ytSignedIn && ui.linked
    val anySigned = ui.linked || ytSignedIn
    val sortedDevices = ui.devices.sortedByDescending { it.online }

    suspend fun runChallengeGoogleSignIn(afterSignIn: () -> Unit) {
        val picker = onGoogleSignIn ?: return
        val client = connect
        val authGeneration = client.authorizationGeneration()
        if (!client.isAuthorizationCurrent(authGeneration)) {
            onToast(tr("Вход отменён", "Sign-in cancelled"))
            return
        }
        busy = true
        try {
            val ch = client.requestAuthChallenge("sign_in").getOrElse { err ->
                Telemetry.log("google_sign_in", source = "CONNECT", label = "challenge_failed", payload = buildJsonObject {
                    put("stage", "challenge")
                    put("error", connectErrorTag(err))
                })
                onToast(connectErrorText(err, langRu))
                return
            }
            if (!client.isAuthorizationCurrent(authGeneration)) {
                onToast(tr("Вход отменён", "Sign-in cancelled"))
                return
            }
            picker(ch).fold(
                onSuccess = { idTok ->
                    if (!client.isAuthorizationCurrent(authGeneration)) {
                        Telemetry.log("google_sign_in", source = "CONNECT", label = "cancelled", payload = buildJsonObject {
                            put("stage", "sign_in")
                        })
                        onToast(tr("Вход отменён", "Sign-in cancelled"))
                        return
                    }
                    client.signInGoogle(idTok, ch, expectedAuthGeneration = authGeneration).fold(
                        onSuccess = {
                            Telemetry.log("google_sign_in", source = "CONNECT", label = "ok")
                            afterSignIn()
                        },
                        onFailure = {
                            Telemetry.log("google_sign_in", source = "CONNECT", label = "sign_in_failed", payload = buildJsonObject {
                                put("stage", "sign_in")
                                put("error", connectErrorTag(it))
                            })
                            onToast(connectErrorText(it, langRu))
                        },
                    )
                },
                onFailure = { err ->
                    val cancelled = err.message == tr("Вход отменён", "Sign-in cancelled")
                    Telemetry.log("google_sign_in", source = "CONNECT", label = if (cancelled) "cancelled" else "picker_failed", payload = buildJsonObject {
                        put("stage", "picker")
                        put("result", if (cancelled) "cancelled" else "failed")
                        if (!cancelled) put("error", connectErrorTag(err))
                    })
                    // Never echo arbitrary provider/exception text into UI strings.
                    if (!cancelled) onToast(tr("Не удалось войти", "Sign-in failed"))
                },
            )
        } finally {
            busy = false
        }
    }
    val connectStatusText = when {
        ui.ready -> who?.let { tr("$it · синхронизация активна", "$it · device sync is active") }
            ?: tr("Синхронизация устройств активна", "Device sync is active")
        ui.linked -> who?.let { tr("$it · переподключение…", "$it · reconnecting…") }
            ?: tr("Нет связи с сервером — переподключение…", "No connection to the server — reconnecting…")
        else -> tr("Это устройство не привязано к синхронизации устройств", "This device is not linked to device sync")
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
            if (!ui.linked) {
                Spacer(Modifier.height(12.dp))
                Btn(tr("Привязать это устройство", "Link this device"), null, primary = true, enabled = !busy) {
                    showLinkDialog = true
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    tr(
                        "Отсканируйте QR-код на устройстве, где уже выполнен вход, или введите 6-значный код.",
                        "Scan the QR code on a device that is already linked, or enter the 6-digit code.",
                    ),
                    style = t(12, color = x.onSurfaceVariant),
                )
            } else if (ui.ready) {
                Spacer(Modifier.height(12.dp))
                Btn(tr("Пригласить другое устройство", "Link another device"), null, primary = false, enabled = !busy && !inviteBusy) {
                    requestPairCode()
                }
            } else {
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
            } else if (!anySigned && (onGoogleSignIn != null || onYouTubeSignIn != null)) {
                Spacer(Modifier.height(6.dp))
                StatusLine(
                    tr(
                        "Войдите через Google для рекомендаций YouTube Music, библиотеки и синхронизации устройств",
                        "Sign in with Google for YouTube Music recommendations, your library and device sync",
                    ),
                )
            }
            if (!guestMode) {
                if (!ytSignedIn && !ui.linked) {
                    if (onYouTubeSignIn != null) {
                        Spacer(Modifier.height(14.dp))
                        Btn(tr("Войти через Google", "Sign in with Google"), XIcons.User, primary = true, enabled = !busy) { onYouTubeSignIn() }
                    }
                    if (onGoogleSignIn != null && onQrYouTubeSync != null && onOpenQrSync != null) {
                        Spacer(Modifier.height(10.dp))
                        Btn(tr("Быстрый вход (аккаунт + QR)", "Quick sign-in (account + QR)"), null, primary = onYouTubeSignIn == null, enabled = !busy) {
                            scope.launch { runChallengeGoogleSignIn { onOpenQrSync() } }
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
                        scope.launch { runChallengeGoogleSignIn { onToast(tr("Вы вошли", "You're signed in")) } }
                    }
                }
            }
        } else {
            // Desktop: Connect sign-in is a separate Google OIDC button, available without the YouTube capability
            // and outside the legacy guest-mode wrapper. The YouTube Music account lives in DesktopAccountControls.
            Spacer(Modifier.height(12.dp))
            val desktop = requireNotNull(desktopAccount)
            val notice = desktop.googleNotice?.takeIf { it.isNotBlank() }
            if (!ui.linked) {
                if (onGoogleSignIn != null) {
                    Btn(
                        tr("Войти в xMusic Connect через Google", "Sign in to xMusic Connect with Google"),
                        XIcons.User,
                        primary = true,
                        enabled = !busy,
                    ) {
                        scope.launch { runChallengeGoogleSignIn { onToast(tr("Вы вошли", "You're signed in")) } }
                    }
                    if (notice != null) {
                        Spacer(Modifier.height(6.dp))
                        StatusLine(notice)
                    }
                } else {
                    StatusLine(notice ?: tr("OAuth не настроен", "Google sign-in is not configured"))
                }
            } else if (notice != null) {
                Spacer(Modifier.height(6.dp))
                StatusLine(notice)
            }
            DesktopAccountControls(
                account = desktop,
                connectUi = ui,
                state = signInState ?: FeatureState.Unknown,
                onShowQr = onOpenYtSyncQr,
                onToast = onToast,
            )
        }
        val managementVisible = if (desktopMode) ui.linked else anySigned
        if (managementVisible) {
            Spacer(Modifier.height(10.dp))
            if (!desktopMode) {
                Btn(tr("Выйти", "Sign out"), null, primary = false, enabled = !busy) {
                    scope.launch {
                        busy = true
                        try {
                            Telemetry.log("sign_out", source = "CONNECT", payload = buildJsonObject {
                                put("linked", ui.linked)
                                put("ytSignedIn", ytSignedIn)
                            })
                            // Explicit sign-out always invalidates pending Connect auth generation and manual unlink,
                            // even when the Connect UI is not linked yet (e.g. a Google OIDC login is in flight).
                            connect.signOut()
                            onYouTubeSignOut?.invoke()
                            if (connect.ui.value.signOutPending) {
                                onToast(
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
                            } else {
                                onToast(tr("Вы вышли", "You're signed out"))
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
            // Legacy phone sends its own YouTube Music session by QR; desktop owns this in DesktopAccountControls.
            if (!desktopMode && ytSignedIn && ui.linked && onOpenYtSyncQr != null) {
                Spacer(Modifier.height(10.dp))
                Btn(tr("Показать QR", "Show QR"), null, primary = false, enabled = !busy) { onOpenYtSyncQr() }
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
        if (showLinkDialog && !ui.linked) {
            LinkDeviceDialog(
                connect = connect,
                onDismiss = { showLinkDialog = false },
                onLinked = {
                    showLinkDialog = false
                    onToast(tr("Устройство привязано", "Device linked"))
                },
            )
        }
        if (showPairDialog && ui.linked) {
            val shownCode = ui.pairCode
            if (shownCode != null) {
                val expiresAt = ui.pairExpiresTs
                val remainingSec = if (expiresAt != null && expiresAt > 0L) {
                    ((expiresAt - pairNowMs).coerceAtLeast(0L) / 1000L)
                } else null
                PairCodeDialog(
                    code = shownCode,
                    remainingSec = remainingSec,
                    desktopMode = desktopMode,
                    onCopyText = onCopyText,
                    onRefresh = { requestPairCode() },
                    onClose = { showPairDialog = false },
                )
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
 * Shared Focus-host switch/status row for both the legacy null snapshot and registry branches.
 * With a wired callback an enabled host keeps a checked operable off switch (with the non-ready
 * reason beside it) even after losing support, module, network or developer mode; without a
 * callback it stays status-only. Enabling is gated by [canToggleFocusHost].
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
        if (!legacy && state != null && state !is FeatureState.Ready) {
            StatusLine(capabilityStatusText(state, langRu))
        }
    } else if (legacy) {
        if (host.enabled || host.supported || developerMode) {
            Spacer(Modifier.height(4.dp))
            StatusLine(tr("Хост Фокуса", "Focus host"))
        }
    } else {
        Spacer(Modifier.height(4.dp))
        CapabilityStatusRow(
            tr("Хост Фокуса", "Focus host"),
            state ?: FeatureState.Unknown,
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
                    Telemetry.log("yt_qr_sync", source = "CONNECT", label = "ok")
                    onToast(tr("YouTube Music подключён", "YouTube Music connected"))
                    onClose()
                },
                onFailure = { err ->
                    val cancelled = err.message == tr("Сканирование отменено", "Scan cancelled")
                    Telemetry.log("yt_qr_sync", source = "CONNECT", label = if (cancelled) "cancelled" else "failed", payload = buildJsonObject {
                        if (!cancelled) put("error", connectErrorTag(err))
                    })
                    if (!cancelled) {
                        onToast(
                            tr(
                                "Не удалось получить сессию. Обновите код и повторите попытку",
                                "Could not receive the session. Refresh the code and try again",
                            ),
                        )
                    }
                },
            )
        } finally {
            busy = false
        }
    }

    LaunchedEffect(autoLaunch) {
        if (autoLaunch) runScan()
    }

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
                Text(tr("Подключить YouTube Music", "Connect YouTube Music"), style = t(18, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 44.dp, iconSize = 20.dp, onClick = onClose)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                tr(
                    "Откройте xMusic на устройстве, где уже выполнен вход → Настройки → Показать QR и наведите камеру на код, чтобы не вводить пароль",
                    "Open xMusic on the device that is already signed in → Settings → Show QR, then point the camera at it to skip the password",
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

/** What this phone's own YouTube session offer looks like right now (the desktop's `yt_sync_qr_state`). */
data class YtSyncOfferUi(
    val uri: String? = null,
    val remainingSec: Int = 0,
    val sent: Boolean = false,
    val done: Boolean = false,
    val error: String? = null,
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

/** This phone as the sender: the QR another device scans to pull its YouTube Music session. */
@Composable
fun YtSyncShowSheet(offer: YtSyncOfferUi, onRefresh: () -> Unit, onClose: () -> Unit) {
    val x = LocalX.current
    val matrix = remember(offer.uri) { offer.uri?.let { runCatching { qrMatrix(it) }.getOrNull() } }
    val showQr = offer.uri != null && offer.remainingSec > 0
    // As on the PC: the sheet closes itself once the other device has saved the session.
    LaunchedEffect(offer.done) { if (offer.done) onClose() }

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
                Text(tr("Вход на другом устройстве по QR", "Sign in on another device by QR"),
                    style = t(18, FontWeight.SemiBold), modifier = Modifier.weight(1f))
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 44.dp, iconSize = 20.dp, onClick = onClose)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                tr(
                    "Откройте xMusic на другом устройстве → Настройки → Сканировать QR и наведите камеру на этот код",
                    "Open xMusic on the other device → Settings → Scan QR, then point its camera at this code",
                ),
                style = t(13, color = x.onSurfaceVariant),
            )
            Spacer(Modifier.height(14.dp))
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                when {
                    showQr && matrix != null -> {
                        Box(
                            Modifier.size(268.dp).clip(RoundedCornerShape(12.dp)).background(Color.White).padding(22.dp)
                                .testTag("yt-qr"),
                        ) {
                            Canvas(Modifier.fillMaxSize()) {
                                val n = matrix.size
                                val cell = size.minDimension / n
                                val left = (size.width - cell * n) / 2f
                                val top = (size.height - cell * n) / 2f
                                for (r in 0 until n) {
                                    for (c in 0 until n) {
                                        if (matrix[r][c]) {
                                            drawRect(Color.Black, Offset(left + c * cell, top + r * cell), Size(cell, cell))
                                        }
                                    }
                                }
                            }
                        }
                    }
                    offer.uri != null && !showQr -> {
                        // An expired QR is never drawn: there is nothing to scan, only Refresh remains.
                    }
                    else -> {
                        Text(tr("QR-код не создан", "No QR code yet"), style = t(14, color = x.onSurfaceVariant))
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            val time = "${offer.remainingSec / 60}:${(offer.remainingSec % 60).toString().padStart(2, '0')}"
            val line = when {
                offer.error != null -> ytSyncOfferErrorText(offer.error, Lang.isRu)
                offer.sent -> tr("Отправлено, жду сохранения…", "Sent, waiting for it to be saved…")
                showQr -> tr("Код действует $time", "The code is valid for $time")
                else -> tr("Код истёк", "Code expired")
            }
            Text(line, style = t(13, color = if (offer.error != null) x.err else x.onSurfaceVariant))
            Spacer(Modifier.height(14.dp))
            Btn(tr("Обновить", "Refresh"), null, primary = false, onClick = onRefresh)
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
        "offline", "disconnected", "network_error", "not_connected" -> if (langRu) "Нет связи с сервером" else "No connection to the server"
        "bad_token", "device_removed" -> if (langRu) "Устройство отвязано — привяжите его заново" else "This device was unlinked — link it again"
        "bad_google_token", "bad_challenge", "auth_failed" -> if (langRu) "Не удалось войти в аккаунт" else "Could not sign in to the account"
        "command_refused" -> if (langRu) "Другое устройство отклонило команду" else "The other device refused the command"
        else -> if (langRu) "Не удалось выполнить действие ($tag)" else "Action failed ($tag)"
    }
}

/** One-time 6-digit pairing code, its validity countdown and a QR encoding the same digits. */
@Composable
private fun PairCodePanel(
    code: String,
    remainingSec: Long?,
    desktopMode: Boolean,
    onCopy: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val matrix = remember(code) { runCatching { qrMatrix(code) }.getOrNull() }
    val copyInteraction = if (onCopy != null) {
        Modifier.pointerInput(code, desktopMode) {
            detectTapGestures(
                onTap = { if (desktopMode) onCopy() },
                onLongPress = { if (!desktopMode) onCopy() },
            )
        }
    } else Modifier
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        if (matrix != null) {
            Box(
                Modifier.size(220.dp).clip(RoundedCornerShape(12.dp)).background(Color.White).padding(18.dp)
                    .testTag("pair-qr"),
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val n = matrix.size
                    val cell = size.minDimension / n
                    val left = (size.width - cell * n) / 2f
                    val top = (size.height - cell * n) / 2f
                    for (r in 0 until n) {
                        for (c in 0 until n) {
                            if (matrix[r][c]) drawRect(Color.Black, Offset(left + c * cell, top + r * cell), Size(cell, cell))
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }
        Box(
            Modifier.clip(RoundedCornerShape(14.dp)).background(x.surfaceContainer)
                .then(copyInteraction).padding(horizontal = 18.dp, vertical = 10.dp)
                .testTag("pair-code"),
        ) {
            Text(code.chunked(3).joinToString(" "), style = t(28, FontWeight.SemiBold))
        }
        Spacer(Modifier.height(4.dp))
        if (onCopy != null) {
            Text(
                if (desktopMode) tr("Нажмите на код, чтобы скопировать", "Tap the code to copy")
                else tr("Нажмите и удерживайте код, чтобы скопировать", "Press and hold the code to copy"),
                style = t(11, color = x.onSurfaceVariant),
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            when {
                remainingSec == null -> tr("Одноразовый код для привязки другого устройства", "One-time code to link another device")
                remainingSec <= 0L -> tr("Срок действия кода истёк — создайте новый", "The code has expired — create a new one")
                else -> {
                    val time = "${remainingSec / 60}:${(remainingSec % 60).toString().padStart(2, '0')}"
                    tr("Код действует ещё $time", "The code is valid for $time")
                }
            },
            style = t(12, color = x.onSurfaceVariant),
        )
    }
}

/** Popup shown on a linked device: QR + one-time code, tap (desktop) / long-press (Android) copies the digits. */
@Composable
private fun PairCodeDialog(
    code: String,
    remainingSec: Long?,
    desktopMode: Boolean,
    onCopyText: ((String) -> Unit)?,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
) {
    val x = LocalX.current
    Dialog(onDismissRequest = onClose) {
        Column(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().glass(RoundedCornerShape(22.dp), x.glassFillStrong).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Пригласить другое устройство", "Link another device"),
                    style = t(18, FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 36.dp, iconSize = 18.dp, onClick = onClose)
            }
            Text(
                tr(
                    "Отсканируйте QR-код на новом устройстве в разделе «Аккаунт» или введите код вручную.",
                    "Scan this QR code on the new device in Account, or enter the code manually.",
                ),
                style = t(12, color = x.onSurfaceVariant),
            )
            PairCodePanel(
                code = code,
                remainingSec = remainingSec,
                desktopMode = desktopMode,
                onCopy = onCopyText?.let { copy -> { copy(code) } },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    Btn(tr("Обновить код", "Refresh code"), null, primary = false) { onRefresh() }
                }
                Box(Modifier.weight(1f)) {
                    Btn(tr("Готово", "Done"), null, primary = true) { onClose() }
                }
            }
        }
    }
}

/**
 * Single entry point for linking a new device: live camera QR scanner (Android; neutral placeholder where no
 * camera implementation exists) with an "Enter code" button that opens the 6-digit field right over the preview.
 */
@Composable
private fun LinkDeviceDialog(
    connect: ConnectClient,
    onDismiss: () -> Unit,
    onLinked: () -> Unit,
) {
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    val langRu = Lang.isRu
    val shortcuts = LocalShortcutState.current
    var showCodeEntry by remember { mutableStateOf(false) }
    var codeInput by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var lastScan by remember { mutableStateOf<String?>(null) }

    fun pairWithCode(raw: String) {
        if (busy) return
        val code = parsePairLinkCode(raw)
        if (code == null) {
            error = tr("Это не код привязки xMusic", "This is not an xMusic link code")
            return
        }
        error = null
        busy = true
        scope.launch {
            try {
                Telemetry.log("connect_pair", source = "CONNECT", label = "attempt")
                connect.pair(code).fold(
                    onSuccess = {
                        Telemetry.log("connect_pair", source = "CONNECT", label = "ok")
                        onLinked()
                    },
                    onFailure = { err ->
                        Telemetry.log("connect_pair", source = "CONNECT", label = "failed", payload = buildJsonObject {
                            put("code", connectErrorTag(err))
                        })
                        error = connectErrorText(err, langRu)
                    },
                )
            } finally {
                busy = false
            }
        }
    }

    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().glass(RoundedCornerShape(22.dp), x.glassFillStrong).padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Привязать устройство", "Link device"),
                    style = t(18, FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 36.dp, iconSize = 18.dp, onClick = { if (!busy) onDismiss() })
            }
            Text(
                tr(
                    "Наведите камеру на QR-код в разделе «Аккаунт» на уже привязанном устройстве или введите 6-значный код.",
                    "Point the camera at the QR code in Account on a device that is already linked, or enter the 6-digit code.",
                ),
                style = t(12, color = x.onSurfaceVariant),
            )
            Box(Modifier.fillMaxWidth().height(300.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black)) {
                QrScannerPreview(
                    onCodeScanned = { raw ->
                        if (!showCodeEntry && !busy && raw != lastScan) {
                            lastScan = raw
                            pairWithCode(raw)
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                    active = !showCodeEntry && !busy,
                )
                Column(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(10.dp)
                        .glass(RoundedCornerShape(14.dp), x.surfaceContainerHigh).padding(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (!showCodeEntry) {
                        Btn(tr("Ввести код", "Enter code"), null, primary = true, enabled = !busy) {
                            showCodeEntry = true
                            error = null
                        }
                    } else {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                                    .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                            ) {
                                if (codeInput.isEmpty()) Text(tr("6 цифр", "6 digits"), style = t(14, color = x.outline))
                                BasicTextField(
                                    value = codeInput,
                                    onValueChange = { v -> codeInput = v.filter { it.isDigit() }.take(6); error = null },
                                    singleLine = true,
                                    textStyle = t(14),
                                    cursorBrush = SolidColor(x.primary),
                                    modifier = Modifier.fillMaxWidth().testTag("link-device-code")
                                        .trackTextInputFocus("link-device-code", shortcuts),
                                )
                            }
                            Btn(tr("Привязать", "Link"), null, primary = true, enabled = !busy && codeInput.length == 6) {
                                pairWithCode(codeInput)
                            }
                        }
                        Text(
                            tr("Сканировать QR", "Scan QR"),
                            style = t(12, color = x.primary),
                            modifier = Modifier.clickable(enabled = !busy) {
                                showCodeEntry = false
                                error = null
                            }.testTag("link-device-scan-instead"),
                        )
                    }
                }
            }
            error?.let { errText ->
                Text(errText, style = t(12, color = x.err), modifier = Modifier.testTag("link-device-error"))
            }
            Btn(tr("Отмена", "Cancel"), null, primary = false, enabled = !busy) { onDismiss() }
        }
    }
}
