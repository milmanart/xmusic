package win.milmanart.xmusic

import android.app.LocaleManager
import android.content.Context
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList

actual object AppLanguage {
    private const val PREFS = "xmusic.language"
    private const val KEY = "choice"
    @Volatile private var app: Context? = null

    /** Once from Application.onCreate. */
    fun init(context: Context) {
        app = context.applicationContext
        refresh()
    }

    /** Re-reads the choice and the system language (activity created, configuration changed). */
    fun refresh() {
        Lang.set(resolve(choice()))
    }

    actual fun choice(): String {
        val ctx = app ?: return "system"
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+: the per-app language in the system settings is the source of truth (it can change there).
            val locales = runCatching { ctx.getSystemService(LocaleManager::class.java)?.applicationLocales }.getOrNull()
            return if (locales == null || locales.isEmpty) "system" else normalize(locales[0].language)
        }
        return normalize(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))
    }

    actual fun setChoice(choice: String) {
        val c = normalize(choice)
        val ctx = app
        if (ctx != null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, c).apply()
            if (Build.VERSION.SDK_INT >= 33) {
                runCatching {
                    ctx.getSystemService(LocaleManager::class.java)?.applicationLocales =
                        if (c == "system") LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(c)
                }
            }
        }
        Lang.set(resolve(c))
    }

    private fun normalize(value: String?): String = when (value) {
        "ru", "en" -> value
        else -> "system"
    }

    private fun resolve(choice: String): String = when (choice) {
        "ru", "en" -> choice
        else -> if (systemLanguage() == "ru") "ru" else "en"
    }

    private fun systemLanguage(): String {
        val ctx = app
        if (Build.VERSION.SDK_INT >= 33 && ctx != null) {
            runCatching { ctx.getSystemService(LocaleManager::class.java)?.systemLocales }.getOrNull()
                ?.takeIf { !it.isEmpty }?.let { return it[0].language }
        }
        return Resources.getSystem().configuration.locales.takeIf { !it.isEmpty }?.get(0)?.language.orEmpty()
    }
}
