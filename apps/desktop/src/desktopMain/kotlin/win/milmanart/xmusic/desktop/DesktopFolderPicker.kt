package win.milmanart.xmusic.desktop

import java.awt.Component
import java.awt.GraphicsEnvironment
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import javax.swing.JDialog
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * Lifecycle handle for one desktop folder picker request.
 * [cancel] is safe from any thread; it dismisses the ownerless dialog on the EDT and completes the request once.
 */
internal interface DesktopFolderPickerRequest {
    val isActive: Boolean
    fun cancel()
}

/** Injectable desktop directory picker; duplicate/concurrent dialogs are rejected while a request is active. */
internal interface DesktopFolderPicker {
    /**
     * Starts a single directory picker request. Returns null for a headless host or while another request is active.
     * The callback is invoked exactly once with the chosen path or null (cancel/error/dismissal).
     */
    fun open(title: String, onResult: (Path?) -> Unit): DesktopFolderPickerRequest?
}

/** One modal directory dialog owned by the picker so it can be dismissed explicitly from the EDT. */
internal interface FolderPickerDialogHandle {
    /** Blocks the EDT in the modal dialog's nested loop until the user chooses/cancels or [dismiss] disposes it. */
    fun show(onResult: (Path?) -> Unit)

    /** Dismisses the dialog (EDT only); must cause [show] to return and complete the result with null if needed. */
    fun dismiss()
}

/** Exposes the protected JFileChooser dialog factory so the picker owns and disposes the exact modal dialog. */
internal class MusicFolderChooser : JFileChooser() {
    public override fun createDialog(parent: Component?): JDialog = super.createDialog(parent)
}

/** Configures the single-select directory-only JFileChooser used by production. */
internal fun configureMusicFolderChooser(chooser: JFileChooser, title: String) {
    chooser.dialogTitle = title
    chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
    chooser.isMultiSelectionEnabled = false
    chooser.isAcceptAllFileFilterUsed = false
}

/** Production Swing dialog wrapper; owns its JDialog so cancellation can dispose it safely on the EDT. */
internal class SwingFolderPickerDialog(
    private val title: String,
    private val chooserFactory: () -> MusicFolderChooser = { MusicFolderChooser() },
) : FolderPickerDialogHandle {
    private val lock = Any()
    private var chooser: JFileChooser? = null
    private var dialog: JDialog? = null
    private var onResult: ((Path?) -> Unit)? = null
    private var finished = false

    private fun finish(path: Path?) {
        val callback: ((Path?) -> Unit)?
        synchronized(lock) {
            if (finished) return
            finished = true
            callback = onResult
            onResult = null
        }
        runCatching { callback?.invoke(path) }
    }

    override fun show(onResult: (Path?) -> Unit) {
        synchronized(lock) {
            if (finished) return
            this.onResult = onResult
        }
        val chooser: MusicFolderChooser
        val dialog: JDialog
        try {
            chooser = chooserFactory()
            configureMusicFolderChooser(chooser, title)
            dialog = chooser.createDialog(null)
        } catch (_: Throwable) {
            finish(null)
            return
        }
        synchronized(lock) {
            this.chooser = chooser
            this.dialog = dialog
        }
        chooser.addActionListener { event ->
            when (event.actionCommand) {
                JFileChooser.APPROVE_SELECTION -> {
                    val file = chooser.selectedFile
                    finish(file?.toPath())
                    runCatching { dialog.dispose() }
                }
                JFileChooser.CANCEL_SELECTION -> {
                    finish(null)
                    runCatching { dialog.dispose() }
                }
            }
        }
        dialog.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent?) {
                runCatching { chooser.cancelSelection() }
                finish(null)
            }

            override fun windowClosed(e: WindowEvent?) {
                finish(null)
            }
        })
        try {
            dialog.isModal = true
            dialog.setLocationRelativeTo(null)
            chooser.rescanCurrentDirectory()
            dialog.isVisible = true
        } catch (_: Throwable) {
            runCatching { dialog.dispose() }
            finish(null)
            return
        } finally {
            // Release the chooser UI/dialog listeners and content as showOpenDialog does; the dialog is disposed on
            // cancel/approve and the picker request keeps no reference after completion.
            runCatching { dialog.contentPane.removeAll() }
        }
        runCatching { dialog.dispose() }
        finish(null)
    }

    override fun dismiss() {
        val chooser: JFileChooser?
        val dialog: JDialog?
        synchronized(lock) {
            chooser = this.chooser
            dialog = this.dialog
        }
        if (chooser != null) runCatching { chooser.cancelSelection() }
        if (dialog != null) runCatching { dialog.dispose() }
        finish(null)
    }
}

/**
 * Non-blocking Swing directory picker. All dialog work and dismissal run on the EDT via [onEdt]; callers never
 * block an EDT/coroutine dispatcher on invokeAndWait. Cancellation is atomic with completion: a late approval queued
 * before dismissal can never deliver a path, and the active request guard is released only when the dialog actually
 * completes so an interrupted/cancelled caller cannot leave an ownerless modal dialog behind.
 *
 * Integration note (Discord async picker consumers, present only on integration branches): keep the same atomic
 * picker semantics and additionally cancel rejected registrations and validate the consumer generation inside its
 * mutation lock after the callback (for example Vencord checkout generation at applyChosenVencordCheckout time).
 */
internal class SwingDesktopFolderPicker(
    private val headless: () -> Boolean = { GraphicsEnvironment.isHeadless() },
    private val onEdt: (() -> Unit) -> Unit = { task -> SwingUtilities.invokeLater { task() } },
    private val dialogFactory: (String) -> FolderPickerDialogHandle = { title -> SwingFolderPickerDialog(title) },
) : DesktopFolderPicker {
    private val lock = Any()
    private var active: ActiveRequest? = null

    private inner class ActiveRequest(
        val title: String,
        val onResult: (Path?) -> Unit,
    ) : DesktopFolderPickerRequest {
        private val stateLock = Any()
        private var done = false
        private var cancelRequested = false
        private var cancelTaskPosted = false
        private var dialog: FolderPickerDialogHandle? = null

        override val isActive: Boolean get() = synchronized(stateLock) { !done && !cancelRequested }

        /** True while neither a result nor a cancellation has won the single terminal transition. */
        fun isOpenForDialog(): Boolean = synchronized(stateLock) { !done && !cancelRequested }

        /**
         * Atomically settles the single terminal outcome. Once cancellation is requested, an approval callback is
         * ignored and only [finishCancellation] (after EDT dismissal) may complete with null.
         */
        private fun completeTerminal(path: Path?, cancellation: Boolean): Boolean {
            val callback: (Path?) -> Unit
            val finalPath: Path?
            synchronized(stateLock) {
                if (done) return false
                if (cancelRequested && !cancellation) return false
                done = true
                finalPath = if (cancelRequested || cancellation) null else path
                callback = onResult
            }
            synchronized(lock) { if (active === this) active = null }
            runCatching { callback(finalPath) }
            return true
        }

        fun complete(path: Path?) {
            completeTerminal(path, cancellation = false)
        }

        fun finishCancellation() {
            completeTerminal(null, cancellation = true)
        }

        /** Registers the dialog unless cancellation already won; a rejected dialog must be dismissed. */
        fun attachDialog(handle: FolderPickerDialogHandle): Boolean = synchronized(stateLock) {
            if (done || cancelRequested) return false
            dialog = handle
            true
        }

        override fun cancel() {
            val postCancel: Boolean
            synchronized(stateLock) {
                if (done || cancelRequested) return
                cancelRequested = true
                postCancel = !cancelTaskPosted
                cancelTaskPosted = true
            }
            if (!postCancel) return
            try {
                onEdt {
                    val handle: FolderPickerDialogHandle?
                    synchronized(stateLock) { handle = dialog }
                    if (handle != null) runCatching { handle.dismiss() }
                    finishCancellation()
                }
            } catch (_: Throwable) {
                finishCancellation()
            }
        }
    }

    override fun open(title: String, onResult: (Path?) -> Unit): DesktopFolderPickerRequest? {
        if (headless()) return null
        val request: ActiveRequest
        synchronized(lock) {
            if (active != null) return null
            request = ActiveRequest(title, onResult)
            active = request
        }
        try {
            onEdt {
                if (!request.isOpenForDialog()) {
                    request.complete(null)
                    return@onEdt
                }
                val dialog = runCatching { dialogFactory(request.title) }.getOrNull()
                if (dialog == null) {
                    request.complete(null)
                    return@onEdt
                }
                if (!request.attachDialog(dialog)) {
                    runCatching { dialog.dismiss() }
                    request.complete(null)
                    return@onEdt
                }
                try {
                    dialog.show { path -> request.complete(path) }
                } catch (_: Throwable) {
                    runCatching { dialog.dismiss() }
                    request.complete(null)
                }
            }
        } catch (_: Throwable) {
            request.complete(null)
        }
        return request
    }
}


/**
 * Serializes picker request registration with generation invalidation and shutdown. Rejected handles are always
 * cancelled, and every generation/shutdown/isActive check is repeated after registration so a close that races the
 * check-then-set window can never leave an uncancelled dialog registered.
 */
internal class DesktopFolderPickerRegistration {
    private val lock = Any()
    private var generation = 0L
    private var active: DesktopFolderPickerRequest? = null

    /** Starts a new request attempt, invalidating older completion callbacks; returns its generation token. */
    fun beginAttempt(): Long = synchronized(lock) {
        generation += 1
        generation
    }

    fun isCurrent(attemptGeneration: Long): Boolean = synchronized(lock) {
        generation == attemptGeneration
    }

    fun hasActive(): Boolean = synchronized(lock) {
        val current = active
        if (current != null && !current.isActive) {
            active = null
            false
        } else {
            current != null
        }
    }

    fun isRegistered(request: DesktopFolderPickerRequest): Boolean = synchronized(lock) {
        active === request
    }

    /** Invalidates every pending callback and cancels the registered handle atomically with registration. */
    fun invalidate() {
        val victim: DesktopFolderPickerRequest?
        synchronized(lock) {
            generation += 1
            victim = active
            active = null
        }
        victim?.let { runCatching { it.cancel() } }
    }

    fun release(request: DesktopFolderPickerRequest) {
        synchronized(lock) {
            if (active === request) active = null
        }
    }

    fun register(
        request: DesktopFolderPickerRequest,
        attemptGeneration: Long,
        shutdown: () -> Boolean,
    ): Boolean {
        var accepted = false
        var rejected = false
        synchronized(lock) {
            if (generation != attemptGeneration || active != null || shutdown() || !request.isActive) {
                rejected = true
            } else {
                active = request
                // Repeat every validation after registration: close-between-check-and-registration rejects and
                // clears the handle, then cancels it outside the lock.
                if (generation != attemptGeneration || shutdown() || !request.isActive) {
                    if (active === request) active = null
                    rejected = true
                } else {
                    accepted = true
                }
            }
        }
        if (rejected) runCatching { request.cancel() }
        return accepted
    }
}

private val sharedDesktopFolderPicker = SwingDesktopFolderPicker()

/** Production directory picker request entry point; returns null for headless or duplicate requests. */
internal fun openMusicFolderPicker(title: String, onResult: (Path?) -> Unit): DesktopFolderPickerRequest? =
    sharedDesktopFolderPicker.open(title, onResult)
