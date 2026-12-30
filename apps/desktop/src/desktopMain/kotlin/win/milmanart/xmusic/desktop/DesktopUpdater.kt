package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.update.State as UpdateState
import win.milmanart.xmusic.update.UpdateControl
import win.milmanart.xmusic.update.UpdateUi
import win.milmanart.xmusic.xlog
import win.milmanart.xmusic.desktop.update.DefaultUpdateTransport
import win.milmanart.xmusic.desktop.update.ResolvedUpdateFeed
import win.milmanart.xmusic.desktop.update.UpdateActivationHandle
import win.milmanart.xmusic.desktop.update.UpdateActivator
import win.milmanart.xmusic.desktop.update.UpdateFailureException
import win.milmanart.xmusic.desktop.update.UpdateFailureKind
import win.milmanart.xmusic.desktop.update.UpdateFeedClient
import win.milmanart.xmusic.desktop.update.UpdateFeedResolution
import win.milmanart.xmusic.desktop.update.UpdateFeedResolver
import win.milmanart.xmusic.desktop.update.UpdateInstalledTarget
import win.milmanart.xmusic.desktop.update.UpdateManifest
import win.milmanart.xmusic.desktop.update.UpdateManifestCodec
import win.milmanart.xmusic.desktop.update.UpdatePaths
import win.milmanart.xmusic.desktop.update.UpdateRuntime
import win.milmanart.xmusic.desktop.update.UpdateTransport
import win.milmanart.xmusic.desktop.update.updateFailureMessage
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/**
 * Desktop in-app updater (Wave 5b) implementing the existing [UpdateControl] contract without touching the shared
 * `UpdateUi.kt`/`UpdateCard.kt` files.
 *
 * - Detects an installed layout (`versions/<v>/app` + root `xMusic.exe`/`current.json`); a dev checkout reports
 *   updates unavailable unless an explicit `XMUSIC_UPDATE_FEED`/`<profile>/update_feed.txt` override is present.
 * - Signed feed: verifies `latest.json` bytes against `latest.json.sig` (Ed25519) before trusting any field; strict
 *   manifest/version/file/size/SHA-256/notes caps; HTTPS by default (loopback/local only for override/tests).
 * - Schedule: delayed startup check (~3 s), periodic every 4 h, foreground checks throttled 600 s, manual
 *   user-initiated checks bypass the throttle, concurrent checks coalesce, installs are single-flight.
 * - Install: download bounded with progress, verify exact size + SHA-256, extract into `versions/.<ver>.tmp` with
 *   strict zip safety, atomically rename, promote optional root files with backups/rollback, write pending
 *   `current.json`, save explicit resume (`kind = "update"`, actual playing state), launch `--after-update`, then
 *   clean shutdown + exit via injected callbacks. `current.json` pending is cleared only by the existing
 *   `DesktopLauncherProtocol.confirmStarted()` after graph/window readiness in the new process.
 * - Smoke mode performs no network, filesystem or probe activity; close/start are idempotent.
 */
class DesktopUpdater internal constructor(
    private val profileDir: Path,
    private val prefs: Prefs,
    private val currentVersion: String = DesktopGraph.APP_VERSION,
    installedTarget: UpdateInstalledTarget? = null,
    autoDetectInstalled: Boolean = true,
    feedConfig: ResolvedUpdateFeed? = null,
    private val transport: UpdateTransport = DefaultUpdateTransport,
    private val activator: UpdateActivator = UpdateActivator(profileDir.resolve("updates").resolve("rollback")),
    private val relaunch: UpdateRelaunchPort? = null,
    private val shutdown: () -> Boolean = { false },
    private val exitApp: () -> Unit = {},
    private val exitDispatcher: (() -> Unit) -> Unit = { action ->
        Thread({ action() }, "xmusic-update-exit").apply { isDaemon = true }.start()
    },
    private val clockMs: () -> Long = { Platform.nowMs() },
    private val startupDelayMs: Long = STARTUP_DELAY_MS,
    private val checkEveryMs: Long = CHECK_EVERY_MS,
    private val foregroundGapMs: Long = FOREGROUND_GAP_MS,
    private val smoke: Boolean = false,
    private val afterUpdate: Boolean = false,
    private val env: Map<String, String> = System.getenv(),
    private val feedPublicKeyHex: String = UpdateFeedResolver.PUBLIC_KEY_HEX,
) : UpdateControl, AutoCloseable {
    private data class RuntimeState(
        val target: UpdateInstalledTarget?,
        val feed: ResolvedUpdateFeed?,
        val invalidOverride: Boolean,
        val usable: Boolean,
        val devBuild: Boolean,
    )

    private val runtimeState: RuntimeState = resolveRuntime(
        smoke = smoke,
        profileDir = profileDir,
        installedTarget = installedTarget,
        autoDetectInstalled = autoDetectInstalled,
        feedConfig = feedConfig,
        env = env,
        publicKeyHex = feedPublicKeyHex,
    )

    private val stateLock = Any()
    private val updaterJob = SupervisorJob()
    private val updaterScope = CoroutineScope(updaterJob + Dispatchers.IO)
    private val _ui = MutableStateFlow(
        UpdateUi(
            checkMessage = if (afterUpdate && !smoke) {
                tr("Обновление установлено", "Update installed")
            } else {
                null
            },
        ),
    )
    override val ui: StateFlow<UpdateUi> = _ui.asStateFlow()

    @Volatile private var started = false
    @Volatile private var closed = false
    private var schedulerJob: Job? = null
    private var installJob: Job? = null
    private var manifest: UpdateManifest? = null
    private var checkingInProgress = false
    private var installing = false
    private var installGeneration = 0L
    private var lastCheckAt = 0L

    internal val isClosed: Boolean get() = synchronized(stateLock) { closed }
    internal val isStarted: Boolean get() = synchronized(stateLock) { started }
    internal val isChecking: Boolean get() = synchronized(stateLock) { checkingInProgress }
    internal val isInstalling: Boolean get() = synchronized(stateLock) { installing }
    internal val currentManifest: UpdateManifest? get() = synchronized(stateLock) { manifest }
    internal val hasUsableFeed: Boolean get() = runtimeState.usable
    internal val isDevBuild: Boolean get() = runtimeState.devBuild

    /** Starts the delayed startup check + 4-hour periodic loop once; idempotent. Smoke/dev-no-override do nothing. */
    fun start() {
        synchronized(stateLock) {
            if (closed || started) return
            started = true
            if (smoke || !runtimeState.usable) return
            lastCheckAt = clockMs()
            schedulerJob = updaterScope.launch {
                cleanupCacheInBackground()
                if (startupDelayMs > 0L) delay(startupDelayMs)
                while (isActive && !isClosed) {
                    if (reserveCheck(userInitiated = false, force = true)) {
                        runReservedCheck(userInitiated = false)
                    }
                    if (checkEveryMs > 0L) delay(checkEveryMs) else delay(1_000L)
                }
            }
        }
    }

    /** Foreground/window-visible trigger: throttled to one automatic check per [foregroundGapMs] (default 600 s). */
    internal fun onForeground() {
        synchronized(stateLock) {
            if (closed || smoke || !started || installing) return
        }
        if (!reserveCheck(userInitiated = false, force = false)) return
        updaterScope.launch { runReservedCheck(userInitiated = false) }
    }

    override fun checkNow(userInitiated: Boolean) {
        if (smoke) return
        synchronized(stateLock) {
            if (closed) return
            if (!runtimeState.usable) {
                if (userInitiated && !installing) {
                    val message = when {
                        runtimeState.invalidOverride -> updateFailureMessage(UpdateFailureKind.INVALID_FEED)
                        runtimeState.devBuild -> devBuildMessage()
                        else -> updateFailureMessage(UpdateFailureKind.CHECK_FAILED)
                    }
                    _ui.update { it.copy(checkMessage = message) }
                }
                return
            }
        }
        if (!reserveCheck(userInitiated = userInitiated, force = userInitiated)) return
        updaterScope.launch { runReservedCheck(userInitiated) }
    }

    private fun reserveCheck(userInitiated: Boolean, force: Boolean): Boolean {
        synchronized(stateLock) {
            if (closed || smoke || !runtimeState.usable || installing) return false
            if (checkingInProgress) return false
            val now = clockMs()
            if (!force && !userInitiated && lastCheckAt != 0L && now - lastCheckAt < foregroundGapMs) {
                return false
            }
            checkingInProgress = true
            lastCheckAt = now
            _ui.update {
                it.copy(
                    checking = true,
                    checkMessage = if (userInitiated) null else it.checkMessage,
                )
            }
            return true
        }
    }

    private suspend fun runReservedCheck(userInitiated: Boolean) {
        val generation = synchronized(stateLock) { installGeneration }
        val config = runtimeState.feed
        val installedVersion = runtimeState.target?.runningVersion ?: currentVersion
        try {
            val fetched = config?.let { UpdateFeedClient.fetchManifest(it, transport) }
                ?: throw UpdateFailureException(UpdateFailureKind.CHECK_FAILED)
            synchronized(stateLock) {
                if (closed || installing || generation != installGeneration) return
                if (UpdateManifestCodec.offer(fetched, installedVersion)) {
                    manifest = fetched
                    _ui.value = UpdateUi(
                        state = UpdateState.AVAILABLE,
                        version = fetched.version,
                        notes = fetched.notes,
                        notesEn = fetched.notesEn,
                    )
                    xlog("update: ${fetched.version} available")
                } else {
                    manifest = null
                    _ui.value = UpdateUi(
                        checkMessage = if (userInitiated) {
                            tr("Установлена последняя версия", "The latest version is installed")
                        } else {
                            null
                        },
                    )
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UpdateFailureException) {
            val safeKind = when (e.kind) {
                UpdateFailureKind.BAD_SIGNATURE -> UpdateFailureKind.BAD_SIGNATURE
                UpdateFailureKind.MANIFEST_TOO_LARGE, UpdateFailureKind.BAD_MANIFEST -> UpdateFailureKind.BAD_MANIFEST
                UpdateFailureKind.BAD_VERSION -> UpdateFailureKind.BAD_VERSION
                UpdateFailureKind.INVALID_FEED -> UpdateFailureKind.INVALID_FEED
                UpdateFailureKind.BAD_FILE, UpdateFailureKind.BAD_SIZE, UpdateFailureKind.BAD_SHA,
                UpdateFailureKind.DAMAGED -> UpdateFailureKind.BAD_FILE
                else -> UpdateFailureKind.CHECK_FAILED
            }
            xlog("update: check failed (${safeKind.name})")
            synchronized(stateLock) {
                if (closed || installing || generation != installGeneration) return
                val message = updateFailureMessage(safeKind)
                _ui.update { it.copy(checkMessage = message, error = message) }
            }
        } catch (_: Throwable) {
            xlog("update: check failed (${UpdateFailureKind.CHECK_FAILED.name})")
            synchronized(stateLock) {
                if (closed || installing || generation != installGeneration) return
                val message = updateFailureMessage(UpdateFailureKind.CHECK_FAILED)
                _ui.update { it.copy(checkMessage = message, error = message) }
            }
        } finally {
            synchronized(stateLock) {
                checkingInProgress = false
                if (!closed) _ui.update { it.copy(checking = false) }
            }
        }
    }

    override fun install() {
        var toInstall: UpdateManifest? = null
        var generation = 0L
        synchronized(stateLock) {
            if (closed || smoke || installing) return
            val target = runtimeState.target
            if (target == null) {
                val cur = _ui.value
                val message = if (runtimeState.devBuild && runtimeState.feed?.explicitOverride != true) {
                    devBuildMessage()
                } else {
                    updateFailureMessage(UpdateFailureKind.NOT_INSTALLED)
                }
                _ui.value = cur.copy(
                    state = UpdateState.ERROR,
                    error = message,
                )
                return
            }
            if (!runtimeState.usable || runtimeState.feed == null) {
                val cur = _ui.value
                _ui.value = cur.copy(
                    state = UpdateState.ERROR,
                    error = updateFailureMessage(
                        if (runtimeState.invalidOverride) UpdateFailureKind.INVALID_FEED
                        else UpdateFailureKind.CHECK_FAILED,
                    ),
                )
                return
            }
            val selected = manifest ?: return
            if (_ui.value.state == UpdateState.DOWNLOADING || _ui.value.state == UpdateState.INSTALLING) return
            installing = true
            installGeneration++
            generation = installGeneration
            toInstall = selected
            _ui.value = UpdateUi(
                state = UpdateState.DOWNLOADING,
                version = selected.version,
                notes = selected.notes,
                notesEn = selected.notesEn,
                progress = 0f,
            )
        }
        val selected = toInstall ?: return
        xlog("update: ${selected.version} install requested")
        val job = updaterScope.launch { runInstall(selected, generation) }
        synchronized(stateLock) {
            if (generation == installGeneration) installJob = job
        }
    }

    private suspend fun runInstall(manifestToInstall: UpdateManifest, generation: Long) {
        val config = runtimeState.feed
        val target = runtimeState.target
        val cacheDir = profileDir.resolve("updates")
        val part = cacheDir.resolve("${manifestToInstall.file}.part")
        val backupRoot = cacheDir.resolve("rollback")
        var activation: UpdateActivationHandle? = null
        var resumeAttempted = false
        var launched = false
        try {
            if (config == null || target == null) {
                throw UpdateFailureException(
                    if (target == null) UpdateFailureKind.NOT_INSTALLED else UpdateFailureKind.INVALID_FEED,
                )
            }
            if (shouldAbortInstall(generation)) throw CancellationException("update closed")
            val archive = UpdateFeedClient.downloadArchive(
                config = config,
                manifest = manifestToInstall,
                transport = transport,
                destination = part,
                onProgress = { progress ->
                    val clamped = progress.coerceIn(0f, 1f)
                    synchronized(stateLock) {
                        if (!closed && installing && generation == installGeneration) {
                            _ui.update {
                                if (it.state == UpdateState.DOWNLOADING) it.copy(progress = clamped) else it
                            }
                        }
                    }
                },
            )
            if (shouldAbortInstall(generation)) throw CancellationException("update closed")
            synchronized(stateLock) {
                if (!installing || generation != installGeneration) throw CancellationException("update closed")
                _ui.value = UpdateUi(
                    state = UpdateState.INSTALLING,
                    version = manifestToInstall.version,
                    notes = manifestToInstall.notes,
                    notesEn = manifestToInstall.notesEn,
                    progress = 1f,
                )
            }
            val handle = activator.activate(
                target = target,
                manifest = manifestToInstall,
                archive = archive,
                backupRoot = backupRoot,
            )
            activation = handle
            runCatching {
                if (UpdatePaths.isPlainRegularFile(archive)) Files.deleteIfExists(archive)
            }
            if (shouldAbortInstall(generation)) throw CancellationException("update closed")
            val relauncher = relaunch ?: throw UpdateFailureException(UpdateFailureKind.LAUNCH_FAILED)
            resumeAttempted = true
            try {
                relauncher.saveResume(DesktopResume.KIND_UPDATE)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                xlog("update: resume save failed (${e::class.simpleName ?: "error"})")
            }
            if (shouldAbortInstall(generation)) throw CancellationException("update closed")
            val launchOk = runCatching { relauncher.launchAfterUpdate() }.getOrDefault(false)
            if (!launchOk) throw UpdateFailureException(UpdateFailureKind.LAUNCH_FAILED)
            launched = true
            handle.commit()
            activation = null
            synchronized(stateLock) {
                installing = false
                installJob = null
                manifest = null
                if (generation == installGeneration && !closed) {
                    _ui.value = UpdateUi(
                        state = UpdateState.IDLE,
                        checkMessage = tr("Обновление установлено", "Update installed"),
                    )
                }
            }
            xlog("update: ${manifestToInstall.version} launched")
            scheduleShutdownAndExit()
        } catch (e: CancellationException) {
            val openActivation = activation
            if (openActivation != null) runCatching { openActivation.rollback() }
            if (resumeAttempted && !launched) runCatching { relaunch?.clearSavedResume() }
            cleanupArchive(part)
            synchronized(stateLock) {
                installJob = null
                if (generation == installGeneration) installing = false
            }
            throw e
        } catch (t: Throwable) {
            val kind = (t as? UpdateFailureException)?.kind ?: UpdateFailureKind.INSTALL_FAILED
            xlog("update: install failed (${kind.name})")
            val openActivation = activation
            if (openActivation != null) runCatching { openActivation.rollback() }
            if (resumeAttempted && !launched) runCatching { relaunch?.clearSavedResume() }
            cleanupArchive(part)
            synchronized(stateLock) {
                if (generation == installGeneration) {
                    installing = false
                    installJob = null
                    manifest = manifestToInstall
                    if (!closed) {
                        _ui.value = UpdateUi(
                            state = UpdateState.ERROR,
                            version = manifestToInstall.version,
                            notes = manifestToInstall.notes,
                            notesEn = manifestToInstall.notesEn,
                            error = updateFailureMessage(kind),
                        )
                    }
                }
            }
        }
    }

    private fun scheduleShutdownAndExit() {
        val action: () -> Unit = {
            val shutdownOk = runCatching { shutdown() }.getOrDefault(false)
            if (!shutdownOk) xlog("desktop: updater shutdown returned false")
            runCatching { exitApp() }.onFailure { xlog("desktop: updater exit callback failed (${it::class.simpleName})") }
            Unit
        }
        try {
            exitDispatcher(action)
        } catch (t: Throwable) {
            xlog("desktop: updater exit dispatch failed (${t::class.simpleName ?: "error"})")
            action()
        }
    }

    private fun shouldAbortInstall(generation: Long): Boolean = synchronized(stateLock) {
        closed || generation != installGeneration || updaterJob.isCancelled
    }

    private fun cleanupArchive(part: Path) {
        runCatching {
            if (Files.exists(part, LinkOption.NOFOLLOW_LINKS) && UpdatePaths.isPlainRegularFile(part)) {
                Files.deleteIfExists(part)
            }
        }
    }

    private fun cleanupCacheInBackground() {
        runCatching {
            val dir = profileDir.resolve("updates")
            if (UpdatePaths.isPlainDirectory(dir)) {
                val children = Files.newDirectoryStream(dir).use { it.toList() }
                for (child in children) {
                    val name = child.fileName?.toString() ?: continue
                    if (name.endsWith(".part") && UpdatePaths.isPlainRegularFile(child)) {
                        runCatching { Files.deleteIfExists(child) }
                    }
                }
                val rollback = dir.resolve("rollback")
                if (UpdatePaths.isPlainDirectory(rollback)) activator.cleanupStaleBackups(rollback)
            }
        }
    }

    /**
     * Called by Main after `DesktopLauncherProtocol.confirmStarted()` succeeded after graph/window readiness.
     * Pending state is cleared only by that existing protocol; this merely reflects the successful start in the
     * update UI (new process after an update).
     */
    internal fun onLauncherConfirmed(outcome: ConfirmStartedOutcome) {
        if (!outcome.ok || !outcome.stateChanged || smoke) return
        synchronized(stateLock) {
            if (closed || installing || checkingInProgress) return
            _ui.update { it.copy(checkMessage = tr("Обновление установлено", "Update installed")) }
        }
    }

    internal fun capabilityState(): FeatureState {
        if (smoke) {
            return FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, devBuildMessage())
        }
        if (runtimeState.usable) return FeatureState.Ready("Ed25519")
        val message = when {
            runtimeState.invalidOverride -> updateFailureMessage(UpdateFailureKind.INVALID_FEED)
            runtimeState.devBuild -> devBuildMessage()
            else -> updateFailureMessage(UpdateFailureKind.CHECK_FAILED)
        }
        return FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, message)
    }

    private fun devBuildMessage(): String = tr(
        "Автоматические обновления недоступны в dev-сборке",
        "Automatic updates are unavailable in a dev build",
    )

    /** Idempotent non-blocking close: cancels scheduled/installing work and releases any active download. */
    override fun close() {
        synchronized(stateLock) {
            if (closed) return
            closed = true
            schedulerJob?.cancel()
            schedulerJob = null
            installJob?.cancel()
            installJob = null
            checkingInProgress = false
            _ui.update { it.copy(checking = false) }
        }
        updaterJob.cancel()
    }

    /** Closes and waits (bounded) for all updater coroutines to finish; used by DesktopGraph shutdown. */
    suspend fun closeAndJoin(timeoutMs: Long = 2_000L): Boolean {
        close()
        return try {
            withTimeoutOrNull(timeoutMs.coerceAtLeast(0L)) {
                updaterJob.cancelAndJoin()
                true
            } ?: false
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        const val STARTUP_DELAY_MS = 3_000L
        const val CHECK_EVERY_MS = 4L * 60L * 60L * 1000L
        const val FOREGROUND_GAP_MS = 600_000L
        const val MAX_MANIFEST_BYTES = 256 * 1024
        const val MAX_SIG_BYTES = 4 * 1024
        const val MAX_ARCHIVE_BYTES = 350L * 1024 * 1024
        const val MAX_UNPACKED_BYTES = 1024L * 1024 * 1024

        private fun resolveRuntime(
            smoke: Boolean,
            profileDir: Path,
            installedTarget: UpdateInstalledTarget?,
            autoDetectInstalled: Boolean,
            feedConfig: ResolvedUpdateFeed?,
            env: Map<String, String>,
            publicKeyHex: String,
        ): RuntimeState {
            if (smoke) {
                return RuntimeState(target = null, feed = null, invalidOverride = false, usable = false, devBuild = true)
            }
            val target = installedTarget ?: if (autoDetectInstalled) UpdateRuntime.detectInstalledTarget() else null
            val resolution = if (feedConfig != null) {
                UpdateFeedResolution.Resolved(feedConfig)
            } else {
                UpdateFeedResolver.resolve(profileDir, env, publicKeyHex = publicKeyHex)
            }
            return when (resolution) {
                is UpdateFeedResolution.InvalidOverride -> RuntimeState(
                    target = target,
                    feed = null,
                    invalidOverride = true,
                    usable = false,
                    devBuild = target == null,
                )
                is UpdateFeedResolution.Resolved -> {
                    val config = resolution.config
                    RuntimeState(
                        target = target,
                        feed = config,
                        invalidOverride = false,
                        usable = target != null || config.explicitOverride,
                        devBuild = target == null,
                    )
                }
            }
        }
    }
}
