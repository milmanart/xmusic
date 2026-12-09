package win.milmanart.xmusic.app

import android.app.Application
import win.milmanart.xmusic.xlog
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.Json
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import io.ktor.client.statement.bodyAsText
import io.ktor.client.request.get
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.webkit.CookieManager
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.app.update.Resume
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.KeystoreSecretStore
import win.milmanart.xmusic.connect.connectHttpClient
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.offload.OffloadClient
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.app.update.Updater

/** Service data only (theme, quality, YouTube visitorData); audio never goes here. */
class SharedPrefs(c: Context) : Prefs {
    private val sp = c.getSharedPreferences("xmusic", Context.MODE_PRIVATE)
    override fun get(key: String): String? = sp.getString(key, null)
    override fun put(key: String, value: String?) {
        sp.edit().apply { if (value == null) remove(key) else putString(key, value) }.apply()
    }
}

class XMusicApp : Application() {
    val prefs: Prefs by lazy { SharedPrefs(this) }
    val ytSecrets: KeystoreSecretStore by lazy { KeystoreSecretStore(this, "yt_cookie") }
    val jsSolver: WebViewJsSolver by lazy { WebViewJsSolver(this) }
    val yt: InnerTube by lazy {
        InnerTube(Platform.httpClient(), prefs, jsSolver).also { it.setCookie(ytSecrets.get()) }
    }

    /**
     * Debug/qa builds only (`--es solver_probe <base64 json>`): solves real sig/n challenges with the same WebView
     * solver the Premium path uses and logs timing and whether the answer equals the desktop's. No values are logged.
     */
    fun debugSolverProbe(b64: String) {
        CoroutineScope(Dispatchers.Default + crashLogger("solverProbe")).launch {
            runCatching {
                val cfg = Json.parseToJsonElement(String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT))).jsonObject
                fun str(k: String) = cfg.getValue(k).jsonPrimitive.content
                val url = str("player_url")
                val t0 = Platform.monoMs()
                val code = Platform.httpClient().get(url).bodyAsText()
                xlog("solver_probe: player js ${code.length / 1024} KB downloaded in ${Platform.monoMs() - t0} ms")
                for (round in 1..3) {
                    val t1 = Platform.monoMs()
                    val r = runCatching { jsSolver.solve(url, { code }, listOf(str("n")), listOf(str("sig"))) }
                    val ms = Platform.monoMs() - t1
                    val (nMap, sigMap) = r.getOrNull() ?: (emptyMap<String, String>() to emptyMap())
                    xlog("solver_probe: round $round ${ms} ms ok=${r.isSuccess} n_match=${nMap[str("n")] == str("expected_n")} " +
                        "sig_match=${sigMap[str("sig")] == str("expected_sig")} err=${r.exceptionOrNull()?.let { it::class.simpleName + ": " + it.message?.take(100) }}")
                }
            }.onFailure { xlog("solver_probe: bad input (${it::class.simpleName})") }
        }
    }

    /** Saves or clears YouTube Music session cookies and updates InnerTube auth in RAM. */
    fun saveYouTubeCookie(cookie: String?) {
        if (cookie.isNullOrBlank()) {
            ytSecrets.clear()
            yt.setCookie(null)
            runCatching { CookieManager.getInstance().removeAllCookies(null) }
        } else {
            ytSecrets.put(cookie)
            yt.setCookie(cookie)
        }
    }

    /** On-device neural vocal remover (M4 fallback when no PC GPU host is connected). */
    val localFocus: LocalFocusEngine by lazy { LocalFocusEngine(this, Platform.httpClient()) }

    /** Vocal removal offloaded to the desktop host (M3), falling back to on-device NPU/CPU (M4). */
    val offload: OffloadClient by lazy { OffloadClient({ connect }, localFocus) }
    val player: Player by lazy {
        Player(yt, Platform.httpClient(), createAudioEngine()).also { p ->
            p.attachOffload(offload)
            // Focus survives a restart, process death and an in-app update (it never switches itself off).
            p.onVocalModeChanged = { on -> prefs.put(PREF_FOCUS, if (on) "1" else null) }
            // The queue saved right before an in-app update wins over the account's place on the server.
            p.serverResumeAllowed = { !Resume.hasUpdateSave(prefs) }
            if (prefs.get(PREF_FOCUS) == "1") p.restoreVocalMode(true)
        }
    }
    /** This phone as the account's Focus host (spec B4): one core shared with the local NPU path. */
    val focusHost: FocusHostController by lazy {
        FocusHostController(
            context = this,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("focusHost")),
            connectProvider = { connect },
            playerProvider = { player },
            prefs = prefs,
            localFocus = localFocus,
        )
    }

    val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }

    /** In-app updates (U1): the check loop, the install and the playback point across a replaced APK. */
    val updates: Updater by lazy { Updater(this) }

    /** The queue auto-save loop (item 43); its own root scope so the handler logs instead of killing the app. */
    private val autoSaveScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("app"))

    /** What the last auto-save wrote, so the 30 s tick only writes on a change (or a forced refresh). */
    private var autoSaveIds: List<String>? = null
    private var autoSaveIndex = -1
    private var autoSaveAt = 0L

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        // The system language (or the per-app one in the system settings) changed.
        win.milmanart.xmusic.AppLanguage.refresh()
    }

    override fun onCreate() {
        super.onCreate()
        // First: every later string (notification, InnerTube hl) reads the app language.
        win.milmanart.xmusic.AppLanguage.init(this)
        // Debug builds are not release-signed: the updater logs one line and stays idle.
        updates.start()
        watchNetwork()
        // NPU caches of an older firmware / QAIRT / skel set would otherwise stay forever (~100 MB each).
        Thread({ LocalFocusEngine.pruneStaleFiles(this) }, "xmusic-prune").apply { isDaemon = true }.start()
        startAutoSave()
    }

    /** Item 43: the queue survives a kill/swipe; only the device that owns playback writes it. */
    private fun startAutoSave() {
        autoSaveScope.launch {
            // Linked but the broker never answered (offline, broker down): the phone's own last queue comes back.
            delay(RESUME_FALLBACK_MS)
            if (connect.ui.value.linked && !connect.ui.value.ready && player.ui.value.current == null) {
                Resume.restore(this@XMusicApp, afterUpdate = false, fallback = true)
            }
        }
        autoSaveScope.launch {
            while (true) {
                delay(AUTO_SAVE_TICK_MS)
                runCatching { saveAutoResume() }
                    .onFailure { xlog("app: auto-save failed (${it::class.simpleName})") }
            }
        }
    }

    private fun saveAutoResume() {
        val u = player.ui.value
        if (u.remoteDevice != null) return
        val point = player.resumePoint() ?: return
        val ids = point.queue.map { it.videoId }
        val now = Platform.nowMs()
        if (ids == autoSaveIds && point.index == autoSaveIndex && now - autoSaveAt < AUTO_SAVE_FORCE_MS) {
            // Same queue and track: only the position moves, a two-key write instead of the whole queue.
            Resume.saveAutoPosition(prefs, point.positionMs)
            return
        }
        Resume.saveAuto(prefs, point)
        autoSaveIds = ids
        autoSaveIndex = point.index
        autoSaveAt = now
    }

    private fun watchNetwork() {
        runCatching {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            var initialized = false
            var lastHandle: Long? = null
            var lastTransport = 0

            fun notifyIfChanged(handle: Long?, transport: Int) {
                if (!initialized) {
                    initialized = true
                    lastHandle = handle
                    lastTransport = transport
                    return
                }
                if (handle != lastHandle || (transport != 0 && transport != lastTransport)) {
                    lastHandle = handle
                    if (transport != 0) lastTransport = transport
                    connect.onNetworkChanged()
                    player.onNetworkChanged()
                    offload.onNetworkChanged()
                }
            }

            fun transportBits(caps: NetworkCapabilities): Int {
                var bits = 0
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) bits = bits or 1
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) bits = bits or 2
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) bits = bits or 4
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) bits = bits or 8
                return bits
            }

            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull()
                    val tr = if (caps != null) transportBits(caps) else lastTransport
                    notifyIfChanged(network.networkHandle, tr)
                }

                override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                    notifyIfChanged(network.networkHandle, transportBits(networkCapabilities))
                }
            })
        }
    }

    /** The Connect link (docs/ARCHITECTURE.md §6): one per app, created and started with the first access. */
    val connect: ConnectClient by lazy {
        ConnectClient(
            http = connectHttpClient(),
            secrets = KeystoreSecretStore(this),
            prefs = prefs,
            device = { deviceInfo() },
            urlProvider = { prefs.get(PREF_URL)?.takeIf { it.isNotBlank() } ?: DEFAULT_URL },
            userAgent = "xMusic/$version (android)",
        ).also {
            player.attachConnect(it)
            it.start()
        }
    }

    private fun deviceInfo(): DeviceInfo {
        val name = prefs.get(PREF_NAME)?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim()
        return DeviceInfo(name = name, platform = "android", model = Build.MODEL, appVersion = version)
    }

    companion object {
        const val PREF_URL = "connect.url"
        const val PREF_FOCUS = "focus.on"
        const val PREF_NAME = "connect.name"
        const val DEFAULT_URL = "wss://xmusic.milmanart.win/v1/ws"
        private const val AUTO_SAVE_TICK_MS = 30_000L
        private const val RESUME_FALLBACK_MS = 15_000L
        // The write is repeated this often even without a change, so a kill loses very little of the position.
        private const val AUTO_SAVE_FORCE_MS = 60_000L
    }
}
