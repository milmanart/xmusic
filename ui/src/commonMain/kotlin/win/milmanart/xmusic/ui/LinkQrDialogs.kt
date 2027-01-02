package win.milmanart.xmusic.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.qr.LinkQrPayload
import win.milmanart.xmusic.qr.QrScannerPreview
import win.milmanart.xmusic.qr.buildCombinedLinkQrUri
import win.milmanart.xmusic.qr.parseLinkQrPayload
import win.milmanart.xmusic.qr.qrMatrix
import win.milmanart.xmusic.qr.qrScannerSupported
import win.milmanart.xmusic.qr.sha256Hex
import win.milmanart.xmusic.tr

private enum class LinkStage {
    IDLE, PAIRING, PAIRING_STEP1, GOOGLE_STEP1, SYNC_YT, SYNC_YT_STEP2,
}

private sealed interface GoogleOutcome {
    data object Success : GoogleOutcome
    data object Cancelled : GoogleOutcome
    data object Failed : GoogleOutcome
}

private const val MAX_LINK_INPUT_CHARS = 2048

private fun offlineMessage(): String = tr("Нет связи с сервером", "No connection to the server")

private fun selfQrMessage(): String =
    tr("Нельзя использовать QR-код этого же устройства", "You cannot use this device’s own QR code")

private fun youtubeUnavailableMessage(): String =
    tr("Вход в YouTube Music недоступен на этом устройстве", "YouTube Music sign-in is unavailable on this device")

private fun youtubeReceiveErrorMessage(): String = tr(
    "Не удалось получить сессию. Обновите код и повторите попытку",
    "Could not receive the session. Refresh the code and try again",
)

private fun partialLinkErrorMessage(): String = tr(
    "Устройство привязано, но не удалось перенести YouTube Music. Обновите QR на другом устройстве и повторите.",
    "Device linked, but YouTube Music could not be transferred. Refresh the QR on the other device and try again.",
)

private fun invalidQrMessage(): String = tr("Это не QR-код xMusic", "This is not an xMusic QR code")

/**
 * Single receiver dialog for all device/account linking: Android shows a live camera scanner with an optional
 * 6-digit code overlay; desktop/iOS use a direct code-or-URI field. A combined sender QR links Connect first and then
 * transfers the YouTube Music session in one pass. All raw QR payloads stay out of persistent state; Android camera
 * dedup retains only a SHA-256 fingerprint.
 */
@Composable
internal fun LinkByQrDialog(
    connect: ConnectClient?,
    connectUi: ConnectUi,
    ytSignedIn: Boolean,
    signInAllowed: Boolean,
    ytSyncAllowed: Boolean = signInAllowed,
    onGoogleSignIn: (suspend (nonce: String?) -> Result<String>)?,
    onYouTubeSignIn: (() -> Unit)?,
    onReceiveYtSyncUri: (suspend (String) -> Result<Unit>)?,
    sessionGeneration: Long,
    onDismiss: () -> Unit,
    onToast: (String) -> Unit,
    hostOwnsYtToast: Boolean = false,
) {
    val x = LocalX.current
    val scope = rememberCoroutineScope()
    val shortcuts = LocalShortcutState.current
    val latestYtSignedIn = rememberUpdatedState(ytSignedIn)
    val latestSignInAllowed = rememberUpdatedState(signInAllowed)
    val latestYtSyncAllowed = rememberUpdatedState(ytSyncAllowed)
    val latestOnGoogle = rememberUpdatedState(onGoogleSignIn)
    val latestOnYouTube = rememberUpdatedState(onYouTubeSignIn)
    val latestReceive = rememberUpdatedState(onReceiveYtSyncUri)
    val latestOnDismiss = rememberUpdatedState(onDismiss)
    val latestOnToast = rememberUpdatedState(onToast)
    val latestConnectUi = rememberUpdatedState(connectUi)

    var input by remember { mutableStateOf("") }
    var showCodeEntry by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var stage by remember { mutableStateOf(LinkStage.IDLE) }
    var error by remember { mutableStateOf<String?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    var lastScanDigest by remember { mutableStateOf<String?>(null) }
    var pairLinkedInThisDialog by remember { mutableStateOf(false) }
    val fieldFocus = remember { FocusRequester() }
    val codeFocus = remember { FocusRequester() }

    fun currentDeviceId(client: ConnectClient): String? =
        client.ui.value.deviceId?.takeIf { it.isNotBlank() }
            ?: latestConnectUi.value.deviceId?.takeIf { it.isNotBlank() }

    fun currentlyLinkedReady(client: ConnectClient): Boolean =
        (client.ui.value.linked && client.ui.value.ready) ||
            (latestConnectUi.value.linked && latestConnectUi.value.ready)

    fun closeDialog() {
        input = ""
        error = null
        lastScanDigest = null
        busy = false
        stage = LinkStage.IDLE
        job = null
        latestOnDismiss.value()
    }

    fun cancelAll() {
        val active = job
        job = null
        active?.cancel()
        input = ""
        error = null
        lastScanDigest = null
        showCodeEntry = false
        busy = false
        stage = LinkStage.IDLE
        latestOnDismiss.value()
    }

    fun succeedAndClose(message: String) {
        latestOnToast.value(message)
        closeDialog()
    }

    fun succeedYtAndClose(linkedMessage: String, ytOnlyMessage: String, linkedByThisFlow: Boolean) {
        if (!hostOwnsYtToast) {
            succeedAndClose(if (linkedByThisFlow) linkedMessage else ytOnlyMessage)
            return
        }
        if (linkedByThisFlow) latestOnToast.value(tr("Устройство привязано", "Device linked"))
        closeDialog()
    }

    suspend fun runOidc(client: ConnectClient): GoogleOutcome {
        val picker = latestOnGoogle.value
        if (picker == null) {
            error = tr("Вход через Google недоступен", "Google sign-in is unavailable")
            return GoogleOutcome.Failed
        }
        val authGeneration = client.authorizationGeneration()
        if (!client.isAuthorizationCurrent(authGeneration)) return GoogleOutcome.Cancelled
        val ch = client.requestAuthChallenge("sign_in").getOrElse { err ->
            Telemetry.log("google_sign_in", source = "CONNECT", label = "challenge_failed", payload = buildJsonObject {
                put("stage", "challenge")
                put("error", connectErrorTag(err))
            })
            error = connectErrorText(err, Lang.isRu)
            return GoogleOutcome.Failed
        }
        if (!client.isAuthorizationCurrent(authGeneration)) return GoogleOutcome.Cancelled
        val idTok = picker(ch).getOrElse { err ->
            val cancelled = err.message == tr("Вход отменён", "Sign-in cancelled")
            Telemetry.log("google_sign_in", source = "CONNECT", label = if (cancelled) "cancelled" else "picker_failed", payload = buildJsonObject {
                put("stage", "picker")
                put("result", if (cancelled) "cancelled" else "failed")
                if (!cancelled) put("error", connectErrorTag(err))
            })
            if (!cancelled) error = tr("Не удалось войти", "Sign-in failed")
            return if (cancelled) GoogleOutcome.Cancelled else GoogleOutcome.Failed
        }
        if (!client.isAuthorizationCurrent(authGeneration)) {
            Telemetry.log("google_sign_in", source = "CONNECT", label = "cancelled", payload = buildJsonObject {
                put("stage", "sign_in")
            })
            return GoogleOutcome.Cancelled
        }
        return client.signInGoogle(idTok, ch, expectedAuthGeneration = authGeneration).fold(
            onSuccess = {
                Telemetry.log("google_sign_in", source = "CONNECT", label = "ok")
                GoogleOutcome.Success
            },
            onFailure = { err ->
                Telemetry.log("google_sign_in", source = "CONNECT", label = "sign_in_failed", payload = buildJsonObject {
                    put("stage", "sign_in")
                    put("error", connectErrorTag(err))
                })
                error = connectErrorText(err, Lang.isRu)
                GoogleOutcome.Failed
            },
        )
    }

    suspend fun pairConnect(client: ConnectClient, code: String): Boolean {
        Telemetry.log("connect_pair", source = "CONNECT", label = "attempt")
        return client.pair(code).fold(
            onSuccess = {
                Telemetry.log("connect_pair", source = "CONNECT", label = "ok")
                true
            },
            onFailure = { err ->
                Telemetry.log("connect_pair", source = "CONNECT", label = "failed", payload = buildJsonObject {
                    put("code", connectErrorTag(err))
                })
                error = connectErrorText(err, Lang.isRu)
                false
            },
        )
    }

    suspend fun syncYt(
        client: ConnectClient,
        parsed: LinkQrPayload,
        raw: String?,
        step2: Boolean,
        failureText: String,
    ): Boolean {
        if (raw == null) {
            error = failureText
            return false
        }
        val callback = latestReceive.value
        if (callback == null || !latestYtSyncAllowed.value) {
            error = youtubeUnavailableMessage()
            return false
        }
        if (!currentlyLinkedReady(client)) {
            error = offlineMessage()
            return false
        }
        val sender = when (parsed) {
            is LinkQrPayload.YouTubeOnly -> parsed.senderDeviceId
            is LinkQrPayload.Combined -> parsed.senderDeviceId
            else -> null
        }
        val myDid = currentDeviceId(client)
        if (sender != null && myDid != null && sender == myDid) {
            error = selfQrMessage()
            return false
        }
        stage = if (step2) LinkStage.SYNC_YT_STEP2 else LinkStage.SYNC_YT
        val result = try {
            callback(raw)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
        if (result.isSuccess) {
            Telemetry.log("yt_qr_sync", source = "CONNECT", label = "ok")
            return true
        }
        val failure = result.exceptionOrNull()
        val cancelled = failure?.message == tr("Сканирование отменено", "Scan cancelled")
        Telemetry.log("yt_qr_sync", source = "CONNECT", label = if (cancelled) "cancelled" else "failed", payload = buildJsonObject {
            if (!cancelled) put("error", connectErrorTag(failure ?: IllegalStateException("failed")))
        })
        if (cancelled) {
            error = null
            return false
        }
        error = failureText
        return false
    }

    suspend fun runFlow(client: ConnectClient, parsed: LinkQrPayload, raw: String?) {
        val uiNow = latestConnectUi.value
        val canYt = latestReceive.value != null && latestYtSyncAllowed.value
        when (parsed) {
            is LinkQrPayload.PairOnly -> {
                if (uiNow.linked) {
                    error = if (!uiNow.ready) offlineMessage() else tr(
                        "Устройство уже привязано. Отсканируйте QR с устройства с активным YouTube Music.",
                        "This device is already linked. Scan a QR from a device signed in to YouTube Music.",
                    )
                    return
                }
                stage = LinkStage.PAIRING
                if (!pairConnect(client, parsed.code)) return
                if (canYt && !latestYtSignedIn.value) {
                    pairLinkedInThisDialog = true
                    error = null
                    return
                }
                succeedAndClose(tr("Устройство привязано", "Device linked"))
            }
            is LinkQrPayload.YouTubeOnly -> {
                if (uiNow.linked) {
                    if (!uiNow.ready) {
                        error = offlineMessage()
                        return
                    }
                    if (latestYtSignedIn.value) {
                        succeedAndClose(tr("YouTube Music подключён", "YouTube Music connected"))
                        return
                    }
                    if (!canYt) {
                        error = youtubeUnavailableMessage()
                        return
                    }
                    val ok = syncYt(client, parsed, raw, step2 = false, failureText = youtubeReceiveErrorMessage())
                    if (ok) {
                        succeedYtAndClose(
                            tr("Устройство привязано и YouTube Music подключён", "Device linked and YouTube Music connected"),
                            tr("YouTube Music подключён", "YouTube Music connected"),
                            linkedByThisFlow = false,
                        )
                    } else if (latestYtSignedIn.value) {
                        latestOnToast.value(youtubeReceiveErrorMessage())
                        closeDialog()
                    }
                    return
                }
                if (!canYt || latestOnGoogle.value == null) {
                    error = tr(
                        "Этот QR только для YouTube Music. Сначала привяжите устройство 6-значным кодом.",
                        "This QR is for YouTube Music only. Link this device with a 6-digit code first.",
                    )
                    return
                }
                stage = LinkStage.GOOGLE_STEP1
                when (runOidc(client)) {
                    GoogleOutcome.Cancelled -> {
                        error = null
                        return
                    }
                    GoogleOutcome.Failed -> return
                    GoogleOutcome.Success -> Unit
                }
                if (!currentlyLinkedReady(client)) {
                    error = offlineMessage()
                    return
                }
                pairLinkedInThisDialog = true
                if (latestYtSignedIn.value) {
                    succeedAndClose(tr("Устройство привязано", "Device linked"))
                    return
                }
                val ok = syncYt(client, parsed, raw, step2 = true, failureText = partialLinkErrorMessage())
                if (ok) {
                    succeedYtAndClose(
                        tr("Устройство привязано и YouTube Music подключён", "Device linked and YouTube Music connected"),
                        tr("YouTube Music подключён", "YouTube Music connected"),
                        linkedByThisFlow = true,
                    )
                } else if (latestYtSignedIn.value) {
                    latestOnToast.value(partialLinkErrorMessage())
                    closeDialog()
                }
            }
            is LinkQrPayload.Combined -> {
                if (uiNow.linked) {
                    if (!uiNow.ready) {
                        error = offlineMessage()
                        return
                    }
                    if (latestYtSignedIn.value) {
                        succeedAndClose(tr("YouTube Music подключён", "YouTube Music connected"))
                        return
                    }
                    if (!canYt) {
                        error = youtubeUnavailableMessage()
                        return
                    }
                    val ok = syncYt(client, parsed, raw, step2 = false, failureText = youtubeReceiveErrorMessage())
                    if (ok) {
                        succeedYtAndClose(
                            tr("Устройство привязано и YouTube Music подключён", "Device linked and YouTube Music connected"),
                            tr("YouTube Music подключён", "YouTube Music connected"),
                            linkedByThisFlow = false,
                        )
                    }
                    else if (latestYtSignedIn.value) {
                        latestOnToast.value(youtubeReceiveErrorMessage())
                        closeDialog()
                    }
                    return
                }
                val willSync = canYt && !latestYtSignedIn.value
                stage = if (willSync) LinkStage.PAIRING_STEP1 else LinkStage.PAIRING
                if (!pairConnect(client, parsed.pairCode)) return
                pairLinkedInThisDialog = true
                if (!willSync || latestYtSignedIn.value) {
                    succeedAndClose(tr("Устройство привязано", "Device linked"))
                    return
                }
                val ok = syncYt(client, parsed, raw, step2 = true, failureText = partialLinkErrorMessage())
                if (ok) {
                    succeedYtAndClose(
                        tr("Устройство привязано и YouTube Music подключён", "Device linked and YouTube Music connected"),
                        tr("YouTube Music подключён", "YouTube Music connected"),
                        linkedByThisFlow = true,
                    )
                } else if (latestYtSignedIn.value) {
                    latestOnToast.value(partialLinkErrorMessage())
                    closeDialog()
                }
            }
        }
    }

    fun launchWork(initialStage: LinkStage, work: suspend () -> Unit) {
        if (busy) return
        error = null
        busy = true
        stage = initialStage
        val launched = scope.launch {
            try {
                work()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                if (isActive) error = tr("Не удалось выполнить действие", "Action failed")
            } finally {
                if (isActive) {
                    busy = false
                    stage = LinkStage.IDLE
                    job = null
                }
            }
        }
        job = launched
    }

    fun submitRaw(raw: String) {
        if (busy) return
        val trimmed = raw.trim()
        input = ""
        if (trimmed.isEmpty()) return
        val parsed = parseLinkQrPayload(trimmed)
        if (parsed == null) {
            error = invalidQrMessage()
            return
        }
        val client = connect
        if (client == null) {
            error = offlineMessage()
            return
        }
        val uiNow = latestConnectUi.value
        val sender = when (parsed) {
            is LinkQrPayload.YouTubeOnly -> parsed.senderDeviceId
            is LinkQrPayload.Combined -> parsed.senderDeviceId
            else -> null
        }
        val myDid = currentDeviceId(client)
        if (sender != null && (uiNow.linked || client.ui.value.linked) && myDid != null && sender == myDid) {
            error = selfQrMessage()
            return
        }
        error = null
        val uriForSync: String? = when (parsed) {
            is LinkQrPayload.PairOnly -> null
            else -> trimmed
        }
        launchWork(LinkStage.IDLE) { runFlow(client, parsed, uriForSync) }
    }

    fun startFallbackOidc(client: ConnectClient) {
        launchWork(LinkStage.GOOGLE_STEP1) {
            when (runOidc(client)) {
                GoogleOutcome.Success -> succeedAndClose(tr("Вы вошли", "You're signed in"))
                GoogleOutcome.Cancelled -> error = null
                GoogleOutcome.Failed -> Unit
            }
        }
    }

    fun launchBrowserFallback() {
        if (busy) return
        val callback = latestOnYouTube.value ?: return
        cancelAll()
        callback()
    }

    var lastSessionGeneration by remember { mutableStateOf(sessionGeneration) }
    LaunchedEffect(sessionGeneration) {
        if (sessionGeneration != lastSessionGeneration) {
            lastSessionGeneration = sessionGeneration
            // A successful desktop YouTube receive bumps sessionGeneration while the ACK/save callback is still
            // finishing. Let that in-flight transfer complete (the host validates/owns the session transition);
            // cancel stale auth/pair operations and any idle dialog instead.
            val syncing = busy && (stage == LinkStage.SYNC_YT || stage == LinkStage.SYNC_YT_STEP2)
            if (!syncing) cancelAll()
        }
    }

    val receiveAllowed = ytSyncAllowed && onReceiveYtSyncUri != null
    val receiveMode = connectUi.linked && connectUi.ready && !ytSignedIn && receiveAllowed
    var wasReceiveMode by remember { mutableStateOf(receiveMode) }
    LaunchedEffect(receiveMode, ytSignedIn, busy, connectUi.linked, connectUi.ready) {
        if (busy) return@LaunchedEffect
        if (wasReceiveMode && (!receiveMode || ytSignedIn)) {
            cancelAll()
        } else if (ytSignedIn && connectUi.linked && connectUi.ready) {
            cancelAll()
        }
        wasReceiveMode = receiveMode
    }
    LaunchedEffect(connectUi.linked) {
        if (connectUi.linked) showCodeEntry = false
    }
    DisposableEffect(Unit) {
        onDispose {
            job?.cancel()
            job = null
            input = ""
        }
    }

    val scanner = qrScannerSupported
    val offline = connectUi.linked && !connectUi.ready
    val linked = connectUi.linked
    val canYt = ytSyncAllowed && onReceiveYtSyncUri != null
    val waitingLinked = pairLinkedInThisDialog && linked && !ytSignedIn
    val canManualCode = !linked
    val hasYouTubeFallback = onYouTubeSignIn != null && signInAllowed
    val showYouTubeNoDevice = !linked && !ytSignedIn && hasYouTubeFallback
    val showBrowser = linked && !ytSignedIn && hasYouTubeFallback
    val showOidc = !linked && onGoogleSignIn != null && !showYouTubeNoDevice && (isDesktopPlatform || signInAllowed)

    LaunchedEffect(scanner, offline) {
        if (!scanner && !offline) runCatching { fieldFocus.requestFocus() }
    }
    LaunchedEffect(showCodeEntry, scanner) {
        if (scanner && showCodeEntry) runCatching { codeFocus.requestFocus() }
    }

    val description = when {
        offline -> tr("Сервер недоступен — приложение переподключается.", "Server is unreachable — reconnecting.")
        linked && !ytSignedIn -> if (scanner) {
            tr(
                "Отсканируйте QR-код на другом устройстве, чтобы перенести YouTube Music.",
                "Scan the QR code on another device to transfer YouTube Music.",
            )
        } else {
            tr(
                "Вставьте ссылку из QR-кода телефона, чтобы перенести YouTube Music.",
                "Paste the link from your phone’s QR code to transfer YouTube Music.",
            )
        }
        !linked && scanner -> if (canYt && !ytSignedIn) {
            tr(
                "Отсканируйте QR-код на другом устройстве — привяжет синхронизацию и перенесёт YouTube Music.",
                "Scan the QR code on another device to link sync and transfer YouTube Music.",
            )
        } else {
            tr(
                "Отсканируйте QR-код на другом устройстве или введите 6-значный код, чтобы привязать синхронизацию.",
                "Scan the QR code on another device or enter the 6-digit code to link device sync.",
            )
        }
        !linked -> tr(
            "Введите 6-значный код или вставьте ссылку из QR-кода другого устройства, либо войдите через Google.",
            "Enter the 6-digit code or paste the link from another device’s QR code, or sign in with Google.",
        )
        else -> tr(
            "Отсканируйте QR-код на другом устройстве, чтобы перенести YouTube Music.",
            "Scan the QR code on another device to transfer YouTube Music.",
        )
    }

    val stageLabel = when (stage) {
        LinkStage.PAIRING -> tr("Подтвердите вход на другом устройстве…", "Approve sign-in on the other device…")
        LinkStage.PAIRING_STEP1 -> tr("Шаг 1 из 2 · Подтвердите вход на другом устройстве…", "Step 1 of 2 · Approve sign-in on the other device…")
        LinkStage.GOOGLE_STEP1 -> tr("Шаг 1 из 2 · Подтвердите аккаунт Google…", "Step 1 of 2 · Confirm your Google account…")
        LinkStage.SYNC_YT -> tr("Переносим YouTube Music…", "Transferring YouTube Music…")
        LinkStage.SYNC_YT_STEP2 -> tr("Шаг 2 из 2 · Переносим YouTube Music…", "Step 2 of 2 · Transferring YouTube Music…")
        LinkStage.IDLE -> null
    }

    val desktopVisualTransformation = if (input.any { !it.isDigit() }) {
        PasswordVisualTransformation()
    } else {
        VisualTransformation.None
    }

    Dialog(onDismissRequest = { cancelAll() }) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        cancelAll()
                        true
                    } else false
                }
                .glass(RoundedCornerShape(22.dp), x.glassFillStrong)
                .padding(18.dp)
                .testTag("link-qr-dialog"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Ручная привязка", "Manual linking"),
                    style = t(18, FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 36.dp, iconSize = 18.dp, onClick = { cancelAll() })
            }
            Text(description, style = t(12, color = x.onSurfaceVariant))
            if (waitingLinked && error == null) {
                Text(
                    if (scanner) {
                        tr(
                            "Устройство привязано. Отсканируйте QR-код на устройстве с активным YouTube Music, чтобы перенести YouTube Music.",
                            "Device linked. Scan the QR code on a device signed in to YouTube Music to transfer YouTube Music.",
                        )
                    } else {
                        tr(
                            "Устройство привязано. Вставьте ссылку из QR-кода телефона, чтобы перенести YouTube Music.",
                            "Device linked. Paste the link from your phone’s QR code to transfer YouTube Music.",
                        )
                    },
                    style = t(12, color = x.primary),
                    modifier = Modifier.testTag("link-qr-linked"),
                )
            }
            if (busy && stageLabel != null) {
                Text(
                    stageLabel,
                    style = t(13, FontWeight.Medium),
                    modifier = Modifier.testTag("link-qr-stage"),
                )
            }
            if (!offline) {
                if (scanner) {
                    Box(Modifier.fillMaxWidth().height(300.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black)) {
                        QrScannerPreview(
                            onCodeScanned = { raw ->
                                if (!(showCodeEntry && canManualCode) && !busy) {
                                    val digest = sha256Hex(raw)
                                    if (digest != lastScanDigest) {
                                        lastScanDigest = digest
                                        submitRaw(raw)
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                            active = !busy && !(showCodeEntry && canManualCode),
                        )
                        if (canManualCode) {
                            Column(
                                Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(10.dp)
                                    .glass(RoundedCornerShape(14.dp), x.surfaceContainerHigh).padding(10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (!showCodeEntry) {
                                    Btn(
                                        tr("Ввести код", "Enter code"),
                                        null,
                                        primary = true,
                                        enabled = !busy,
                                        modifier = Modifier.testTag("link-qr-code-toggle"),
                                    ) {
                                        showCodeEntry = true
                                        input = ""
                                        error = null
                                        lastScanDigest = null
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
                                            if (input.isEmpty()) Text(tr("6 цифр", "6 digits"), style = t(14, color = x.outline))
                                            BasicTextField(
                                                value = input,
                                                onValueChange = { value ->
                                                    input = value.filter { it.isDigit() }.take(6)
                                                    error = null
                                                },
                                                singleLine = true,
                                                textStyle = t(14),
                                                cursorBrush = SolidColor(x.primary),
                                                modifier = Modifier.fillMaxWidth()
                                                    .focusRequester(codeFocus)
                                                    .trackTextInputFocus("link-qr-code", shortcuts)
                                                    .testTag("link-qr-code-field"),
                                            )
                                        }
                                        Btn(
                                            tr("Привязать", "Link"),
                                            null,
                                            primary = true,
                                            enabled = !busy && input.length == 6,
                                            modifier = Modifier.testTag("link-qr-submit"),
                                        ) { submitRaw(input) }
                                    }
                                    Text(
                                        tr("Сканировать QR", "Scan QR"),
                                        style = t(12, color = x.primary),
                                        modifier = Modifier.clickable(enabled = !busy) {
                                            showCodeEntry = false
                                            input = ""
                                            error = null
                                            lastScanDigest = null
                                        }.testTag("link-qr-scan-instead"),
                                    )
                                }
                            }
                        }
                    }
                } else {
                    Box(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                            .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        val placeholder = if (linked) "xmusic://…" else tr("6 цифр или xmusic://…", "6 digits or xmusic://…")
                        if (input.isEmpty()) {
                            Text(placeholder, style = t(14, color = x.outline), maxLines = 1)
                        }
                        BasicTextField(
                            value = input,
                            onValueChange = { value ->
                                input = value.replace("\n", "").replace("\r", "").take(MAX_LINK_INPUT_CHARS)
                                error = null
                            },
                            singleLine = true,
                            textStyle = t(14),
                            cursorBrush = SolidColor(x.primary),
                            visualTransformation = desktopVisualTransformation,
                            modifier = Modifier.fillMaxWidth()
                                .focusRequester(fieldFocus)
                                .trackTextInputFocus("link-qr-field", shortcuts)
                                .testTag("link-qr-field"),
                        )
                    }
                }
            }
            error?.let { message ->
                Text(message, style = t(12, color = x.err), modifier = Modifier.testTag("link-qr-error"))
            }
            if (scanner && error != null && !busy && !showCodeEntry) {
                Text(
                    tr("Сканировать снова", "Scan again"),
                    style = t(12, color = x.primary),
                    modifier = Modifier.clickable {
                        error = null
                        lastScanDigest = null
                    }.testTag("link-qr-scan-again"),
                )
            }
            if (showYouTubeNoDevice) {
                Btn(
                    tr("Нет другого устройства? Войти через Google", "No other device? Sign in with Google"),
                    XIcons.User,
                    primary = false,
                    enabled = !busy,
                    modifier = Modifier.testTag("link-qr-google-fallback"),
                ) { launchBrowserFallback() }
            }
            if (showBrowser) {
                Btn(
                    tr("Войти в браузере", "Sign in via browser"),
                    XIcons.User,
                    primary = false,
                    enabled = !busy,
                    modifier = Modifier.testTag("link-qr-browser-fallback"),
                ) { launchBrowserFallback() }
            }
            if (showOidc) {
                Btn(
                    tr("Войти через Google", "Sign in with Google"),
                    XIcons.User,
                    primary = false,
                    enabled = !busy,
                    modifier = Modifier.testTag("link-qr-google-fallback"),
                ) {
                    val client = connect ?: return@Btn
                    startFallbackOidc(client)
                }
            }
            when {
                pairLinkedInThisDialog && linked && !ytSignedIn -> {
                    if (!scanner && !offline) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Btn(
                                tr("Готово", "Done"),
                                null,
                                primary = false,
                                enabled = !busy,
                                modifier = Modifier.testTag("link-qr-done"),
                            ) {
                                latestOnToast.value(tr("Устройство привязано", "Device linked"))
                                closeDialog()
                            }
                            Btn(
                                tr("Подключить", "Connect"),
                                null,
                                primary = true,
                                enabled = !busy && input.isNotBlank(),
                                modifier = Modifier.testTag("link-qr-submit"),
                            ) { submitRaw(input) }
                        }
                    } else {
                        Btn(
                            tr("Готово", "Done"),
                            null,
                            primary = true,
                            enabled = !busy,
                            modifier = Modifier.testTag("link-qr-done"),
                        ) {
                            latestOnToast.value(tr("Устройство привязано", "Device linked"))
                            closeDialog()
                        }
                    }
                }
                scanner || offline -> {
                    Btn(
                        tr("Отмена", "Cancel"),
                        null,
                        primary = false,
                        enabled = true,
                        modifier = Modifier.testTag("link-qr-cancel"),
                    ) { cancelAll() }
                }
                else -> {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Btn(
                            tr("Отмена", "Cancel"),
                            null,
                            primary = false,
                            enabled = true,
                            modifier = Modifier.testTag("link-qr-cancel"),
                        ) { cancelAll() }
                        Btn(
                            if (linked) tr("Подключить", "Connect") else tr("Привязать", "Link"),
                            null,
                            primary = true,
                            enabled = !busy && input.isNotBlank(),
                            modifier = Modifier.testTag("link-qr-submit"),
                        ) { submitRaw(input) }
                    }
                }
            }
        }
    }
}

/**
 * Single sender dialog: one QR for another device (combined Connect + YouTube Music when the sender is signed in,
 * otherwise Connect-only) plus the copyable 6-digit code. Never draws a QR until every expected part is ready.
 */
@Composable
internal fun ShareLinkQrDialog(
    pairCode: String?,
    pairRemainingSec: Long?,
    ytOffer: YtSyncOfferUi,
    expectYtSync: Boolean,
    staleYtFingerprint: String? = null,
    pairBusy: Boolean,
    pairError: String?,
    desktopMode: Boolean,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
    onCopyText: ((String) -> Unit)? = null,
) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val freshYtUri = if (expectYtSync) {
        ytOffer.uri?.takeIf { staleYtFingerprint == null || sha256Hex(it) != staleYtFingerprint }
    } else null
    var hadYtOffer by remember(staleYtFingerprint, expectYtSync) { mutableStateOf(false) }
    LaunchedEffect(freshYtUri) { if (freshYtUri != null) hadYtOffer = true }
    val ytError = if (expectYtSync) ytOffer.error else null
    val ytRetired = expectYtSync && ytError == null && freshYtUri == null &&
        (ytOffer.sent || ytOffer.done || hadYtOffer)
    val ytRemaining = if (expectYtSync && freshYtUri != null) ytOffer.remainingSec.toLong().coerceAtLeast(0L) else null
    val remainingSec = when {
        ytRemaining != null && pairRemainingSec != null -> minOf(ytRemaining, pairRemainingSec)
        ytRemaining != null -> ytRemaining
        else -> pairRemainingSec
    }
    val qrUri = if (pairError == null && pairCode != null && ytError == null && !ytRetired &&
        (!expectYtSync || freshYtUri != null)
    ) {
        buildCombinedLinkQrUri(pairCode, freshYtUri)
    } else null
    val expired = remainingSec != null && remainingSec <= 0L
    val showQr = qrUri != null && !expired && !ytRetired
    val matrix = remember(qrUri) { qrUri?.let { runCatching { qrMatrix(it) }.getOrNull() } }
    val showError = pairError ?: ytError?.let { ytSyncOfferErrorText(it, langRu) }
    val loading = showError == null && (pairCode == null || (expectYtSync && freshYtUri == null && !ytRetired))
    val copyCallback = onCopyText?.let { copy -> { text: String -> copy(text) } }
    val codeExpired = expired || ytRetired
    val copyCodeAllowed = pairCode != null && pairError == null && showError == null &&
        !codeExpired && !(expectYtSync && ytOffer.sent)

    LaunchedEffect(ytOffer.done, ytOffer.linkId) {
        if (ytOffer.done && ytOffer.linkId == null) onClose()
    }

    Dialog(onDismissRequest = onClose) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        onClose()
                        true
                    } else false
                }
                .glass(RoundedCornerShape(24.dp), x.glassFillStrong)
                .padding(18.dp)
                .testTag("share-link-dialog"),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Ручная привязка по QR", "Manual linking by QR"),
                    style = t(18, FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 44.dp, iconSize = 20.dp, onClick = onClose)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                if (expectYtSync) {
                    tr(
                        "Отсканируйте этот QR-код в ручном режиме на новом устройстве — он привяжет устройство и перенесёт YouTube Music.",
                        "Scan this QR on the new device in manual mode to link it and transfer YouTube Music.",
                    )
                } else {
                    tr(
                        "Отсканируйте этот QR-код в ручном режиме на новом устройстве или введите 6-значный код.",
                        "Scan this QR on the new device in manual mode or enter the 6-digit code.",
                    )
                },
                style = t(13, color = x.onSurfaceVariant),
            )
            Spacer(Modifier.height(14.dp))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    showQr && matrix != null -> {
                        Box(
                            Modifier.size(268.dp).clip(RoundedCornerShape(12.dp)).background(Color.White).padding(22.dp)
                                .testTag("share-link-qr"),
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
                        Spacer(Modifier.height(10.dp))
                    }
                    loading -> {
                        Text(tr("Создаём QR-код…", "Creating QR code…"), style = t(14, color = x.onSurfaceVariant))
                        Spacer(Modifier.height(10.dp))
                    }
                    showQr -> {
                        Text(tr("QR-код не создан", "No QR code yet"), style = t(14, color = x.onSurfaceVariant))
                        Spacer(Modifier.height(10.dp))
                    }
                    else -> Unit
                }
                if (pairCode != null && pairError == null) {
                    val copyInteraction = if (copyCallback != null && copyCodeAllowed) {
                        Modifier.pointerInput(pairCode, desktopMode) {
                            detectTapGestures(
                                onTap = { if (desktopMode) copyCallback(pairCode) },
                                onLongPress = { if (!desktopMode) copyCallback(pairCode) },
                            )
                        }
                    } else Modifier
                    Box(
                        Modifier.clip(RoundedCornerShape(14.dp)).background(x.surfaceContainer)
                            .then(copyInteraction).padding(horizontal = 18.dp, vertical = 10.dp)
                            .testTag("pair-code"),
                    ) {
                        Text(pairCode.chunked(3).joinToString(" "), style = t(28, FontWeight.SemiBold))
                    }
                    if (copyCallback != null && copyCodeAllowed) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (desktopMode) tr("Нажмите на код, чтобы скопировать", "Tap the code to copy")
                            else tr("Нажмите и удерживайте код, чтобы скопировать", "Press and hold the code to copy"),
                            style = t(11, color = x.onSurfaceVariant),
                        )
                    }
                }
                if (showError != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        showError,
                        style = t(12, color = x.err),
                        modifier = Modifier.testTag("share-link-error"),
                    )
                } else if (!loading) {
                    Spacer(Modifier.height(6.dp))
                    val time = remainingSec?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }
                    val line = when {
                        expectYtSync && ytOffer.sent -> tr("Отправлено, жду сохранения…", "Sent, waiting for it to be saved…")
                        ytRetired || expired -> tr("Код истёк", "Code expired")
                        time != null -> tr("Код действует $time", "The code is valid for $time")
                        else -> tr("Одноразовый код для привязки другого устройства", "One-time code to link another device")
                    }
                    Text(line, style = t(12, color = x.onSurfaceVariant))
                }
            }
            Spacer(Modifier.height(14.dp))
            if (!desktopMode && copyCallback != null && qrUri != null && !expired && !ytRetired && showError == null && !loading) {
                Btn(
                    tr("Скопировать ссылку (для ПК)", "Copy link (for PC)"),
                    null,
                    primary = false,
                    enabled = !pairBusy,
                    modifier = Modifier.testTag("share-link-copy"),
                ) { copyCallback(qrUri) }
                Spacer(Modifier.height(8.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.weight(1f)) {
                    Btn(
                        tr("Обновить", "Refresh"),
                        null,
                        primary = false,
                        enabled = !pairBusy,
                        modifier = Modifier.testTag("share-link-refresh"),
                    ) { onRefresh() }
                }
                Box(Modifier.weight(1f)) {
                    Btn(
                        tr("Готово", "Done"),
                        null,
                        primary = true,
                        modifier = Modifier.testTag("share-link-done"),
                    ) { onClose() }
                }
            }
        }
    }
}
