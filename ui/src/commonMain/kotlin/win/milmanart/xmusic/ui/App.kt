package win.milmanart.xmusic.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.ImageLoader
import coil3.compose.setSingletonImageLoaderFactory
import coil3.memory.MemoryCache
import coil3.network.ktor3.KtorNetworkFetcherFactory
import dev.chrisbanes.haze.hazeSource
import dev.chrisbanes.haze.rememberHazeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.AppLanguage
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.CapabilitySnapshot
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectException
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.LinkAttemptPhase
import win.milmanart.xmusic.connect.OutgoingLinkAttempt
import win.milmanart.xmusic.innertube.ExploreView
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.innertube.Tile
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.HomeRecommendationUi
import win.milmanart.xmusic.personalization.RecommendationCandidate
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.telemetryJson
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.qr.sha256Hex
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.update.UpdateControl
import win.milmanart.xmusic.update.UpdateUi

/** Back navigation from the platform (Android back gesture). */
@Composable
expect fun PlatformBackHandler(enabled: Boolean, onBack: () -> Unit)

/**
 * The phone's own Focus host (spec B4): [supported] is "this device can compute Focus for others" (QNN HTP), [enabled]
 * is the user's switch, [otherHostName] is the account's host when it is another device (so the subtitle can say who
 * would be switched off by enabling here).
 */
data class FocusHostUi(
    val supported: Boolean = false,
    val enabled: Boolean = false,
    val otherHostName: String? = null,
)

/** Status/navigation bar icons that match the app theme (not the system one). */
@Composable
expect fun PlatformSystemBars(dark: Boolean)

private val chromeGap = 4.dp
/** How far the floating rail (and the player card above it) hangs above the gesture bar (owner, 06.12.2026). */
private val chromeBottom = 12.dp

/** The floating chrome at the bottom: how tall it is right now and whether the rail is tucked away. */
class ChromeState {
    var railVisible by mutableStateOf(true)
    var playerHeightPx by mutableIntStateOf(0)
    var railHeightPx by mutableIntStateOf(0)

    /** The rail stays while nothing plays: there is no player card to hide under. */
    val railShown: Boolean get() = railVisible || playerHeightPx == 0

    /** The floating controls and the margins around them. */
    @Composable
    fun height(): Dp {
        val d = LocalDensity.current
        val player = with(d) { playerHeightPx.toDp() }
        val rail = if (railShown) with(d) { railHeightPx.toDp() } else 0.dp
        return (if (playerHeightPx > 0) player + (if (railShown) chromeGap else 0.dp) else 0.dp) + rail + chromeBottom
    }

    /**
     * The bottom padding of a page. It keeps the rail's height even when the rail is tucked away, so hiding
     * the rail on scroll never changes the list's content padding (no jump under the finger).
     */
    @Composable
    fun contentInset(): Dp {
        val d = LocalDensity.current
        val player = with(d) { playerHeightPx.toDp() }
        val rail = with(d) { railHeightPx.toDp() }
        return (if (playerHeightPx > 0) player + chromeGap else 0.dp) + rail + chromeGap + chromeBottom
    }
}

val LocalChrome = staticCompositionLocalOf { ChromeState() }

enum class ToastKind { INFO, ERROR }

data class ToastMsg(val id: Long, val text: String, val kind: ToastKind = ToastKind.INFO)

/** Context-menu target with the queue context it was opened from (Downloads menus stay local-only/sanitized). */
private data class SongActionTarget(val song: Song, val downloadsContext: Boolean = false)

/** Classifies a free-form toast message as error or neutral info so only real errors turn red. */
internal fun inferToastKind(message: String): ToastKind {
    val lower = message.lowercase()
    val errorMarkers = listOf(
        "ошибк", "не удалось", "нет связи", "недоступн", "невозможно", "сбой",
        "error", "couldn't", "could not", "no connection", "failed", "unavailable",
    )
    return if (errorMarkers.any { lower.contains(it) }) ToastKind.ERROR else ToastKind.INFO
}

private data class Route(
    val page: Page,
    val tile: Tile? = null,
    val from: Page = Page.HOME,
    val selectionMeta: SelectionMeta? = null,
)

/** Live desktop host bindings for playback-quality popovers and previews; null on legacy/mobile hosts. */
internal data class DesktopPlaybackUi(
    val bindings: DesktopUiBindings,
    val openSound: () -> Unit,
)

internal val LocalDesktopPlaybackUi = staticCompositionLocalOf<DesktopPlaybackUi?> { null }

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun App(
    yt: InnerTube,
    player: Player,
    prefs: Prefs,
    version: String,
    updates: UpdateControl? = null,
    connect: ConnectClient? = null,
    onGoogleSignIn: (suspend (nonce: String?) -> Result<String>)? = null,
    onYouTubeSignIn: (() -> Unit)? = null,
    onYouTubeSignOut: (() -> Unit)? = null,
    onReceiveYtSyncUri: (suspend (String) -> Result<Unit>)? = null,
    /** Automatic link receiver: raw QR/link, broker rid and the selected sender device id. */
    onReceiveLinkUri: (suspend (raw: String, rid: String, senderDeviceId: String) -> Result<Unit>)? = null,
    /** Device B automatic prompt hook: asks the host to mint a targeted YouTube-only QR for [rid]. */
    onShowAutomaticLinkQr: ((rid: String, fromDeviceId: String, expiresTs: Long) -> Unit)? = null,
    /** Scoped manual QR cancel (never cancels a newer automatic prompt offer); falls back to [onCloseYtSyncQr]. */
    onCloseManualLinkQr: (() -> Unit)? = null,
    /** Scoped automatic QR cancel for [rid] (null = any automatic offer); never cancels manual or newer RID. */
    onCancelAutomaticLinkQr: ((rid: String?) -> Unit)? = null,
    /** Competing modal state for QR offer eligibility (excludes the current automatic share dialog itself). */
    onLinkModalBusyChanged: ((Boolean) -> Unit)? = null,
    /** True only when the window/activity showing the QR is actually visible and not minimized. */
    windowVisibleForQr: (() -> Boolean)? = null,
    /** Android-only process-scoped cold-start latch; null on Windows/desktop (never auto-offer at startup). */
    claimColdStartSignIn: (() -> Boolean)? = null,
    /** Cold-start network guard (validated internet reachability); null means online/legacy. */
    isOnline: (() -> Boolean)? = null,
    /** Compose-observable cold-start signals from the Android host (defaults keep desktop/legacy unchanged). */
    coldStartNetworkAvailable: Boolean = true,
    coldStartForeground: Boolean = true,
    onCopyFocusDiagnostics: (() -> Boolean)? = null,
    onCopyText: ((String) -> Boolean)? = null,
    focusHost: FocusHostUi = FocusHostUi(),
    onFocusHostToggle: ((Boolean) -> Unit)? = null,
    focusModelOffer: FocusModelOffer? = null,
    onFocusModelAnswer: (Boolean) -> Unit = {},
    focusModuleUndecided: Boolean = false,
    onFocusModuleAnswer: (Boolean) -> Unit = {},
    focusModuleOn: Boolean = false,
    onFocusModuleToggle: ((Boolean) -> Unit)? = null,
    onRecheckFocusModel: (() -> Unit)? = null,
    ytSyncOffer: YtSyncOfferUi = YtSyncOfferUi(),
    onShowYtSyncQr: (() -> Unit)? = null,
    onRefreshYtSyncQr: (() -> Unit)? = null,
    onCloseYtSyncQr: (() -> Unit)? = null,
    homeRec: HomeRecommendationUi? = null,
    onRecImpression: ((String) -> Unit)? = null,
    onMoodChipsVisible: ((String, List<Pair<String, Int>>) -> Unit)? = null,
    onCuratedTracks: ((moodCategoryId: String, playlistId: String, trackIds: List<String>) -> Unit)? = null,
    onCandidatesDiscovered: ((List<RecommendationCandidate>) -> Unit)? = null,
    personalizationCard: (@Composable () -> Unit)? = null,
    modelsDevCard: (@Composable () -> Unit)? = null,
    // Optional registry from :base. Null = legacy callers (Android app before wiring): all gating helpers treat the
    // features as available, so login, Focus, downloads and updates behave exactly as before.
    capabilities: CapabilityRegistry? = null,
    // Optional window-level key dispatcher wired by desktop hosts so shortcuts keep working regardless of focus.
    windowKeyDispatcher: WindowKeyDispatcher? = null,
    // Optional initial page; desktop smoke runs start on SEARCH (empty query) so no catalog request is fired at boot.
    initialPage: Page = Page.HOME,
    // Optional desktop-only settings card; receives the live developer-mode flag so technical diagnostics are
    // rendered only in developer mode.
    desktopSettingsCard: (@Composable (Boolean) -> Unit)? = null,
    // Typed desktop host contract (Wave 2a). Null keeps the legacy UI (Android and old desktop Main) untouched.
    desktop: DesktopUiBindings? = null,
) {
    setSingletonImageLoaderFactory { ctx ->
        ImageLoader.Builder(ctx)
            .components { add(KtorNetworkFetcherFactory(httpClient = { Platform.httpClient() })) }
            .memoryCache { MemoryCache.Builder().maxSizePercent(ctx, 0.15).build() }
            .diskCache(null)  // nothing on disk, covers included
            .build()
    }
    var theme by remember { mutableStateOf(prefs.get("ui.theme") ?: "system") }
    var language by remember { mutableStateOf(AppLanguage.choice()) }
    // The last open settings category is remembered (as on Windows).
    var settingsTab by remember {
        mutableStateOf(prefs.get("ui.settings_tab")?.let { runCatching { SettingsTab.valueOf(it) }.getOrNull() } ?: SettingsTab.GENERAL)
    }
    fun openSettingsTab(t: SettingsTab) {
        settingsTab = t
        prefs.put("ui.settings_tab", t.name)
    }
    // Legacy quality state is only read/written without a desktop host; desktop quality is owned by the host.
    var quality by remember {
        mutableStateOf(
            if (desktop == null) {
                prefs.get("audio.quality")?.let { runCatching { Quality.valueOf(it) }.getOrNull() } ?: Quality.AUTO
            } else {
                Quality.AUTO
            },
        )
    }
    var developerMode by remember(prefs) { mutableStateOf(prefs.get("ui.developer_mode") == "1") }
    LaunchedEffect(quality, desktop == null) { if (desktop == null) player.quality = quality }

    val hostUriHandler = LocalUriHandler.current
    val desktopOpenLink = desktop?.onOpenExternalLink
    val effectiveUriHandler: UriHandler = remember(hostUriHandler, desktopOpenLink) {
        effectiveDesktopUriHandler(hostUriHandler, desktop)
    }
    val effectiveTheme = if (theme == "system" && desktop?.systemDark != null) {
        if (desktop.systemDark) "dark" else "light"
    } else {
        theme
    }
    CompositionLocalProvider(LocalUriHandler provides effectiveUriHandler) {
    XTheme(effectiveTheme) {
        val x = LocalX.current
        val ui by player.ui.collectAsStateWithLifecycle()
        val connectUi by remember(connect) { connect?.ui ?: MutableStateFlow(ConnectUi()) }.collectAsStateWithLifecycle()
        val ytSignedIn by yt.signedIn.collectAsStateWithLifecycle()
        // User-facing screens trust the desktop host's confirmed session; legacy screens keep yt.signedIn.
        val accountSignedIn = if (desktop != null) desktop.account.signedIn else ytSignedIn
        val sessionGeneration = desktop?.account?.sessionGeneration ?: 0L
        // U1: the update card is idle everywhere except on Android, where the Updater feeds it.
        val update by remember(updates) { updates?.ui ?: MutableStateFlow(UpdateUi()) }.collectAsStateWithLifecycle()
        // Capability snapshot from :base (optional). With a snapshot, UI entry points for unusable features are
        // hidden or reduced to an honest status row; auth/playback code itself is never changed.
        val capSnapshot: CapabilitySnapshot? = if (capabilities != null) {
            val flow = remember(capabilities) { capabilities.snapshot }
            val state by flow.collectAsStateWithLifecycle()
            state
        } else null
        val signInAllowed = capabilityCanInteract(capSnapshot, FeatureKey.YOUTUBE_SIGN_IN)
        // Connect pairing/reconnect surfaces stay reachable while configured but unlinked or temporarily offline.
        val connectAllowed = capabilityAllowsConnectUi(capSnapshot)
        val offlineAllowed = capabilityIsUsable(capSnapshot, FeatureKey.OFFLINE_DOWNLOADS)
        val updatesAllowed = capabilityIsUsable(capSnapshot, FeatureKey.UPDATES)
        val focusLocalAllowed = capabilityCanInteract(capSnapshot, FeatureKey.FOCUS_LOCAL)
        // Turning an active effect off is always reachable, even when inference is not interactive.
        val focusSurfaceAllowed = focusLocalAllowed || ui.vocalOff
        // Gated UI callbacks: identical references when the capability is available (or when no snapshot is given).
        val gatedYouTubeSignIn: (() -> Unit)? = if (signInAllowed) onYouTubeSignIn else null
        // Desktop Google sign-in belongs to Connect only and does not depend on YOUTUBE_SIGN_IN capability.
        val gatedGoogleSignIn: (suspend (nonce: String?) -> Result<String>)? = when {
            desktop != null -> if (connect != null && connectAllowed) onGoogleSignIn else null
            signInAllowed && connectAllowed -> onGoogleSignIn
            else -> null
        }
        // Desktop YOUTUBE_SIGN_IN is reported Unavailable(SIGN_IN_REQUIRED/SERVICE_UNAVAILABLE) while Connect is
        // unlinked even though a combined QR pairs Connect first and can then transfer YouTube Music. Keep the
        // receive callback for that recoverable state; genuinely disabled/unsupported configurations stay excluded.
        val ytCapabilityState = capSnapshot?.get(FeatureKey.YOUTUBE_SIGN_IN)
        val desktopConnectRecoverableYt = desktop != null && connectAllowed &&
            ytCapabilityState is FeatureState.Unavailable &&
            (ytCapabilityState.reasonCode == ReasonCode.SIGN_IN_REQUIRED ||
                ytCapabilityState.reasonCode == ReasonCode.SERVICE_UNAVAILABLE)
        val ytSyncAllowed = signInAllowed || desktopConnectRecoverableYt
        val gatedReceiveYtSyncUri: (suspend (String) -> Result<Unit>)? = when {
            !connectAllowed -> null
            desktop != null -> if (ytSyncAllowed) desktop.account.onReceiveUri else null
            ytSyncAllowed -> onReceiveYtSyncUri
            else -> null
        }
        val gatedReceiveLinkUri: (suspend (String, String, String) -> Result<Unit>)? = when {
            !connectAllowed -> null
            desktop != null -> if (ytSyncAllowed) desktop.account.onReceiveLinkUri else null
            ytSyncAllowed -> onReceiveLinkUri
            else -> null
        }
        val latestSignInAllowed by rememberUpdatedState(signInAllowed)
        val latestYtSyncAllowed by rememberUpdatedState(ytSyncAllowed)
        val latestAccountSignedIn by rememberUpdatedState(accountSignedIn)
        val latestGatedGoogleSignIn by rememberUpdatedState(gatedGoogleSignIn)
        val latestGatedYouTubeSignIn by rememberUpdatedState(gatedYouTubeSignIn)
        val latestGatedReceiveLinkUri by rememberUpdatedState(gatedReceiveLinkUri)
        val latestOnShowAutomaticLinkQr by rememberUpdatedState(onShowAutomaticLinkQr)
        val latestCloseManualLinkQr by rememberUpdatedState(onCloseManualLinkQr)
        val latestCancelAutomaticLinkQr by rememberUpdatedState(onCancelAutomaticLinkQr)
        val latestLinkModalBusyChanged by rememberUpdatedState(onLinkModalBusyChanged)
        // Desktop QR sender needs a confirmed YouTube session, linked/ready Connect with a device id, and a callback.
        val gatedShowYtSyncQr: (() -> Unit)? = if (desktop != null) {
            if (desktop.account.signedIn && connect != null && connectUi.linked && connectUi.ready &&
                !connectUi.deviceId.isNullOrBlank()
            ) {
                onShowYtSyncQr
            } else null
        } else if (signInAllowed && connectAllowed) {
            onShowYtSyncQr
        } else null
        PlatformSystemBars(dark = x.dark)
        // A new language: YouTube texts must be fetched again (hl), so the page cache starts over.
        val cache = remember(Lang.current) { PageCache() }
        // Logout, 401 and even a true → true session replacement (new sessionGeneration) drop all account caches.
        val accountSessionKey = Triple(accountSignedIn, sessionGeneration, desktop == null)
        var lastAccountSessionKey by remember { mutableStateOf(accountSessionKey) }
        LaunchedEffect(accountSessionKey) {
            if (lastAccountSessionKey != accountSessionKey) {
                lastAccountSessionKey = accountSessionKey
                cache.resetForSession()
            }
        }
        var route by remember { mutableStateOf(Route(initialPage)) }
        // Retains a pending smart-budget request across settings/tab navigation (reversal ordering).
        val downloadBudgetState = remember(player.downloads) { DesktopDownloadBudgetState() }
        LaunchedEffect(route) {
            val r = route
            Telemetry.log(
                "page_open",
                source = "NAV",
                label = r.page.name,
                payload = buildJsonObject {
                    put("page", r.page.name)
                    put("from", r.from.name)
                    put("tileKind", r.tile?.kind?.name)
                    put("tileId", r.tile?.id)
                    put("tileTitle", r.tile?.title)
                    r.selectionMeta?.let { m ->
                        put("selectionSource", m.source.name)
                        put("prompted", m.prompted)
                        put("playlistId", m.playlistId)
                        put("playlistTitle", m.playlistTitle)
                        put("predictionId", m.predictionId)
                        put("candidateId", m.candidateId)
                        put("moodCategoryId", m.moodCategoryId)
                        if (Telemetry.isDetailed()) {
                            put("selectionMeta", telemetryJson.encodeToJsonElement(SelectionMeta.serializer(), m))
                        }
                    }
                },
            )
        }
        val catalogHistory = remember { mutableStateListOf<Pair<Route, Boolean>>() }
        var expanded by remember { mutableStateOf(false) }
        var showQueue by remember { mutableStateOf(false) }
        val catalogUri = LocalUriHandler.current
        var showDevices by remember { mutableStateOf(false) }
        var showLinkByQrDialog by remember { mutableStateOf(false) }
        var showShareLinkQr by remember { mutableStateOf(false) }
        var signInDialog by remember { mutableStateOf<SignInDialogState?>(null) }
        var signInError by remember { mutableStateOf<String?>(null) }
        var signInSaving by remember { mutableStateOf(false) }
        var signInFlowGen by remember { mutableLongStateOf(0L) }
        var signInAuthJob by remember { mutableStateOf<Job?>(null) }
        var signInRequestJob by remember { mutableStateOf<Job?>(null) }
        var signInReceiveJob by remember { mutableStateOf<Job?>(null) }
        var signInAcceptedAttempt by remember { mutableStateOf<Int?>(null) }
        var signInAcceptedDeadline by remember { mutableLongStateOf(0L) }
        var autoPromptActiveRid by remember { mutableStateOf<String?>(null) }
        var accountDeleteDialogOpen by remember { mutableStateOf(false) }
        var sharePairCode by remember { mutableStateOf<String?>(null) }
        var sharePairExpiresTs by remember { mutableStateOf<Long?>(null) }
        var sharePairBusy by remember { mutableStateOf(false) }
        var sharePairError by remember { mutableStateOf<String?>(null) }
        var shareExpectYt by remember { mutableStateOf(false) }
        var shareStaleYtFingerprint by remember { mutableStateOf<String?>(null) }
        var shareNowMs by remember { mutableLongStateOf(0L) }
        var sharePairRequestGeneration by remember { mutableLongStateOf(0L) }
        var sharePairJob by remember { mutableStateOf<Job?>(null) }
        // Long-press actions of a song or a card.
        var songActions by remember { mutableStateOf<SongActionTarget?>(null) }
        var tileActions by remember { mutableStateOf<Tile?>(null) }
        fun openDesktopAccount() {
            expanded = false
            showQueue = false
            showDevices = false
            songActions = null
            tileActions = null
            catalogHistory.clear()
            openSettingsTab(SettingsTab.GENERAL)
            route = Route(Page.SETTINGS)
        }
        val rail = if (route.page == Page.COLLECTION) route.from else route.page
        fun openCatalog(tile: Tile, fromPlayer: Boolean, selectionMeta: SelectionMeta? = null) {
            val current = route.tile
            if (current != null && current.kind == tile.kind &&
                (current.id.isNotBlank() && current.id == tile.id ||
                    current.id.isBlank() && tile.id.isBlank() && current.title == tile.title)) {
                expanded = false
                return
            }
            if (route.page != Page.COLLECTION) catalogHistory.clear()
            catalogHistory.add(route to fromPlayer)
            route = Route(Page.COLLECTION, tile, rail, selectionMeta)
            expanded = false
        }
        fun activeHomeFilterTitle(): String? =
            if (route.page == Page.HOME && !cache.showingDiscovery) cache.homeFilter?.title else null
        fun activeHomeMoodMeta(tile: Tile? = null): SelectionMeta? {
            if (route.page != Page.HOME) return null
            return if (!cache.showingDiscovery) {
                cache.homeFilter?.let { activeFilter ->
                    SelectionMeta(
                        source = ChoiceSource.HOME_CHIP,
                        playlistId = tile?.id,
                        playlistTitle = tile?.title,
                        shelfTitle = activeFilter.title,
                        moodCategoryId = activeFilter.title,
                        prompted = true,
                        predictionId = homeRec?.predictionId,
                    )
                }
            } else if (cache.exploreView == ExploreView.MOODS) {
                cache.homeTopic?.let { topic ->
                    SelectionMeta(
                        source = ChoiceSource.HOME_CHIP,
                        playlistId = tile?.id,
                        playlistTitle = tile?.title,
                        shelfTitle = topic.title,
                        moodCategoryId = topic.title,
                        prompted = true,
                    )
                }
            } else null
        }
        fun open(tile: Tile) {
            when (tile.kind) {
                Tile.Kind.SONG -> tile.song?.let {
                    val meta = activeHomeMoodMeta() ?: SelectionMeta(
                        source = if (route.page == Page.HOME) ChoiceSource.HOME_SHELF else ChoiceSource.LIBRARY,
                    )
                    player.playSong(it, meta)
                }
                Tile.Kind.PROFILE, Tile.Kind.PODCAST, Tile.Kind.UPLOAD ->
                    catalogTileUrl(tile)?.let { catalogUri.openUri(it) }
                else -> {
                    val meta = if (tile.kind == Tile.Kind.PLAYLIST || tile.kind == Tile.Kind.ALBUM) {
                        activeHomeMoodMeta(tile)
                    } else null
                    openCatalog(tile, false, meta)
                }
            }
        }
        // An artist or album page: «Назад» returns to the full-screen player when it was opened from there, and to the
        // page behind it when it was opened from a list or the compact card.
        val openArtistFromPage: (String, String) -> Unit = { id, name ->
            openCatalog(Tile(Tile.Kind.ARTIST, id, name, "", null), false)
        }
        fun leaveCollection() {
            val previous = catalogHistory.removeLastOrNull()
            route = previous?.first ?: Route(route.from)
            if (previous?.second == true && ui.current != null) expanded = true
        }
        // Closing the sender dialog ends the offer: its key never outlives the code on screen.
        fun closeShareLinkQr() {
            sharePairRequestGeneration += 1
            sharePairJob?.cancel()
            sharePairJob = null
            sharePairBusy = false
            if (!showShareLinkQr) return
            showShareLinkQr = false
            sharePairCode = null
            sharePairExpiresTs = null
            sharePairError = null
            shareStaleYtFingerprint = null
            shareExpectYt = false
            (latestCloseManualLinkQr ?: onCloseYtSyncQr)?.invoke()
        }
        fun closeLinkByQr() {
            showLinkByQrDialog = false
        }
        PlatformBackHandler(enabled = showLinkByQrDialog && connectAllowed) { closeLinkByQr() }
        PlatformBackHandler(enabled = !(showLinkByQrDialog && connectAllowed) && showShareLinkQr) { closeShareLinkQr() }
        PlatformBackHandler(
            enabled = !(showLinkByQrDialog && connectAllowed) && !showShareLinkQr &&
                showDevices && connectAllowed,
        ) { showDevices = false }
        PlatformBackHandler(
            enabled = !(showLinkByQrDialog && connectAllowed) && !showShareLinkQr &&
                !(showDevices && connectAllowed) && route.page == Page.COLLECTION && !expanded,
        ) { leaveCollection() }

        val toasts = remember { mutableStateListOf<ToastMsg>() }
        var nextToastId by remember { mutableLongStateOf(1L) }
        fun pushToast(text: String, kind: ToastKind = inferToastKind(text)) {
            toasts.add(ToastMsg(nextToastId++, text, kind))
        }
        var clipboardNotice by remember { mutableStateOf<Pair<Long, String>?>(null) }
        val copyText: ((String) -> Unit)? = onCopyText?.let { copy ->
            { text ->
                val copied = copy(text)
                val message = if (copied) tr("Скопировано", "Copied") else tr("Не удалось скопировать", "Could not copy")
                clipboardNotice = nextToastId++ to message
            }
        }
        LaunchedEffect(clipboardNotice) {
            if (clipboardNotice != null) {
                delay(2400)
                clipboardNotice = null
            }
        }
        val appScope = rememberCoroutineScope()

        fun cancelManualLinkQr() {
            (latestCloseManualLinkQr ?: onCloseYtSyncQr)?.invoke()
        }

        fun cancelAutomaticLinkQr(rid: String?) {
            val scoped = latestCancelAutomaticLinkQr
            if (scoped != null) scoped(rid) else onCloseYtSyncQr?.invoke()
        }

        fun resetAcceptedAttempt() {
            signInAcceptedAttempt = null
            signInAcceptedDeadline = 0L
        }

        fun closeSignInDialog() {
            signInFlowGen += 1
            signInAuthJob?.cancel()
            signInAuthJob = null
            signInRequestJob?.cancel()
            signInRequestJob = null
            if (!signInSaving) {
                signInReceiveJob?.cancel()
                signInReceiveJob = null
            }
            signInDialog = null
            signInError = null
            signInSaving = false
            resetAcceptedAttempt()
            val client = connect
            val att = client?.ui?.value?.outgoingLinkAttempt
            if (client != null && att != null && att.phase == LinkAttemptPhase.ENDED) {
                appScope.launch { runCatching { client.clearLinkPromptState(attempt = att.attempt) } }
            }
        }

        fun cancelUnifiedSignIn() {
            signInFlowGen += 1
            signInAuthJob?.cancel()
            signInAuthJob = null
            signInRequestJob?.cancel()
            signInRequestJob = null
            if (!signInSaving) {
                signInReceiveJob?.cancel()
                signInReceiveJob = null
            }
            signInDialog = null
            signInError = null
            signInSaving = false
            signInAcceptedAttempt = null
            signInAcceptedDeadline = 0L
            val client = connect
            val att = client?.ui?.value?.outgoingLinkAttempt
            if (client != null && att != null) {
                if (att.phase != LinkAttemptPhase.ENDED) {
                    appScope.launch { runCatching { client.endLink(attempt = att.attempt, reason = "cancelled") } }
                } else {
                    appScope.launch { runCatching { client.clearLinkPromptState(attempt = att.attempt) } }
                }
            }
        }

        fun requestAutomaticFromB(client: ConnectClient, gen: Long) {
            if (gen != signInFlowGen) return
            val uiNow = client.ui.value
            fun fail(message: String) {
                signInError = message
                signInDialog = SignInDialogState.Error(message)
                resetAcceptedAttempt()
            }
            when {
                !uiNow.linked -> {
                    fail(tr("Устройство не привязано", "This device is not linked"))
                    return
                }
                latestGatedReceiveLinkUri == null -> {
                    fail(tr("Вход в YouTube Music недоступен на этом устройстве", "YouTube Music sign-in is unavailable on this device"))
                    return
                }
            }
            signInError = null
            resetAcceptedAttempt()
            signInRequestJob?.cancel()
            signInRequestJob = appScope.launch {
                // Retire any previous ended/active attempt locally before publishing Receiving, so a stale
                // ended attempt cannot flash an error into the new dialog.
                val cur = client.ui.value.outgoingLinkAttempt
                if (cur != null) {
                    if (cur.phase == LinkAttemptPhase.ENDED) {
                        runCatching { client.clearLinkPromptState(attempt = cur.attempt) }
                    } else {
                        runCatching { client.endLink(attempt = cur.attempt, reason = "cancelled") }
                    }
                }
                if (gen != signInFlowGen) return@launch
                signInDialog = SignInDialogState.Receiving
                // A linked device that is still reconnecting gets a short bounded wait for its ticket/welcome
                // instead of failing the first tap. The accepted attempt is bounded by its own deadline below.
                val ready = withTimeoutOrNull(4_000L) {
                    if (!client.ui.value.linked) return@withTimeoutOrNull false
                    client.ui.first { it.linked && it.ready }
                    client.syncSession.first { it != null }
                    true
                } == true
                if (gen != signInFlowGen) return@launch
                if (!ready) {
                    fail(tr("Нет связи с сервером", "No connection to the server"))
                    return@launch
                }
                if (!client.ui.value.linkPromptSupported) {
                    fail(connectErrorText(ConnectException("unsupported", "unsupported"), Lang.isRu))
                    return@launch
                }
                val result = try {
                    client.requestLinkPrompt()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    Result.failure(t)
                }
                if (gen != signInFlowGen) return@launch
                if (result.isSuccess) {
                    if (signInDialog != SignInDialogState.Receiving) return@launch
                    val att = client.ui.value.outgoingLinkAttempt
                    if (att != null) {
                        signInAcceptedAttempt = att.attempt
                        signInAcceptedDeadline = if (att.expiresTs > 0L) att.expiresTs else client.serverNowMs() + 90_000L
                    } else {
                        fail(linkEndedMessage("failed"))
                    }
                } else if (!signInSaving) {
                    val err = result.exceptionOrNull() ?: ConnectException("failed", "failed")
                    fail(connectErrorText(err, Lang.isRu))
                    val att = client.ui.value.outgoingLinkAttempt
                    if (att != null && att.phase == LinkAttemptPhase.ENDED) {
                        runCatching { client.clearLinkPromptState(attempt = att.attempt) }
                    }
                }
            }
        }

        fun startUnifiedSignIn() {
            val client = connect ?: return
            if (!connectAllowed || signInSaving) return
            signInFlowGen += 1
            val gen = signInFlowGen
            signInAuthJob?.cancel()
            signInAuthJob = null
            signInRequestJob?.cancel()
            signInRequestJob = null
            signInError = null
            signInSaving = false
            signInDialog = null
            resetAcceptedAttempt()
            val uiNow = client.ui.value
            if (!uiNow.linked) {
                val picker = latestGatedGoogleSignIn
                if (picker == null) {
                    if (!latestSignInAllowed) {
                        // Connect-only/guest capability: keep the manual QR/code pairing flow reachable.
                        showLinkByQrDialog = true
                    } else {
                        val msg = tr("Вход через Google недоступен", "Google sign-in is unavailable")
                        signInError = msg
                        signInDialog = SignInDialogState.Error(msg)
                    }
                    return
                }
                signInDialog = SignInDialogState.Authorizing
                signInAuthJob = appScope.launch {
                    var oidcError: String? = null
                    val outcome = runConnectGoogleSignIn(client, picker) { message -> oidcError = message }
                    if (gen != signInFlowGen) return@launch
                    when (outcome) {
                        GoogleFlowOutcome.CANCELLED -> {
                            // Quiet guest: explicit cancel never opens an error or retry dialog.
                            if (signInDialog == SignInDialogState.Authorizing) signInDialog = null
                            signInError = null
                        }
                        GoogleFlowOutcome.FAILED -> {
                            val msg = oidcError ?: tr("Не удалось войти", "Sign-in failed")
                            signInError = msg
                            signInDialog = SignInDialogState.Error(msg)
                        }
                        GoogleFlowOutcome.SUCCESS -> {
                            val ready = withTimeoutOrNull(12_000L) {
                                client.ui.first { it.linked && it.ready }
                            } != null
                            if (gen != signInFlowGen) return@launch
                            if (!ready) {
                                val msg = tr("Нет связи с сервером", "No connection to the server")
                                signInError = msg
                                signInDialog = SignInDialogState.Error(msg)
                                return@launch
                            }
                            if (latestAccountSignedIn) {
                                signInDialog = null
                                pushToast(tr("Вы вошли", "You're signed in"))
                                return@launch
                            }
                            if (latestYtSyncAllowed) {
                                requestAutomaticFromB(client, gen)
                            } else {
                                signInDialog = null
                                pushToast(tr("Устройство привязано", "Device linked"))
                            }
                        }
                    }
                }
            } else {
                if (latestAccountSignedIn) return
                if (!latestYtSyncAllowed) {
                    if (!latestSignInAllowed && latestGatedGoogleSignIn == null) {
                        showLinkByQrDialog = true
                    } else {
                        val msg = tr(
                            "Вход в YouTube Music недоступен на этом устройстве",
                            "YouTube Music sign-in is unavailable on this device",
                        )
                        signInError = msg
                        signInDialog = SignInDialogState.Error(msg)
                    }
                    return
                }
                requestAutomaticFromB(client, gen)
            }
        }

        fun openUnifiedSignIn() {
            // Manual sign-in taps consume the one-per-process cold-start latch.
            claimColdStartSignIn?.invoke()
            startUnifiedSignIn()
        }

        suspend fun androidAccountSignOut(client: ConnectClient?): Result<Unit> {
            var failed = false
            try {
                onYouTubeSignOut?.invoke()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                failed = true
            }
            try {
                client?.signOut()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                failed = true
            }
            val uiNow = client?.ui?.value
            return if (!failed && uiNow?.signOutPending != true) {
                Result.success(Unit)
            } else {
                Result.failure(IllegalStateException("sign-out failed"))
            }
        }

        // One shared sign-out owner for Windows and Android: cancel in-flight sign-in/link flows, wipe offers and
        // close every account modal, run the platform sign-out owner (Connect + YouTube/Google credentials), drop
        // account caches and leave the UI in guest mode where the unified sign-in action is available again.
        suspend fun performFullAccountSignOut(): Result<Unit> {
            val client = connect
            signInFlowGen += 1
            signInAuthJob?.cancel()
            signInAuthJob = null
            signInRequestJob?.cancel()
            signInRequestJob = null
            signInReceiveJob?.cancel()
            signInReceiveJob = null
            signInDialog = null
            signInError = null
            signInSaving = false
            resetAcceptedAttempt()
            autoPromptActiveRid = null
            showLinkByQrDialog = false
            showDevices = false
            if (showShareLinkQr) closeShareLinkQr() else cancelManualLinkQr()
            onCloseYtSyncQr?.invoke()
            val result = try {
                if (desktop != null) {
                    val owner = desktop.account.onSignOutAll
                    if (owner != null) owner() else androidAccountSignOut(client)
                } else {
                    androidAccountSignOut(client)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (client != null) runCatching { client.clearLinkPromptState() }
            autoPromptActiveRid = null
            showLinkByQrDialog = false
            showDevices = false
            if (showShareLinkQr) closeShareLinkQr() else cancelManualLinkQr()
            onCloseYtSyncQr?.invoke()
            signInDialog = null
            signInError = null
            signInSaving = false
            resetAcceptedAttempt()
            cache.resetForSession()
            return result
        }

        val accountSignOutAction: (suspend () -> Result<Unit>)? = ({ performFullAccountSignOut() })
        val unifiedSignInAction: (() -> Unit)? =
            if (connect != null && connectAllowed) ({ openUnifiedSignIn() }) else gatedYouTubeSignIn

        fun requestSharePairCode(client: ConnectClient) {
            sharePairJob?.cancel()
            sharePairRequestGeneration += 1
            val generation = sharePairRequestGeneration
            val authGeneration = client.authorizationGeneration()
            sharePairBusy = true
            sharePairError = null
            sharePairJob = appScope.launch {
                try {
                    Telemetry.log("connect_pair_create", source = "CONNECT", label = "attempt")
                    client.createPairCode().fold(
                        onSuccess = { code ->
                            Telemetry.log("connect_pair_create", source = "CONNECT", label = "ok")
                            if (showShareLinkQr && generation == sharePairRequestGeneration &&
                                connect === client && client.isAuthorizationCurrent(authGeneration)
                            ) {
                                sharePairCode = code
                                sharePairExpiresTs = client.ui.value.pairExpiresTs
                                shareNowMs = client.serverNowMs()
                            }
                        },
                        onFailure = { err ->
                            Telemetry.log("connect_pair_create", source = "CONNECT", label = "failed", payload = buildJsonObject {
                                put("code", connectErrorTag(err))
                            })
                            if (showShareLinkQr && generation == sharePairRequestGeneration && connect === client) {
                                sharePairError = connectErrorText(err, Lang.isRu)
                            }
                        },
                    )
                } finally {
                    if (generation == sharePairRequestGeneration) {
                        sharePairBusy = false
                        sharePairJob = null
                    }
                }
            }
        }
        fun openLinkByQr() {
            if (connect != null && connectAllowed) showLinkByQrDialog = true
        }
        fun openShareLinkQr() {
            val client = connect ?: return
            if (!connectAllowed || !connectUi.linked || !connectUi.ready) return
            val expectYt = accountSignedIn && gatedShowYtSyncQr != null
            shareExpectYt = expectYt
            shareStaleYtFingerprint = ytSyncOffer.uri?.let { sha256Hex(it) }
            sharePairCode = null
            sharePairExpiresTs = null
            sharePairError = null
            shareNowMs = client.serverNowMs()
            showShareLinkQr = true
            requestSharePairCode(client)
            if (expectYt) gatedShowYtSyncQr?.invoke()
        }
        fun refreshShareLinkQr() {
            val client = connect ?: return
            if (!showShareLinkQr) return
            sharePairCode = null
            sharePairExpiresTs = null
            sharePairError = null
            shareStaleYtFingerprint = ytSyncOffer.uri?.let { sha256Hex(it) }
            requestSharePairCode(client)
            if (shareExpectYt) (onRefreshYtSyncQr ?: gatedShowYtSyncQr)?.invoke()
        }
        // Desktop: one shared like/media/warm owner for every visible track copy, recreated per confirmed session.
        val trackInteractions: TrackInteractions? = if (desktop != null) {
            remember(player, appScope, accountSignedIn, sessionGeneration) {
                TrackInteractions(
                    scope = appScope,
                    readMedia = { id -> player.trackMedia(id) },
                    writeLike = { id, liked -> player.setLike(id, liked) },
                    warm = { id -> player.warmTrack(id) },
                    onNotice = { message -> pushToast(message) },
                    onLibraryInvalidated = { cache.library = null },
                    signedIn = accountSignedIn,
                    signInAction = { openDesktopAccount() },
                    warmAllowed = { id ->
                        val playerUi = player.ui.value
                        val downloaded = player.downloads?.state?.value?.saved?.any { it.song.videoId == id } == true
                        playerUi.current?.videoId != id && playerUi.remoteDevice == null && !downloaded
                    },
                )
            }
        } else null
        DisposableEffect(trackInteractions) {
            onDispose { trackInteractions?.close() }
        }
        LaunchedEffect(connectAllowed) {
            if (!connectAllowed) {
                showDevices = false
                showLinkByQrDialog = false
                closeShareLinkQr()
            }
        }
        LaunchedEffect(showShareLinkQr, connectUi.linked, connectUi.ready, shareExpectYt, gatedShowYtSyncQr) {
            if (showShareLinkQr && (!connectAllowed || !connectUi.linked || !connectUi.ready ||
                    (shareExpectYt && gatedShowYtSyncQr == null))
            ) {
                closeShareLinkQr()
            }
        }
        // The manual sender dialog closes/cancels on a finished ACK, session replacement and window disposal too.
        // Automatic prompt offers keep linkId != null, so their terminal done snapshot never closes a later manual dialog.
        LaunchedEffect(ytSyncOffer.done, ytSyncOffer.linkId) {
            if (ytSyncOffer.done && ytSyncOffer.linkId == null && showShareLinkQr) closeShareLinkQr()
        }
        LaunchedEffect(accountSignedIn, sessionGeneration) {
            if (showShareLinkQr) closeShareLinkQr()
        }
        LaunchedEffect(showShareLinkQr, sharePairCode, sharePairExpiresTs) {
            val c = connect ?: return@LaunchedEffect
            if (!showShareLinkQr || sharePairExpiresTs == null) return@LaunchedEffect
            while (true) {
                shareNowMs = c.serverNowMs()
                delay(1_000)
            }
        }
        val shareOpen by rememberUpdatedState(showShareLinkQr)
        val closeShareOffer by rememberUpdatedState(onCloseManualLinkQr ?: onCloseYtSyncQr)
        DisposableEffect(Unit) {
            onDispose { if (shareOpen) closeShareOffer?.invoke() }
        }
        LaunchedEffect(Unit) {
            player.toasts.collect { msg -> pushToast(msg) }
        }

        val updateFlowActive = update.state == win.milmanart.xmusic.update.State.PERMISSION ||
            update.state == win.milmanart.xmusic.update.State.DOWNLOADING ||
            update.state == win.milmanart.xmusic.update.State.INSTALLING ||
            update.state == win.milmanart.xmusic.update.State.CONFIRMATION
        val coldBlockingModal = focusModuleUndecided ||
            (focusModelOffer != null && (capSnapshot == null || focusModuleOn)) ||
            accountDeleteDialogOpen ||
            updateFlowActive
        // Competing modals pause new automatic offers; the current automatic share dialog is deliberately excluded.
        val linkBlockingModal = coldBlockingModal ||
            connectUi.pendingPairConfirm != null ||
            signInDialog != null ||
            showLinkByQrDialog ||
            showDevices
        LaunchedEffect(linkBlockingModal) { latestLinkModalBusyChanged?.invoke(linkBlockingModal) }
        DisposableEffect(Unit) { onDispose { latestLinkModalBusyChanged?.invoke(false) } }

        // Device B: an incoming broker link prompt opens the automatic QR modal without a click, and the host
        // mints a fresh targeted YouTube-only offer. Remote link.ended clears the prompt; local expiry also closes.
        LaunchedEffect(connectUi.incomingLinkPrompt?.rid, connectAllowed, linkBlockingModal) {
            val prompt = connectUi.incomingLinkPrompt?.takeIf { connectAllowed }
            if (prompt == null) {
                if (autoPromptActiveRid != null) {
                    val oldRid = autoPromptActiveRid
                    autoPromptActiveRid = null
                    cancelAutomaticLinkQr(oldRid)
                }
                return@LaunchedEffect
            }
            if (autoPromptActiveRid != prompt.rid) {
                if (linkBlockingModal) {
                    // A competing modal is open: never acknowledge/show an obscured QR; end promptly as unavailable.
                    autoPromptActiveRid = prompt.rid
                    connect?.let { c ->
                        appScope.launch { runCatching { c.endLink(rid = prompt.rid, reason = "unavailable") } }
                    }
                    return@LaunchedEffect
                }
                val oldRid = autoPromptActiveRid
                if (oldRid != null) cancelAutomaticLinkQr(oldRid)
                if (showShareLinkQr) closeShareLinkQr()
                if (showLinkByQrDialog) showLinkByQrDialog = false
                autoPromptActiveRid = prompt.rid
                latestOnShowAutomaticLinkQr?.invoke(prompt.rid, prompt.fromDeviceId, prompt.expiresTs)
            } else if (linkBlockingModal) {
                // The prompt was already active when another modal opened: stop the offer and end as unavailable.
                cancelAutomaticLinkQr(prompt.rid)
                connect?.let { c ->
                    appScope.launch { runCatching { c.endLink(rid = prompt.rid, reason = "unavailable") } }
                }
            }
        }
        LaunchedEffect(connectUi.incomingLinkPrompt?.rid, connectUi.incomingLinkPrompt?.expiresTs) {
            val prompt = connectUi.incomingLinkPrompt ?: return@LaunchedEffect
            val client = connect ?: return@LaunchedEffect
            val remaining = (prompt.expiresTs - client.serverNowMs()).coerceIn(0L, 180_000L)
            if (remaining > 0L) delay(remaining + 150L)
            if (connect?.ui?.value?.incomingLinkPrompt?.rid == prompt.rid) {
                cancelAutomaticLinkQr(prompt.rid)
                runCatching { client.clearLinkPromptState(rid = prompt.rid) }
            }
        }

        // Device A: react to the broker's terminal `link.ended` while the receive dialog is waiting/shown.
        val outgoingNow = connectUi.outgoingLinkAttempt
        LaunchedEffect(outgoingNow?.attempt, outgoingNow?.phase, outgoingNow?.reason, signInDialog, signInSaving) {
            val attempt = outgoingNow ?: return@LaunchedEffect
            if (signInDialog != SignInDialogState.Receiving) return@LaunchedEffect
            if (attempt.phase != LinkAttemptPhase.ENDED) return@LaunchedEffect
            if (signInSaving) return@LaunchedEffect // host awaits completion and reports confirmation_lost if needed
            when (attempt.reason) {
                "completed" -> Unit // the receive callback closes after local save + broker-confirmed ACK
                "cancelled" -> {
                    signInDialog = null
                    signInError = null
                    resetAcceptedAttempt()
                }
                else -> {
                    val msg = linkEndedMessage(attempt.reason)
                    signInError = msg
                    signInDialog = SignInDialogState.Error(msg)
                    resetAcceptedAttempt()
                    val client = connect
                    if (client != null) {
                        appScope.launch { runCatching { client.clearLinkPromptState(attempt = attempt.attempt) } }
                    }
                }
            }
        }

        // Accepted attempt tracking: refresh the deadline from link.shown and fail promptly when a reconnect/teardown
        // drops the attempt before saving instead of leaving "Looking for a device..." forever.
        LaunchedEffect(outgoingNow?.attempt, outgoingNow?.phase, outgoingNow?.expiresTs, signInAcceptedAttempt, signInDialog, signInSaving) {
            if (signInDialog != SignInDialogState.Receiving || signInSaving) return@LaunchedEffect
            val accepted = signInAcceptedAttempt ?: return@LaunchedEffect
            if (outgoingNow == null) {
                resetAcceptedAttempt()
                val msg = linkEndedMessage("offline")
                signInError = msg
                signInDialog = SignInDialogState.Error(msg)
            } else if (outgoingNow.attempt == accepted) {
                if (outgoingNow.phase != LinkAttemptPhase.ENDED && outgoingNow.expiresTs > 0L &&
                    outgoingNow.expiresTs != signInAcceptedDeadline
                ) {
                    signInAcceptedDeadline = outgoingNow.expiresTs
                }
            } else if (outgoingNow.phase != LinkAttemptPhase.ENDED) {
                resetAcceptedAttempt()
                val msg = linkEndedMessage("offline")
                signInError = msg
                signInDialog = SignInDialogState.Error(msg)
            }
        }

        // Bound the wait for the peer/QR by the broker prompt deadline, even if no terminal push arrives.
        LaunchedEffect(signInAcceptedAttempt, signInAcceptedDeadline, signInDialog, signInSaving) {
            val accepted = signInAcceptedAttempt ?: return@LaunchedEffect
            if (signInDialog != SignInDialogState.Receiving || signInSaving) return@LaunchedEffect
            val client = connect ?: return@LaunchedEffect
            val remaining = if (signInAcceptedDeadline > 0L) {
                (signInAcceptedDeadline - client.serverNowMs()).coerceIn(0L, 180_000L)
            } else {
                90_000L
            }
            if (remaining > 0L) delay(remaining + 150L)
            if (signInDialog == SignInDialogState.Receiving && signInAcceptedAttempt == accepted && !signInSaving) {
                val msg = linkEndedMessage("expired")
                signInError = msg
                signInDialog = SignInDialogState.Error(msg)
                resetAcceptedAttempt()
                val att = client.ui.value.outgoingLinkAttempt
                if (att?.attempt == accepted && att.phase != LinkAttemptPhase.ENDED) {
                    appScope.launch { runCatching { client.endLink(attempt = accepted, reason = "cancelled") } }
                } else {
                    appScope.launch { runCatching { client.clearLinkPromptState(attempt = accepted) } }
                }
            }
        }

        // If YouTube Music became signed in (e.g. from another path) while waiting for the peer, cancel the prompt.
        // During Saving the callback owns save + positive ACK and closes the dialog afterwards.
        LaunchedEffect(accountSignedIn, signInSaving) {
            if (accountSignedIn && !signInSaving && signInDialog == SignInDialogState.Receiving) {
                val client = connect
                val attempt = client?.ui?.value?.outgoingLinkAttempt
                if (client != null && attempt != null && attempt.phase != LinkAttemptPhase.ENDED) {
                    appScope.launch { runCatching { client.endLink(attempt = attempt.attempt, reason = "cancelled") } }
                }
                signInDialog = null
                signInError = null
                resetAcceptedAttempt()
                pushToast(tr("Вы вошли", "You're signed in"))
            }
        }

        // Android-only cold-start Google account offer: one startup decision per process. A signed-in launch consumes
        // the latch immediately (so a later explicit sign-out cannot re-open the picker in the same process); an
        // eligible guest waits for settled capabilities, foreground/resumed state, validated network and no modal.
        val coldCapSettled = capSnapshot != null &&
            capSnapshot[FeatureKey.CONNECT_SYNC] != FeatureState.Unknown &&
            capSnapshot[FeatureKey.CONNECT_SYNC] != FeatureState.Probing &&
            capSnapshot[FeatureKey.YOUTUBE_SIGN_IN] != FeatureState.Unknown &&
            capSnapshot[FeatureKey.YOUTUBE_SIGN_IN] != FeatureState.Probing
        LaunchedEffect(
            claimColdStartSignIn,
            capSnapshot,
            connectUi.linked,
            connectUi.ready,
            connectUi.signOutPending,
            accountSignedIn,
            connectAllowed,
            signInAllowed,
            coldBlockingModal,
            signInDialog,
            coldStartForeground,
            coldStartNetworkAvailable,
        ) {
            val claim = claimColdStartSignIn ?: return@LaunchedEffect
            if (signInDialog != null) return@LaunchedEffect
            if (connectUi.linked || accountSignedIn) {
                // Finish the single startup decision for an already signed-in launch.
                claim()
                return@LaunchedEffect
            }
            if (!coldCapSettled) return@LaunchedEffect
            if (!coldStartForeground) return@LaunchedEffect
            if (coldBlockingModal) return@LaunchedEffect
            val allowed = canAutoOfferColdStartGoogleSignIn(
                claimAvailable = true,
                capabilitySettled = coldCapSettled,
                blockingModal = coldBlockingModal,
                connectAllowed = connectAllowed,
                signInAllowed = signInAllowed,
                linked = connectUi.linked,
                signedIn = accountSignedIn,
                signOutPending = connectUi.signOutPending,
                pickerAvailable = gatedGoogleSignIn != null,
                online = coldStartNetworkAvailable && isOnline?.invoke() != false,
            )
            if (!allowed) return@LaunchedEffect
            if (!claim()) return@LaunchedEffect
            startUnifiedSignIn()
        }

        // The page is the haze source: the floating cards blur whatever scrolls under them.
        val haze = rememberHazeState()
        val chrome = remember { ChromeState() }
        PlatformBackHandler(
            enabled = !(showLinkByQrDialog && connectAllowed) && !showShareLinkQr &&
                !(showDevices && connectAllowed) && expanded,
        ) { expanded = false }
        LaunchedEffect(ui.current) {
            if (ui.current == null) {
                chrome.playerHeightPx = 0
                chrome.railVisible = true
                expanded = false
            }
        }
        LaunchedEffect(route.page) { chrome.railVisible = true }

        val density = LocalDensity.current
        // The player card hangs over the rail; when the rail tucks away the card drops into the freed space.
        val railOffset by animateDpAsState(
            if (chrome.railShown) with(density) { chrome.railHeightPx.toDp() } + (if (chrome.playerHeightPx > 0) chromeGap else 0.dp) else 0.dp,
            spring(dampingRatio = .85f, stiffness = 380f),
        )
        val railScale by animateFloatAsState(if (chrome.railShown) 1f else .6f, lively())
        val railAlpha by animateFloatAsState(if (chrome.railShown) 1f else 0f, soft())
        // The scrim follows the same spring as the player card; `chrome.height()` alone jumps while the rail
        // tucks away, which would expose the list for a few frames (Neon, 30.11.2026).
        // Opaque as before, but lower (owner, 06.12.2026): it reaches only the middle of the topmost floating element
        // (the player card, or the rail when nothing plays), so the upper half floats over the page.
        val topHalf = with(density) {
            (if (chrome.playerHeightPx > 0) chrome.playerHeightPx else if (chrome.railShown) chrome.railHeightPx else 0).toDp()
        } / 2
        val scrimHeight = with(density) { chrome.playerHeightPx.toDp() } + railOffset + chromeBottom - topHalf

        val shortcuts = remember { ShortcutState() }
        val hotkeyRecorder = remember { HotkeyRecorderState() }
        val rootFocus = remember { FocusRequester() }
        val focusManager = LocalFocusManager.current
        var restoreVolume by remember { mutableFloatStateOf(0.5f) }
        LaunchedEffect(ui.volume) { if (ui.volume > 0.02f) restoreVolume = ui.volume }
        // Current host bindings and navigation for popovers; updated every recomposition (incl. account generation).
        val liveDesktop by rememberUpdatedState(desktop)
        val openSound by rememberUpdatedState<() -> Unit> {
            expanded = false
            openSettingsTab(SettingsTab.PLAYBACK)
            route = Route(Page.SETTINGS)
        }
        val desktopPlaybackUi = liveDesktop?.let { DesktopPlaybackUi(bindings = it, openSound = openSound) }
        CompositionLocalProvider(
            LocalChrome provides chrome,
            LocalShortcutState provides shortcuts,
            LocalRootFocus provides rootFocus,
            LocalTrackInteractions provides trackInteractions,
            LocalDesktopPlaybackUi provides desktopPlaybackUi,
            LocalHotkeyRecorder provides hotkeyRecorder,
        ) {
            SharedTransitionLayout {
                Box(
                    Modifier.fillMaxSize().background(if (expanded) x.glassFillStrong else x.bg)
                        // The keyboard covers the player and the rail (it does not push them up over the page).
                        .windowInsetsPadding(WindowInsets.safeDrawing.exclude(WindowInsets.ime)),
                ) {
                    // All state that must survive a resize (route, cache/search query, settings tab, expanded player,
                    // queue visibility, dialogs) is declared above this point. The layout class is resolved from the
                    // window width here, and the page slot keeps its composition position in every layout.
                    AdaptiveWindowLayout(Modifier.fillMaxSize()) { layout ->
                        LaunchedEffect(rootFocus) { runCatching { rootFocus.requestFocus() } }
                        val isCompact = layout == WindowLayout.COMPACT
                        val expandedLayout = layout == WindowLayout.EXPANDED
                        val wideRail = useWideSideRail(maxWidth)
                        val compactArtwork = useCompactArtwork(maxHeight)
                        val paneWidth = sidePaneWidthFor(maxWidth.value)
                        val devicesAction: (() -> Unit)? = if (connect != null && connectAllowed) {
                            {
                                if (connectUi.linked) showDevices = true
                                else { expanded = false; openSettingsTab(SettingsTab.GENERAL); route = Route(Page.SETTINGS) }
                            }
                        } else null
                        LaunchedEffect(layout) {
                            // The expanded layout always has now-playing in the side pane: no full-screen overlay and
                            // no modal queue sheet there (the pane already holds the queue).
                            if (expandedLayout) {
                                expanded = false
                                showQueue = false
                            }
                            // Leaving compact disposes the phone rail; reset its tucked state for the way back.
                            if (!isCompact) chrome.railVisible = true
                        }
                        // Layers that belong to this window (sheets + expanded player) versus dialog windows, which
                        // handle their own Escape. While any modal is open, transport/navigation shortcuts are not
                        // intercepted; Escape first closes the topmost layer and only then blurs input / goes back.
                        val sheetOpen = songActions != null || tileActions != null ||
                            (showQueue && !expandedLayout) ||
                            (showDevices && connect != null && connectAllowed)
                        val dialogOpen = focusModuleUndecided ||
                            (focusModelOffer != null && (capSnapshot == null || focusModuleOn)) ||
                            (connectAllowed && connectUi.pendingPairConfirm != null) ||
                            (connectAllowed && showLinkByQrDialog) ||
                            showShareLinkQr
                        val modalOpen = sheetOpen || dialogOpen
                        val fullPlayerOpen = expanded && ui.current != null && !expandedLayout
                        val canGoBack = route.page == Page.COLLECTION && !sheetOpen && !dialogOpen
                        fun dismissTopLayer() {
                            when {
                                songActions != null -> songActions = null
                                tileActions != null -> tileActions = null
                                showQueue && !expandedLayout -> showQueue = false
                                showDevices && connect != null && connectAllowed -> showDevices = false
                                showShareLinkQr -> closeShareLinkQr()
                                showLinkByQrDialog -> closeLinkByQr()
                                expanded && ui.current != null && !expandedLayout -> expanded = false
                                else -> Unit // a dialog window handles its own Escape
                            }
                        }
                        val toastBottom = when {
                            isCompact -> chrome.height() + 8.dp
                            layout == WindowLayout.MEDIUM && ui.current != null -> 88.dp
                            else -> 16.dp
                        }
                        fun handleKeyEvent(event: KeyEvent): Boolean {
                            val keysUi = desktop?.hotkeys
                            if (keysUi != null) {
                                val consumedByRecorder = hotkeyRecorder.handleKeyEvent(event, keysUi)
                                if (consumedByRecorder != null) return consumedByRecorder
                            }
                            if (event.type != KeyEventType.KeyDown) return false
                            val action = shortcutFor(
                                key = shortcutKeyOf(event),
                                ctrlMeta = event.isCtrlPressed || event.isMetaPressed,
                                textInputFocused = shortcuts.textInputFocused,
                                arrowInputFocused = shortcuts.arrowInputFocused,
                                alt = event.isAltPressed,
                                shift = event.isShiftPressed,
                                modalOpen = modalOpen,
                                topLayerOpen = modalOpen || fullPlayerOpen,
                                canGoBack = canGoBack,
                            )
                            // The hotkey text field keeps its own Ctrl+F instead of jumping to Search.
                            if (action == ShortcutAction.FOCUS_SEARCH && hotkeyRecorder.textFieldAction != null) return false
                            return when (action) {
                                ShortcutAction.NONE -> false
                                ShortcutAction.TOGGLE_PLAY -> { if (ui.current != null) player.toggle(); true }
                                ShortcutAction.PREVIOUS -> { if (ui.current != null) player.prev(); true }
                                ShortcutAction.NEXT -> {
                                    if (ui.current != null && canGoNext(ui)) player.next()
                                    true
                                }
                                ShortcutAction.SEEK_BACK -> {
                                    if (ui.current != null) {
                                        val p = player.progress.value
                                        if (p.durationMs > 0) player.seekTo((p.positionMs - SHORTCUT_SEEK_STEP_MS).coerceAtLeast(0L))
                                    }
                                    true
                                }
                                ShortcutAction.SEEK_FORWARD -> {
                                    if (ui.current != null) {
                                        val p = player.progress.value
                                        if (p.durationMs > 0) player.seekTo((p.positionMs + SHORTCUT_SEEK_STEP_MS).coerceAtMost(p.durationMs))
                                    }
                                    true
                                }
                                ShortcutAction.VOLUME_UP -> {
                                    player.setVolume((ui.volume + SHORTCUT_VOLUME_STEP).coerceIn(0f, 1f), commit = true)
                                    true
                                }
                                ShortcutAction.VOLUME_DOWN -> {
                                    player.setVolume((ui.volume - SHORTCUT_VOLUME_STEP).coerceIn(0f, 1f), commit = true)
                                    true
                                }
                                ShortcutAction.TOGGLE_MUTE -> {
                                    if (ui.volume > 0.02f) player.setVolume(0f, commit = true)
                                    else player.setVolume(restoreVolume.coerceAtLeast(0.1f), commit = true)
                                    true
                                }
                                ShortcutAction.FOCUS_SEARCH -> {
                                    if (fullPlayerOpen) expanded = false
                                    catalogHistory.clear()
                                    if (route.page != Page.SEARCH) route = Route(Page.SEARCH)
                                    shortcuts.requestSearchFocus()
                                    true
                                }
                                ShortcutAction.BLUR_INPUT -> {
                                    focusManager.clearFocus(force = true)
                                    runCatching { rootFocus.requestFocus() }
                                    true
                                }
                                ShortcutAction.DISMISS_TOP -> {
                                    dismissTopLayer()
                                    runCatching { rootFocus.requestFocus() }
                                    true
                                }
                                ShortcutAction.BACK -> { leaveCollection(); true }
                            }
                        }
                        if (windowKeyDispatcher != null) {
                            SideEffect { windowKeyDispatcher.handler = ::handleKeyEvent }
                            DisposableEffect(windowKeyDispatcher) {
                                onDispose { windowKeyDispatcher.handler = null }
                            }
                        }
                        Box(
                            Modifier.fillMaxSize()
                                .then(if (windowKeyDispatcher == null) Modifier.onPreviewKeyEvent(::handleKeyEvent) else Modifier)
                                .focusRequester(rootFocus)
                                .focusable(),
                        ) {
                            AdaptiveScaffoldLayout(
                                layout = layout,
                                modifier = Modifier.fillMaxSize(),
                                sidePaneWidth = paneWidth,
                                sideRail = if (!isCompact) {
                                    {
                                        SideNavigationRail(
                                            active = rail,
                                            wide = wideRail,
                                            onGo = { p ->
                                                catalogHistory.clear()
                                                route = Route(p)
                                            },
                                        )
                                    }
                                } else null,
                                bottomBar = if (layout == WindowLayout.MEDIUM) {
                                    {
                                        MiniPlayerBar(
                                            ui = ui,
                                            player = player,
                                            onExpand = { if (ui.current != null) expanded = true },
                                            onCopyText = copyText,
                                            onOpenArtist = openArtistFromPage,
                                            onOpenQueue = { showQueue = true },
                                            onOpenDevices = devicesAction,
                                            focusAvailable = focusSurfaceAllowed,
                                            onSongContextMenu = { songActions = SongActionTarget(it, ui.queueContext == "downloads") },
                                        )
                                    }
                                } else null,
                                sidePane = if (expandedLayout) {
                                    {
                                        NowPlayingPane(
                                            ui = ui,
                                            player = player,
                                            onOpenArtist = openArtistFromPage,
                                            onCopyText = copyText,
                                            onSongLongPress = { songActions = SongActionTarget(it, ui.queueContext == "downloads") },
                                            onOpenDevices = devicesAction,
                                            onOpenAlbum = { id, title -> openCatalog(Tile(Tile.Kind.ALBUM, id, title, "", null), false) },
                                            signedIn = accountSignedIn,
                                            onSignIn = unifiedSignInAction,
                                            onLikeChanged = { cache.library = null },
                                            focusAvailable = focusSurfaceAllowed,
                                            downloadsAvailable = offlineAllowed,
                                            compactArtwork = compactArtwork,
                                            capabilities = capSnapshot,
                                            modifier = Modifier.fillMaxHeight(),
                                            onAccountSettings = if (desktop != null) ({ openDesktopAccount() }) else null,
                                        )
                                    }
                                } else null,
                            ) {
                        // `.page { animation: page-in }`: fade + rise on --spring-soft.
                        // Haze source is only attached on compact (phone) where ExpandedPlayer blurs the page behind it.
                        AnimatedContent(
                            targetState = route,
                            modifier = Modifier.fillMaxSize().then(if (isCompact) Modifier.hazeSource(haze) else Modifier),
                            transitionSpec = {
                                (fadeIn(soft()) + slideInVertically(soft()) { 14 } + scaleIn(soft(), initialScale = .985f)) togetherWith
                                    fadeOut(tween(90))
                            },
                        ) { r ->
                            when (r.page) {
                                Page.HOME -> HomePage(
                                    cache, yt, accountSignedIn, ::open, if (updatesAllowed) update else UpdateUi(),
                                    {
                                        player.playQueue(
                                            it, 0,
                                            activeHomeMoodMeta() ?: SelectionMeta(source = ChoiceSource.HOME_SHELF),
                                        )
                                    },
                                    onInstall = {
                                        Telemetry.log("update_install", source = "UPDATE", label = version)
                                        updates?.install()
                                    },
                                    onOpenArtist = openArtistFromPage,
                                    onSongLongPress = { songActions = SongActionTarget(it) },
                                    onTileLongPress = { tileActions = it },
                                    homeRec = homeRec,
                                    onRecImpression = onRecImpression,
                                    onMoodChipsVisible = onMoodChipsVisible,
                                    onCandidatesDiscovered = onCandidatesDiscovered,
                                    onOpenTopic = { topic ->
                                        Telemetry.log(
                                            "topic_open",
                                            source = "HOME",
                                            label = topic.title,
                                            payload = buildJsonObject {
                                                put("from", "recommended_genres")
                                            },
                                        )
                                        cache.showingDiscovery = true
                                        cache.exploreView = ExploreView.MOODS
                                        cache.discovery = null
                                        cache.homeTopic = topic
                                        cache.homeTopicShelves = null
                                    },
                                    connectLinked = connectUi.linked,
                                    onContinueSignIn = unifiedSignInAction,
                                )
                                Page.SEARCH -> SearchPage(cache, yt, player, ui, ::open, openArtistFromPage,
                                    { songActions = SongActionTarget(it) }, { tileActions = it },
                                    focusRequest = shortcuts.searchFocusRequest)
                                Page.LIBRARY -> LibraryPage(
                                    cache = cache,
                                    yt = yt,
                                    ytSignedIn = accountSignedIn,
                                    player = player,
                                    ui = ui,
                                    open = ::open,
                                    onYouTubeSignIn = gatedYouTubeSignIn,
                                    onOpenLinkByQr = if (connect != null && connectAllowed) ({ openLinkByQr() }) else null,
                                    onSignIn = unifiedSignInAction,
                                    connectLinked = connectUi.linked,
                                    onOpenArtist = openArtistFromPage,
                                    onCandidatesDiscovered = onCandidatesDiscovered,
                                    onSongLongPress = { songActions = SongActionTarget(it) },
                                    onOfflineSongLongPress = if (desktop?.folder != null) {
                                        { songActions = SongActionTarget(it, downloadsContext = true) }
                                    } else null,
                                    onTileLongPress = { tileActions = it },
                                    signInAvailable = signInAllowed,
                                    downloadsEnabled = offlineAllowed,
                                    onDesktopAccount = if (desktop != null) ({ openDesktopAccount() }) else null,
                                )
                                Page.SETTINGS -> SettingsPage(
                                    theme, { next ->
                                        Telemetry.log("setting_theme", source = "SETTINGS", payload = buildJsonObject {
                                            put("from", theme)
                                            put("to", next)
                                        })
                                        theme = next; prefs.put("ui.theme", next)
                                        desktop?.onThemeChanged?.invoke(next)
                                    },
                                    quality, { next ->
                                        if (desktop != null) {
                                            val previous = desktop.quality
                                            if (next != previous) {
                                                Telemetry.log("setting_quality", source = "SETTINGS", payload = buildJsonObject {
                                                    put("from", previous.name)
                                                    put("to", next.name)
                                                })
                                                desktop.onQualityChange(next)
                                            }
                                        } else {
                                            Telemetry.log("setting_quality", source = "SETTINGS", payload = buildJsonObject {
                                                put("from", quality.name)
                                                put("to", next.name)
                                            })
                                            quality = next; prefs.put("audio.quality", next.name)
                                        }
                                    },
                                    version, update, {
                                        Telemetry.log("update_install", source = "UPDATE", label = version)
                                        updates?.install()
                                    },
                                    onCheckUpdate = if (updates != null && updatesAllowed) { { Telemetry.log("update_check", source = "SETTINGS", label = "manual"); updates.checkNow(true) } } else null,
                                    onAutoCheckUpdate = if (updates != null && updatesAllowed) { { Telemetry.log("update_check", source = "SETTINGS", label = "auto"); updates.checkNow(false) } } else null,
                                    connect, connectUi, gatedGoogleSignIn,
                                    accountSignedIn, gatedYouTubeSignIn, onYouTubeSignOut,
                                    onOpenLinkByQr = if (connect != null && connectAllowed) ({ openLinkByQr() }) else null,
                                    onOpenShareLinkQr = if (connect != null && connectAllowed) ({ openShareLinkQr() }) else null,
                                    onSignIn = unifiedSignInAction,
                                    onSignOut = accountSignOutAction,
                                    onAccountDeletionDialogChange = { accountDeleteDialogOpen = it },
                                    onToast = { msg -> pushToast(msg) },
                                    onCopyText = copyText,
                                    developerMode = developerMode,
                                    onDeveloperMode = {
                                        Telemetry.log("setting_developer_mode", source = "SETTINGS", label = if (it) "on" else "off", payload = buildJsonObject {
                                            put("enabled", it)
                                        })
                                        prefs.put("ui.developer_mode", if (it) "1" else null)
                                        developerMode = it
                                    },
                                    onCopyFocusDiagnostics = onCopyFocusDiagnostics,
                                    focusModuleOn = focusModuleOn,
                                    onFocusModuleToggle = onFocusModuleToggle?.let { toggle ->
                                        { on ->
                                            Telemetry.log("setting_focus_module", source = "SETTINGS", label = if (on) "on" else "off", payload = buildJsonObject {
                                                put("enabled", on)
                                            })
                                            toggle(on)
                                        }
                                    },
                                    onRecheckFocusModel = onRecheckFocusModel?.let { recheck ->
                                        {
                                            // The probe needs the model to itself: the module must be on and Focus off.
                                            if (!focusModuleOn) {
                                                pushToast(
                                                    tr("Сначала включите модуль шумоподавления",
                                                        "Turn on the noise-cancelling module first"),
                                                    ToastKind.INFO,
                                                )
                                            } else if (ui.vocalOff) {
                                                pushToast(
                                                    tr("Сначала выключите Focus", "Turn Focus off first"),
                                                    ToastKind.INFO,
                                                )
                                            } else if (focusHost.enabled) {
                                                pushToast(
                                                    tr("Сначала выключите хост Фокуса",
                                                        "Turn off Focus hosting first"),
                                                    ToastKind.INFO,
                                                )
                                            } else recheck()
                                        }
                                    },
                                    onCopyPlaybackDiagnostics = copyText?.let { copy ->
                                        {
                                            val history = yt.playbackDiagnostics()
                                            val empty = tr("Пока нет событий", "No events yet")
                                            copy("xMusic $version | playback\n${history.ifBlank { empty }}")
                                        }
                                    },
                                    tab = settingsTab,
                                    onTab = ::openSettingsTab,
                                    focusHost = focusHost,
                                    onFocusHostToggle = onFocusHostToggle,
                                    deviceName = prefs.get("connect.name").orEmpty(),
                                    onDeviceNameSave = { name ->
                                        val clean = name.trim().take(64)
                                        Telemetry.log("setting_device_name", source = "SETTINGS", payload = buildJsonObject {
                                            put("length", clean.length)
                                            put("empty", clean.isEmpty())
                                        })
                                        prefs.put("connect.name", clean.takeIf { it.isNotEmpty() })
                                        if (clean.isNotEmpty() && connect != null) {
                                            appScope.launch { connect.updateDeviceName(clean) }
                                        }
                                    },
                                    onPlayHistory = { tid, title ->
                                        player.playSong(Song(tid, title), SelectionMeta(source = ChoiceSource.HISTORY))
                                    },
                                    language = language,
                                    onLanguage = {
                                        Telemetry.log("setting_language", source = "SETTINGS", payload = buildJsonObject {
                                            put("from", language)
                                            put("to", it)
                                        })
                                        language = it; AppLanguage.setChoice(it)
                                    },
                                    downloads = player.downloads,
                                    downloadBudgetState = downloadBudgetState,
                                    personalizationCard = personalizationCard,
                                    modelsDevCard = modelsDevCard,
                                    desktopSettingsCard = desktopSettingsCard,
                                    capabilities = capSnapshot,
                                    desktop = desktop,
                                )
                                Page.COLLECTION -> {
                                    val tile = r.tile ?: return@AnimatedContent
                                    if (tile.kind == Tile.Kind.ARTIST) {
                                        ArtistPage(tile, yt, player, ui, ::leaveCollection, copyText, openArtistFromPage,
                                            { songActions = SongActionTarget(it) }, ::open, { tileActions = it })
                                    } else {
                                        CollectionPage(tile, yt, player, ui, openArtistFromPage, r.selectionMeta, onCuratedTracks,
                                            { songActions = SongActionTarget(it) }, downloadsEnabled = offlineAllowed, onBack = ::leaveCollection)
                                    }
                                }
                            }
                        }
                    }
                    // `.toasts`: bottom centre, monochrome glass-strong cards for INFO; red error container strictly for ERROR.
                    Column(
                        Modifier.align(Alignment.BottomCenter).padding(bottom = toastBottom).testTag("toast-host"),
                        verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        ui.volumeHud?.let { hud ->
                            Text(hud, style = t(15, FontWeight.SemiBold, x.onSurface),
                                modifier = Modifier.glass(RoundedCornerShape(18.dp), x.glassFillStrong)
                                    .padding(horizontal = 18.dp, vertical = 10.dp))
                        }
                        for (toast in toasts.toList()) {
                            androidx.compose.runtime.key(toast.id) {
                                var shown by remember { mutableStateOf(false) }
                                LaunchedEffect(Unit) {
                                    shown = true
                                    delay(4500)
                                    shown = false
                                    delay(250)
                                    toasts.remove(toast)
                                }
                                val isError = toast.kind == ToastKind.ERROR
                                val fill = if (isError) x.errContainer else x.glassFillStrong
                                val fg = if (isError) x.err else x.onSurface
                                AnimatedVisibility(shown, enter = fadeIn(lively()) + slideInVertically(lively()) { it / 2 },
                                    exit = fadeOut(tween(220)) + slideOutVertically(tween(220)) { it / 3 }) {
                                    Text(
                                        toast.text,
                                        style = t(14, FontWeight.Medium, fg),
                                        modifier = Modifier
                                            .glass(RoundedCornerShape(16.dp), fill)
                                            .padding(horizontal = 18.dp, vertical = 12.dp)
                                            .testTag(if (isError) "toast-error" else "toast-info"),
                                    )
                                }
                            }
                        }
                    }
                    if (isCompact) {
                        // Compact keeps the phone shell unchanged: solid scrim behind the floating chrome, the
                        // bottom rail that tucks away on scroll, and the floating card that morphs into the player.
                        // A solid scrim behind the whole bottom chrome: the page never peeks between the player
                        // card and the rail, and the rail's rounded corners do not show list fragments (owner, 30.11.2026).
                        Box(
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(scrimHeight)
                                .background(x.bg),
                        )
                        // `nav.rail.glass.soft`, floating: it slides under the player card when the page scrolls down.
                        Box(
                            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                .padding(start = 12.dp, end = 12.dp, bottom = chromeBottom)
                                .graphicsLayer {
                                    scaleY = railScale
                                    alpha = railAlpha
                                    transformOrigin = TransformOrigin(.5f, 1f)
                                }
                                .onSizeChanged { chrome.railHeightPx = it.height },
                        ) {
                            Rail(rail, chrome.railShown) { p ->
                                catalogHistory.clear()
                                route = Route(p)
                            }
                        }
                        // The player card floats above the rail and morphs into the full-screen player.
                        PlayerOverlay(
                            ui = ui,
                            player = player,
                            expanded = expanded,
                            bottom = chromeBottom + railOffset,
                            chrome = chrome,
                            haze = haze,
                            onExpand = { if (ui.current != null) expanded = true },
                            onCollapse = { expanded = false },
                            onOpenArtist = { id, name -> openCatalog(Tile(Tile.Kind.ARTIST, id, name, "", null), true) },
                            onOpenArtistFromBar = openArtistFromPage,
                            onOpenAlbum = { id, title -> openCatalog(Tile(Tile.Kind.ALBUM, id, title, "", null), true) },
                            onCopyText = copyText,
                            signedIn = accountSignedIn,
                            onSignIn = unifiedSignInAction,
                            onLikeChanged = { cache.library = null },
                            onOpenQueue = { showQueue = true },
                            connectUi = connectUi,
                            onOpenDevices = devicesAction,
                            focusAvailable = focusSurfaceAllowed,
                            downloadsAvailable = offlineAllowed,
                            capabilities = capSnapshot,
                            onSongContextMenu = { songActions = SongActionTarget(it, ui.queueContext == "downloads") },
                            onAccountSettings = if (desktop != null) ({ openDesktopAccount() }) else null,
                        )
                    } else if (fullPlayerOpen) {
                        // Medium layout: tapping the fixed mini bar opens the same full-screen player overlay.
                        // (Expanded never gets here: the side pane already shows now-playing and queue.)
                        PlayerOverlay(
                            ui = ui,
                            player = player,
                            expanded = true,
                            bottom = 0.dp,
                            chrome = chrome,
                            haze = haze,
                            onExpand = {},
                            onCollapse = { expanded = false },
                            onOpenArtist = { id, name -> openCatalog(Tile(Tile.Kind.ARTIST, id, name, "", null), true) },
                            onOpenArtistFromBar = openArtistFromPage,
                            onOpenAlbum = { id, title -> openCatalog(Tile(Tile.Kind.ALBUM, id, title, "", null), true) },
                            onCopyText = copyText,
                            signedIn = accountSignedIn,
                            onSignIn = unifiedSignInAction,
                            onLikeChanged = { cache.library = null },
                            onOpenQueue = { showQueue = true },
                            connectUi = connectUi,
                            onOpenDevices = devicesAction,
                            focusAvailable = focusSurfaceAllowed,
                            downloadsAvailable = offlineAllowed,
                            capabilities = capSnapshot,
                            onSongContextMenu = { songActions = SongActionTarget(it, ui.queueContext == "downloads") },
                            onAccountSettings = if (desktop != null) ({ openDesktopAccount() }) else null,
                        )
                    }
                    AnimatedContent(
                        targetState = clipboardNotice?.second,
                        modifier = Modifier.align(Alignment.BottomCenter)
                            .padding(bottom = if (expanded) 76.dp else toastBottom),
                        transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(160)) },
                        label = "clipboard",
                    ) { notice ->
                        if (notice != null) {
                            Text(notice, style = t(13, FontWeight.Medium),
                                modifier = Modifier.glass(RoundedCornerShape(16.dp), x.glassFillStrong)
                                    .semantics { liveRegion = LiveRegionMode.Polite }
                                    .padding(horizontal = 16.dp, vertical = 9.dp))
                        }
                    }
                    songActions?.let { target ->
                        val song = target.song
                        val downloadsContext = target.downloadsContext
                        fun downloadsPlayableNow(id: String): Boolean {
                            if (id.isBlank()) return false
                            val state = player.downloads?.state?.value ?: return false
                            return id !in state.unavailableIds && state.saved.any { it.song.videoId == id }
                        }
                        val playbackEnabled = !downloadsContext || downloadsPlayableNow(song.videoId)
                        SongActionsSheet(
                            song = song,
                            playbackEnabled = playbackEnabled,
                            onPlayNext = {
                                // Revalidate at commit time: availability may have changed while the menu was open.
                                if (!downloadsContext || downloadsPlayableNow(song.videoId)) {
                                    val actionSong = if (downloadsContext) song.copy(thumb = null) else song
                                    player.playNext(actionSong, context = if (downloadsContext) "downloads" else null)
                                    pushToast(
                                        tr("Добавлено в плейлист: {t}", "Added to playlist: {t}").replace("{t}", song.title),
                                        ToastKind.INFO,
                                    )
                                }
                            },
                            onEnqueue = {
                                if (!downloadsContext || downloadsPlayableNow(song.videoId)) {
                                    val actionSong = if (downloadsContext) song.copy(thumb = null) else song
                                    player.enqueue(actionSong, context = if (downloadsContext) "downloads" else null)
                                }
                            },
                            onDownload = if (offlineAllowed) player.downloads?.let { { it.save(listOf(song)) } } else null,
                            onCopy = copyText?.let { { it(song.title + " — " + song.artistLine) } },
                            onOpenArtist = song.artistIds.firstOrNull { it.isNotBlank() }?.let { id ->
                                { openCatalog(Tile(Tile.Kind.ARTIST, id, song.artists.firstOrNull().orEmpty(), "", null), false) }
                            },
                            onOpenAlbum = song.albumId?.takeIf { it.isNotBlank() }?.let { id ->
                                { openCatalog(Tile(Tile.Kind.ALBUM, id, song.album.orEmpty(), "", null), false) }
                            },
                            onClose = { songActions = null },
                        )
                    }
                    tileActions?.let { tile ->
                        TileActionsSheet(
                            tile = tile,
                            onOpen = { open(tile) },
                            onPlayNext = tile.song?.let { song -> { player.playNext(song) } },
                            onEnqueue = tile.song?.let { song -> { player.enqueue(song) } },
                            onDownload = if (offlineAllowed) tile.song?.let { song -> player.downloads?.let { { it.save(listOf(song)) } } } else null,
                            onCopy = copyText?.let { { it(tile.title) } },
                            onClose = { tileActions = null },
                        )
                    }
                    // Expanded shows the queue in the side pane; only compact/medium use the modal sheet.
                    if (showQueue && !expandedLayout) QueueSheet(ui, player,
                        onSongLongPress = { songActions = SongActionTarget(it, ui.queueContext == "downloads") },
                        onOpenArtist = { id, name ->
                            showQueue = false
                            openCatalog(Tile(Tile.Kind.ARTIST, id, name, "", null), false)
                        },
                        onClose = { showQueue = false })
                    if (showDevices && connect != null && connectAllowed) {
                        DevicesSheet(
                            ui = connectUi,
                            connect = connect,
                            player = player,
                            onClose = { showDevices = false },
                            onOpenSettings = {
                                showDevices = false; expanded = false
                                openSettingsTab(SettingsTab.GENERAL)  // account and devices live under «Общие»
                                route = Route(Page.SETTINGS)
                            },
                            onToast = { msg -> pushToast(msg) },
                        )
                    }
                    if (showLinkByQrDialog && connectAllowed && connect != null) {
                        LinkByQrDialog(
                            connect = connect,
                            connectUi = connectUi,
                            ytSignedIn = accountSignedIn,
                            signInAllowed = signInAllowed,
                            ytSyncAllowed = ytSyncAllowed,
                            onGoogleSignIn = gatedGoogleSignIn,
                            onYouTubeSignIn = gatedYouTubeSignIn,
                            onReceiveYtSyncUri = gatedReceiveYtSyncUri,
                            sessionGeneration = sessionGeneration,
                            onDismiss = { showLinkByQrDialog = false },
                            onToast = { msg -> pushToast(msg) },
                            hostOwnsYtToast = desktop != null,
                        )
                    }
                    if (showShareLinkQr && connect != null) {
                        val pairRemainingSec = sharePairExpiresTs?.takeIf { it > 0L }?.let {
                            ((it - shareNowMs).coerceAtLeast(0L)) / 1000L
                        }
                        ShareLinkQrDialog(
                            pairCode = sharePairCode,
                            pairRemainingSec = pairRemainingSec,
                            ytOffer = ytSyncOffer,
                            expectYtSync = shareExpectYt,
                            staleYtFingerprint = shareStaleYtFingerprint,
                            pairBusy = sharePairBusy,
                            pairError = sharePairError,
                            desktopMode = desktop != null,
                            onRefresh = { refreshShareLinkQr() },
                            onClose = { closeShareLinkQr() },
                            onCopyText = copyText,
                        )
                    }
                    // Device A unified sign-in dialog (authorizing / waiting / receiving / error+fallback).
                    val activeSignIn = signInDialog
                    if (activeSignIn != null && connect != null && connectAllowed) {
                        val receiving = activeSignIn == SignInDialogState.Receiving
                        AutomaticLinkReceiveDialog(
                            attempt = if (receiving) connectUi.outgoingLinkAttempt else null,
                            busy = receiving && signInSaving,
                            error = (activeSignIn as? SignInDialogState.Error)?.message,
                            authorizing = activeSignIn == SignInDialogState.Authorizing,
                            onCancel = {
                                when (activeSignIn) {
                                    SignInDialogState.Authorizing, SignInDialogState.Receiving -> cancelUnifiedSignIn()
                                    else -> closeSignInDialog()
                                }
                            },
                            onRetry = { startUnifiedSignIn() },
                            onClose = { closeSignInDialog() },
                            onReceive = { raw, rid, sender, _ ->
                                if (!signInSaving) {
                                    val recv = latestGatedReceiveLinkUri
                                    if (recv == null) {
                                        val msg = tr(
                                            "Вход в YouTube Music недоступен на этом устройстве",
                                            "YouTube Music sign-in is unavailable on this device",
                                        )
                                        signInError = msg
                                        signInDialog = SignInDialogState.Error(msg)
                                        resetAcceptedAttempt()
                                    } else {
                                        signInSaving = true
                                        signInError = null
                                        signInReceiveJob?.cancel()
                                        val gen = signInFlowGen
                                        signInReceiveJob = appScope.launch {
                                            val result = try {
                                                recv(raw, rid, sender)
                                            } catch (ce: CancellationException) {
                                                throw ce
                                            } catch (t: Throwable) {
                                                Result.failure(t)
                                            }
                                            if (gen != signInFlowGen) return@launch
                                            signInSaving = false
                                            val failure = result.exceptionOrNull()
                                            if (result.isSuccess) {
                                                resetAcceptedAttempt()
                                                val att = connect.ui.value.outgoingLinkAttempt
                                                if (att != null) {
                                                    runCatching { connect.clearLinkPromptState(attempt = att.attempt) }
                                                }
                                                signInDialog = null
                                                signInError = null
                                                pushToast(tr("Вы вошли", "You're signed in"))
                                            } else if (isConfirmationLost(failure)) {
                                                // Local cookies were persisted and the user is signed in, but the
                                                // broker/peer did not confirm completion within the bounded wait.
                                                resetAcceptedAttempt()
                                                val att = connect.ui.value.outgoingLinkAttempt
                                                if (att != null) {
                                                    runCatching { connect.clearLinkPromptState(attempt = att.attempt) }
                                                } else {
                                                    runCatching { connect.clearLinkPromptState() }
                                                }
                                                signInDialog = null
                                                signInError = null
                                                pushToast(confirmationLostToastText(), ToastKind.INFO)
                                            } else {
                                                resetAcceptedAttempt()
                                                val msg = safeReceiveErrorMessage(failure)
                                                signInError = msg
                                                signInDialog = SignInDialogState.Error(msg)
                                                val att = connect.ui.value.outgoingLinkAttempt
                                                if (att != null) {
                                                    runCatching { connect.endLink(attempt = att.attempt, reason = "cancelled") }
                                                } else {
                                                    runCatching { connect.clearLinkPromptState() }
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            onLocalYouTube = latestGatedYouTubeSignIn?.let { local ->
                                {
                                    closeSignInDialog()
                                    local()
                                }
                            },
                            onManualQr = {
                                closeSignInDialog()
                                showLinkByQrDialog = true
                            },
                        )
                    }
                    // Device B automatic sender dialog (QR only; no pair.create / passive code).
                    val incomingPromptNow = connectUi.incomingLinkPrompt
                    if (incomingPromptNow != null && connect != null && connectAllowed) {
                        val prompt = incomingPromptNow
                        AutoLinkShareDialog(
                            prompt = prompt,
                            offer = ytSyncOffer,
                            desktopMode = desktop != null,
                            onMarkShown = { rid, ref ->
                                appScope.launch {
                                    connect.markLinkShown(rid, ref).onFailure { err ->
                                        if (connectErrorTag(err) in setOf("link_stale", "link_unavailable", "link_expired")) {
                                            cancelAutomaticLinkQr(rid)
                                            runCatching { connect.clearLinkPromptState(rid = rid) }
                                        }
                                    }
                                }
                            },
                            onDecline = {
                                cancelAutomaticLinkQr(prompt.rid)
                                appScope.launch { runCatching { connect.endLink(rid = prompt.rid, reason = "declined") } }
                            },
                            onDone = {
                                cancelAutomaticLinkQr(prompt.rid)
                                appScope.launch { runCatching { connect.clearLinkPromptState(rid = prompt.rid) } }
                            },
                            onCopyText = copyText,
                            windowVisible = windowVisibleForQr,
                        )
                    }
                    // A missing Focus model: the whole app asks once, at the root, before anything is downloaded.
                    if (focusModuleUndecided) FocusModuleDialog(onFocusModuleAnswer)
                    if (focusModelOffer != null && (capSnapshot == null || focusModuleOn)) {
                        FocusModelDialog(focusModelOffer, onFocusModelAnswer)
                    }
                    if (connectAllowed) connectUi.pendingPairConfirm?.let { req ->
                        val pairClient = connect
                        PairConfirmDialog(req) { approve ->
                            if (!approve) {
                                // Rejecting an unrelated pair confirmation closes only the manual share dialog;
                                // it must never cancel a current automatic link offer.
                                if (showShareLinkQr) closeShareLinkQr()
                            }
                            pairClient?.let { c ->
                                appScope.launch {
                                    // Carry the exact pending request instance as the opaque identity so a delayed
                                    // callback from an older account/session can never approve a reused req_id.
                                    c.respondPairConfirm(req, approve).onFailure { err ->
                                        pushToast(connectErrorText(err, Lang.isRu), ToastKind.ERROR)
                                    }
                                }
                            }
                        }
                    }
                        } // inner shortcut/focus Box
                    } // AdaptiveWindowLayout
                }
            }
        }
    }
    }
}
