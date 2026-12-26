package win.milmanart.xmusic.update

import kotlinx.coroutines.flow.StateFlow

/**
 * The in-app update state the page shows (U1). Everything except [IDLE] means "there is something to tell the user":
 * an update waits, it is being downloaded or installed, or the last attempt failed.
 */
data class UpdateUi(
    val state: State = State.IDLE,
    val version: String = "",
    val notes: String = "",
    val progress: Float = 0f,
    val error: String? = null,
    val checking: Boolean = false,
    val checkMessage: String? = null,
    /** English "what's new"; empty = the release has none, so an English UI shows no notes (never the Russian ones). */
    val notesEn: String = "",
)

enum class State { IDLE, AVAILABLE, PERMISSION, DOWNLOADING, INSTALLING, CONFIRMATION, ERROR }

/** What a page needs to show the update card; Android passes its Updater, iOS passes nothing. */
interface UpdateControl {
    val ui: StateFlow<UpdateUi>
    fun install()
    fun checkNow(userInitiated: Boolean = true) {}
}
