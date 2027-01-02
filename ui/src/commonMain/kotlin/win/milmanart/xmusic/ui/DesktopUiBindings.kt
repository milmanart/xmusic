package win.milmanart.xmusic.ui

import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.platform.UriHandler
import win.milmanart.xmusic.audio.AudioOutputDevice
import win.milmanart.xmusic.audio.dsp.EqProfile
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.TrackArtist
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.SaveIssue

/**
 * The one typed contract between the shared Compose UI and a desktop host (Wave 2a).
 *
 * All state is supplied by the host, recreating these values whenever its flows change. The UI never keeps a
 * private copy of bindings, profiles, quality or account state without a key. `desktop == null` keeps the legacy
 * UI (auto sign-in, local quality writes, no fourth settings tab) untouched.
 */
data class DesktopUiBindings(
    val audio: DesktopAudioUi,
    val account: DesktopAccountUi,
    val hotkeys: DesktopKeysUi?,
    val quality: Quality,
    val onQualityChange: (Quality) -> Unit,
    val onOpenExternalLink: (String) -> Unit,
    val onThemeChanged: (String) -> Unit,
    val systemDark: Boolean? = null,
    val formats: List<String> = emptyList(),
    val formatNotice: String? = null,
    val previewArtist: (suspend (String) -> TrackArtist?)? = null,
    val folder: DesktopFolderActions? = null,
    val focus: DesktopFocusUi? = null,
)

/**
 * Desktop Focus settings state and actions. All strings are stable machine values (`light|balanced|max`,
 * `auto|dml|cpu`) and diagnostics are path-free telemetry lines supplied by the desktop host.
 */
data class DesktopFocusUi(
    val preset: String = "balanced",
    val device: String = "auto",
    val lowLoad: Boolean = false,
    val hostEnabled: Boolean = false,
    val hostSupported: Boolean = false,
    val hostBusy: Boolean = false,
    val hostOtherName: String? = null,
    val diagnostics: List<String> = emptyList(),
    val onPreset: (String) -> Unit = {},
    val onDevice: (String) -> Unit = {},
    val onLowLoad: (Boolean) -> Unit = {},
    val onHostToggle: ((Boolean) -> Unit)? = null,
)

/**
 * Desktop downloads-folder actions and sanitized state; null keeps the legacy downloads UI.
 *
 * [name] is the display basename only (never a full path). [sessionOnly]/[notice] surface persistence failures
 * honestly without exposing any filesystem location.
 */
data class DesktopFolderActions(
    val choose: () -> Unit,
    val clear: () -> Unit,
    val rescan: () -> Unit,
    val setNetworkFallback: (Boolean) -> Unit,
    val name: String? = null,
    val status: FolderStatus = FolderStatus.NONE,
    val networkFallback: Boolean = false,
    /** Requested consent including a grant still awaiting persistence; Off must be clickable while pending. */
    val networkFallbackRequested: Boolean = networkFallback,
    val issue: SaveIssue? = null,
    val sessionOnly: Boolean = false,
    val notice: String? = null,
    /** Root generation this snapshot/control state belongs to; stale commands must not mutate a newer root. */
    val generation: Long = 0L,
)

/** Desktop audio settings state: output devices and the 10-band equalizer profile. */
data class DesktopAudioUi(
    val outputDevices: List<AudioOutputDevice> = emptyList(),
    val selectedOutputDeviceId: String? = null,
    val deviceBusy: Boolean = false,
    val deviceNotice: String? = null,
    val onRefreshDevices: (() -> Unit)? = null,
    val onSelectOutputDevice: ((String?) -> Unit)? = null,
    val eqProfile: EqProfile = EqProfile(),
    val onEqProfileChange: ((EqProfile) -> Unit)? = null,
    val onRetryEq: (() -> Unit)? = null,
)

/** Desktop YouTube Music account state (separate from the Connect profile). */
data class DesktopAccountUi(
    val signedIn: Boolean = false,
    val account: YouTubeAccountInfo? = null,
    val premium: Boolean? = null,
    val loading: Boolean = false,
    val sessionGeneration: Long = 0L,
    val googleNotice: String? = null,
    val onReceiveUri: (suspend (String) -> Result<Unit>)? = null,
    /** Automatic link receiver: raw QR/link, broker rid and the selected sender device id. */
    val onReceiveLinkUri: (suspend (raw: String, rid: String, senderDeviceId: String) -> Result<Unit>)? = null,
    val onSignOutAll: (suspend () -> Result<Unit>)? = null,
)

/**
 * URI handler for the root of the app: with a desktop host every call is delegated exactly once to
 * [DesktopUiBindings.onOpenExternalLink] (a host refusal is final); without one the original handler stays in place.
 */
internal fun effectiveDesktopUriHandler(host: UriHandler, desktop: DesktopUiBindings?): UriHandler {
    val open = desktop?.onOpenExternalLink ?: return host
    return object : UriHandler {
        override fun openUri(uri: String) {
            open(uri)
        }
    }
}

/** The six editable global hotkey actions. */
enum class KeyActionUi { PLAY_PAUSE, NEXT, PREV, INSTRUMENTAL, VOLUME_UP, VOLUME_DOWN }

/** Desktop global hotkey state: user intent, media keys, editable bindings and failures. */
data class DesktopKeysUi(
    val enabled: Boolean,
    val mediaKeys: Boolean,
    val bindings: Map<KeyActionUi, String>,
    val busy: Boolean,
    val failedCombos: List<String>,
    val keyName: (KeyEvent) -> String?,
    val onEnabled: (Boolean) -> Unit,
    val onMediaKeys: (Boolean) -> Unit,
    val onBind: (KeyActionUi, String) -> Unit,
    val onReset: () -> Unit,
)
