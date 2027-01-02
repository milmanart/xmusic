package win.milmanart.xmusic.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.tr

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
 * Settings → General (including the `connect == null` case). The caller supplies the outer card. Device linking and
 * YouTube transfer now goes through the single unified «Войти в Google аккаунт» action; manual QR dialogs remain as fallback.
 */
@Composable
internal fun DesktopAccountControls(
    account: DesktopAccountUi,
    connectUi: ConnectUi,
    state: FeatureState,
    onToast: (String) -> Unit,
) {
    val x = LocalX.current
    val langRu = Lang.isRu
    val scope = rememberCoroutineScope()
    val latestAccount by rememberUpdatedState(account)
    // Not keyed by sessionGeneration: the button stays locked until the sign-out owner actually returns.
    var signingOut by remember { mutableStateOf(false) }

    val checking = account.loading || state == FeatureState.Probing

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
                enabled = !signingOut,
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
}
