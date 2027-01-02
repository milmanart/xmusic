package win.milmanart.xmusic.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.IncomingLinkPrompt
import win.milmanart.xmusic.connect.LinkAttemptPhase
import win.milmanart.xmusic.connect.OutgoingLinkAttempt
import win.milmanart.xmusic.connect.linkShownReference
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.qr.LinkQrPayload
import win.milmanart.xmusic.qr.QrScannerPreview
import win.milmanart.xmusic.qr.parseLinkQrPayload
import win.milmanart.xmusic.qr.qrMatrix
import win.milmanart.xmusic.qr.qrScannerSupported
import win.milmanart.xmusic.qr.sha256Hex
import win.milmanart.xmusic.tr

internal enum class GoogleFlowOutcome { SUCCESS, CANCELLED, FAILED }

/**
 * Android cold-start Google-account offer predicate (pure, testable). Deliberately does NOT suppress after an
 * explicit manual unlink: after a successful logout the next cold launch must offer Google again; only an
 * unfinished pending cleanup ([signOutPending]) waits for the next launch.
 */
fun canAutoOfferColdStartGoogleSignIn(
    claimAvailable: Boolean,
    capabilitySettled: Boolean,
    blockingModal: Boolean,
    connectAllowed: Boolean,
    signInAllowed: Boolean,
    linked: Boolean,
    signedIn: Boolean,
    signOutPending: Boolean,
    pickerAvailable: Boolean,
    online: Boolean,
): Boolean = claimAvailable && capabilitySettled && !blockingModal && connectAllowed && signInAllowed &&
    !linked && !signedIn && !signOutPending && pickerAvailable && online

/** Dialog state of the single unified Google/YouTube sign-in coordinator on device A. */
internal sealed interface SignInDialogState {
    data object Authorizing : SignInDialogState
    data object Receiving : SignInDialogState
    data class Error(val message: String) : SignInDialogState
}

/**
 * Shared Google OIDC helper for the entry/account sign-in flow. Pins the client and authorization generation
 * around every suspension and maps all failures to localized, data-free text.
 */
internal suspend fun runConnectGoogleSignIn(
    client: ConnectClient,
    picker: (suspend (nonce: String?) -> Result<String>)?,
    onError: (String) -> Unit,
): GoogleFlowOutcome {
    if (picker == null) {
        onError(tr("Вход через Google недоступен", "Google sign-in is unavailable"))
        return GoogleFlowOutcome.FAILED
    }
    val authGeneration = client.authorizationGeneration()
    if (!client.isAuthorizationCurrent(authGeneration)) return GoogleFlowOutcome.CANCELLED
    val ch = client.requestAuthChallenge("sign_in").getOrElse { err ->
        Telemetry.log("google_sign_in", source = "CONNECT", label = "challenge_failed", payload = buildJsonObject {
            put("stage", "challenge")
            put("error", connectErrorTag(err))
        })
        onError(connectErrorText(err, Lang.isRu))
        return GoogleFlowOutcome.FAILED
    }
    if (!client.isAuthorizationCurrent(authGeneration)) return GoogleFlowOutcome.CANCELLED
    val idTok = try {
        picker(ch)
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Result.failure(t)
    }.getOrElse { err ->
        val cancelled = err.message == tr("Вход отменён", "Sign-in cancelled")
        Telemetry.log("google_sign_in", source = "CONNECT", label = if (cancelled) "cancelled" else "picker_failed", payload = buildJsonObject {
            put("stage", "picker")
            put("result", if (cancelled) "cancelled" else "failed")
            if (!cancelled) put("error", connectErrorTag(err))
        })
        if (!cancelled) onError(tr("Не удалось войти", "Sign-in failed"))
        return if (cancelled) GoogleFlowOutcome.CANCELLED else GoogleFlowOutcome.FAILED
    }
    if (!client.isAuthorizationCurrent(authGeneration)) return GoogleFlowOutcome.CANCELLED
    return client.signInGoogle(idTok, ch, expectedAuthGeneration = authGeneration).fold(
        onSuccess = {
            Telemetry.log("google_sign_in", source = "CONNECT", label = "ok")
            GoogleFlowOutcome.SUCCESS
        },
        onFailure = { err ->
            Telemetry.log("google_sign_in", source = "CONNECT", label = "sign_in_failed", payload = buildJsonObject {
                put("stage", "sign_in")
                put("error", connectErrorTag(err))
            })
            onError(connectErrorText(err, Lang.isRu))
            GoogleFlowOutcome.FAILED
        },
    )
}

/** Automatic offers are bare YouTube-only links whose sender and public reference must match the prompt. */
internal fun validateAutomaticOffer(raw: String, expectedSender: String, expectedRef: String?): LinkQrPayload.YouTubeOnly? {
    val parsed = parseLinkQrPayload(raw) as? LinkQrPayload.YouTubeOnly ?: return null
    if (parsed.senderDeviceId != expectedSender) return null
    if (expectedRef != null && linkShownReference(parsed.sid) != expectedRef) return null
    return parsed
}

private fun linkFlowCodeText(code: String?): String {
    val c = code.orEmpty().trim().lowercase()
    return connectErrorText(win.milmanart.xmusic.connect.ConnectException(c.ifEmpty { "failed" }), Lang.isRu)
}

private fun automaticReceiveErrorText(): String =
    tr("Не удалось получить сессию с другого устройства", "Could not get the session from the other device")

/** Fixed user-safe text for an ended automatic prompt (never echoes broker/peer text). */
internal fun linkEndedMessage(reason: String?): String = when (reason?.trim()?.lowercase()) {
    "declined" -> tr("Вход отклонён на другом устройстве", "Sign-in was declined on the other device")
    "expired" -> tr("Время ожидания истекло — попробуйте ещё раз", "Timed out — try again")
    "unavailable" -> tr("На другом устройстве сейчас нельзя войти", "Sign-in is unavailable on the other device right now")
    "offline" -> tr("Другое устройство отключилось", "The other device went offline")
    "failed" -> tr("Не удалось завершить вход", "Could not complete sign-in")
    else -> tr("Не удалось завершить вход", "Could not complete sign-in")
}

/** A receive failure after local cookie persistence where broker/peer confirmation was not completed. */
internal fun isConfirmationLost(error: Throwable?): Boolean =
    (error as? win.milmanart.xmusic.connect.ConnectException)?.code == "confirmation_lost"

internal fun confirmationLostToastText(): String =
    tr("Сессия сохранена, но подтверждение не получено", "Session saved, but confirmation was not received")

/** Maps a receive failure to a fixed localized message; raw host/exception text never reaches the UI. *//** Maps a receive failure to a fixed localized message; raw host/exception text never reaches the UI. */
internal fun safeReceiveErrorMessage(error: Throwable?): String {
    val raw = error?.message?.trim().orEmpty()
    val known = setOf(
        tr("Это не QR-код xMusic", "This is not an xMusic QR code"),
        tr("Устройство не привязано", "This device is not linked"),
        tr("Не удалось получить сессию с другого устройства", "Could not get the session from the other device"),
        tr("Не удалось получить сессию. Обновите код и повторите попытку", "Could not receive the session. Refresh the code and try again"),
        tr("Не удалось сохранить сессию в хранилище", "Could not save session to storage"),
        tr("Сначала войдите в YouTube Music", "Sign in to YouTube Music first"),
        tr("Код истёк", "Code expired"),
        tr("Нет связи с сервером — попробуйте ещё раз", "No connection to the server — try again"),
    )
    if (raw in known) return raw
    if (error is win.milmanart.xmusic.connect.ConnectException) {
        return when (error.code) {
            "expired" -> tr("Код устарел — повторите вход", "The code has expired — start sign-in again")
            "not_signed_in" -> tr(
                "На устройстве-источнике не выполнен вход в YouTube Music",
                "The source device is not signed in to YouTube Music",
            )
            "replay" -> tr("QR-код уже использован", "This QR code was already used")
            "offline" -> tr("Нет связи с сервером", "No connection to the server")
            else -> automaticReceiveErrorText()
        }
    }
    return automaticReceiveErrorText()
}

/** User-facing platform label for an automatic prompt; unknown values are mapped to a neutral label. */
internal fun platformDisplayName(raw: String): String? {
    val value = raw.trim().lowercase()
    return when (value) {
        "android" -> "Android"
        "windows", "win" -> "Windows"
        "ios" -> "iOS"
        "macos", "mac", "osx" -> "macOS"
        "linux" -> "Linux"
        "" -> null
        else -> value.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(16).takeIf { it.isNotEmpty() }
    }
}

/**
 * Device A automatic receiver:
 * - waiting for B to render its QR (`link.shown`),
 * - Android camera scanner + paste fallback, Windows masked link paste field,
 * - error/fallback state with retry, local YouTube fallback and manual compatibility entry.
 */
@Composable
internal fun AutomaticLinkReceiveDialog(
    attempt: OutgoingLinkAttempt?,
    busy: Boolean,
    error: String?,
    authorizing: Boolean = false,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    onReceive: (raw: String, rid: String, sender: String, ref: String) -> Unit,
    onLocalYouTube: (() -> Unit)? = null,
    onManualQr: (() -> Unit)? = null,
) {
    val x = LocalX.current
    val shortcuts = LocalShortcutState.current
    val scanner = qrScannerSupported
    var input by remember { mutableStateOf("") }
    var showPaste by remember { mutableStateOf(!scanner) }
    var localError by remember { mutableStateOf<String?>(null) }
    var lastScanDigest by remember { mutableStateOf<String?>(null) }
    val fieldFocus = remember { FocusRequester() }
    val latestOnReceive by rememberUpdatedState(onReceive)
    val latestOnCancel by rememberUpdatedState(onCancel)

    val phase = attempt?.phase
    val shown = phase == LinkAttemptPhase.SHOWN
    val completed = phase == LinkAttemptPhase.ENDED && attempt?.reason == "completed"
    val savingNow = busy || completed
    val rid = attempt?.rid
    val sender = attempt?.toDeviceId
    val ref = attempt?.ref

    fun submit(raw: String) {
        val clean = raw.trim()
        if (clean.isEmpty() || savingNow) return
        input = ""
        val currentRid = rid
        val currentSender = sender
        if (currentRid == null || currentSender.isNullOrBlank()) {
            localError = automaticReceiveErrorText()
            return
        }
        val parsed = validateAutomaticOffer(clean, currentSender, ref)
        if (parsed == null) {
            localError = tr("Это не QR-код xMusic", "This is not an xMusic QR code")
            return
        }
        localError = null
        latestOnReceive(clean, currentRid, currentSender, ref.orEmpty())
    }

    LaunchedEffect(shown, scanner, error, authorizing) {
        if (shown && !scanner && error == null && !savingNow && !authorizing) runCatching { fieldFocus.requestFocus() }
    }

    val displayedError = error ?: localError

    Dialog(onDismissRequest = { if (!savingNow) latestOnCancel() }) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        if (!savingNow) latestOnCancel()
                        true
                    } else false
                }
                .glass(RoundedCornerShape(22.dp), x.glassFillStrong)
                .padding(18.dp)
                .testTag("account-signin-dialog"),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Войти в Google аккаунт", "Sign in to Google account"),
                    style = t(18, FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 36.dp, iconSize = 18.dp, onClick = { if (!savingNow) latestOnCancel() })
            }
            when {
                error != null -> {
                    Text(
                        displayedError ?: "",
                        style = t(13, color = x.err),
                        modifier = Modifier.testTag("link-qr-error"),
                    )
                    Btn(
                        tr("Повторить", "Try again"),
                        null,
                        primary = true,
                        enabled = !savingNow,
                        modifier = Modifier.testTag("account-signin-retry"),
                    ) { onRetry() }
                    if (onLocalYouTube != null) {
                        Btn(
                            tr("Войти в YouTube Music на этом устройстве", "Sign in to YouTube Music on this device"),
                            XIcons.User,
                            primary = false,
                            enabled = !savingNow,
                            modifier = Modifier.testTag("account-signin-local-youtube"),
                        ) { onLocalYouTube() }
                    }
                    if (onManualQr != null) {
                        Btn(
                            tr("Ручная привязка по QR", "Link manually by QR"),
                            null,
                            primary = false,
                            enabled = !savingNow,
                            modifier = Modifier.testTag("account-signin-manual-qr"),
                        ) { onManualQr() }
                    }
                    Btn(
                        tr("Закрыть", "Close"),
                        null,
                        primary = false,
                        enabled = !savingNow,
                        modifier = Modifier.testTag("account-signin-close"),
                    ) { onClose() }
                }
                savingNow -> {
                    Text(
                        tr("Переносим YouTube Music…", "Transferring YouTube Music…"),
                        style = t(13, FontWeight.Medium),
                        modifier = Modifier.testTag("account-signin-saving"),
                    )
                }
                authorizing -> {
                    Text(
                        tr("Подтвердите аккаунт Google…", "Confirm your Google account…"),
                        style = t(13, color = x.onSurfaceVariant),
                        modifier = Modifier.testTag("account-signin-authorizing"),
                    )
                    Btn(
                        tr("Отмена", "Cancel"),
                        null,
                        primary = false,
                        modifier = Modifier.testTag("link-qr-cancel"),
                    ) { onCancel() }
                }
                !shown -> {
                    Text(
                        tr(
                            "Ищем устройство с YouTube Music…",
                            "Looking for a device signed in to YouTube Music…",
                        ),
                        style = t(13, color = x.onSurfaceVariant),
                        modifier = Modifier.testTag("account-signin-waiting"),
                    )
                    Btn(
                        tr("Отмена", "Cancel"),
                        null,
                        primary = false,
                        modifier = Modifier.testTag("link-qr-cancel"),
                    ) { onCancel() }
                }
                scanner -> {
                    Text(
                        tr(
                            "Отсканируйте QR-код на устройстве, где открылось окно входа.",
                            "Scan the QR code shown on the device with the sign-in window.",
                        ),
                        style = t(12, color = x.onSurfaceVariant),
                    )
                    if (!showPaste) {
                        Box(Modifier.fillMaxWidth().height(300.dp).clip(RoundedCornerShape(16.dp)).background(Color.Black)) {
                            QrScannerPreview(
                                onCodeScanned = { raw ->
                                    if (!savingNow && !showPaste) {
                                        val digest = sha256Hex(raw)
                                        if (digest != lastScanDigest) {
                                            lastScanDigest = digest
                                            val parsed = if (rid != null && !sender.isNullOrBlank() && shown) {
                                                validateAutomaticOffer(raw, sender, ref)
                                            } else null
                                            if (parsed == null) {
                                                localError = tr("Это не QR-код xMusic", "This is not an xMusic QR code")
                                            } else {
                                                submit(raw)
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxSize(),
                                active = !savingNow && !showPaste,
                            )
                            Btn(
                                tr("Вставить ссылку", "Paste link"),
                                null,
                                primary = false,
                                enabled = !savingNow,
                                modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp)
                                    .testTag("link-qr-code-toggle"),
                            ) {
                                showPaste = true
                                input = ""
                                localError = null
                                lastScanDigest = null
                            }
                        }
                    } else {
                        Box(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                                .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp))
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                        ) {
                            if (input.isEmpty()) Text(tr("Вставьте ссылку xmusic://…", "Paste an xmusic://… link"), style = t(14, color = x.outline))
                            BasicTextField(
                                value = input,
                                onValueChange = { value ->
                                    input = value.replace("\n", "").replace("\r", "").take(2048)
                                    localError = null
                                },
                                singleLine = true,
                                textStyle = t(14),
                                cursorBrush = SolidColor(x.primary),
                                visualTransformation = PasswordVisualTransformation(),
                                modifier = Modifier.fillMaxWidth()
                                    .focusRequester(fieldFocus)
                                    .trackTextInputFocus("link-qr-field", shortcuts)
                                    .testTag("link-qr-field"),
                            )
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Btn(
                                tr("Сканировать QR", "Scan QR"),
                                null,
                                primary = false,
                                enabled = !savingNow,
                                modifier = Modifier.testTag("link-qr-scan-instead"),
                            ) {
                                showPaste = false
                                input = ""
                                localError = null
                                lastScanDigest = null
                            }
                            Btn(
                                tr("Подключить", "Connect"),
                                null,
                                primary = true,
                                enabled = !savingNow && input.isNotBlank(),
                                modifier = Modifier.testTag("link-qr-submit"),
                            ) { submit(input) }
                        }
                    }
                    displayedError?.let { message ->
                        Text(message, style = t(12, color = x.err), modifier = Modifier.testTag("link-qr-error"))
                    }
                    Btn(
                        tr("Отмена", "Cancel"),
                        null,
                        primary = false,
                        modifier = Modifier.testTag("link-qr-cancel"),
                    ) { onCancel() }
                }
                else -> {
                    Text(
                        tr(
                            "Вставьте ссылку из QR-кода на телефоне, чтобы перенести YouTube Music.",
                            "Paste the link from your phone’s QR code to transfer YouTube Music.",
                        ),
                        style = t(12, color = x.onSurfaceVariant),
                    )
                    Box(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                            .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (input.isEmpty()) Text("xmusic://…", style = t(14, color = x.outline), maxLines = 1)
                        BasicTextField(
                            value = input,
                            onValueChange = { value ->
                                input = value.replace("\n", "").replace("\r", "").take(2048)
                                localError = null
                            },
                            singleLine = true,
                            textStyle = t(14),
                            cursorBrush = SolidColor(x.primary),
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                                .focusRequester(fieldFocus)
                                .trackTextInputFocus("link-qr-field", shortcuts)
                                .testTag("link-qr-field"),
                        )
                    }
                    displayedError?.let { message ->
                        Text(message, style = t(12, color = x.err), modifier = Modifier.testTag("link-qr-error"))
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Btn(
                            tr("Отмена", "Cancel"),
                            null,
                            primary = false,
                            modifier = Modifier.testTag("link-qr-cancel"),
                        ) { onCancel() }
                        Btn(
                            tr("Подключить", "Connect"),
                            null,
                            primary = true,
                            enabled = !savingNow && input.isNotBlank(),
                            modifier = Modifier.testTag("link-qr-submit"),
                        ) { submit(input) }
                    }
                }
            }
        }
    }
}

/**
 * Device B automatic sender modal: request identity + QR only (no pair.create, no passive 6-digit comparison code,
 * no Refresh). Calls [onMarkShown] once after the QR matrix is composed; hides QR/copy on first valid pull; closes
 * only after positive ACK via [onDone], decline, or remote `link.ended` (which clears the prompt in ConnectUi).
 */
@Composable
internal fun AutoLinkShareDialog(
    prompt: IncomingLinkPrompt,
    offer: YtSyncOfferUi,
    desktopMode: Boolean,
    onMarkShown: (rid: String, ref: String) -> Unit,
    onDecline: () -> Unit,
    onDone: () -> Unit,
    onCopyText: ((String) -> Unit)? = null,
    windowVisible: (() -> Boolean)? = null,
) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val matches = offer.linkId == prompt.rid
    val uri = if (matches) offer.uri else null
    val sent = matches && offer.sent
    val done = matches && offer.done
    val error = if (matches) offer.error else null
    val ref = if (matches) offer.ref else null
    val matrix = remember(uri) { uri?.let { runCatching { qrMatrix(it) }.getOrNull() } }
    var markedRid by remember { mutableStateOf<String?>(null) }
    val latestMark by rememberUpdatedState(onMarkShown)
    val latestDone by rememberUpdatedState(onDone)
    val latestDecline by rememberUpdatedState(onDecline)

    val latestVisible by rememberUpdatedState(windowVisible)
    LaunchedEffect(done) { if (done) latestDone() }
    val remaining = if (matches) offer.remainingSec.coerceAtLeast(0) else 0
    val requester = prompt.fromName.trim().takeIf { it.isNotEmpty() }
        ?: tr("новом устройстве", "new device")
    val platformLabel = platformDisplayName(prompt.platform)
    val expired = matches && uri == null && !sent && !done && error == null && remaining <= 0
    val showQr = matches && uri != null && matrix != null && !sent && !done && error == null
    // Once the requester pulled the sealed session, declining is no longer allowed: wait for ACK/expiry/disconnect.
    val sentWaiting = sent && !done && error == null
    // Acknowledge `link.shown` only once the matching QR branch is actually composed/drawn and the hosting
    // window/activity is visible. A hidden/minimized window waits instead of telling A to open a scanner.
    LaunchedEffect(showQr, matrix, ref, prompt.rid, markedRid) {
        if (!showQr || matrix == null || ref == null || markedRid == prompt.rid) return@LaunchedEffect
        while (true) {
            if (latestVisible?.invoke() != false) {
                withFrameNanos { }
                if (markedRid != prompt.rid) {
                    markedRid = prompt.rid
                    latestMark(prompt.rid, ref)
                }
                break
            }
            delay(50L)
        }
    }
    LaunchedEffect(prompt.rid) { markedRid = null }

    Dialog(onDismissRequest = { if (!sentWaiting) latestDecline() }) {
        Column(
            Modifier.widthIn(max = 460.dp).fillMaxWidth()
                .onPreviewKeyEvent { event ->
                    if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                        if (!sentWaiting) latestDecline()
                        true
                    } else false
                }
                .glass(RoundedCornerShape(24.dp), x.glassFillStrong)
                .padding(18.dp)
                .testTag("auto-link-share-dialog"),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    tr("Вход на устройстве $requester", "Sign-in on $requester"),
                    style = t(18, FontWeight.SemiBold),
                    modifier = Modifier.weight(1f),
                )
                if (!sentWaiting) {
                    IconBtn(XIcons.Close, tr("Закрыть", "Close"), size = 44.dp, iconSize = 20.dp, onClick = { latestDecline() })
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                if (platformLabel != null) {
                    tr("Запрос на вход · $platformLabel", "Sign-in request · $platformLabel")
                } else {
                    tr("Запрос на вход", "Sign-in request")
                },
                style = t(13, color = x.onSurfaceVariant),
                modifier = Modifier.testTag("auto-link-platform"),
            )
            Spacer(Modifier.height(10.dp))
            Text(
                if (sent) {
                    tr(
                        "Отправлено, жду сохранения на новом устройстве…",
                        "Sent, waiting for it to be saved on the new device…",
                    )
                } else {
                    tr(
                        "Отсканируйте QR-код на новом устройстве, чтобы войти в аккаунт.",
                        "Scan the QR code on the new device to sign in.",
                    )
                },
                style = t(13, color = x.onSurfaceVariant),
            )
            Spacer(Modifier.height(12.dp))
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                when {
                    showQr -> {
                        Box(
                            Modifier.size(268.dp).clip(RoundedCornerShape(12.dp)).background(Color.White).padding(22.dp)
                                .testTag("share-link-qr"),
                        ) {
                            Canvas(Modifier.fillMaxSize()) {
                                val n = matrix!!.size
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
                    sent && !done && error == null -> {
                        Text(
                            tr("Отправлено, жду сохранения…", "Sent, waiting for it to be saved…"),
                            style = t(14, FontWeight.Medium),
                            modifier = Modifier.testTag("share-link-saving"),
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    error != null -> {
                        Text(
                            ytSyncOfferErrorText(error, langRu),
                            style = t(12, color = x.err),
                            modifier = Modifier.testTag("share-link-error"),
                        )
                        Spacer(Modifier.height(8.dp))
                    }
                    expired -> {
                        Text(
                            tr("Код истёк", "Code expired"),
                            style = t(14, color = x.onSurfaceVariant),
                            modifier = Modifier.testTag("share-link-expired"),
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                    else -> {
                        Text(
                            tr("Создаём QR-код…", "Creating QR code…"),
                            style = t(14, color = x.onSurfaceVariant),
                            modifier = Modifier.testTag("share-link-loading"),
                        )
                        Spacer(Modifier.height(10.dp))
                    }
                }
                if (showQr) {
                    val time = "${remaining / 60}:${(remaining % 60).toString().padStart(2, '0')}"
                    Text(
                        tr("Код действует $time", "The code is valid for $time"),
                        style = t(12, color = x.onSurfaceVariant),
                    )
                } else if (sent && !done && error == null) {
                    val time = "${remaining / 60}:${(remaining % 60).toString().padStart(2, '0')}"
                    Text(
                        tr("Осталось $time", "$time left"),
                        style = t(12, color = x.onSurfaceVariant),
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            if (!desktopMode && onCopyText != null && showQr && uri != null) {
                Btn(
                    tr("Скопировать ссылку (для ПК)", "Copy link (for PC)"),
                    null,
                    primary = false,
                    modifier = Modifier.fillMaxWidth().testTag("share-link-copy"),
                ) { onCopyText(uri) }
                Spacer(Modifier.height(8.dp))
            }
            if (!sentWaiting) {
                Btn(
                    tr("Отклонить", "Decline"),
                    null,
                    primary = false,
                    modifier = Modifier.fillMaxWidth().testTag("share-link-decline"),
                ) { onDecline() }
            }
        }
    }
}
