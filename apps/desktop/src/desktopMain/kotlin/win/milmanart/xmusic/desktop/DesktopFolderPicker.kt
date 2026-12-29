package win.milmanart.xmusic.desktop

import java.awt.GraphicsEnvironment
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/**
 * Injectable desktop directory picker used by Main and desktop tests.
 *
 * Production implementation follows Main's JFileChooser pattern: the modal dialog is shown on the Swing EDT,
 * accepts a single directory only, and returns null for cancellation, headless environments or chooser failures.
 * The chosen path is never logged or included in errors.
 */
internal fun interface DesktopFolderPicker {
    fun choose(title: String): Path?
}

/**
 * Swing directory chooser with test seams for the EDT dispatcher, headless detection and dialog interaction.
 * A single picker instance rejects a second dialog while one is already open.
 */
internal class SwingDesktopFolderPicker(
    private val headless: () -> Boolean = { GraphicsEnvironment.isHeadless() },
    private val onEdt: (Runnable) -> Unit = ::runOnSwingEdt,
    private val chooserFactory: () -> JFileChooser = { JFileChooser() },
    private val showDialog: (JFileChooser) -> Int = { chooser -> chooser.showOpenDialog(null) },
) : DesktopFolderPicker {
    private val dialogOpen = AtomicBoolean(false)

    override fun choose(title: String): Path? {
        if (headless()) return null
        if (!dialogOpen.compareAndSet(false, true)) return null
        var result: Path? = null
        try {
            val task = Runnable {
                runCatching {
                    val chooser = chooserFactory()
                    chooser.dialogTitle = title
                    chooser.fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
                    chooser.isMultiSelectionEnabled = false
                    chooser.isAcceptAllFileFilterUsed = false
                    if (showDialog(chooser) == JFileChooser.APPROVE_OPTION) {
                        result = chooser.selectedFile?.toPath()
                    }
                }
            }
            onEdt(task)
        } finally {
            dialogOpen.set(false)
        }
        return result
    }
}

private fun runOnSwingEdt(task: Runnable) {
    if (SwingUtilities.isEventDispatchThread()) {
        task.run()
        return
    }
    try {
        SwingUtilities.invokeAndWait(task)
    } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
    } catch (_: Throwable) {
        // The chooser failed to open (e.g. display shutdown); treat it as cancellation.
    }
}

private val sharedDesktopFolderPicker = SwingDesktopFolderPicker()

/** Production directory chooser entry point; cancellation/headless/errors return null. */
internal fun chooseMusicFolder(title: String): Path? = sharedDesktopFolderPicker.choose(title)
