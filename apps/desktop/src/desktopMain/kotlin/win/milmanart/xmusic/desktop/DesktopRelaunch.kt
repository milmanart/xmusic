package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.ResumePoint
import win.milmanart.xmusic.xlog
import win.milmanart.xmusic.desktop.update.UpdatePaths
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean

/** Command used to start a fresh xMusic process after an update/restart. */
data class RelaunchCommand(
    val executable: Path,
    val arguments: List<String>,
    val workingDirectory: Path,
)

/** Process launch seam; production starts a detached process, tests inject a recorder and never spawn. */
fun interface RelaunchProcessLauncher {
    fun launch(command: RelaunchCommand): Boolean
}

/** Default detached process launcher: no console inheritance, output discarded, no blocking wait. */
object SystemRelaunchProcessLauncher : RelaunchProcessLauncher {
    override fun launch(command: RelaunchCommand): Boolean = try {
        val builder = ProcessBuilder(listOf(command.executable.toString()) + command.arguments)
        builder.directory(command.workingDirectory.toFile())
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD)
        builder.redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.redirectInput(ProcessBuilder.Redirect.PIPE)
        builder.start()
        true
    } catch (t: Throwable) {
        xlog("desktop: relaunch process start failed (${t::class.simpleName ?: "error"})")
        false
    }
}

/** Relaunch seam used by the updater (save resume, launch `xMusic.exe --after-update`, clear on failure). */
interface UpdateRelaunchPort {
    suspend fun saveResume(kind: String): ResumePoint?
    fun launchAfterUpdate(): Boolean
    fun clearSavedResume()
}

/**
 * Explicit restart/update launcher.
 *
 * Right before launching it snapshots the local queue, position and actual playing intent into an explicit
 * `DesktopResume` record (`kind = "restart" | "update"`), launches the installed stable `xMusic.exe --after-update`
 * (or an injectable/test fallback), then shuts the old graph down cleanly and releases the single-instance lock
 * before the exit callback runs. The new process waits for that lock release (`SingleInstanceLock --after-update`).
 */
class DesktopRelaunch internal constructor(
    private val prefs: Prefs,
    private val player: Player,
    private val installRoot: Path? = null,
    private val runningVersion: String? = null,
    private val launcherPath: Path? = null,
    private val launcherArguments: List<String> = listOf(AFTER_UPDATE_ARG),
    private val processLauncher: RelaunchProcessLauncher = SystemRelaunchProcessLauncher,
    private val fallbackCommandProvider: (() -> RelaunchCommand?)? = null,
) : UpdateRelaunchPort {
    private val restartInProgress = AtomicBoolean(false)

    override suspend fun saveResume(kind: String): ResumePoint? =
        DesktopResume.captureForRelaunch(prefs, player, kind)

    override fun clearSavedResume() {
        DesktopResume.clearExplicit(prefs)
    }

    internal fun resolveCommand(): RelaunchCommand? {
        val explicitPath = launcherPath
        if (explicitPath != null) {
            val normalized = explicitPath.toAbsolutePath().normalize()
            val workDir = installRoot?.toAbsolutePath()?.normalize()
                ?: normalized.parent
                ?: Paths.get("").toAbsolutePath().normalize()
            return RelaunchCommand(normalized, launcherArguments.toList(), workDir)
        }
        val root = installRoot?.toAbsolutePath()?.normalize()
        if (root != null) {
            val launcher = root.resolve("xMusic.exe")
            if (UpdatePaths.isPlainRegularFile(launcher)) {
                return RelaunchCommand(launcher, launcherArguments.toList(), root)
            }
        }
        fallbackCommandProvider?.let { return it() }
        return defaultFallbackCommand(launcherArguments)
    }

    override fun launchAfterUpdate(): Boolean {
        val command = resolveCommand() ?: return false
        val ok = runCatching { processLauncher.launch(command) }.getOrDefault(false)
        if (!ok) xlog("desktop: relaunch launch failed")
        return ok
    }

    /**
     * Explicit restart: save `kind = "restart"` with actual playing state, launch the new process, shut the old
     * graph down, release the instance lock, then invoke the injected exit callback. Launch failure leaves the old
     * process running and clears the unsaved relaunch intent.
     */
    suspend fun restart(
        shutdown: suspend () -> Boolean,
        releaseLock: () -> Unit = {},
        exitApp: () -> Unit = {},
    ): Boolean {
        if (!restartInProgress.compareAndSet(false, true)) return false
        try {
            saveResume(DesktopResume.KIND_RESTART)
        } catch (_: Throwable) {
            // A missing local snapshot must not block an explicit restart; launch still proceeds.
        }
        if (!launchAfterUpdate()) {
            runCatching { clearSavedResume() }
            restartInProgress.set(false)
            return false
        }
        val shutdownOk = try {
            shutdown()
        } catch (_: Throwable) {
            false
        }
        runCatching { releaseLock() }
        runCatching { exitApp() }
        return shutdownOk
    }

    companion object {
        const val AFTER_UPDATE_ARG = "--after-update"

        /** True when the process was started with `--after-update` (launcher forwards all arguments unchanged). */
        fun parseAfterUpdate(args: Array<String>): Boolean = args.any { it == AFTER_UPDATE_ARG }

        /**
         * Development fallback when no installed `xMusic.exe` exists: relaunch the current JVM with the current
         * classpath and main class plus the launch arguments.
         */
        internal fun defaultFallbackCommand(launchArguments: List<String> = listOf(AFTER_UPDATE_ARG)): RelaunchCommand? {
            val cwd = System.getProperty("user.dir")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { Paths.get(it) }.getOrNull() }
                ?.toAbsolutePath()?.normalize() ?: return null
            val javaHome = System.getProperty("java.home")?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { Paths.get(it) }.getOrNull() } ?: return null
            val bin = javaHome.resolve("bin")
            val candidates = if (DesktopOs.current() == DesktopOs.WINDOWS) {
                listOf("javaw.exe", "java.exe")
            } else {
                listOf("java")
            }
            val javaExe = candidates.asSequence().map { bin.resolve(it) }
                .firstOrNull { runCatching { Files.isRegularFile(it) }.getOrDefault(false) }
                ?: return null
            val args = ArrayList<String>()
            val jvmArgs = runCatching {
                java.lang.management.ManagementFactory.getRuntimeMXBean().inputArguments
            }.getOrNull().orEmpty()
            for (arg in jvmArgs) {
                if (arg.startsWith("-D") || arg.startsWith("-X") || arg.startsWith("-javaagent") ||
                    arg.startsWith("--add-opens") || arg.startsWith("--enable-native-access")
                ) {
                    args.add(arg)
                }
            }
            val classpath = System.getProperty("java.class.path").orEmpty()
            if (classpath.isNotBlank()) {
                args.add("-cp")
                args.add(classpath)
            }
            args.add("win.milmanart.xmusic.desktop.MainKt")
            args.addAll(launchArguments)
            return RelaunchCommand(javaExe.toAbsolutePath().normalize(), args, cwd)
        }
    }
}
