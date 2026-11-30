package win.milmanart.xmusic.app

import android.app.Application
import android.content.Context
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.createAudioEngine
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.player.Player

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
    val player: Player by lazy { Player(yt, Platform.httpClient(), createAudioEngine()) }
    val version: String by lazy { packageManager.getPackageInfo(packageName, 0).versionName ?: "" }
}
