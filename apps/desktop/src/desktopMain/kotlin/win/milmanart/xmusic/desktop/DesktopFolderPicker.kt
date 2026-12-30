package win.milmanart.xmusic.desktop

import java.awt.Component
import java.awt.GraphicsEnvironment
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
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
 * block an EDT/coroutine dispatcher on invokeAndWait. The active request guard is released only when the dialog
 * actually completes, so an interrupted/cancelled caller can never leave an ownerless modal dialog behind.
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
        private val done = AtomicBoolean(false)
        private val cancelRequested = AtomicBoolean(false)
        @Volatile var cancelled = false
        @Volatile var dialog: FolderPickerDialogHandle? = null

        override val isActive: Boolean get() = !done.get()

        fun complete(path: Path?) {
            if (!done.compareAndSet(false, true)) return
            synchronized(lock) { if (active === this) active = null }
            runCatching { onResult(path) }
        }

        override fun cancel() {
            if (!cancelRequested.compareAndSet(false, true)) return
            cancelled = true
            try {
                onEdt {
                    val handle = dialog
                    if (handle != null) runCatching { handle.dismiss() }
                    complete(null)
                }
            } catch (_: Throwable) {
                complete(null)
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
                if (request.cancelled || !request.isActive) {
                    request.complete(null)
                    return@onEdt
                }
                val dialog = runCatching { dialogFactory(request.title) }.getOrNull()
                if (dialog == null) {
                    request.complete(null)
                    return@onEdt
                }
                request.dialog = dialog
                if (request.cancelled) {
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

internal val sharedDesktopFolderPicker = SwingDesktopFolderPicker()

/** Production directory picker request entry point; returns null for headless or duplicate requests. */
internal fun openMusicFolderPicker(title: String, onResult: (Path?) -> Unit): DesktopFolderPickerRequest? =
    sharedDesktopFolderPicker.open(title, onResult)
