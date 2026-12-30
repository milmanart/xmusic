package win.milmanart.xmusic.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.StateFlow
import win.milmanart.xmusic.innertube.TrackClip
import win.milmanart.xmusic.player.Progress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Windows desktop video runtime: resolves the packaged/absolute worker and probes Media Foundation honestly. */
object DesktopVideoRuntime {
    private val isWindows: Boolean =
        System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

    @Volatile
    private var cached: Boolean? = null

    /** True only when the worker executable exists and its handshake reports real video-decode capability. */
    val available: Boolean
        get() = probe()

    fun probe(): Boolean {
        cached?.let { return it }
        synchronized(this) {
            cached?.let { return it }
            val result = if (!isWindows) {
                false
            } else {
                val exe = resolveVideoWorkerExecutable(WorkerPathInputs.fromSystem(), isWindows = true)
                exe != null && probeVideoWorker(exe)
            }
            cached = result
            return result
        }
    }

    internal fun resetForTest() {
        cached = null
    }

    internal fun newSession(clip: TrackClip): ClipSession {
        if (!available) return UnavailableClipSession("video runtime unavailable")
        val exe = resolveVideoWorkerExecutable(WorkerPathInputs.fromSystem(), isWindows = isWindows)
            ?: return UnavailableClipSession("video worker unavailable")
        return WorkerClipSession(clip, exe)
    }
}

internal data class WorkerPathInputs(
    val explicitWorker: String? = null,
    val explicitDir: String? = null,
    val xcoreDir: String? = null,
    val smtcDir: String? = null,
    val userDir: String? = null,
    val appPath: String? = null,
    val envWorker: String? = null,
    val envDir: String? = null,
) {
    companion object {
        fun fromSystem(): WorkerPathInputs = WorkerPathInputs(
            explicitWorker = System.getProperty("xmusic.video.worker"),
            explicitDir = System.getProperty("xmusic.video.dir"),
            xcoreDir = System.getProperty("xmusic.xcore.dir"),
            smtcDir = System.getProperty("xmusic.smtc.dir"),
            userDir = System.getProperty("user.dir"),
            appPath = System.getProperty("jpackage.app-path"),
            envWorker = System.getenv("XMUSIC_VIDEO_WORKER"),
            envDir = System.getenv("XMUSIC_VIDEO_DIR"),
        )
    }
}

/**
 * Resolves only an existing, absolute, normalized worker executable with the exact expected filename.
 * Relative candidate directories are resolved against [WorkerPathInputs.userDir]; explicit worker overrides
 * must already be absolute. Returns null for any missing/relative/wrongly-named candidate (honest unavailable).
 */
internal fun resolveVideoWorkerExecutable(
    inputs: WorkerPathInputs,
    isWindows: Boolean = true,
    exists: (Path) -> Boolean = { Files.isRegularFile(it) },
    workerName: String = if (isWindows) "xmusic-video-worker.exe" else "xmusic-video-worker",
): Path? {
    val userBase: Path = runCatching {
        inputs.userDir?.takeIf { it.isNotBlank() }?.let { Paths.get(it).toAbsolutePath().normalize() }
            ?: Paths.get("").toAbsolutePath().normalize()
    }.getOrDefault(Paths.get("").toAbsolutePath().normalize())

    fun absoluteCandidate(raw: String?): Path? {
        if (raw.isNullOrBlank()) return null
        return try {
            val p = Paths.get(raw)
            val resolved = if (p.isAbsolute) p else userBase.resolve(p)
            resolved.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            null
        }
    }

    val candidates = LinkedHashSet<Path>()
    for (raw in listOf(inputs.explicitWorker, inputs.envWorker)) {
        if (raw.isNullOrBlank()) continue
        val parsed = try { Paths.get(raw) } catch (_: Throwable) { null } ?: continue
        if (!parsed.isAbsolute) continue
        absoluteCandidate(raw)?.let { candidates.add(it) }
    }
    for (rawDir in listOf(inputs.explicitDir, inputs.envDir, inputs.xcoreDir, inputs.smtcDir)) {
        val dir = absoluteCandidate(rawDir) ?: continue
        candidates.add(dir.resolve(workerName).normalize())
    }
    candidates.add(userBase.resolve(workerName))
    var walk: Path? = userBase
    repeat(3) {
        val base = walk ?: return@repeat
        candidates.add(base.resolve("native").resolve("win_video").resolve("build").resolve("windows-x64").resolve(workerName))
        walk = base.parent
    }
    absoluteCandidate(inputs.appPath)?.let { app ->
        candidates.add(app.resolve(workerName).normalize())
        val dir = app.parent
        if (dir != null) {
            candidates.add(dir.resolve(workerName).normalize())
            candidates.add(dir.resolve("app").resolve(workerName).normalize())
            dir.parent?.let { candidates.add(it.resolve(workerName).normalize()) }
        }
    }
    return candidates.firstOrNull { candidate ->
        candidate.isAbsolute &&
            candidate.fileName?.toString() == workerName &&
            runCatching { exists(candidate) }.getOrDefault(false)
    }
}

actual val trackVideoAvailable: Boolean
    get() = DesktopVideoRuntime.available

@Composable
actual fun TrackVideo(
    clip: TrackClip,
    progress: StateFlow<Progress>,
    playing: Boolean,
    modifier: Modifier,
    onUnavailable: () -> Unit,
) = key(clip) {
    DesktopClipSurface(clip, progress, playing, modifier, onUnavailable)
}
