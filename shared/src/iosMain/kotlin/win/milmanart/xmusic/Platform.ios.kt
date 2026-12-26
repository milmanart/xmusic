package win.milmanart.xmusic

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import platform.Foundation.NSDate
import platform.Foundation.NSLocale
import platform.Foundation.NSProcessInfo
import platform.Foundation.countryCode
import platform.Foundation.currentLocale
import platform.Foundation.languageCode
import platform.Foundation.timeIntervalSince1970

actual object Platform {
    actual fun nowMs(): Long = (NSDate().timeIntervalSince1970 * 1000).toLong()
    actual fun monoMs(): Long = (NSProcessInfo.processInfo.systemUptime * 1000).toLong()
    actual fun language(): String = Lang.current
    actual fun region(): String = NSLocale.currentLocale.countryCode ?: ""
    actual fun localHour(): Int = platform.Foundation.NSCalendar.currentCalendar.component(platform.Foundation.NSCalendarUnitHour, platform.Foundation.NSDate()).toInt()
    actual val name: String = "ios"
    private val client by lazy { HttpClient(Darwin) { expectSuccess = false } }
    actual fun httpClient(): HttpClient = client
}

actual fun xlog(msg: String) {
    println("xmusic: $msg")
}

private val platformLock = platform.Foundation.NSRecursiveLock()

actual fun <T> platformLocked(lock: Any, block: () -> T): T {
    platformLock.lock()
    return try {
        block()
    } finally {
        platformLock.unlock()
    }
}
