package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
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
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.tr

private const val RECEIVE_ERROR_NOT_XMUSIC = "not_xmusic"
private const val RECEIVE_ERROR_FAILED = "receive_failed"
private const val MAX_RECEIVE_URI_LENGTH = 2048

private fun receiveErrorText(code: String): String = when (code) {
    RECEIVE_ERROR_NOT_XMUSIC -> tr("Это не QR-код xMusic", "This is not an xMusic QR code")
    else -> tr(
        "Не удалось получить сессию. Обновите код и повторите попытку",
        "Could not receive the session. Refresh the code and try again",
    )
}

private fun isAllowedAvatarUrl(raw: String?): Boolean {
    val url = raw?.trim().orEmpty()
    if (url.isEmpty() || url.length > 2048) return false
    if (!url.startsWith("https://", ignoreCase = true)) return false
    val rest = url.substring("https://".length)
    val hostEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    val host = if (hostEnd < 0) rest else rest.substring(0, hostEnd)
    if (host.isEmpty()) return false
    if (host.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }) return false
    if (url.any { it.code < 0x20 || it.code == 0x7F }) return false
    return true
}

/**
 * Desktop YouTube Music account block (separate from the Connect profile).
 *
 * Rendered once per settings tree: inside [ConnectSettingsCard] when Connect is available, otherwise directly in
 * Settings → General (including the `connect == null` case). The caller supplies the outer card.
 */
@Composable
internal fun DesktopAccountControls(
    account: DesktopAccountUi,
    connectUi: ConnectUi,
    state: FeatureState,
    onShowQr: (() -> Unit)?,
    onToast: (String) -> Unit,
) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val scope = rememberCoroutineScope()
    val shortcuts = LocalShortcutState.current
    val latestAccount by rememberUpdatedState(account)
    val latestConnect by rememberUpdatedState(connectUi)
    val latestState by rememberUpdatedState(state)
    // Plain remember (not saveable): the one-time receive URI never persists across recreation.
    var showReceive by remember { mutableStateOf(false) }
    var uriText by remember { mutableStateOf("") }
    var submitting by remember { mutableStateOf(false) }
    var receiveError by remember { mutableStateOf<String?>(null) }
    var receiveJob by remember { mutableStateOf<Job?>(null) }
    // Not keyed by sessionGeneration: the button stays locked until the sign-out owner actually returns.
    var signingOut by remember { mutableStateOf(false) }

    val checking = account.loading || state == FeatureState.Probing
    val receiveHostReady = connectUi.linked &&
        connectUi.ready &&
        !connectUi.deviceId.isNullOrBlank() &&
        capabilityIsInteractive(state) &&
        account.onReceiveUri != null
    val receiveCondition = !account.signedIn &&
        !account.loading &&
        receiveHostReady
    val sendCondition = account.signedIn &&
        connectUi.linked &&
        connectUi.ready &&
        !connectUi.deviceId.isNullOrBlank() &&
        onShowQr != null

    fun closeReceive() {
        showReceive = false
        uriText = ""
        receiveError = null
    }

    fun cancelReceiveJob() {
        receiveJob?.cancel()
        receiveJob = null
        submitting = false
    }

    fun cancelReceive() {
        cancelReceiveJob()
        closeReceive()
    }

    fun receiveStillAllowed(): Boolean {
        val currentAccount = latestAccount
        val currentConnect = latestConnect
        return !currentAccount.signedIn &&
            currentConnect.linked &&
            currentConnect.ready &&
            !currentConnect.deviceId.isNullOrBlank() &&
            capabilityIsInteractive(latestState) &&
            currentAccount.onReceiveUri != null
    }

    fun submitReceive() {
        if (submitting) return
        val raw = uriText.trim()
        if (raw.isEmpty()) return
        if (!raw.startsWith("xmusic://", ignoreCase = true)) {
            uriText = ""
            receiveError = RECEIVE_ERROR_NOT_XMUSIC
            return
        }
        val callback = latestAccount.onReceiveUri ?: return
        val generation = latestAccount.sessionGeneration
        uriText = ""
        receiveError = null
        submitting = true
        // The coroutine lives in the controls' scope, not in the dialog/button that loading may hide.
        val job = scope.launch {
            val result = try {
                callback(raw)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (!isActive) return@launch
            if (latestAccount.sessionGeneration != generation) {
                submitting = false
                receiveJob = null
                return@launch
            }
            submitting = false
            receiveJob = null
            if (result.isSuccess) {
                // Success notice is owned by the host (single owner); the dialog just closes and clears.
                closeReceive()
            } else if (showReceive && receiveStillAllowed()) {
                // Loading during applyCookies must not eat the failure: the dialog stays open with the error.
                receiveError = RECEIVE_ERROR_FAILED
            } else {
                // The dialog is gone (e.g. the host already flipped to signed in): report the failure at least once.
                closeReceive()
                onToast(receiveErrorText(RECEIVE_ERROR_FAILED))
            }
        }
        receiveJob = job.takeIf { it.isActive }
    }

    LaunchedEffect(account.sessionGeneration) {
        cancelReceiveJob()
        closeReceive()
    }
    LaunchedEffect(receiveHostReady, account.signedIn, submitting) {
        if (!receiveHostReady) {
            cancelReceive()
        } else if (account.signedIn && !submitting) {
            closeReceive()
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            // No persistent state or coroutine tied to the field survives leaving the screen.
            receiveJob?.cancel()
            receiveJob = null
            uriText = ""
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(tr("YouTube Music", "YouTube Music"), style = t(14, FontWeight.SemiBold), modifier = Modifier.weight(1f))
            if (account.signedIn && account.premium == true) QualityBadge("Premium", hi = true)
        }
        if (checking) {
            StatusLine(tr("Проверяем аккаунт…", "Checking account…"))
        }
        if (account.signedIn) {
            val info: YouTubeAccountInfo? = account.account
            if (info != null) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val avatar = info.avatarUrl?.takeIf(::isAllowedAvatarUrl)
                    if (avatar != null) {
                        Art(avatar, Modifier.size(40.dp), 20.dp)
                    } else {
                        Box(
                            Modifier.size(40.dp).clip(CircleShape).background(x.surfaceContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(XIcons.User, null, Modifier.size(22.dp), tint = x.onSurfaceVariant)
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        val name = info.name.trim()
                        val email = info.email?.trim().orEmpty()
                        if (name.isNotEmpty()) {
                            Text(name, style = t(14, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else if (email.isNotEmpty()) {
                            Text(email, style = t(14, FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        val handle = info.handle?.trim().orEmpty()
                        if (handle.isNotEmpty()) {
                            Text(handle, style = t(12, color = x.onSurfaceVariant), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            } else if (!checking) {
                StatusLine(tr("Данные аккаунта недоступны", "Account details unavailable"))
            }
        } else if (!checking) {
            if (!connectUi.linked || !connectUi.ready) {
                StatusLine(
                    tr(
                        "Для переноса YouTube Music привяжите оба устройства к одному аккаунту Connect",
                        "Link both devices to the same Connect account to transfer YouTube Music",
                    ),
                )
            }
        }
        if (state is FeatureState.Degraded || state is FeatureState.Unavailable) {
            StatusLine(capabilityStatusText(state, langRu))
        }

        if (receiveCondition) {
            Btn(
                text = tr("Получить с телефона", "Receive from phone"),
                icon = null,
                primary = true,
                enabled = !submitting,
                modifier = Modifier.testTag("yt-receive"),
            ) {
                showReceive = true
                uriText = ""
                receiveError = null
            }
        }
        if (sendCondition) {
            Btn(
                text = tr("Показать QR", "Show QR"),
                icon = null,
                primary = false,
                enabled = !signingOut,
                modifier = Modifier.testTag("yt-send"),
            ) { onShowQr?.invoke() }
        }
        if ((account.signedIn || connectUi.linked) && account.onSignOutAll != null) {
            val label = if (account.signedIn && !connectUi.linked) {
                tr("Выйти из YouTube Music", "Sign out of YouTube Music")
            } else {
                tr("Выйти из Connect и YouTube Music", "Sign out of Connect and YouTube Music")
            }
            Btn(
                text = label,
                icon = null,
                primary = false,
                enabled = !signingOut && !submitting,
                modifier = Modifier.testTag("yt-sign-out"),
            ) {
                if (!signingOut) {
                    signingOut = true
                    val callback = latestAccount.onSignOutAll
                    scope.launch {
                        val result = try {
                            callback?.invoke() ?: Result.failure<Unit>(IllegalStateException("no sign-out owner"))
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Result.failure(t)
                        }
                        signingOut = false
                        if (result.isSuccess) {
                            onToast(tr("Вы вышли", "You're signed out"))
                        } else {
                            onToast(tr("Не удалось завершить выход", "Could not complete sign-out"))
                        }
                    }
                }
            }
        }
    }

    // The dialog stays open while submitting and after a failure even if the host sets loading = true
    // (applyCookies does): it only closes on success, explicit cancel/Esc/unlink, or when the account becomes signed in.
    if (showReceive && (submitting || receiveStillAllowed())) {
        val fieldFocus = remember { FocusRequester() }
        Dialog(
            onDismissRequest = { cancelReceive() },
        ) {
            LaunchedEffect(Unit) { runCatching { fieldFocus.requestFocus() } }
            Column(
                Modifier.fillMaxWidth().widthIn(max = 460.dp)
                    .onPreviewKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                            cancelReceive()
                            true
                        } else false
                    }
                    .glass(RoundedCornerShape(22.dp), x.glassFillStrong)
                    .padding(18.dp)
                    .testTag("yt-receive-dialog"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(tr("Получить с телефона", "Receive from phone"), style = t(18, FontWeight.SemiBold))
                Text(
                    tr(
                        "Вставьте ссылку из QR-кода телефона",
                        "Paste the link from the phone\u2019s QR code",
                    ),
                    style = t(13, color = x.onSurfaceVariant),
                )
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(x.surfaceContainer)
                        .border(1.dp, x.outlineVariant, RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    if (uriText.isEmpty()) {
                        Text(
                            "xmusic://…",
                            style = t(14, color = x.outline),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    BasicTextField(
                        value = uriText,
                        onValueChange = { value ->
                            uriText = value.replace("\n", "").replace("\r", "").take(MAX_RECEIVE_URI_LENGTH)
                            receiveError = null
                        },
                        singleLine = true,
                        textStyle = t(14),
                        cursorBrush = SolidColor(x.primary),
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                            .focusRequester(fieldFocus)
                            .trackTextInputFocus("yt-receive-uri", shortcuts)
                            .testTag("yt-receive-field"),
                    )
                }
                receiveError?.let { code ->
                    Text(receiveErrorText(code), style = t(12, color = x.err))
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Btn(
                        text = tr("Отмена", "Cancel"),
                        icon = null,
                        primary = false,
                        modifier = Modifier.testTag("yt-receive-cancel"),
                    ) { cancelReceive() }
                    Btn(
                        text = tr("Подключить", "Connect"),
                        icon = null,
                        primary = true,
                        enabled = !submitting && uriText.isNotBlank(),
                        modifier = Modifier.testTag("yt-receive-connect"),
                    ) { submitReceive() }
                }
            }
        }
    }
}
