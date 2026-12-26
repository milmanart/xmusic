package win.milmanart.xmusic

import platform.Foundation.NSLocale
import platform.Foundation.NSUserDefaults
import platform.Foundation.currentLocale
import platform.Foundation.languageCode

actual object AppLanguage {
    private const val KEY = "xmusic.language"

    actual fun choice(): String = when (val v = NSUserDefaults.standardUserDefaults.stringForKey(KEY)) {
        "ru", "en" -> v
        else -> "system"
    }

    actual fun setChoice(choice: String) {
        NSUserDefaults.standardUserDefaults.setObject(choice, KEY)
        refresh()
    }

    fun refresh() {
        val c = choice()
        Lang.set(if (c != "system") c else if (NSLocale.currentLocale.languageCode == "ru") "ru" else "en")
    }
}
