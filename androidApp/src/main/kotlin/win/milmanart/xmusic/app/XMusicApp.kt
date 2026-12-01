package win.milmanart.xmusic.app

import android.app.Application
import android.content.Context
import android.os.Build
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.KeystoreSecretStore
import win.milmanart.xmusic.connect.connectHttpClient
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
    val yt: InnerTube by lazy { InnerTube(Platform.httpClient(), prefs) }

    /** Vocal removal offloaded to the desktop host (M3): one per app, wired into the player. */
    val offload: OffloadClient by lazy { OffloadClient { connect } }
    val player: Player by lazy {
        Player(yt, Platform.httpClient(), createAudioEngine()).also { it.attachOffload(offload) }
    }
    val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }

    /** In-app updates (U1): the check loop, the install and the playback point across a replaced APK. */
    val updates: Updater by lazy { Updater(this) }

    override fun onCreate() {
        super.onCreate()
        // Debug builds are not release-signed: the updater logs one line and stays idle.
        updates.start()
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
        const val PREF_NAME = "connect.name"
        const val DEFAULT_URL = "wss://xmusic.milmanart.win/v1/ws"
    }
}
