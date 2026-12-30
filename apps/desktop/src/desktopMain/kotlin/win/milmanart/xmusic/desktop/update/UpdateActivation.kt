package win.milmanart.xmusic.desktop.update

import win.milmanart.xmusic.desktop.DesktopLauncherProtocol
import win.milmanart.xmusic.desktop.InstalledReleaseState
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** Transaction handle returned after a staged version was renamed and `current.json` was written as pending. */
internal class UpdateActivationHandle(
    val version: String,
    val previous: String,
    val state: InstalledReleaseState,
    val installedDir: Path,
    val promotedRootFiles: List<String>,
    private val commitAction: () -> Unit,
    private val rollbackAction: () -> Boolean,
) {
    private val lock = Any()
    private var settled = 0 // 0 open, 1 committed, 2 rolled back

    fun commit() {
        synchronized(lock) {
            if (settled != 0) return
            settled = 1
            runCatching { commitAction() }
        }
    }

    fun rollback(): Boolean {
        synchronized(lock) {
            if (settled == 1) return false
            if (settled == 2) return true
            settled = 2
            return runCatching { rollbackAction() }.getOrDefault(false)
        }
    }
}

/**
 * Staged update activation per `packaging/windows/README.md`:
 * 1. clean owned `versions/.<version>.tmp`, extract into it, validate the app layout;
 * 2. atomically rename it to `versions/<version>`;
 * 3. promote optional root `xMusic.exe`, `xmusic.ico`, `Uninstall xMusic.exe` with backups and rollback; identical
 *    files are left untouched (never replace the running launcher blindly);
 * 4. atomically write `current.json` (`version=new, previous=old non-pending, pending=true, tries=0, started_at=0`,
 *    preserving `rolledBackFrom`). Any failure rolls back promotions + removes the new version and leaves the
 *    previous `current.json` active. The returned handle can roll back after a failed process launch or commit
 *    once the new process was started.
 */
internal class UpdateActivator(
    private val defaultBackupRoot: Path? = null,
) {
    private data class Promotion(
        val name: String,
        val target: Path,
        val existed: Boolean,
        val backup: Path?,
        val changed: Boolean,
    )

    fun activate(
        target: UpdateInstalledTarget,
        manifest: UpdateManifest,
        archive: Path,
        backupRoot: Path? = defaultBackupRoot,
    ): UpdateActivationHandle {
        val root = target.root.toAbsolutePath().normalize()
        if (!runCatching { Files.isDirectory(root) }.getOrDefault(false)) {
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        val version = manifest.version
        if (!DesktopLauncherProtocol.isSafeVersionName(version)) {
            throw UpdateFailureException(UpdateFailureKind.BAD_VERSION)
        }
        val versionsDir = root.resolve("versions")
        if (Files.exists(versionsDir, LinkOption.NOFOLLOW_LINKS)) {
            if (!UpdatePaths.isPlainDirectory(versionsDir)) {
                throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
            }
        } else if (!UpdatePaths.ensurePlainDirectory(versionsDir)) {
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        val finalDir = versionsDir.resolve(version)
        val stageDir = versionsDir.resolve(".$version.tmp")
        if (Files.exists(finalDir, LinkOption.NOFOLLOW_LINKS)) {
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        if (Files.exists(stageDir, LinkOption.NOFOLLOW_LINKS)) {
            if (!UpdatePaths.isPlainDirectory(stageDir) || !UpdatePaths.deletePlainTree(stageDir)) {
                throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
            }
        }
        val currentPath = root.resolve(DesktopLauncherProtocol.CURRENT_FILE_NAME)
        if (Files.exists(currentPath, LinkOption.NOFOLLOW_LINKS) && !UpdatePaths.isPlainRegularFile(currentPath)) {
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        val oldCurrentBytes: ByteArray? = if (Files.exists(currentPath, LinkOption.NOFOLLOW_LINKS)) {
            UpdatePaths.readBoundedRegularFile(currentPath, DesktopLauncherProtocol.MAX_CURRENT_JSON_BYTES)
                ?: throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        } else {
            null
        }
        val oldState: InstalledReleaseState? = oldCurrentBytes?.let {
            DesktopLauncherProtocol.parseCurrentJson(String(it, Charsets.UTF_8)).first
        }

        try {
            Files.createDirectory(stageDir)
        } catch (_: Throwable) {
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        if (!UpdatePaths.isPlainDirectory(stageDir)) {
            runCatching { UpdatePaths.deletePlainTree(stageDir) }
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
        try {
            SafeZipExtractor.extract(archive, stageDir)
        } catch (t: Throwable) {
            runCatching { UpdatePaths.deletePlainTree(stageDir) }
            if (t is UpdateFailureException) throw t
            throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
        }
        try {
            Files.move(stageDir, finalDir, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Throwable) {
            runCatching { UpdatePaths.deletePlainTree(stageDir) }
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }

        val promotions = ArrayList<Promotion>()
        var backupDir: Path? = null
        val nonce = System.nanoTime()
        val promotedNames = ArrayList<String>()

        fun restorePromotions(): Boolean {
            var allOk = true
            for (promotion in promotions.asReversed()) {
                if (!promotion.changed) continue
                if (promotion.existed && promotion.backup != null) {
                    val temp = root.resolve(".${promotion.name}.$nonce.rollback.tmp")
                    val restored = UpdatePaths.copyFileAtomic(promotion.backup, promotion.target, temp)
                    if (!restored) allOk = false
                } else if (!promotion.existed) {
                    val deleted = runCatching {
                        if (Files.exists(promotion.target, LinkOption.NOFOLLOW_LINKS)) {
                            if (!UpdatePaths.isPlainRegularFile(promotion.target)) return@runCatching false
                            Files.deleteIfExists(promotion.target)
                        }
                        true
                    }.getOrDefault(false)
                    if (!deleted) allOk = false
                }
            }
            return allOk
        }

        fun cleanupBackup() {
            val dir = backupDir ?: return
            runCatching { UpdatePaths.deletePlainTree(dir) }
        }

        try {
            for (name in UPDATE_OPTIONAL_ROOT_FILES) {
                val source = finalDir.resolve(name)
                if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) continue
                if (!UpdatePaths.isPlainRegularFile(source)) {
                    throw UpdateFailureException(UpdateFailureKind.LAYOUT_INVALID)
                }
                val targetPath = root.resolve(name)
                val existed = Files.exists(targetPath, LinkOption.NOFOLLOW_LINKS)
                if (existed && !UpdatePaths.isPlainRegularFile(targetPath)) {
                    throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
                }
                if (existed) {
                    val oldHash = runCatching { UpdatePaths.sha256(targetPath) }.getOrNull()
                    val newHash = runCatching { UpdatePaths.sha256(source) }.getOrNull()
                    if (oldHash != null && oldHash == newHash) {
                        promotions.add(Promotion(name, targetPath, existed = true, backup = null, changed = false))
                        continue
                    }
                }
                if (backupDir == null) {
                    val baseRoot = backupRoot ?: throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
                    val base = baseRoot.toAbsolutePath().normalize()
                    if (!UpdatePaths.ensurePlainDirectory(base)) {
                        throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
                    }
                    var candidate = base.resolve("activate-$version-$nonce")
                    var suffix = 0
                    while (Files.exists(candidate, LinkOption.NOFOLLOW_LINKS)) {
                        suffix++
                        candidate = base.resolve("activate-$version-$nonce-$suffix")
                    }
                    if (!UpdatePaths.ensurePlainDirectory(candidate)) {
                        throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
                    }
                    backupDir = candidate
                }
                var backupPath: Path? = null
                if (existed) {
                    val backup = backupDir!!.resolve(name)
                    try {
                        Files.copy(targetPath, backup, StandardCopyOption.COPY_ATTRIBUTES)
                    } catch (_: Throwable) {
                        throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
                    }
                    if (!UpdatePaths.isPlainRegularFile(backup)) {
                        throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
                    }
                    backupPath = backup
                }
                val temp = root.resolve(".$name.$nonce.new.tmp")
                if (!UpdatePaths.copyFileAtomic(source, targetPath, temp)) {
                    throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
                }
                promotions.add(Promotion(name, targetPath, existed, backupPath, changed = true))
                promotedNames.add(name)
            }

            val oldNonPending = when {
                oldState != null && !oldState.pending &&
                    oldState.version.isNotEmpty() && oldState.version != version -> oldState.version
                oldState != null && oldState.pending &&
                    oldState.previous.isNotEmpty() && oldState.previous != version -> oldState.previous
                else -> target.runningVersion
            }
            val previous = oldNonPending.takeIf {
                it.isNotEmpty() && it != version && DesktopLauncherProtocol.isSafeVersionName(it)
            } ?: ""
            val rolledBackFrom = oldState?.rolledBackFrom?.takeIf {
                it.isNotEmpty() && DesktopLauncherProtocol.isSafeVersionName(it)
            } ?: ""
            val newState = InstalledReleaseState(
                version = version,
                previous = previous,
                pending = true,
                tries = 0,
                startedAt = 0L,
                rolledBackFrom = rolledBackFrom,
            )
            val currentBytes = DesktopLauncherProtocol.serializeCurrentJson(newState).toByteArray(Charsets.UTF_8)
            if (!UpdatePaths.writeBytesAtomic(
                    root,
                    DesktopLauncherProtocol.CURRENT_FILE_NAME,
                    DesktopLauncherProtocol.CURRENT_TMP_NAME,
                    currentBytes,
                )
            ) {
                throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
            }
            val capturedBackupDir = backupDir
            val handle = UpdateActivationHandle(
                version = version,
                previous = previous,
                state = newState,
                installedDir = finalDir,
                promotedRootFiles = promotedNames.toList(),
                commitAction = {
                    if (capturedBackupDir != null) {
                        UpdatePaths.deletePlainTree(capturedBackupDir)
                    }
                },
                rollbackAction = {
                    var ok = true
                    if (oldCurrentBytes != null) {
                        if (!UpdatePaths.writeBytesAtomic(
                                root,
                                DesktopLauncherProtocol.CURRENT_FILE_NAME,
                                DesktopLauncherProtocol.CURRENT_TMP_NAME,
                                oldCurrentBytes,
                            )
                        ) {
                            ok = false
                        }
                    } else {
                        val deleted = runCatching {
                            if (Files.exists(currentPath, LinkOption.NOFOLLOW_LINKS)) {
                                if (!UpdatePaths.isPlainRegularFile(currentPath)) return@runCatching false
                                Files.deleteIfExists(currentPath)
                            }
                            true
                        }.getOrDefault(false)
                        if (!deleted) ok = false
                    }
                    if (!restorePromotions()) ok = false
                    if (!UpdatePaths.deletePlainTree(finalDir)) ok = false
                    cleanupBackup()
                    ok
                },
            )
            return handle
        } catch (t: Throwable) {
            restorePromotions()
            cleanupBackup()
            runCatching { UpdatePaths.deletePlainTree(finalDir) }
            if (t is UpdateFailureException) throw t
            throw UpdateFailureException(UpdateFailureKind.INSTALL_FAILED)
        }
    }

    fun cleanupStaleBackups(backupRoot: Path) {
        val base = backupRoot.toAbsolutePath().normalize()
        if (!UpdatePaths.isPlainDirectory(base)) return
        val children = runCatching { Files.newDirectoryStream(base).use { it.toList() } }.getOrNull() ?: return
        for (child in children) {
            val name = child.fileName?.toString() ?: continue
            if (!name.startsWith("activate-")) continue
            if (UpdatePaths.isPlainDirectory(child)) {
                runCatching { UpdatePaths.deletePlainTree(child) }
            }
        }
    }
}
