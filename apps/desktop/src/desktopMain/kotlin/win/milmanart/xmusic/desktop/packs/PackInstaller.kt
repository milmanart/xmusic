package win.milmanart.xmusic.desktop.packs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import win.milmanart.xmusic.ml.Sha256
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** Source of verified-after-download pack file bytes. No source is opened without explicit consent. */
interface PackContentSource {
    /** Complete list of file paths the source would provide. Checked before any write. */
    fun listEntries(): List<String>

    /** Opens one declared path; caller enforces size and SHA-256 while streaming. */
    fun open(path: String): InputStream
}

class MapPackContentSource(private val files: Map<String, ByteArray>) : PackContentSource {
    override fun listEntries(): List<String> = files.keys.toList()

    override fun open(path: String): InputStream {
        val bytes = files[path] ?: throw IOException("source has no entry '$path'")
        return ByteArrayInputStream(bytes)
    }
}

/** Directory-backed source used by tests and local staging fixtures; rejects links/reparse points. */
class DirectoryPackContentSource(directory: Path) : PackContentSource {
    private val root: Path = directory.toAbsolutePath().normalize()

    override fun listEntries(): List<String> {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw IOException("source directory is missing")
        if (PackFiles.isLinkOrReparsePoint(root)) throw IOException("source directory is a link or reparse point")
        val out = ArrayList<String>()
        Files.walk(root).use { stream ->
            val paths = stream.sorted().toList()
            for (path in paths) {
                if (path == root) continue
                if (PackFiles.isLinkOrReparsePoint(path)) {
                    throw IOException("source contains a symlink/reparse point: ${root.relativize(path)}")
                }
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("source contains a non-regular file")
                val relative = root.relativize(path).toString().replace('\\', '/')
                val check = PackPathRules.validateRelative(relative)
                if (!check.ok) throw IOException("unsafe source path: ${check.message}")
                out.add(relative)
            }
        }
        return out
    }

    override fun open(path: String): InputStream {
        val check = PackPathRules.validateRelative(path)
        if (!check.ok) throw IOException(check.message)
        val resolved = root.resolve(path).normalize()
        if (!resolved.startsWith(root)) throw IOException("source path escapes root")
        if (PackFiles.hasReparsePointUnder(root, resolved)) throw IOException("source path contains a link/reparse point")
        if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) throw IOException("source entry '$path' is missing")
        return Files.newInputStream(resolved, StandardOpenOption.READ)
    }
}

data class PackValidationResult(
    val ok: Boolean,
    val code: PackFailureCode = PackFailureCode.PROBE_FAILED,
    val message: String = "",
)

/** Isolated candidate validation hook (data-only descriptor check or external probe worker). */
interface PackPostInstallValidator {
    suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult
}

class DefaultDataPackValidator : PackPostInstallValidator {
    override suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult {
        val entry = stagedRoot.resolve(manifest.entrypoint).normalize()
        if (!entry.startsWith(stagedRoot.normalize())) {
            return PackValidationResult(false, PackFailureCode.UNSAFE_PATH, "entrypoint escapes staging root")
        }
        if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) || PackFiles.isLinkOrReparsePoint(entry)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "entrypoint '${manifest.entrypoint}' is missing")
        }
        return PackValidationResult(true)
    }
}

/** Deterministic fault injection points used to exercise rollback/disk-full/cancellation paths. */
interface PackFaultInjector {
    fun beforeWriteFile(path: String) {}
    fun afterWriteFile(path: String) {}
    fun beforeValidation() {}
    fun beforeReceiptWrite() {}
    fun beforePublish() {}
    fun beforeActivation() {}
    fun onCancellationCheck() {}
}

object NoPackFaults : PackFaultInjector

class PackInjectedFailure(val code: PackFailureCode, message: String) : Exception(message)

/** Cross-process (file lock) + in-process transaction lock keyed by every pack in a dependency set. */
class PackTransactionLock(root: Path) {
    private val locksDir: Path = root.toAbsolutePath().normalize().resolve(".locks")
    private val processLocks = ConcurrentHashMap<String, ReentrantLock>()

    suspend fun <T> withExclusiveLocks(ids: Collection<String>, block: suspend () -> T): T? {
        val sorted = ids.distinct().sorted()
        if (sorted.isEmpty()) return null
        if (sorted.any { !PackPathRules.validatePackId(it).ok }) return null
        val heldProcess = ArrayList<ReentrantLock>()
        val channels = ArrayList<FileChannel>()
        val fileLocks = ArrayList<FileLock>()
        try {
            Files.createDirectories(locksDir)
            if (PackFiles.isLinkOrReparsePoint(locksDir)) return null
            for (id in sorted) {
                val processLock = processLocks.computeIfAbsent(id) { ReentrantLock() }
                if (!processLock.tryLock()) return null
                heldProcess.add(processLock)
                val channel = try {
                    FileChannel.open(locksDir.resolve(lockFileName(id)), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                } catch (_: IOException) {
                    return null
                }
                channels.add(channel)
                val fileLock = try {
                    channel.tryLock()
                } catch (_: OverlappingFileLockException) {
                    null
                } catch (_: IOException) {
                    null
                }
                if (fileLock == null) return null
                fileLocks.add(fileLock)
            }
            return block()
        } finally {
            for (lock in fileLocks) runCatching { lock.release() }
            for (channel in channels) runCatching { channel.close() }
            for (i in heldProcess.indices.reversed()) runCatching { heldProcess[i].unlock() }
        }
    }

    private fun lockFileName(id: String): String = "pack-" + Sha256.hex(id.toByteArray(StandardCharsets.UTF_8)) + ".lock"
}

class PackLease internal constructor(
    val packId: String,
    private val onRelease: () -> Unit,
) : AutoCloseable {
    private var closed = false

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
        }
        onRelease()
    }
}

data class PackConsentOffer(
    val packId: String,
    val version: String,
    val role: PackRole,
    val downloadBytes: Long,
    val expandedBytes: Long,
    val fileCount: Int,
    val dependencies: List<String>,
    val sources: List<PackSource>,
    val consentFingerprint: String,
)

data class PackInstallProgress(
    val phase: String,
    val fileName: String?,
    val bytesDone: Long,
    val bytesTotal: Long,
)

sealed interface PackInstallResult {
    data class Installed(
        val packId: String,
        val version: String,
        val manifestSha256: String,
        val expandedBytes: Long,
        val selectionPersisted: Boolean,
    ) : PackInstallResult

    data class NeedsConsent(val offer: PackConsentOffer) : PackInstallResult

    data class Rejected(val code: PackFailureCode, val message: String) : PackInstallResult
}

sealed interface PackUninstallResult {
    data class Removed(val packId: String, val removedVersions: List<String>) : PackUninstallResult
    data class ScheduledCleanup(val packId: String, val pendingVersions: List<String>) : PackUninstallResult
    data class Rejected(val code: PackFailureCode, val message: String) : PackUninstallResult
}

sealed interface PackEnableResult {
    data class Enabled(val packId: String, val version: String) : PackEnableResult
    data class Rejected(val code: PackFailureCode, val message: String) : PackEnableResult
}

sealed interface PackRollbackResult {
    data class Activated(val packId: String, val version: String) : PackRollbackResult
    data class Rejected(val code: PackFailureCode, val message: String) : PackRollbackResult
}

sealed interface PackResolveResult {
    data class Ready(
        val packId: String,
        val version: String,
        val manifestSha256: String,
        val role: PackRole,
        val releaseSequence: Long,
        val entrypoint: String,
        val expandedBytes: Long,
        val consentFingerprint: String,
    ) : PackResolveResult

    data class Unavailable(
        val code: PackFailureCode,
        val health: PackHealth,
        val message: String,
    ) : PackResolveResult
}

data class PackRevalidateRecord(
    val packId: String,
    val activeVersion: String?,
    val previousVersion: String?,
    val health: PackHealth,
    val remediation: PackRemediation,
    val message: String,
    val fellBackTo: String? = null,
)

data class PackCompatibilityDisable(
    val packId: String,
    val version: String,
    val code: PackFailureCode,
    val message: String,
    val switchedToVersion: String? = null,
    val disabled: Boolean = false,
)

data class PackRecoveryReport(
    val cleanedStaging: List<String> = emptyList(),
    val removedOrphanVersions: List<String> = emptyList(),
    val completedCleanups: List<String> = emptyList(),
    val errors: List<String> = emptyList(),
)

data class PackInstalledRecord(
    val packId: String,
    val version: String,
    val manifest: PackManifest?,
    val active: Boolean,
    val previous: Boolean,
    val enabled: Boolean,
    val tombstoned: Boolean,
    val pendingCleanup: Boolean,
    val health: PackHealth,
    val remediation: PackRemediation,
    val message: String,
    val downloadBytes: Long,
    val expandedBytes: Long,
    val consentFingerprint: String?,
)

/**
 * Per-user pack transaction owner.
 *
 * Layout under [root]:
 *  - `<packId>/<version>/` immutable verified payload (+ `.xmusic-pack-owner.json`)
 *  - `<packId>/receipts/<version>.json` durable receipt + exact signed release
 *  - `<packId>/activation.json` atomic active/previous/tombstone receipt
 *  - `.tmp/stage-*.tmp/` same-volume staging with an ownership marker
 *  - `.locks/` cross-process transaction locks
 *
 * Selection lives in a separate [PackSelectionStore] and is never embedded in activation receipts.
 */
class PackInstaller(
    root: Path,
    private val catalog: VerifiedPackCatalog,
    private val selectionStore: PackSelectionStore? = null,
    private val faults: PackFaultInjector = NoPackFaults,
    private val validator: PackPostInstallValidator = DefaultDataPackValidator(),
    private val nowProvider: () -> Long = { System.currentTimeMillis() },
) {
    private val normalizedRoot: Path = root.toAbsolutePath().normalize()
    private val txLock = PackTransactionLock(normalizedRoot)
    private val stateLock = Any()
    private val leases = HashMap<String, Int>()
    private val externalSelections = HashMap<String, MutableSet<String>>()

    val initialRecovery: PackRecoveryReport

    init {
        initialRecovery = synchronized(stateLock) { recoverLocked() }
    }

    private data class VersionVerification(
        val health: PackHealth,
        val message: String,
        val manifest: PackManifest? = null,
        val receipt: PackReceipt? = null,
    )

    // ---------------------------------------------------------------------------------------------
    // Installation transaction
    // ---------------------------------------------------------------------------------------------

    suspend fun install(
        release: SignedPackRelease,
        env: PackEnvironment,
        consent: Boolean,
        confirmTombstone: Boolean = false,
        source: PackContentSource? = null,
        onProgress: (PackInstallProgress) -> Unit = {},
    ): PackInstallResult {
        val admission = catalog.verifyRelease(release, env.nowEpochMs, allowRotatedKey = false)
        if (admission is PackAdmissionResult.Rejected) {
            return PackInstallResult.Rejected(admission.code, admission.message)
        }
        val accepted = admission as PackAdmissionResult.Accepted
        val manifest = accepted.manifest
        val compat = manifest.checkCompatibility(env)
        if (!compat.compatible) {
            val issue = compat.issues.first()
            return PackInstallResult.Rejected(issue.code, issue.message)
        }
        if (manifest.files.size > catalog.limits.maxFiles) {
            return PackInstallResult.Rejected(PackFailureCode.LIMIT_EXCEEDED, "pack declares too many files")
        }
        if (manifest.expandedSizeBytes > catalog.limits.maxExpandedBytes) {
            return PackInstallResult.Rejected(PackFailureCode.LIMIT_EXCEEDED, "pack expanded size exceeds limit")
        }
        if (manifest.downloadSizeBytes > catalog.limits.maxDownloadBytes) {
            return PackInstallResult.Rejected(PackFailureCode.LIMIT_EXCEEDED, "pack download size exceeds limit")
        }
        val offer = PackConsentOffer(
            packId = manifest.id,
            version = manifest.version,
            role = manifest.role,
            downloadBytes = manifest.downloadSizeBytes,
            expandedBytes = manifest.expandedSizeBytes,
            fileCount = manifest.files.size,
            dependencies = manifest.dependencies.map { "${it.id}:${it.range.describe()}" },
            sources = manifest.sources,
            consentFingerprint = manifest.consentFingerprint(),
        )
        if (!consent) return PackInstallResult.NeedsConsent(offer)
        if (source == null) {
            return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "no consented content source was provided")
        }

        val lockIds = dependencyLockSet(manifest)
        val result = txLock.withExclusiveLocks(lockIds) {
            installLocked(accepted, release, manifest, env, offer, confirmTombstone, source, onProgress)
        }
        return result ?: PackInstallResult.Rejected(
            PackFailureCode.LOCKED,
            "pack transaction already in progress for ${lockIds.sorted().joinToString(",")}",
        )
    }

    private fun dependencyLockSet(manifest: PackManifest): Set<String> {
        val ids = LinkedHashSet<String>()
        val queue = ArrayDeque<String>()
        queue.add(manifest.id)
        ids.add(manifest.id)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val deps = if (id == manifest.id) manifest.requiredDependencies() else {
                catalog.versions(id).flatMap { it.requiredDependencies() }.distinctBy { it.id }
            }
            for (dep in deps) {
                if (ids.add(dep.id)) queue.add(dep.id)
            }
        }
        return ids
    }

    private suspend fun installLocked(
        accepted: PackAdmissionResult.Accepted,
        release: SignedPackRelease,
        manifest: PackManifest,
        env: PackEnvironment,
        offer: PackConsentOffer,
        confirmTombstone: Boolean,
        source: PackContentSource,
        onProgress: (PackInstallProgress) -> Unit,
    ): PackInstallResult {
        val id = manifest.id
        val version = manifest.version
        val corruptActivation = synchronized(stateLock) {
            activationFileExists(id) && readActivation(id) == null
        }
        if (corruptActivation) {
            return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt for '$id' is corrupt")
        }
        val activation = synchronized(stateLock) { readActivation(id) }
        val tombstoned = (activation?.tombstoned == true) ||
            (selectionStore?.choice(id)?.tombstoned == true)
        if (tombstoned && !confirmTombstone) {
            return PackInstallResult.Rejected(PackFailureCode.TOMBSTONED, "pack '$id' is tombstoned; explicit reinstall confirmation is required")
        }

        // Required dependencies must already be active and compatible.
        for (dep in manifest.requiredDependencies()) {
            val depActivation = synchronized(stateLock) { readActivation(dep.id) }
                ?: return PackInstallResult.Rejected(PackFailureCode.MISSING_DEPENDENCY, "required dependency '${dep.id}' is not installed")
            val depVersion = depActivation.activeVersion
            if (depActivation.disabled || depActivation.tombstoned || depVersion == null) {
                return PackInstallResult.Rejected(PackFailureCode.MISSING_DEPENDENCY, "required dependency '${dep.id}' is not active")
            }
            if (!dep.range.contains(depVersion)) {
                return PackInstallResult.Rejected(
                    PackFailureCode.INCOMPATIBLE_DEPENDENCY,
                    "dependency '${dep.id}' version '$depVersion' is outside ${dep.range.describe()}",
                )
            }
            val depVerify = verifyVersionLocked(dep.id, depVersion, env)
            if (depVerify.health != PackHealth.READY) {
                return PackInstallResult.Rejected(
                    PackFailureCode.INCOMPATIBLE_DEPENDENCY,
                    "dependency '${dep.id}@$depVersion' is not ready: ${depVerify.message}",
                )
            }
        }

        val vdir = versionDir(id, version)
        if (Files.exists(vdir, LinkOption.NOFOLLOW_LINKS)) {
            val existing = verifyVersionLocked(id, version, env)
            val existingReceipt = existing.receipt
            if (existing.health != PackHealth.READY || existingReceipt == null) {
                return PackInstallResult.Rejected(
                    PackFailureCode.CONFLICTING_IDENTITY,
                    "existing version directory for $id@$version is not a valid install: ${existing.message}",
                )
            }
            if (existingReceipt.manifestSha256 != accepted.manifestSha256) {
                return PackInstallResult.Rejected(PackFailureCode.CONFLICTING_IDENTITY, "existing $id@$version has a different manifest")
            }
            val updated = synchronized(stateLock) {
                val current = readActivation(id) ?: PackActivation(packId = id)
                val next = nextActivationForInstall(current, manifest, accepted.manifestSha256, existingReceipt, env)
                if (!writeActivation(next)) null else next
            }
            if (updated == null) return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot publish activation receipt")
            val persisted = persistSelection(manifest, env)
            return PackInstallResult.Installed(id, version, accepted.manifestSha256, manifest.expandedSizeBytes, persisted)
        }

        // Source enumeration is bounded and must match the manifest exactly before staging.
        val sourceEntries = try {
            source.listEntries()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return PackInstallResult.Rejected(mapFailure(t), "cannot enumerate pack source: ${t.message ?: t::class.simpleName}")
        }
        if (sourceEntries.size > catalog.limits.maxFiles) {
            return PackInstallResult.Rejected(PackFailureCode.LIMIT_EXCEEDED, "source provides too many files")
        }
        if (sourceEntries.size != sourceEntries.toSet().size) {
            return PackInstallResult.Rejected(PackFailureCode.DUPLICATE_PATH, "source enumerates duplicate paths")
        }
        val expected = manifest.files.map { it.path }.toSet()
        val provided = sourceEntries.toSet()
        if (provided != expected) {
            val extra = provided - expected
            if (extra.isNotEmpty()) {
                return PackInstallResult.Rejected(PackFailureCode.UNLISTED_FILE, "source contains unlisted file '${extra.sorted().first()}'")
            }
            val missing = expected - provided
            return PackInstallResult.Rejected(PackFailureCode.MISSING_FILE, "source is missing file '${missing.sorted().first()}'")
        }

        // Staging root checks.
        try {
            Files.createDirectories(normalizedRoot)
        } catch (t: Throwable) {
            return PackInstallResult.Rejected(mapFailure(t), "cannot create pack root")
        }
        if (PackFiles.isLinkOrReparsePoint(normalizedRoot)) {
            return PackInstallResult.Rejected(PackFailureCode.UNSAFE_PATH, "pack root is a symlink or reparse point")
        }
        val tmpRoot = normalizedRoot.resolve(".tmp")
        try {
            Files.createDirectories(tmpRoot)
        } catch (t: Throwable) {
            return PackInstallResult.Rejected(mapFailure(t), "cannot create staging root")
        }
        if (!Files.isDirectory(tmpRoot, LinkOption.NOFOLLOW_LINKS) || PackFiles.isLinkOrReparsePoint(tmpRoot)) {
            return PackInstallResult.Rejected(PackFailureCode.UNSAFE_PATH, "staging root is not a safe directory")
        }
        val txId = UUID.randomUUID().toString()
        var staging: Path? = tmpRoot.resolve("stage-$txId.tmp")
        var publishedNew: Path? = null
        var receiptPathWritten: Path? = null
        try {
            Files.createDirectory(staging!!)
            writeStagingMarker(staging!!, id, version, accepted.manifestSha256, txId)
            val totalBytes = manifest.expandedSizeBytes
            var totalExpanded = 0L
            var totalRead = 0L
            for (file in manifest.files) {
                currentCoroutineContext().ensureActive()
                faults.onCancellationCheck()
                faults.beforeWriteFile(file.path)
                val target = safeChild(staging!!, file.path)
                    ?: return PackInstallResult.Rejected(PackFailureCode.UNSAFE_PATH, "unsafe target path '${file.path}'")
                ensureSafeParents(staging!!, target.parent)
                val digest = Sha256()
                var fileBytes = 0L
                val input = try {
                    source.open(file.path)
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    return PackInstallResult.Rejected(mapFailure(t), "cannot open source file '${file.path}'")
                }
                input.use { ins ->
                    Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { out ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            faults.onCancellationCheck()
                            val n = ins.read(buffer)
                            if (n < 0) break
                            if (n == 0) continue
                            if (n > buffer.size) {
                                return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "source returned an oversized chunk")
                            }
                            val nextFile = fileBytes + n
                            val nextTotal = totalExpanded + n
                            val nextRead = totalRead + n
                            if (nextFile > file.sizeBytes || fileBytes > Long.MAX_VALUE - n) {
                                return PackInstallResult.Rejected(PackFailureCode.SIZE_MISMATCH, "file '${file.path}' exceeds declared size")
                            }
                            if (nextTotal > manifest.expandedSizeBytes || totalExpanded > Long.MAX_VALUE - n) {
                                return PackInstallResult.Rejected(PackFailureCode.SIZE_MISMATCH, "expanded bytes exceed declared size")
                            }
                            if (nextRead > manifest.downloadSizeBytes || totalRead > Long.MAX_VALUE - n) {
                                return PackInstallResult.Rejected(PackFailureCode.SIZE_MISMATCH, "download bytes exceed declared size")
                            }
                            out.write(buffer, 0, n)
                            digest.update(buffer, 0, n)
                            fileBytes = nextFile
                            totalExpanded = nextTotal
                            totalRead = nextRead
                            onProgress(PackInstallProgress("write", file.path, totalRead, manifest.downloadSizeBytes))
                            faults.onCancellationCheck()
                        }
                    }
                }
                if (fileBytes != file.sizeBytes) {
                    return PackInstallResult.Rejected(PackFailureCode.SIZE_MISMATCH, "file '${file.path}' size $fileBytes does not match ${file.sizeBytes}")
                }
                val actual = digest.digestHex()
                if (!Sha256.constantTimeEqualsHex(actual, file.sha256)) {
                    return PackInstallResult.Rejected(PackFailureCode.HASH_MISMATCH, "SHA-256 mismatch for '${file.path}'")
                }
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || PackFiles.isLinkOrReparsePoint(target)) {
                    return PackInstallResult.Rejected(PackFailureCode.UNSAFE_PATH, "staged file '${file.path}' is not a safe regular file")
                }
                if (Files.size(target) != file.sizeBytes) {
                    return PackInstallResult.Rejected(PackFailureCode.SIZE_MISMATCH, "staged file '${file.path}' changed size")
                }
                faults.afterWriteFile(file.path)
            }
            if (totalExpanded != totalBytes) {
                return PackInstallResult.Rejected(PackFailureCode.SIZE_MISMATCH, "expanded bytes $totalExpanded do not match declared $totalBytes")
            }
            faults.beforeValidation()
            val validation = try {
                validator.validate(manifest, staging!!)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                PackValidationResult(false, mapFailure(t), "validator failed: ${t.message ?: t::class.simpleName}")
            }
            if (!validation.ok) {
                return PackInstallResult.Rejected(validation.code, validation.message)
            }

            val consentFingerprint = manifest.consentFingerprint()
            val receipt = PackReceipt(
                packId = id,
                version = version,
                manifestSha256 = accepted.manifestSha256,
                releaseSequence = manifest.releaseSequence,
                entrypoint = manifest.entrypoint,
                downloadSizeBytes = manifest.downloadSizeBytes,
                expandedSizeBytes = manifest.expandedSizeBytes,
                consentFingerprint = consentFingerprint,
                files = manifest.files.map { PackReceiptFile(it.path, it.sizeBytes, it.sha256) },
                release = release,
            )

            // Write the durable receipt before publishing the directory so an interrupted publish leaves
            // enough metadata for recovery to remove only owned files.
            faults.beforeReceiptWrite()
            val receiptTarget = receiptPath(id, version)
            if (PackFiles.hasReparsePointUnder(normalizedRoot, receiptTarget)) {
                return PackInstallResult.Rejected(PackFailureCode.UNSAFE_PATH, "receipt path contains a link/reparse point")
            }
            if (!PackFiles.writeAtomic(receiptTarget, PackReceiptCodec.encode(receipt))) {
                return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot write install receipt")
            }
            receiptPathWritten = receiptTarget
            faults.beforePublish()
            writeOwnerMarker(staging!!, id, version, accepted.manifestSha256, txId)
            // The staging marker identifies interrupted staging under .tmp; it must not be published
            // into the immutable version directory (which verifies the exact manifest file set).
            Files.deleteIfExists(staging!!.resolve(PackFiles.STAGING_MARKER))
            val packDir = packDir(id)
            if (PackFiles.isLinkOrReparsePoint(packDir)) {
                return PackInstallResult.Rejected(PackFailureCode.UNSAFE_PATH, "pack directory contains a link/reparse point")
            }
            Files.createDirectories(packDir)
            if (PackFiles.isLinkOrReparsePoint(packDir)) {
                return PackInstallResult.Rejected(PackFailureCode.UNSAFE_PATH, "pack directory contains a link/reparse point")
            }
            try {
                Files.move(staging!!, vdir, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(staging!!, vdir)
            }
            staging = null
            publishedNew = vdir
            faults.beforeActivation()
            val next = synchronized(stateLock) {
                val current = readActivation(id) ?: PackActivation(packId = id)
                val updated = nextActivationForInstall(current, manifest, accepted.manifestSha256, receipt, env)
                if (!writeActivation(updated)) null else updated
            }
            if (next == null) {
                return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot atomically publish activation receipt")
            }
            publishedNew = null
            receiptPathWritten = null
            val persisted = persistSelection(manifest, env)
            return PackInstallResult.Installed(id, version, accepted.manifestSha256, manifest.expandedSizeBytes, persisted)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return PackInstallResult.Rejected(mapFailure(t), "install of $id@$version failed: ${t.message ?: t::class.simpleName}")
        } finally {
            staging?.let { PackFiles.deleteTree(it) }
            receiptPathWritten?.let { runCatching { Files.deleteIfExists(it) } }
            if (publishedNew != null) {
                PackFiles.deleteTree(publishedNew!!)
            }
        }
    }

    private fun nextActivationForInstall(
        current: PackActivation,
        manifest: PackManifest,
        manifestSha256: String,
        receipt: PackReceipt,
        env: PackEnvironment,
    ): PackActivation {
        val active = current.activeVersion
        val previous: String?
        val previousSha: String?
        if (active != null && active != manifest.version) {
            previous = active
            previousSha = current.activeManifestSha256 ?: readReceipt(current.packId, active)?.manifestSha256
        } else if (active == manifest.version) {
            previous = current.previousVersion
            previousSha = current.previousManifestSha256
        } else {
            previous = current.previousVersion
            previousSha = current.previousManifestSha256
        }
        val cleanup = current.cleanupVersions.filter { it != manifest.version }
        return current.copy(
            activeVersion = manifest.version,
            previousVersion = previous,
            activeManifestSha256 = manifestSha256,
            previousManifestSha256 = previousSha,
            disabled = false,
            tombstoned = false,
            pendingCleanup = current.pendingCleanup && cleanup.isNotEmpty(),
            cleanupVersions = cleanup,
            updatedEpochMs = env.nowEpochMs,
        )
    }

    private fun persistSelection(manifest: PackManifest, env: PackEnvironment): Boolean {
        val store = selectionStore ?: return false
        return store.save(
            PackChoice(
                packId = manifest.id,
                selectedVersion = manifest.version,
                consentFingerprint = manifest.consentFingerprint(),
                enabled = true,
                tombstoned = false,
                consentedAtEpochMs = env.nowEpochMs,
            )
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Leases, disable/enable, uninstall, cleanup
    // ---------------------------------------------------------------------------------------------

    fun acquireLease(packId: String): PackLease {
        synchronized(stateLock) {
            leases[packId] = (leases[packId] ?: 0) + 1
        }
        return PackLease(packId) { releaseLease(packId) }
    }

    fun activeLeaseCount(packId: String): Int = synchronized(stateLock) { leases[packId] ?: 0 }

    private fun releaseLease(packId: String) {
        val cleanup = synchronized(stateLock) {
            val count = leases[packId] ?: 0
            if (count <= 1) leases.remove(packId) else leases[packId] = count - 1
            (leases[packId] ?: 0) == 0
        }
        if (cleanup) {
            synchronized(stateLock) { cleanupPendingLocked(packId, nowProvider()) }
        }
    }

    fun registerExternalSelection(packId: String, path: Path) {
        synchronized(stateLock) {
            externalSelections.getOrPut(packId) { LinkedHashSet() }.add(PackFiles.pathKey(path))
        }
    }

    fun uninstall(packId: String): PackUninstallResult = synchronized(stateLock) {
        if (!PackPathRules.validatePackId(packId).ok) {
            return PackUninstallResult.Rejected(PackFailureCode.INVALID_ID, "invalid pack id '$packId'")
        }
        val activation = loadActivationForUpdate(packId)
            ?: return PackUninstallResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt for '$packId' is corrupt")
        val versions = ownedVersionsForPack(packId, activation)
        val currentChoice = selectionStore?.choice(packId)
        selectionStore?.save(
            PackChoice(
                packId = packId,
                selectedVersion = null,
                consentFingerprint = currentChoice?.consentFingerprint,
                enabled = false,
                tombstoned = true,
                consentedAtEpochMs = currentChoice?.consentedAtEpochMs ?: 0L,
                purpose = currentChoice?.purpose ?: PackSelectionStore.DEFAULT_PURPOSE,
            )
        )
        if ((leases[packId] ?: 0) > 0) {
            val updated = activation.copy(
                activeVersion = null,
                previousVersion = null,
                activeManifestSha256 = null,
                previousManifestSha256 = null,
                disabled = true,
                tombstoned = true,
                pendingCleanup = true,
                cleanupVersions = versions,
                updatedEpochMs = nowProvider(),
            )
            if (!writeActivation(updated)) {
                return PackUninstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist scheduled cleanup receipt")
            }
            return PackUninstallResult.ScheduledCleanup(packId, versions)
        }
        val updated = activation.copy(
            activeVersion = null,
            previousVersion = null,
            activeManifestSha256 = null,
            previousManifestSha256 = null,
            disabled = true,
            tombstoned = true,
            pendingCleanup = false,
            cleanupVersions = emptyList(),
            updatedEpochMs = nowProvider(),
        )
        if (!writeActivation(updated)) {
            return PackUninstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist uninstall tombstone")
        }
        val removed = ArrayList<String>()
        for (version in versions) {
            if (removeOwnedVersionLocked(packId, version)) removed.add(version)
        }
        PackUninstallResult.Removed(packId, removed)
    }

    fun disable(packId: String): Boolean = synchronized(stateLock) {
        val activation = loadActivationForUpdate(packId) ?: return false
        val updated = activation.copy(disabled = true, tombstoned = true, updatedEpochMs = nowProvider())
        if (!writeActivation(updated)) return false
        val existing = selectionStore?.choice(packId)
        selectionStore?.save(
            PackChoice(
                packId = packId,
                selectedVersion = existing?.selectedVersion ?: activation.activeVersion,
                consentFingerprint = existing?.consentFingerprint,
                enabled = false,
                tombstoned = true,
                consentedAtEpochMs = existing?.consentedAtEpochMs ?: 0L,
                purpose = existing?.purpose ?: PackSelectionStore.DEFAULT_PURPOSE,
            )
        )
        true
    }

    fun enable(
        packId: String,
        env: PackEnvironment,
        consent: Boolean,
        confirmTombstone: Boolean = false,
    ): PackEnableResult = synchronized(stateLock) {
        if (!consent) {
            return PackEnableResult.Rejected(PackFailureCode.CONSENT_REQUIRED, "enabling a pack requires explicit consent")
        }
        val activation = loadActivationForUpdate(packId)
            ?: return PackEnableResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt for '$packId' is missing or corrupt")
        if (activation.tombstoned && !confirmTombstone) {
            return PackEnableResult.Rejected(PackFailureCode.TOMBSTONED, "pack '$packId' is tombstoned; explicit confirmation is required")
        }
        val active = activation.activeVersion
            ?: return PackEnableResult.Rejected(PackFailureCode.NOT_INSTALLED, "pack '$packId' has no active version")
        val verify = verifyVersionLocked(packId, active, env)
        if (verify.health != PackHealth.READY || verify.manifest == null) {
            return PackEnableResult.Rejected(mapHealthCode(verify.health), "pack '$packId@$active' cannot be enabled: ${verify.message}")
        }
        val updated = activation.copy(disabled = false, tombstoned = false, updatedEpochMs = env.nowEpochMs)
        if (!writeActivation(updated)) {
            return PackEnableResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist activation receipt")
        }
        selectionStore?.save(
            PackChoice(
                packId = packId,
                selectedVersion = active,
                consentFingerprint = verify.manifest.consentFingerprint(),
                enabled = true,
                tombstoned = false,
                consentedAtEpochMs = env.nowEpochMs,
            )
        )
        PackEnableResult.Enabled(packId, active)
    }

    private fun cleanupPendingLocked(packId: String, nowEpochMs: Long) {
        val activation = readActivation(packId) ?: return
        if (!activation.pendingCleanup || (leases[packId] ?: 0) > 0) return
        for (version in activation.cleanupVersions) {
            removeOwnedVersionLocked(packId, version)
        }
        val updated = activation.copy(
            pendingCleanup = false,
            cleanupVersions = emptyList(),
            updatedEpochMs = nowEpochMs,
        )
        writeActivation(updated)
    }

    private fun ownedVersionsForPack(packId: String, activation: PackActivation): List<String> {
        val versions = LinkedHashSet<String>()
        activation.activeVersion?.let { versions.add(it) }
        activation.previousVersion?.let { versions.add(it) }
        activation.cleanupVersions.forEach { versions.add(it) }
        val dir = packDir(packId)
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS) && !PackFiles.isLinkOrReparsePoint(dir)) {
            runCatching {
                Files.list(dir).use { stream ->
                    for (p in stream.toList()) {
                        val name = p.fileName?.toString() ?: continue
                        if (!PackVersions.isValid(name) || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue
                        val marker = PackMarkerCodec.read(p.resolve(PackFiles.OWNER_MARKER))
                        if (marker != null && marker.packId == packId && marker.version == name) versions.add(name)
                    }
                }
            }
        }
        return versions.toList()
    }

    /** Deletes only receipt-listed files inside an owned version directory, never foreign files. */
    private fun removeOwnedVersionLocked(packId: String, version: String): Boolean {
        if (!PackVersions.isValid(version)) return false
        val vdir = versionDir(packId, version)
        if (!Files.exists(vdir, LinkOption.NOFOLLOW_LINKS)) return true
        if (PackFiles.isLinkOrReparsePoint(vdir) || PackFiles.hasReparsePointUnder(normalizedRoot, vdir)) return false
        val marker = PackMarkerCodec.read(vdir.resolve(PackFiles.OWNER_MARKER))
        val receipt = readReceipt(packId, version)
        val owned = (marker != null && marker.packId == packId && marker.version == version && marker.kind == "installed") ||
            (receipt != null && receipt.packId == packId && receipt.version == version)
        if (!owned) return false
        val protected = externalSelections[packId].orEmpty()
        var removedAll = true
        val listedPaths = ArrayList<String>()
        if (receipt != null) {
            for (file in receipt.files) listedPaths.add(file.path)
        }
        for (relative in listedPaths) {
            if (!PackPathRules.validateRelative(relative).ok) {
                removedAll = false
                continue
            }
            val target = vdir.resolve(relative).normalize()
            if (!target.startsWith(vdir) || PackFiles.hasReparsePointUnder(vdir, target)) {
                removedAll = false
                continue
            }
            if (PackFiles.pathKey(target) in protected) {
                removedAll = false
                continue
            }
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (!runCatching { Files.deleteIfExists(target) }.getOrDefault(false)) removedAll = false
            }
        }
        if (!removedAll) return false
        val ownerMarker = vdir.resolve(PackFiles.OWNER_MARKER)
        runCatching { Files.deleteIfExists(ownerMarker) }
        runCatching { Files.deleteIfExists(vdir.resolve(PackFiles.STAGING_MARKER)) }
        // Remove empty directories bottom-up; never delete a directory containing foreign files.
        runCatching {
            Files.walk(vdir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p ->
                    if (p != vdir && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) runCatching { Files.deleteIfExists(p) }
                }
            }
        }
        val empty = runCatching { Files.list(vdir).use { !it.findAny().isPresent } }.getOrDefault(false)
        if (empty) runCatching { Files.deleteIfExists(vdir) }
        runCatching { Files.deleteIfExists(receiptPath(packId, version)) }
        return true
    }

    // ---------------------------------------------------------------------------------------------
    // Resolution, revalidation, rollback, compatibility
    // ---------------------------------------------------------------------------------------------

    fun resolve(packId: String, env: PackEnvironment): PackResolveResult {
        val (activation, corrupt) = synchronized(stateLock) {
            activationFileExists(packId) to readActivation(packId)
        }
        if (corrupt == null) {
            return if (activation) {
                PackResolveResult.Unavailable(PackFailureCode.IO_ERROR, PackHealth.CORRUPT, "activation receipt is corrupt")
            } else {
                PackResolveResult.Unavailable(PackFailureCode.NOT_INSTALLED, PackHealth.NOT_INSTALLED, "pack is not installed")
            }
        }
        if (corrupt.disabled) {
            return PackResolveResult.Unavailable(PackFailureCode.TOMBSTONED, PackHealth.DISABLED, "pack is disabled")
        }
        if (corrupt.tombstoned) {
            return PackResolveResult.Unavailable(PackFailureCode.TOMBSTONED, PackHealth.TOMBSTONED, "pack is tombstoned")
        }
        val active = corrupt.activeVersion
            ?: return PackResolveResult.Unavailable(PackFailureCode.NOT_INSTALLED, PackHealth.NOT_INSTALLED, "pack has no active version")
        if (corrupt.pendingCleanup) {
            return PackResolveResult.Unavailable(PackFailureCode.NOT_INSTALLED, PackHealth.PENDING_REMOVAL, "pack removal is pending lease drain")
        }
        val verify = verifyVersionLocked(packId, active, env)
        val manifest = verify.manifest
        val receipt = verify.receipt
        if (verify.health != PackHealth.READY || manifest == null || receipt == null) {
            return PackResolveResult.Unavailable(mapHealthCode(verify.health), verify.health, verify.message)
        }
        return PackResolveResult.Ready(
            packId = packId,
            version = active,
            manifestSha256 = receipt.manifestSha256,
            role = manifest.role,
            releaseSequence = manifest.releaseSequence,
            entrypoint = manifest.entrypoint,
            expandedBytes = manifest.expandedSizeBytes,
            consentFingerprint = manifest.consentFingerprint(),
        )
    }

    /** Host-internal accessor for the verified entrypoint path; never exposed in inventory DTOs. */
    fun verifiedEntrypointPath(packId: String, env: PackEnvironment): Path? {
        val resolved = resolve(packId, env) as? PackResolveResult.Ready ?: return null
        val vdir = versionDir(packId, resolved.version)
        val target = vdir.resolve(resolved.entrypoint).normalize()
        if (!target.startsWith(vdir)) return null
        if (PackFiles.hasReparsePointUnder(vdir, target)) return null
        if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) return null
        return target
    }

    fun revalidate(packId: String, env: PackEnvironment): PackRevalidateRecord = synchronized(stateLock) {
        if (!PackPathRules.validatePackId(packId).ok) {
            return PackRevalidateRecord(packId, null, null, PackHealth.CORRUPT, PackRemediation.NONE, "invalid pack id")
        }
        val activationExists = activationFileExists(packId)
        val activation = if (activationExists) readActivation(packId) else null
        if (!activationExists) {
            return PackRevalidateRecord(packId, null, null, PackHealth.NOT_INSTALLED, PackRemediation.NONE, "pack is not installed")
        }
        if (activation == null) {
            return PackRevalidateRecord(packId, null, null, PackHealth.CORRUPT, PackRemediation.REINSTALL, "activation receipt is corrupt")
        }
        if (activation.pendingCleanup) {
            return PackRevalidateRecord(
                packId,
                activation.activeVersion,
                activation.previousVersion,
                PackHealth.PENDING_REMOVAL,
                PackRemediation.WAIT_FOR_LEASE,
                "uninstall is waiting for leases to drain",
            )
        }
        if (activation.tombstoned && activation.activeVersion == null) {
            return PackRevalidateRecord(packId, null, null, PackHealth.TOMBSTONED, PackRemediation.NONE, "pack is tombstoned")
        }
        val active = activation.activeVersion
        if (active == null) {
            return PackRevalidateRecord(packId, null, activation.previousVersion, PackHealth.NOT_INSTALLED, PackRemediation.NONE, "pack has no active version")
        }
        val verify = verifyVersionLocked(packId, active, env)
        var health = verify.health
        var message = verify.message
        if (activation.disabled) {
            health = PackHealth.DISABLED
            message = "pack is disabled"
        } else if (activation.tombstoned) {
            health = PackHealth.TOMBSTONED
            message = "pack is tombstoned"
        }
        var fellBackTo: String? = null
        if ((health == PackHealth.CORRUPT || health == PackHealth.MISSING) && activation.previousVersion != null) {
            val previous = activation.previousVersion
            val prevVerify = verifyVersionLocked(packId, previous, env)
            val prevReceipt = prevVerify.receipt
            if (prevVerify.health == PackHealth.READY && prevReceipt != null) {
                val updated = activation.copy(
                    activeVersion = previous,
                    activeManifestSha256 = prevReceipt.manifestSha256,
                    previousVersion = null,
                    previousManifestSha256 = null,
                    updatedEpochMs = env.nowEpochMs,
                )
                if (writeActivation(updated)) {
                    val manifest = prevVerify.manifest
                    if (manifest != null) {
                        selectionStore?.save(
                            PackChoice(
                                packId = packId,
                                selectedVersion = previous,
                                consentFingerprint = manifest.consentFingerprint(),
                                enabled = !updated.disabled && !updated.tombstoned,
                                tombstoned = updated.tombstoned,
                                consentedAtEpochMs = env.nowEpochMs,
                            )
                        )
                    }
                    fellBackTo = previous
                    health = when {
                        updated.disabled -> PackHealth.DISABLED
                        updated.tombstoned -> PackHealth.TOMBSTONED
                        else -> PackHealth.READY
                    }
                    message = "active $active failed (${verify.message}); fell back to verified $previous"
                }
            }
        }
        val remediation = remediationFor(health)
        PackRevalidateRecord(
            packId = packId,
            activeVersion = fellBackTo ?: active,
            previousVersion = if (fellBackTo != null) null else activation.previousVersion,
            health = health,
            remediation = remediation,
            message = message,
            fellBackTo = fellBackTo,
        )
    }

    /** Explicit rollback to the still-trusted, compatible previous version; swaps active/previous. */
    fun rollback(packId: String, env: PackEnvironment): PackRollbackResult = synchronized(stateLock) {
        val activation = loadActivationForUpdate(packId)
            ?: return PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt is missing or corrupt")
        val previous = activation.previousVersion
            ?: return PackRollbackResult.Rejected(PackFailureCode.NO_PREVIOUS_VERSION, "pack '$packId' has no previous version")
        val prevVerify = verifyVersionLocked(packId, previous, env)
        val prevManifest = prevVerify.manifest
        val prevReceipt = prevVerify.receipt
        if (prevVerify.health != PackHealth.READY || prevManifest == null || prevReceipt == null) {
            return PackRollbackResult.Rejected(
                mapHealthCode(prevVerify.health),
                "previous version $packId@$previous is not trusted/compatible: ${prevVerify.message}",
            )
        }
        val oldActive = activation.activeVersion
        val oldSha = activation.activeManifestSha256
        val updated = activation.copy(
            activeVersion = previous,
            activeManifestSha256 = prevReceipt.manifestSha256,
            previousVersion = if (oldActive != null && oldActive != previous) oldActive else activation.previousVersion,
            previousManifestSha256 = if (oldActive != null && oldActive != previous) oldSha else activation.previousManifestSha256,
            disabled = false,
            tombstoned = false,
            updatedEpochMs = env.nowEpochMs,
        )
        if (!writeActivation(updated)) {
            return PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist rollback activation receipt")
        }
        selectionStore?.save(
            PackChoice(
                packId = packId,
                selectedVersion = previous,
                consentFingerprint = prevManifest.consentFingerprint(),
                enabled = true,
                tombstoned = false,
                consentedAtEpochMs = env.nowEpochMs,
            )
        )
        PackRollbackResult.Activated(packId, previous)
    }

    /** Explicit recovery to a still-trusted previous version, dropping the failed active slot. */
    fun recoverPrevious(packId: String, env: PackEnvironment): PackRollbackResult = synchronized(stateLock) {
        val activation = loadActivationForUpdate(packId)
            ?: return PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt is missing or corrupt")
        val previous = activation.previousVersion
            ?: return PackRollbackResult.Rejected(PackFailureCode.NO_PREVIOUS_VERSION, "pack '$packId' has no previous version")
        val prevVerify = verifyVersionLocked(packId, previous, env)
        val prevManifest = prevVerify.manifest
        val prevReceipt = prevVerify.receipt
        if (prevVerify.health != PackHealth.READY || prevManifest == null || prevReceipt == null) {
            return PackRollbackResult.Rejected(
                mapHealthCode(prevVerify.health),
                "previous version $packId@$previous is not trusted/compatible: ${prevVerify.message}",
            )
        }
        val updated = activation.copy(
            activeVersion = previous,
            activeManifestSha256 = prevReceipt.manifestSha256,
            previousVersion = null,
            previousManifestSha256 = null,
            disabled = false,
            tombstoned = false,
            updatedEpochMs = env.nowEpochMs,
        )
        if (!writeActivation(updated)) {
            return PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist recovery activation receipt")
        }
        selectionStore?.save(
            PackChoice(
                packId = packId,
                selectedVersion = previous,
                consentFingerprint = prevManifest.consentFingerprint(),
                enabled = true,
                tombstoned = false,
                consentedAtEpochMs = env.nowEpochMs,
            )
        )
        PackRollbackResult.Activated(packId, previous)
    }

    /**
     * Re-checks every active pack against [env]. An active pack that became incompatible (e.g. after
     * an app rollback) switches to its compatible previous version when one is still trusted;
     * otherwise it is held disabled with a tombstone so it cannot silently activate/reinstall.
     */
    fun enforceCompatibility(env: PackEnvironment): List<PackCompatibilityDisable> = synchronized(stateLock) {
        val out = ArrayList<PackCompatibilityDisable>()
        for (packId in installedPackIds()) {
            val activation = readActivation(packId) ?: continue
            val active = activation.activeVersion ?: continue
            if (activation.pendingCleanup) continue
            val verify = verifyVersionLocked(packId, active, env)
            if (verify.health != PackHealth.INCOMPATIBLE) continue
            var switched = false
            val previous = activation.previousVersion
            if (previous != null && previous != active) {
                val prevVerify = verifyVersionLocked(packId, previous, env)
                val prevManifest = prevVerify.manifest
                val prevReceipt = prevVerify.receipt
                if (prevVerify.health == PackHealth.READY && prevManifest != null && prevReceipt != null) {
                    val updated = activation.copy(
                        activeVersion = previous,
                        activeManifestSha256 = prevReceipt.manifestSha256,
                        previousVersion = null,
                        previousManifestSha256 = null,
                        disabled = false,
                        tombstoned = false,
                        updatedEpochMs = env.nowEpochMs,
                    )
                    if (writeActivation(updated)) {
                        selectionStore?.save(
                            PackChoice(
                                packId = packId,
                                selectedVersion = previous,
                                consentFingerprint = prevManifest.consentFingerprint(),
                                enabled = true,
                                tombstoned = false,
                                consentedAtEpochMs = env.nowEpochMs,
                            )
                        )
                        switched = true
                        out.add(
                            PackCompatibilityDisable(
                                packId = packId,
                                version = active,
                                code = PackFailureCode.UNSUPPORTED_APP,
                                message = "switched $packId from incompatible $active to compatible $previous",
                                switchedToVersion = previous,
                                disabled = false,
                            )
                        )
                    }
                }
            }
            if (!switched) {
                val updated = activation.copy(disabled = true, tombstoned = true, updatedEpochMs = env.nowEpochMs)
                writeActivation(updated)
                val existing = selectionStore?.choice(packId)
                selectionStore?.save(
                    PackChoice(
                        packId = packId,
                        selectedVersion = active,
                        consentFingerprint = existing?.consentFingerprint,
                        enabled = false,
                        tombstoned = true,
                        consentedAtEpochMs = existing?.consentedAtEpochMs ?: 0L,
                    )
                )
                out.add(
                    PackCompatibilityDisable(
                        packId = packId,
                        version = active,
                        code = PackFailureCode.UNSUPPORTED_APP,
                        message = "disabled incompatible $packId@$active: ${verify.message}",
                        switchedToVersion = null,
                        disabled = true,
                    )
                )
            }
        }
        out
    }

    fun installedRecords(env: PackEnvironment): List<PackInstalledRecord> = synchronized(stateLock) {
        val records = ArrayList<PackInstalledRecord>()
        for (packId in installedPackIds()) {
            val activation = readActivation(packId)
            val active = activation?.activeVersion
            val previous = activation?.previousVersion
            val versions = LinkedHashSet<String>()
            activation?.cleanupVersions?.forEach { versions.add(it) }
            active?.let { versions.add(it) }
            previous?.let { versions.add(it) }
            val packDir = packDir(packId)
            if (Files.isDirectory(packDir, LinkOption.NOFOLLOW_LINKS)) {
                runCatching {
                    Files.list(packDir).use { stream ->
                        for (p in stream.toList()) {
                            val name = p.fileName?.toString() ?: continue
                            if (PackVersions.isValid(name) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) versions.add(name)
                        }
                    }
                }
            }
            for (version in versions) {
                val verify = verifyVersionLocked(packId, version, env)
                val manifest = verify.manifest ?: catalog.manifest(packId, version)
                val receipt = verify.receipt ?: readReceipt(packId, version)
                val isActive = version == active
                val isPrevious = version == previous
                var health = verify.health
                var message = verify.message
                if (isActive && activation != null) {
                    when {
                        activation.pendingCleanup -> {
                            health = PackHealth.PENDING_REMOVAL
                            message = "uninstall is waiting for leases"
                        }
                        activation.disabled -> {
                            health = PackHealth.DISABLED
                            message = "pack is disabled"
                        }
                        activation.tombstoned -> {
                            health = PackHealth.TOMBSTONED
                            message = "pack is tombstoned"
                        }
                    }
                }
                val enabled = isActive && activation != null && !activation.disabled && !activation.tombstoned && !activation.pendingCleanup
                records.add(
                    PackInstalledRecord(
                        packId = packId,
                        version = version,
                        manifest = manifest,
                        active = isActive,
                        previous = isPrevious,
                        enabled = enabled,
                        tombstoned = activation?.tombstoned == true,
                        pendingCleanup = activation?.pendingCleanup == true && isActive,
                        health = health,
                        remediation = remediationFor(health),
                        message = message,
                        downloadBytes = manifest?.downloadSizeBytes ?: receipt?.downloadSizeBytes ?: 0L,
                        expandedBytes = manifest?.expandedSizeBytes ?: receipt?.expandedSizeBytes ?: 0L,
                        consentFingerprint = manifest?.consentFingerprint() ?: receipt?.consentFingerprint,
                    )
                )
            }
        }
        records.sortWith(compareBy({ it.packId }, { it.version }))
        records
    }

    // ---------------------------------------------------------------------------------------------
    // Recovery
    // ---------------------------------------------------------------------------------------------

    fun recover(): PackRecoveryReport = synchronized(stateLock) { recoverLocked() }

    private fun recoverLocked(): PackRecoveryReport {
        val cleanedStaging = ArrayList<String>()
        val removedOrphans = ArrayList<String>()
        val completedCleanups = ArrayList<String>()
        val errors = ArrayList<String>()
        if (!Files.exists(normalizedRoot, LinkOption.NOFOLLOW_LINKS)) {
            return PackRecoveryReport()
        }
        if (!Files.isDirectory(normalizedRoot, LinkOption.NOFOLLOW_LINKS) || PackFiles.isLinkOrReparsePoint(normalizedRoot)) {
            errors.add("pack root is not a safe directory")
            return PackRecoveryReport(errors = errors)
        }
        // 1. Owned staging directories only (foreign directories without our marker are preserved).
        val tmpRoot = normalizedRoot.resolve(".tmp")
        if (Files.isDirectory(tmpRoot, LinkOption.NOFOLLOW_LINKS) && !PackFiles.isLinkOrReparsePoint(tmpRoot)) {
            val children = runCatching { Files.list(tmpRoot).use { it.toList() } }.getOrDefault(emptyList())
            for (child in children) {
                val name = child.fileName?.toString() ?: continue
                if (PackFiles.isLinkOrReparsePoint(child)) continue
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    val stagingMarker = PackMarkerCodec.read(child.resolve(PackFiles.STAGING_MARKER))
                    val ownerMarker = if (stagingMarker == null) {
                        PackMarkerCodec.read(child.resolve(PackFiles.OWNER_MARKER))
                    } else {
                        null
                    }
                    val ownedStaging = (stagingMarker != null && stagingMarker.kind == "staging") ||
                        (ownerMarker != null && ownerMarker.kind == "installed")
                    if (ownedStaging) {
                        if (PackFiles.deleteTree(child)) cleanedStaging.add(name)
                    }
                } else if (PackFiles.isOwnTempFile(name)) {
                    runCatching { Files.deleteIfExists(child) }
                }
            }
        }
        // 2. Per-pack recovery.
        for (packId in installedPackIds()) {
            val packDir = packDir(packId)
            if (PackFiles.isLinkOrReparsePoint(packDir)) {
                errors.add("pack directory '$packId' is a link or reparse point")
                continue
            }
            // Clean only our own temp files in the pack directory.
            runCatching {
                Files.list(packDir).use { stream ->
                    for (p in stream.toList()) {
                        val name = p.fileName?.toString() ?: continue
                        if (PackFiles.isOwnTempFile(name) && Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                            runCatching { Files.deleteIfExists(p) }
                        }
                    }
                }
            }
            val activationFile = activationPath(packId)
            var activation: PackActivation? = null
            if (Files.exists(activationFile, LinkOption.NOFOLLOW_LINKS)) {
                activation = readActivation(packId)
                if (activation == null) {
                    errors.add("activation receipt for '$packId' is corrupt; leaving files untouched")
                    continue
                }
            }
            val cleanupPending = activation?.pendingCleanup == true && (leases[packId] ?: 0) == 0
            val keep = HashSet<String>()
            activation?.activeVersion?.let { keep.add(it) }
            activation?.previousVersion?.let { keep.add(it) }
            if (activation?.pendingCleanup == true && !cleanupPending) {
                activation.cleanupVersions.forEach { keep.add(it) }
            }
            // Orphan owned version directories.
            val versionDirs = runCatching {
                Files.list(packDir).use { stream ->
                    stream.toList().filter { p ->
                        val name = p.fileName?.toString()
                        name != null && PackVersions.isValid(name) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)
                    }
                }
            }.getOrDefault(emptyList())
            val versionsWithDirs = HashSet<String>()
            for (vdir in versionDirs) {
                val version = vdir.fileName.toString()
                versionsWithDirs.add(version)
                if (version in keep) continue
                val marker = PackMarkerCodec.read(vdir.resolve(PackFiles.OWNER_MARKER))
                val receipt = readReceipt(packId, version)
                val owned = (marker != null && marker.packId == packId && marker.version == version) ||
                    (receipt != null && receipt.packId == packId && receipt.version == version)
                if (!owned) continue // foreign directory is never touched
                val removed = when {
                    receipt != null -> removeOwnedVersionLocked(packId, version)
                    PackFiles.deleteTree(vdir) -> true
                    else -> false
                }
                if (removed) removedOrphans.add("$packId/$version")
            }
            // Pending cleanup now drains (no leases survive process restart).
            if (activation != null && cleanupPending) {
                var allRemoved = true
                for (version in activation.cleanupVersions) {
                    if (!removeOwnedVersionLocked(packId, version)) {
                        // Version with no dir is already removed; foreign leftover doesn't block tombstone cleanup.
                        if (versionsWithDirs.contains(version)) allRemoved = false
                    }
                }
                val updated = activation.copy(
                    pendingCleanup = false,
                    cleanupVersions = emptyList(),
                    updatedEpochMs = nowProvider(),
                )
                if (writeActivation(updated)) completedCleanups.add(packId)
                if (!allRemoved) errors.add("owned cleanup for '$packId' left protected files")
            }
            // Orphan owned receipts (only our schema/packId) whose version dir no longer exists and is unreferenced.
            val receiptsDir = receiptsDir(packId)
            if (Files.isDirectory(receiptsDir, LinkOption.NOFOLLOW_LINKS) && !PackFiles.isLinkOrReparsePoint(receiptsDir)) {
                runCatching {
                    Files.list(receiptsDir).use { stream ->
                        for (p in stream.toList()) {
                            val name = p.fileName?.toString() ?: continue
                            if (PackFiles.isOwnTempFile(name)) {
                                runCatching { Files.deleteIfExists(p) }
                                continue
                            }
                            if (!name.endsWith(".json")) continue
                            val version = name.removeSuffix(".json")
                            if (version in keep) continue
                            if (version in versionsWithDirs && Files.exists(versionDir(packId, version), LinkOption.NOFOLLOW_LINKS)) continue
                            val receipt = readReceipt(packId, version) ?: continue
                            if (receipt.packId == packId && receipt.version == version) {
                                runCatching { Files.deleteIfExists(p) }
                            }
                        }
                    }
                }
            }
        }
        return PackRecoveryReport(
            cleanedStaging = cleanedStaging.sorted(),
            removedOrphanVersions = removedOrphans.sorted(),
            completedCleanups = completedCleanups.sorted(),
            errors = errors,
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Verification helpers
    // ---------------------------------------------------------------------------------------------

    private fun verifyVersionLocked(packId: String, version: String, env: PackEnvironment): VersionVerification {
        if (!PackPathRules.validatePackId(packId).ok || !PackVersions.isValid(version)) {
            return VersionVerification(PackHealth.CORRUPT, "invalid pack/version identifier")
        }
        val vdir = versionDir(packId, version)
        if (!Files.isDirectory(vdir, LinkOption.NOFOLLOW_LINKS)) {
            return VersionVerification(PackHealth.MISSING, "installed directory for $packId@$version is missing")
        }
        if (PackFiles.hasReparsePointUnder(normalizedRoot, vdir)) {
            return VersionVerification(PackHealth.CORRUPT, "installed directory contains a link or reparse point")
        }
        val receipt = readReceipt(packId, version)
            ?: return VersionVerification(PackHealth.CORRUPT, "install receipt for $packId@$version is missing or corrupt")
        val marker = PackMarkerCodec.read(vdir.resolve(PackFiles.OWNER_MARKER))
            ?: return VersionVerification(PackHealth.CORRUPT, "ownership marker for $packId@$version is missing")
        if (marker.kind != "installed" || marker.packId != packId || marker.version != version) {
            return VersionVerification(PackHealth.CORRUPT, "ownership marker identity mismatch")
        }
        if (marker.manifestSha256 != receipt.manifestSha256) {
            return VersionVerification(PackHealth.CORRUPT, "ownership marker manifest digest mismatch", null, receipt)
        }
        val admission = catalog.verifyStoredRelease(receipt.release, env.nowEpochMs)
        if (admission is PackAdmissionResult.Rejected) {
            val health = when (admission.code) {
                PackFailureCode.KEY_REVOKED,
                PackFailureCode.KEY_ROTATED,
                PackFailureCode.KEY_NOT_VALID,
                PackFailureCode.UNTRUSTED_KEY,
                PackFailureCode.BAD_SIGNATURE,
                PackFailureCode.INVALID_KEY -> PackHealth.REVOKED
                PackFailureCode.STALE_RELEASE, PackFailureCode.NOT_YET_VALID -> PackHealth.INCOMPATIBLE
                else -> PackHealth.CORRUPT
            }
            return VersionVerification(health, "stored manifest rejected: ${admission.message}", null, receipt)
        }
        val accepted = admission as PackAdmissionResult.Accepted
        val manifest = accepted.manifest
        if (manifest.id != packId || manifest.version != version) {
            return VersionVerification(PackHealth.CORRUPT, "stored manifest identity mismatch", null, receipt)
        }
        if (accepted.manifestSha256 != receipt.manifestSha256) {
            return VersionVerification(PackHealth.CORRUPT, "stored manifest digest mismatch", null, receipt)
        }
        if (manifest.expandedSizeBytes != receipt.expandedSizeBytes || manifest.downloadSizeBytes != receipt.downloadSizeBytes) {
            return VersionVerification(PackHealth.CORRUPT, "receipt sizes do not match manifest", manifest, receipt)
        }
        if (manifest.entrypoint != receipt.entrypoint || manifest.consentFingerprint() != receipt.consentFingerprint) {
            return VersionVerification(PackHealth.CORRUPT, "receipt entrypoint/consent fingerprint mismatch", manifest, receipt)
        }
        if (manifest.files.size != receipt.files.size) {
            return VersionVerification(PackHealth.CORRUPT, "receipt file list does not match manifest", manifest, receipt)
        }
        val byPath = receipt.files.associateBy { it.path }
        for (file in manifest.files) {
            val rfile = byPath[file.path]
                ?: return VersionVerification(PackHealth.CORRUPT, "receipt is missing '${file.path}'", manifest, receipt)
            if (rfile.sizeBytes != file.sizeBytes || rfile.sha256 != file.sha256) {
                return VersionVerification(PackHealth.CORRUPT, "receipt mismatch for '${file.path}'", manifest, receipt)
            }
        }
        val compat = manifest.checkCompatibility(env)
        if (!compat.compatible) {
            return VersionVerification(PackHealth.INCOMPATIBLE, compat.summary(), manifest, receipt)
        }
        val listed = HashSet<String>()
        for (file in receipt.files) {
            val check = PackPathRules.validateRelative(file.path, catalog.limits.maxPathLength)
            if (!check.ok) return VersionVerification(PackHealth.CORRUPT, "receipt contains unsafe path", manifest, receipt)
            val target = vdir.resolve(file.path).normalize()
            if (!target.startsWith(vdir) || PackFiles.hasReparsePointUnder(vdir, target)) {
                return VersionVerification(PackHealth.CORRUPT, "installed path '${file.path}' contains a link/reparse point", manifest, receipt)
            }
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                return VersionVerification(PackHealth.CORRUPT, "installed file '${file.path}' is missing", manifest, receipt)
            }
            val size = runCatching { Files.size(target) }.getOrNull()
            if (size != file.sizeBytes) {
                return VersionVerification(PackHealth.CORRUPT, "installed file '${file.path}' size mismatch", manifest, receipt)
            }
            val actual = PackFiles.sha256File(target, file.sizeBytes) ?: return VersionVerification(
                PackHealth.CORRUPT, "cannot hash installed file '${file.path}'", manifest, receipt
            )
            if (!Sha256.constantTimeEqualsHex(actual, file.sha256)) {
                return VersionVerification(PackHealth.CORRUPT, "installed file '${file.path}' SHA-256 mismatch", manifest, receipt)
            }
            listed.add(PackPathRules.caseKey(file.path))
        }
        // Detect unlisted files/symlinks inside the installed version directory.
        val walkResult = runCatching {
            Files.walk(vdir).use { stream ->
                for (p in stream.toList()) {
                    if (p == vdir) continue
                    if (PackFiles.isLinkOrReparsePoint(p)) return@use false
                    if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) continue
                    val relative = vdir.relativize(p).toString().replace('\\', '/')
                    if (relative == PackFiles.OWNER_MARKER) continue
                    if (PackPathRules.caseKey(relative) !in listed) return@use false
                }
                true
            }
        }.getOrDefault(false)
        if (!walkResult) {
            return VersionVerification(PackHealth.CORRUPT, "installed directory contains unlisted files or links", manifest, receipt)
        }
        return VersionVerification(PackHealth.READY, "verified", manifest, receipt)
    }

    // ---------------------------------------------------------------------------------------------
    // Filesystem and codec helpers
    // ---------------------------------------------------------------------------------------------

    private fun packDir(packId: String): Path = normalizedRoot.resolve(packId)

    private fun versionDir(packId: String, version: String): Path = packDir(packId).resolve(version)

    private fun receiptsDir(packId: String): Path = packDir(packId).resolve("receipts")

    private fun receiptPath(packId: String, version: String): Path = receiptsDir(packId).resolve("$version.json")

    private fun activationPath(packId: String): Path = packDir(packId).resolve("activation.json")

    private fun activationFileExists(packId: String): Boolean =
        Files.exists(activationPath(packId), LinkOption.NOFOLLOW_LINKS)

    private fun readActivation(packId: String): PackActivation? {
        if (!PackPathRules.validatePackId(packId).ok) return null
        val bytes = PackFiles.readBounded(activationPath(packId), 64 * 1024) ?: return null
        val activation = PackActivationCodec.decode(bytes) ?: return null
        if (activation.packId != packId) return null
        return activation
    }

    private fun loadActivationForUpdate(packId: String): PackActivation? {
        if (!PackPathRules.validatePackId(packId).ok) return null
        if (!activationFileExists(packId)) return PackActivation(packId = packId)
        return readActivation(packId)
    }

    private fun writeActivation(activation: PackActivation): Boolean {
        val target = activationPath(activation.packId)
        if (PackFiles.hasReparsePointUnder(normalizedRoot, target)) return false
        return PackFiles.writeAtomic(target, PackActivationCodec.encode(activation))
    }

    private fun readReceipt(packId: String, version: String): PackReceipt? {
        if (!PackPathRules.validatePackId(packId).ok || !PackVersions.isValid(version)) return null
        val bytes = PackFiles.readBounded(receiptPath(packId, version), PackReceipt.MAX_BYTES) ?: return null
        val receipt = PackReceiptCodec.decode(bytes) ?: return null
        if (receipt.packId != packId || receipt.version != version) return null
        return receipt
    }

    private fun installedPackIds(): List<String> {
        if (!Files.isDirectory(normalizedRoot, LinkOption.NOFOLLOW_LINKS)) return emptyList()
        val out = ArrayList<String>()
        runCatching {
            Files.list(normalizedRoot).use { stream ->
                for (p in stream.toList()) {
                    val name = p.fileName?.toString() ?: continue
                    if (name == ".tmp" || name == ".locks") continue
                    if (!PackPathRules.validatePackId(name).ok) continue
                    if (Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) out.add(name)
                }
            }
        }
        return out.sorted()
    }

    private fun safeChild(root: Path, relative: String): Path? {
        val check = PackPathRules.validateRelative(relative, catalog.limits.maxPathLength)
        if (!check.ok) return null
        val normalized = root.toAbsolutePath().normalize()
        val child = normalized.resolve(relative).normalize()
        if (!child.startsWith(normalized) || child == normalized) return null
        return child
    }

    private fun ensureSafeParents(root: Path, parent: Path) {
        val normalizedRoot = root.toAbsolutePath().normalize()
        val normalizedParent = parent.toAbsolutePath().normalize()
        if (!normalizedParent.startsWith(normalizedRoot)) throw IOException("staging parent escapes root")
        var current = normalizedRoot
        val relative = normalizedRoot.relativize(normalizedParent)
        for (segment in relative) {
            current = current.resolve(segment)
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (PackFiles.isLinkOrReparsePoint(current) || !Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw IOException("unsafe staging directory component")
                }
            } else {
                Files.createDirectory(current)
            }
        }
    }

    private fun writeStagingMarker(staging: Path, packId: String, version: String, sha: String, txId: String) {
        val bytes = PackMarkerCodec.encode(PackMarker("staging", packId, version, sha, txId))
        Files.write(staging.resolve(PackFiles.STAGING_MARKER), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    }

    private fun writeOwnerMarker(staging: Path, packId: String, version: String, sha: String, txId: String) {
        val bytes = PackMarkerCodec.encode(PackMarker("installed", packId, version, sha, txId))
        Files.write(staging.resolve(PackFiles.OWNER_MARKER), bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
    }

    private fun mapFailure(t: Throwable): PackFailureCode {
        if (t is PackInjectedFailure) return t.code
        val message = (t.message ?: "").lowercase(Locale.ROOT)
        if (message.contains("no space") || message.contains("disk full") || message.contains("not enough space") || message.contains("quota")) {
            return PackFailureCode.DISK_FULL
        }
        return PackFailureCode.IO_ERROR
    }

    private fun mapHealthCode(health: PackHealth): PackFailureCode = when (health) {
        PackHealth.READY -> PackFailureCode.IO_ERROR
        PackHealth.MISSING -> PackFailureCode.MISSING_FILE
        PackHealth.CORRUPT -> PackFailureCode.HASH_MISMATCH
        PackHealth.REVOKED -> PackFailureCode.KEY_REVOKED
        PackHealth.INCOMPATIBLE -> PackFailureCode.UNSUPPORTED_APP
        PackHealth.DISABLED -> PackFailureCode.TOMBSTONED
        PackHealth.TOMBSTONED -> PackFailureCode.TOMBSTONED
        PackHealth.PENDING_REMOVAL -> PackFailureCode.LOCKED
        PackHealth.NOT_INSTALLED -> PackFailureCode.NOT_INSTALLED
    }

    private fun remediationFor(health: PackHealth): PackRemediation = when (health) {
        PackHealth.READY -> PackRemediation.NONE
        PackHealth.NOT_INSTALLED -> PackRemediation.GRANT_CONSENT
        PackHealth.CORRUPT, PackHealth.MISSING -> PackRemediation.REINSTALL
        PackHealth.REVOKED -> PackRemediation.REVIEW_REVOKED
        PackHealth.INCOMPATIBLE -> PackRemediation.UPDATE_APP
        PackHealth.DISABLED, PackHealth.TOMBSTONED -> PackRemediation.ENABLE
        PackHealth.PENDING_REMOVAL -> PackRemediation.WAIT_FOR_LEASE
    }
}
