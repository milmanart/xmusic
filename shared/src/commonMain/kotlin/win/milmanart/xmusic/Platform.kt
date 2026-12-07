package win.milmanart.xmusic

import io.ktor.client.HttpClient

expect object Platform {
    /** Wall clock, ms since the Unix epoch. */
    fun nowMs(): Long
    /** Monotonic clock, ms. */
    fun monoMs(): Long
    /** ISO 639-1 language of the app: UI strings and InnerTube `hl` (one decision point; "ru" until an English UI exists). */
    fun language(): String
    /** ISO 3166 region of the device ("PL"), may be empty. */
    fun region(): String
    val name: String
    /** Local hour 0..23 (the greeting on the home page). */
    fun localHour(): Int
    /** One HTTP client for the whole app (InnerTube, googlevideo, thumbnails). Never caches to disk. */
    fun httpClient(): HttpClient
}

/** Diagnostics to the platform log (logcat tag "xmusic"). Never logs URLs with tokens or account data. */
expect fun xlog(msg: String)
