package win.milmanart.xmusic.desktop.packs

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.ml.Sha256
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.Locale
import java.util.UUID

/** Source of verified-after-download pack file bytes. No source is opened without explicit consent. */
interface PackContentSource {
    /** Complete list of file paths the source would provide. Checked before any write. */
    fun listEntries(): List<String>

    /** Opens one declared path; caller enforces size and SHA-256 while streaming. */
    fun open(path: String): InputStream

    /**
     * Non-null when the source is an archive container (for example "zip"). Archive extraction
     * is explicitly deferred: delivery remains disabled and the installer rejects the source
     * with [PackFailureCode.UNSUPPORTED_SOURCE] before any write.
     */
    fun archiveFormat(): String? = null
}

class MapPackContentSource(private val files: Map<String, ByteArray>) : PackContentSource {
    override fun listEntries(): List<String> = files.keys.toList()

    override fun open(path: String): InputStream {
        val bytes = files[path] ?: throw IOException("source has no entry '$path'")
        return ByteArrayInputStream(bytes)
    }
}

/**
 * Explicitly deferred archive content source. Bounded compressed/expanded ZIP staging is not
 * enabled in this wave, so archive delivery is rejected honestly before listing or writing.
 */
class DeferredArchivePackContentSource(
    private val archiveFormat: String = "zip",
) : PackContentSource {
    override fun archiveFormat(): String = archiveFormat

    override fun listEntries(): List<String> =
        throw IOException("archive source '$archiveFormat' is not supported; delivery is disabled")

    override fun open(path: String): InputStream =
        throw IOException("archive source '$archiveFormat' is not supported; delivery is disabled")
}

/** Directory-backed source used by tests and local staging fixtures; rejects links/reparse points. */
class DirectoryPackContentSource(
    directory: Path,
    private val maxEntries: Int = 4096,
    private val maxTraversedEntries: Int = 16_384,
    private val maxDepth: Int = 128,
) : PackContentSource {
    private val root: Path = directory.toAbsolutePath().normalize()

    init {
        require(maxEntries > 0) { "maxEntries must be positive" }
        require(maxTraversedEntries >= maxEntries) { "maxTraversedEntries must cover maxEntries" }
        require(maxDepth > 0) { "maxDepth must be positive" }
    }

    override fun listEntries(): List<String> {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) throw IOException("source directory is missing")
        if (PackFiles.isLinkOrReparsePoint(root)) throw IOException("source directory is a link or reparse point")
        val out = ArrayList<String>()
        var traversed = 0
        Files.walk(root, maxDepth).use { stream ->
            val iterator = stream.iterator()
            while (iterator.hasNext()) {
                val path = iterator.next()
                if (path == root) continue
                traversed++
                if (traversed > maxTraversedEntries) throw IOException("source traversal exceeds $maxTraversedEntries entries")
                if (PackFiles.isLinkOrReparsePoint(path)) {
                    throw IOException("source contains a symlink/reparse point: ${root.relativize(path)}")
                }
                if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) continue
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw IOException("source contains a non-regular file")
                val relative = root.relativize(path).toString().replace('\\', '/')
                val check = PackPathRules.validateRelative(relative)
                if (!check.ok) throw IOException("unsafe source path: ${check.message}")
                out.add(relative)
                if (out.size > maxEntries) throw IOException("source provides more than $maxEntries files")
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
    /** Unsupported roles remain unavailable until a validator explicitly supports them. */
    fun supports(role: PackRole): Boolean = true

    suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult
}

/** Default validator is intentionally scoped to data-only packs. Executable and model roles need role validators. */
class DefaultDataPackValidator : PackPostInstallValidator {
    override fun supports(role: PackRole): Boolean = role == PackRole.DATA

    override suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult {
        if (!supports(manifest.role)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "no validator supplied for role '${manifest.role.wire}'")
        }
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

/** Trusted host descriptor for model packs; validation compares identity, schema, entrypoint and digest. */
data class PackModelDescriptor(
    val packId: String,
    val version: String,
    val modelSchema: String,
    val entrypoint: String,
    val entrypointSha256: String,
    val dims: List<Int> = emptyList(),
    val manifestSha256: String? = null,
) {
    companion object {
        const val MDX_DIMS_DESCRIPTOR = "4x2560x256"
        const val MDX_TENSOR_BYTES = 4L * 2560L * 256L * 4L
    }
}

class ModelDescriptorPackValidator(
    private val descriptor: PackModelDescriptor,
) : PackPostInstallValidator {
    override fun supports(role: PackRole): Boolean = role == PackRole.FOCUS_MODEL

    override suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult {
        if (!supports(manifest.role)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "model descriptor validator rejects role '${manifest.role.wire}'")
        }
        if (manifest.id != descriptor.packId || manifest.version != descriptor.version) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "model descriptor identity mismatch")
        }
        if (manifest.modelSchema != descriptor.modelSchema || manifest.entrypoint != descriptor.entrypoint) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "model descriptor schema/entrypoint mismatch")
        }
        val file = manifest.files.firstOrNull { it.path == manifest.entrypoint }
            ?: return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "model entrypoint is not declared")
        if (!PackFiles.isValidHash(descriptor.entrypointSha256) ||
            !Sha256.constantTimeEqualsHex(file.sha256, descriptor.entrypointSha256)
        ) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "model descriptor digest mismatch")
        }
        val entry = stagedRoot.resolve(manifest.entrypoint).normalize()
        if (!entry.startsWith(stagedRoot.normalize()) || PackFiles.hasReparsePointUnder(stagedRoot, entry)) {
            return PackValidationResult(false, PackFailureCode.UNSAFE_PATH, "model entrypoint is unsafe")
        }
        if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "model entrypoint is missing")
        }
        val actual = PackFiles.sha256File(entry, file.sizeBytes)
            ?: return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "cannot hash model entrypoint")
        if (!Sha256.constantTimeEqualsHex(actual, descriptor.entrypointSha256)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "staged model digest mismatch")
        }
        return PackValidationResult(true)
    }
}

/** Isolated external probe contract supplied by the host for executable pack roles. */
interface PackExecutableProbe {
    suspend fun probe(manifest: PackManifest, executable: Path, sha256: String): PackValidationResult
}

class ExecutablePackValidator(
    private val probe: PackExecutableProbe,
    private val roles: Set<PackRole> = setOf(PackRole.FOCUS_RUNTIME, PackRole.RTC_WORKER, PackRole.SOLVER),
) : PackPostInstallValidator {
    override fun supports(role: PackRole): Boolean = role in roles

    override suspend fun validate(manifest: PackManifest, stagedRoot: Path): PackValidationResult {
        if (!supports(manifest.role)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "no executable validator for role '${manifest.role.wire}'")
        }
        val declared = manifest.files.firstOrNull { it.path == manifest.entrypoint }
            ?: return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "entrypoint is not listed in manifest files")
        val entry = stagedRoot.resolve(manifest.entrypoint).normalize()
        if (!entry.startsWith(stagedRoot.normalize()) || PackFiles.hasReparsePointUnder(stagedRoot, entry)) {
            return PackValidationResult(false, PackFailureCode.UNSAFE_PATH, "entrypoint is unsafe")
        }
        if (!Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "entrypoint '${manifest.entrypoint}' is missing")
        }
        val digest = PackFiles.sha256File(entry, declared.sizeBytes)
            ?: return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "cannot hash entrypoint")
        if (!Sha256.constantTimeEqualsHex(digest, declared.sha256)) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "staged entrypoint digest mismatch")
        }
        val probed = try {
            probe.probe(manifest, entry, digest)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return PackValidationResult(false, PackFailureCode.PROBE_FAILED, "probe failed: ${t.message ?: t::class.simpleName}")
        }
        if (!probed.ok) return probed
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
    fun beforeAtomicMove(source: Path, target: Path) {}
    fun beforeDeleteFile(path: Path) {}
}

object NoPackFaults : PackFaultInjector

class PackInjectedFailure(val code: PackFailureCode, message: String) : Exception(message)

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
    private val barriers: PackTransactionBarriers = NoPackTransactionBarriers,
) {
    private val normalizedRoot: Path = root.toAbsolutePath().normalize()
    private val coordinator: PackRootCoordinator = PackProcessRegistry.coordinator(normalizedRoot)
    private val stateLock = Any()
    private val externalSelections = HashMap<String, MutableSet<String>>()

    val initialRecovery: PackRecoveryReport

    init {
        initialRecovery = runBlocking {
            coordinator.withExclusive { synchronized(stateLock) { recoverLocked() } }
        }
    }

    private data class PackIssue(
        val code: PackFailureCode,
        val health: PackHealth,
        val message: String,
    )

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
        val admitted = catalog.admitted(manifest.id, manifest.version)
            ?: return PackInstallResult.Rejected(
                PackFailureCode.UNTRUSTED_KEY,
                "release ${manifest.id}@${manifest.version} is not admitted by the trusted catalog",
            )
        if (admitted.manifestSha256 != accepted.manifestSha256 || admitted.keyId != accepted.keyId || admitted.manifest != manifest) {
            return PackInstallResult.Rejected(
                PackFailureCode.CONFLICTING_IDENTITY,
                "release ${manifest.id}@${manifest.version} does not match the admitted catalog identity",
            )
        }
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
        val archiveFormat = source.archiveFormat()
        if (archiveFormat != null) {
            return PackInstallResult.Rejected(
                PackFailureCode.UNSUPPORTED_SOURCE,
                "archive source '$archiveFormat' is not supported; bounded archive staging is deferred and delivery is disabled",
            )
        }

        return try {
            coordinator.withExclusive {
                installLocked(accepted, release, manifest, env, offer, confirmTombstone, source, onProgress)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            PackInstallResult.Rejected(mapFailure(t), "pack transaction failed: ${t.message ?: t::class.simpleName}")
        }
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
        currentCoroutineContext().ensureActive()
        val corruptActivation = synchronized(stateLock) {
            activationFileExists(id) && readActivation(id) == null
        }
        if (corruptActivation) {
            return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt for '$id' is corrupt")
        }
        val activation = synchronized(stateLock) { readActivation(id) }
        val initialGeneration = activation?.generation ?: 0L
        val tombstoned = (activation?.tombstoned == true) ||
            (selectionStore?.choice(id)?.tombstoned == true)
        if (tombstoned && !confirmTombstone) {
            return PackInstallResult.Rejected(PackFailureCode.TOMBSTONED, "pack '$id' is tombstoned; explicit reinstall confirmation is required")
        }
        val sequenceFloor = acceptedSequenceFloor(id, activation)
        if (manifest.releaseSequence < sequenceFloor) {
            return PackInstallResult.Rejected(
                PackFailureCode.STALE_RELEASE,
                "release sequence ${manifest.releaseSequence} of $id@$version is below accepted floor $sequenceFloor; only explicit trusted rollback may downgrade",
            )
        }

        // Required dependencies (recursively) must already be active, compatible and profile-admitted.
        dependencyClosureIssue(manifest, env, HashSet(), LinkedHashSet())?.let { issue ->
            return PackInstallResult.Rejected(issue.code, issue.message)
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
            currentCoroutineContext().ensureActive()
            val updated = synchronized(stateLock) {
                commitActivation(
                    nextActivationForInstall(activation ?: PackActivation(packId = id), manifest, accepted.manifestSha256, existingReceipt, env),
                    initialGeneration,
                )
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
        coordinator.registerTransaction(txId)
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
            if (!validator.supports(manifest.role)) {
                return PackInstallResult.Rejected(
                    PackFailureCode.PROBE_FAILED,
                    "no role-specific validator is available for '${manifest.role.wire}'; pack remains unavailable",
                )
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
            val receiptWritten = PackFiles.writeAtomic(receiptTarget, PackReceiptCodec.encode(receipt)) { source, target ->
                faults.beforeAtomicMove(source, target)
            }
            if (!receiptWritten) {
                return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot write install receipt atomically")
            }
            receiptPathWritten = receiptTarget
            faults.beforePublish()
            barriers.beforePublish(id, version)
            currentCoroutineContext().ensureActive()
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
            faults.beforeAtomicMove(staging!!, vdir)
            try {
                Files.move(staging!!, vdir, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                return PackInstallResult.Rejected(
                    PackFailureCode.IO_ERROR,
                    "atomic publication move is not supported by the pack filesystem; refusing non-atomic publish",
                )
            }
            staging = null
            publishedNew = vdir
            faults.beforeActivation()
            barriers.beforeActivation(id, version)
            currentCoroutineContext().ensureActive()
            val commitIssue = synchronized(stateLock) {
                when {
                    activationFileExists(id) && readActivation(id) == null -> "activation receipt became corrupt before commit"
                    (readActivation(id)?.generation ?: 0L) != initialGeneration -> "activation generation changed during install transaction"
                    ((readActivation(id)?.tombstoned == true) || (selectionStore?.choice(id)?.tombstoned == true)) &&
                        !confirmTombstone -> "pack became tombstoned during install transaction"
                    (selectionStore?.choice(id)?.let { it.enabled || it.tombstoned } == false) && !confirmTombstone ->
                        "pack profile selection became disabled during install transaction"
                    else -> null
                }
            }
            if (commitIssue != null) {
                return PackInstallResult.Rejected(PackFailureCode.CONFLICTING_IDENTITY, commitIssue)
            }
            val next = synchronized(stateLock) {
                val current = readActivation(id) ?: PackActivation(packId = id)
                commitActivation(
                    nextActivationForInstall(current, manifest, accepted.manifestSha256, receipt, env),
                    initialGeneration,
                )
            }
            if (next == null) {
                return PackInstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot atomically publish activation receipt")
            }
            barriers.afterActivation(id, version)
            publishedNew = null
            receiptPathWritten = null
            val persisted = persistSelection(manifest, env)
            return PackInstallResult.Installed(id, version, accepted.manifestSha256, manifest.expandedSizeBytes, persisted)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return PackInstallResult.Rejected(mapFailure(t), "install of $id@$version failed: ${t.message ?: t::class.simpleName}")
        } finally {
            coordinator.unregisterTransaction(txId)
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
            pendingCleanup = cleanup.isNotEmpty(),
            cleanupVersions = cleanup,
            updatedEpochMs = env.nowEpochMs,
            highestAcceptedSequence = maxOf(current.highestAcceptedSequence, manifest.releaseSequence),
        )
    }

    private fun persistSelection(manifest: PackManifest, env: PackEnvironment): Boolean {
        val store = selectionStore ?: return false
        val fingerprint = manifest.consentFingerprint()
        val existing = store.choice(manifest.id)
        val consents = LinkedHashMap(existing?.consents.orEmpty())
        consents[manifest.version] = fingerprint
        return store.save(
            PackChoice(
                packId = manifest.id,
                selectedVersion = manifest.version,
                consentFingerprint = fingerprint,
                enabled = true,
                tombstoned = false,
                consentedAtEpochMs = env.nowEpochMs,
                purpose = existing?.purpose?.takeIf { PackSelectionStore.isValidPurpose(it) } ?: PackSelectionStore.DEFAULT_PURPOSE,
                consents = consents,
            )
        )
    }

    // ---------------------------------------------------------------------------------------------
    // Leases, disable/enable, uninstall, cleanup
    // ---------------------------------------------------------------------------------------------

    fun acquireLease(packId: String, version: String? = null): PackLease {
        val resolvedVersion = version ?: synchronized(stateLock) {
            readActivation(packId)?.activeVersion
        } ?: throw IllegalStateException("pack '$packId' has no active version to lease")
        return coordinator.acquireLease(packId, resolvedVersion) { drainCleanupAfterLease(packId) }
    }

    fun activeLeaseCount(packId: String, version: String? = null): Int =
        coordinator.activeLeaseCount(packId, version)

    private fun drainCleanupAfterLease(packId: String) {
        runCatching {
            runBlocking {
                coordinator.withExclusive {
                    synchronized(stateLock) { cleanupPendingLocked(packId, nowProvider()) }
                }
            }
        }
    }

    fun registerExternalSelection(packId: String, path: Path) {
        synchronized(stateLock) {
            externalSelections.getOrPut(packId) { LinkedHashSet() }.add(PackFiles.pathKey(path))
        }
    }

    fun uninstall(packId: String): PackUninstallResult = runBlocking {
        coordinator.withExclusive {
            synchronized(stateLock) {
                if (!PackPathRules.validatePackId(packId).ok) {
                    return@withExclusive PackUninstallResult.Rejected(PackFailureCode.INVALID_ID, "invalid pack id '$packId'")
                }
                val activation = loadActivationForUpdate(packId)
                    ?: return@withExclusive PackUninstallResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt for '$packId' is corrupt")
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
                        consents = currentChoice?.consents.orEmpty(),
                    )
                )
                val scheduled = activation.copy(
                    activeVersion = null,
                    previousVersion = null,
                    activeManifestSha256 = null,
                    previousManifestSha256 = null,
                    disabled = true,
                    tombstoned = true,
                    pendingCleanup = versions.isNotEmpty(),
                    cleanupVersions = versions,
                    updatedEpochMs = nowProvider(),
                )
                val scheduledWritten = commitActivation(scheduled, activation.generation)
                    ?: return@withExclusive PackUninstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist scheduled cleanup receipt")
                val removed = ArrayList<String>()
                val remaining = ArrayList<String>()
                for (version in versions) {
                    if (coordinator.hasLease(packId, version)) {
                        remaining.add(version)
                    } else if (removeOwnedVersionLocked(packId, version)) {
                        removed.add(version)
                    } else {
                        remaining.add(version)
                    }
                }
                val finalActivation = scheduled.copy(
                    pendingCleanup = remaining.isNotEmpty(),
                    cleanupVersions = remaining,
                    updatedEpochMs = nowProvider(),
                )
                if (commitActivation(finalActivation, scheduledWritten.generation) == null) {
                    return@withExclusive PackUninstallResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist cleanup completion receipt")
                }
                if (remaining.isEmpty()) {
                    PackUninstallResult.Removed(packId, removed)
                } else {
                    PackUninstallResult.ScheduledCleanup(packId, remaining)
                }
            }
        }
    }

    fun disable(packId: String): Boolean = runBlocking {
        coordinator.withExclusive {
            synchronized(stateLock) {
                val activation = loadActivationForUpdate(packId) ?: return@withExclusive false
                val updated = activation.copy(disabled = true, tombstoned = true, updatedEpochMs = nowProvider())
                if (commitActivation(updated, activation.generation) == null) return@withExclusive false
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
                        consents = existing?.consents.orEmpty(),
                    )
                )
                true
            }
        }
    }

    fun enable(
        packId: String,
        env: PackEnvironment,
        consent: Boolean,
        confirmTombstone: Boolean = false,
    ): PackEnableResult = runBlocking {
        coordinator.withExclusive {
            synchronized(stateLock) {
                if (!consent) {
                    return@withExclusive PackEnableResult.Rejected(PackFailureCode.CONSENT_REQUIRED, "enabling a pack requires explicit consent")
                }
                val activation = loadActivationForUpdate(packId)
                    ?: return@withExclusive PackEnableResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt for '$packId' is missing or corrupt")
                if (activation.tombstoned && !confirmTombstone) {
                    return@withExclusive PackEnableResult.Rejected(PackFailureCode.TOMBSTONED, "pack '$packId' is tombstoned; explicit confirmation is required")
                }
                val active = activation.activeVersion
                    ?: return@withExclusive PackEnableResult.Rejected(PackFailureCode.NOT_INSTALLED, "pack '$packId' has no active version")
                activationIntegrityIssue(packId, activation)?.let { issue ->
                    return@withExclusive PackEnableResult.Rejected(mapHealthCode(issue.health), "pack '$packId' activation integrity failed: ${issue.message}")
                }
                val verify = verifyVersionLocked(packId, active, env)
                if (verify.health != PackHealth.READY || verify.manifest == null) {
                    return@withExclusive PackEnableResult.Rejected(mapHealthCode(verify.health), "pack '$packId@$active' cannot be enabled: ${verify.message}")
                }
                if (!validator.supports(verify.manifest.role)) {
                    return@withExclusive PackEnableResult.Rejected(
                        PackFailureCode.PROBE_FAILED,
                        "no role-specific validator is available for '${verify.manifest.role.wire}'",
                    )
                }
                dependencyClosureIssue(verify.manifest, env, HashSet(), LinkedHashSet())?.let { issue ->
                    return@withExclusive PackEnableResult.Rejected(issue.code, "pack '$packId@$active' cannot be enabled: ${issue.message}")
                }
                val updated = activation.copy(disabled = false, tombstoned = false, updatedEpochMs = env.nowEpochMs)
                if (commitActivation(updated, activation.generation) == null) {
                    return@withExclusive PackEnableResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist activation receipt")
                }
                val store = selectionStore
                if (store != null) {
                    val existing = store.choice(packId)
                    val fingerprint = verify.manifest.consentFingerprint()
                    val consents = LinkedHashMap(existing?.consents.orEmpty())
                    consents[active] = fingerprint
                    store.save(
                        PackChoice(
                            packId = packId,
                            selectedVersion = active,
                            consentFingerprint = fingerprint,
                            enabled = true,
                            tombstoned = false,
                            consentedAtEpochMs = env.nowEpochMs,
                            purpose = existing?.purpose?.takeIf { PackSelectionStore.isValidPurpose(it) } ?: PackSelectionStore.DEFAULT_PURPOSE,
                            consents = consents,
                        )
                    )
                }
                PackEnableResult.Enabled(packId, active)
            }
        }
    }

    private fun cleanupPendingLocked(packId: String, nowEpochMs: Long) {
        val activation = readActivation(packId) ?: return
        if (activation.cleanupVersions.isEmpty()) {
            if (activation.pendingCleanup && commitActivation(activation.copy(pendingCleanup = false, updatedEpochMs = nowEpochMs), activation.generation) == null) {
                // best effort normalization
            }
            return
        }
        val remaining = ArrayList<String>()
        for (version in activation.cleanupVersions) {
            if (coordinator.hasLease(packId, version)) {
                remaining.add(version)
                continue
            }
            if (!removeOwnedVersionLocked(packId, version)) remaining.add(version)
        }
        val updated = activation.copy(
            pendingCleanup = remaining.isNotEmpty(),
            cleanupVersions = remaining,
            updatedEpochMs = nowEpochMs,
        )
        if (remaining != activation.cleanupVersions || activation.pendingCleanup != updated.pendingCleanup) {
            commitActivation(updated, activation.generation)
        }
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
                    var seen = 0
                    val it = stream.iterator()
                    while (it.hasNext()) {
                        val p = it.next()
                        if (++seen > catalog.limits.maxFiles * 8 + 64) break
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
                val deleted = try {
                    faults.beforeDeleteFile(target)
                    Files.deleteIfExists(target)
                } catch (_: Throwable) {
                    false
                }
                if (!deleted) removedAll = false
            }
        }
        if (!removedAll) return false
        val ownerMarker = vdir.resolve(PackFiles.OWNER_MARKER)
        val stagingMarker = vdir.resolve(PackFiles.STAGING_MARKER)
        try {
            if (Files.exists(ownerMarker, LinkOption.NOFOLLOW_LINKS)) faults.beforeDeleteFile(ownerMarker)
            Files.deleteIfExists(ownerMarker)
            if (Files.exists(stagingMarker, LinkOption.NOFOLLOW_LINKS)) faults.beforeDeleteFile(stagingMarker)
            Files.deleteIfExists(stagingMarker)
        } catch (_: Throwable) {
            return false
        }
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
        val (activationExists, activation) = synchronized(stateLock) {
            activationFileExists(packId) to readActivation(packId)
        }
        if (activation == null) {
            return if (activationExists) {
                PackResolveResult.Unavailable(PackFailureCode.IO_ERROR, PackHealth.CORRUPT, "activation receipt is corrupt")
            } else {
                PackResolveResult.Unavailable(PackFailureCode.NOT_INSTALLED, PackHealth.NOT_INSTALLED, "pack is not installed")
            }
        }
        if (activation.disabled) {
            return PackResolveResult.Unavailable(PackFailureCode.TOMBSTONED, PackHealth.DISABLED, "pack is disabled")
        }
        if (activation.tombstoned) {
            return PackResolveResult.Unavailable(PackFailureCode.TOMBSTONED, PackHealth.TOMBSTONED, "pack is tombstoned")
        }
        if (activation.pendingCleanup || activation.cleanupVersions.isNotEmpty()) {
            return PackResolveResult.Unavailable(PackFailureCode.NOT_INSTALLED, PackHealth.PENDING_REMOVAL, "pack removal is pending lease drain")
        }
        activationIntegrityIssue(packId, activation)?.let { issue ->
            return PackResolveResult.Unavailable(mapHealthCode(issue.health), issue.health, issue.message)
        }
        val active = activation.activeVersion
            ?: return PackResolveResult.Unavailable(PackFailureCode.NOT_INSTALLED, PackHealth.NOT_INSTALLED, "pack has no active version")
        val verify = verifyVersionLocked(packId, active, env)
        val manifest = verify.manifest
        val receipt = verify.receipt
        if (verify.health != PackHealth.READY || manifest == null || receipt == null) {
            return PackResolveResult.Unavailable(mapHealthCode(verify.health), verify.health, verify.message)
        }
        profileAdmissionIssue(packId, manifest)?.let { issue ->
            return PackResolveResult.Unavailable(issue.code, issue.health, issue.message)
        }
        dependencyClosureIssue(manifest, env, HashSet(), LinkedHashSet())?.let { issue ->
            return PackResolveResult.Unavailable(issue.code, issue.health, issue.message)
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

    fun revalidate(packId: String, env: PackEnvironment): PackRevalidateRecord = runBlocking {
        coordinator.withExclusive {
            synchronized(stateLock) {
                if (!PackPathRules.validatePackId(packId).ok) {
                    return@withExclusive PackRevalidateRecord(packId, null, null, PackHealth.CORRUPT, PackRemediation.NONE, "invalid pack id")
                }
                val activationExists = activationFileExists(packId)
                val activation = if (activationExists) readActivation(packId) else null
                if (!activationExists) {
                    return@withExclusive PackRevalidateRecord(packId, null, null, PackHealth.NOT_INSTALLED, PackRemediation.NONE, "pack is not installed")
                }
                if (activation == null) {
                    return@withExclusive PackRevalidateRecord(packId, null, null, PackHealth.CORRUPT, PackRemediation.REINSTALL, "activation receipt is corrupt")
                }
                if (activation.cleanupVersions.isNotEmpty() || activation.pendingCleanup) {
                    return@withExclusive PackRevalidateRecord(
                        packId,
                        activation.activeVersion,
                        activation.previousVersion,
                        PackHealth.PENDING_REMOVAL,
                        PackRemediation.WAIT_FOR_LEASE,
                        "uninstall is waiting for leases to drain",
                    )
                }
                if (activation.tombstoned && activation.activeVersion == null) {
                    return@withExclusive PackRevalidateRecord(packId, null, null, PackHealth.TOMBSTONED, PackRemediation.NONE, "pack is tombstoned")
                }
                val active = activation.activeVersion
                if (active == null) {
                    return@withExclusive PackRevalidateRecord(packId, null, activation.previousVersion, PackHealth.NOT_INSTALLED, PackRemediation.NONE, "pack has no active version")
                }
                val integrityIssue = activationIntegrityIssue(packId, activation)
                val verify = if (integrityIssue != null) {
                    VersionVerification(PackHealth.CORRUPT, "activation integrity failed: ${integrityIssue.message}")
                } else {
                    verifyVersionLocked(packId, active, env)
                }
                var health = verify.health
                var message = verify.message
                if (integrityIssue != null) {
                    health = PackHealth.CORRUPT
                    message = integrityIssue.message
                } else if (activation.disabled) {
                    health = PackHealth.DISABLED
                    message = "pack is disabled"
                } else if (activation.tombstoned) {
                    health = PackHealth.TOMBSTONED
                    message = "pack is tombstoned"
                } else if (health == PackHealth.READY) {
                    val verifyManifest = verify.manifest
                    if (verifyManifest != null) {
                        profileAdmissionIssue(packId, verifyManifest)?.let { issue ->
                            health = when (issue.code) {
                                PackFailureCode.TOMBSTONED -> PackHealth.TOMBSTONED
                                else -> PackHealth.DISABLED
                            }
                            message = issue.message
                        }
                        if (health == PackHealth.READY) {
                            dependencyClosureIssue(verifyManifest, env, HashSet(), LinkedHashSet())?.let { issue ->
                                health = issue.health
                                message = issue.message
                            }
                        }
                    }
                }
                var fellBackTo: String? = null
                val previousVersion = activation.previousVersion
                // Never rewrite/fall back from an activation receipt whose recorded digest is corrupt:
                // tampering must remain observable instead of being masked by a fallback commit.
                if (integrityIssue == null && (health == PackHealth.CORRUPT || health == PackHealth.MISSING) && previousVersion != null) {
                    val previous = previousVersion
                    val prevVerify = verifyVersionLocked(packId, previous, env)
                    val prevReceipt = prevVerify.receipt
                    val prevClosure = prevVerify.manifest?.let { dependencyClosureIssue(it, env, HashSet(), LinkedHashSet()) }
                    if (prevVerify.health == PackHealth.READY && prevReceipt != null && prevClosure == null) {
                        val updated = activation.copy(
                            activeVersion = previous,
                            activeManifestSha256 = prevReceipt.manifestSha256,
                            previousVersion = null,
                            previousManifestSha256 = null,
                            updatedEpochMs = env.nowEpochMs,
                        )
                        if (commitActivation(updated, activation.generation) != null) {
                            val existingChoice = selectionStore?.choice(packId)
                            if (existingChoice != null) {
                                selectionStore?.save(existingChoice.copy(selectedVersion = previous))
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
        }
    }

    /** Explicit rollback to the still-trusted, compatible previous version; swaps active/previous. */
    fun rollback(packId: String, env: PackEnvironment): PackRollbackResult = runBlocking {
        coordinator.withExclusive {
            synchronized(stateLock) {
                val activation = loadActivationForUpdate(packId)
                    ?: return@withExclusive PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt is missing or corrupt")
                val previous = activation.previousVersion
                    ?: return@withExclusive PackRollbackResult.Rejected(PackFailureCode.NO_PREVIOUS_VERSION, "pack '$packId' has no previous version")
                activationIntegrityIssue(packId, activation)?.let { issue ->
                    return@withExclusive PackRollbackResult.Rejected(mapHealthCode(issue.health), "activation integrity failed: ${issue.message}")
                }
                val prevVerify = verifyVersionLocked(packId, previous, env)
                val prevManifest = prevVerify.manifest
                val prevReceipt = prevVerify.receipt
                if (prevVerify.health != PackHealth.READY || prevManifest == null || prevReceipt == null) {
                    return@withExclusive PackRollbackResult.Rejected(
                        mapHealthCode(prevVerify.health),
                        "previous version $packId@$previous is not trusted/compatible: ${prevVerify.message}",
                    )
                }
                if (!validator.supports(prevManifest.role)) {
                    return@withExclusive PackRollbackResult.Rejected(
                        PackFailureCode.PROBE_FAILED,
                        "no role-specific validator is available for '${prevManifest.role.wire}'",
                    )
                }
                dependencyClosureIssue(prevManifest, env, HashSet(), LinkedHashSet())?.let { issue ->
                    return@withExclusive PackRollbackResult.Rejected(issue.code, "previous version $packId@$previous dependency closure failed: ${issue.message}")
                }
                val oldActive = activation.activeVersion
                val oldSha = activation.activeManifestSha256
                val updated = activation.copy(
                    activeVersion = previous,
                    activeManifestSha256 = prevReceipt.manifestSha256,
                    previousVersion = if (oldActive != null && oldActive != previous) oldActive else activation.previousVersion,
                    previousManifestSha256 = if (oldActive != null && oldActive != previous) oldSha else activation.previousManifestSha256,
                    updatedEpochMs = env.nowEpochMs,
                )
                if (commitActivation(updated, activation.generation) == null) {
                    return@withExclusive PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist rollback activation receipt")
                }
                val existing = selectionStore?.choice(packId)
                if (existing != null) {
                    selectionStore?.save(existing.copy(selectedVersion = previous))
                } else {
                    selectionStore?.save(
                        PackChoice(
                            packId = packId,
                            selectedVersion = previous,
                            consentFingerprint = null,
                            enabled = false,
                            tombstoned = updated.tombstoned,
                            consentedAtEpochMs = 0L,
                        )
                    )
                }
                PackRollbackResult.Activated(packId, previous)
            }
        }
    }

    /** Explicit recovery to a still-trusted previous version, dropping the failed active slot. */
    fun recoverPrevious(packId: String, env: PackEnvironment): PackRollbackResult = runBlocking {
        coordinator.withExclusive {
            synchronized(stateLock) {
                val activation = loadActivationForUpdate(packId)
                    ?: return@withExclusive PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "activation receipt is missing or corrupt")
                val previous = activation.previousVersion
                    ?: return@withExclusive PackRollbackResult.Rejected(PackFailureCode.NO_PREVIOUS_VERSION, "pack '$packId' has no previous version")
                val recordedPrevDigest = activation.previousManifestSha256
                val recordedPrevReceipt = readReceipt(packId, previous)
                if (recordedPrevReceipt != null &&
                    (recordedPrevDigest == null || !Sha256.constantTimeEqualsHex(recordedPrevDigest, recordedPrevReceipt.manifestSha256))
                ) {
                    return@withExclusive PackRollbackResult.Rejected(
                        PackFailureCode.CONFLICTING_IDENTITY,
                        "activation recorded previous manifest digest for $packId@$previous does not match the signed receipt",
                    )
                }
                val activeSlot = activation.activeVersion
                if (activeSlot != null) {
                    val activeReceipt = readReceipt(packId, activeSlot)
                    if (activeReceipt != null) {
                        val recordedActiveDigest = activation.activeManifestSha256
                        if (recordedActiveDigest == null ||
                            !Sha256.constantTimeEqualsHex(recordedActiveDigest, activeReceipt.manifestSha256)
                        ) {
                            return@withExclusive PackRollbackResult.Rejected(
                                PackFailureCode.CONFLICTING_IDENTITY,
                                "activation recorded active manifest digest for $packId@$activeSlot does not match the signed receipt",
                            )
                        }
                        if (activation.highestAcceptedSequence < activeReceipt.releaseSequence) {
                            return@withExclusive PackRollbackResult.Rejected(
                                PackFailureCode.CONFLICTING_IDENTITY,
                                "activation release-sequence floor is below the active receipt sequence",
                            )
                        }
                    }
                }
                val prevVerify = verifyVersionLocked(packId, previous, env)
                val prevManifest = prevVerify.manifest
                val prevReceipt = prevVerify.receipt
                if (prevVerify.health != PackHealth.READY || prevManifest == null || prevReceipt == null) {
                    return@withExclusive PackRollbackResult.Rejected(
                        mapHealthCode(prevVerify.health),
                        "previous version $packId@$previous is not trusted/compatible: ${prevVerify.message}",
                    )
                }
                if (!validator.supports(prevManifest.role)) {
                    return@withExclusive PackRollbackResult.Rejected(
                        PackFailureCode.PROBE_FAILED,
                        "no role-specific validator is available for '${prevManifest.role.wire}'",
                    )
                }
                dependencyClosureIssue(prevManifest, env, HashSet(), LinkedHashSet())?.let { issue ->
                    return@withExclusive PackRollbackResult.Rejected(issue.code, "previous version $packId@$previous dependency closure failed: ${issue.message}")
                }
                val updated = activation.copy(
                    activeVersion = previous,
                    activeManifestSha256 = prevReceipt.manifestSha256,
                    previousVersion = null,
                    previousManifestSha256 = null,
                    updatedEpochMs = env.nowEpochMs,
                )
                if (commitActivation(updated, activation.generation) == null) {
                    return@withExclusive PackRollbackResult.Rejected(PackFailureCode.IO_ERROR, "cannot persist recovery activation receipt")
                }
                val existing = selectionStore?.choice(packId)
                if (existing != null) {
                    selectionStore?.save(existing.copy(selectedVersion = previous))
                } else {
                    selectionStore?.save(
                        PackChoice(
                            packId = packId,
                            selectedVersion = previous,
                            consentFingerprint = null,
                            enabled = false,
                            tombstoned = updated.tombstoned,
                            consentedAtEpochMs = 0L,
                        )
                    )
                }
                PackRollbackResult.Activated(packId, previous)
            }
        }
    }

    /**
     * Re-checks every active pack against [env]. An active pack that became incompatible (e.g. after
     * an app rollback) switches to its compatible previous version when one is still trusted;
     * otherwise it is held disabled with a tombstone so it cannot silently activate/reinstall.
     */
    fun enforceCompatibility(env: PackEnvironment): List<PackCompatibilityDisable> = runBlocking {
        coordinator.withExclusive {
            synchronized(stateLock) {
                val out = ArrayList<PackCompatibilityDisable>()
                for (packId in installedPackIds()) {
                    val activation = readActivation(packId) ?: continue
                    val active = activation.activeVersion ?: continue
                    if (activation.pendingCleanup || activation.cleanupVersions.isNotEmpty()) continue
                    val verify = verifyVersionLocked(packId, active, env)
                    val verifyManifest = verify.manifest
                    val closureIssue = if (verify.health == PackHealth.READY && verifyManifest != null) {
                        dependencyClosureIssue(verifyManifest, env, HashSet(), LinkedHashSet())
                    } else {
                        null
                    }
                    if (verify.health != PackHealth.INCOMPATIBLE && closureIssue == null) continue
                    var switched = false
                    val previous = activation.previousVersion
                    if (previous != null && previous != active) {
                        val prevVerify = verifyVersionLocked(packId, previous, env)
                        val prevManifest = prevVerify.manifest
                        val prevReceipt = prevVerify.receipt
                        val prevClosure = prevManifest?.let { dependencyClosureIssue(it, env, HashSet(), LinkedHashSet()) }
                        if (prevVerify.health == PackHealth.READY && prevManifest != null && prevReceipt != null && prevClosure == null &&
                            validator.supports(prevManifest.role)
                        ) {
                            val updated = activation.copy(
                                activeVersion = previous,
                                activeManifestSha256 = prevReceipt.manifestSha256,
                                previousVersion = null,
                                previousManifestSha256 = null,
                                updatedEpochMs = env.nowEpochMs,
                            )
                            if (commitActivation(updated, activation.generation) != null) {
                                val existingChoice = selectionStore?.choice(packId)
                                if (existingChoice != null) {
                                    selectionStore?.save(existingChoice.copy(selectedVersion = previous))
                                }
                                switched = true
                                out.add(
                                    PackCompatibilityDisable(
                                        packId = packId,
                                        version = active,
                                        code = PackFailureCode.UNSUPPORTED_APP,
                                        message = "switched $packId from incompatible $active to compatible $previous",
                                        switchedToVersion = previous,
                                        disabled = updated.disabled || updated.tombstoned,
                                    )
                                )
                            }
                        }
                    }
                    if (!switched) {
                        val updated = activation.copy(disabled = true, tombstoned = true, updatedEpochMs = env.nowEpochMs)
                        commitActivation(updated, activation.generation)
                        val existing = selectionStore?.choice(packId)
                        selectionStore?.save(
                            PackChoice(
                                packId = packId,
                                selectedVersion = active,
                                consentFingerprint = existing?.consentFingerprint,
                                enabled = false,
                                tombstoned = true,
                                consentedAtEpochMs = existing?.consentedAtEpochMs ?: 0L,
                                purpose = existing?.purpose ?: PackSelectionStore.DEFAULT_PURPOSE,
                                consents = existing?.consents.orEmpty(),
                            )
                        )
                        out.add(
                            PackCompatibilityDisable(
                                packId = packId,
                                version = active,
                                code = PackFailureCode.UNSUPPORTED_APP,
                                message = "disabled incompatible $packId@$active: ${closureIssue?.message ?: verify.message}",
                                switchedToVersion = null,
                                disabled = true,
                            )
                        )
                    }
                }
                out
            }
        }
    }

    fun installedRecords(env: PackEnvironment): List<PackInstalledRecord> = synchronized(stateLock) {
        val records = ArrayList<PackInstalledRecord>()
        for (packId in installedPackIds()) {
            val activation = readActivation(packId)
            val active = activation?.activeVersion
            val previous = activation?.previousVersion
            val cleanupVersions = activation?.cleanupVersions.orEmpty().toSet()
            val versions = LinkedHashSet<String>()
            cleanupVersions.forEach { versions.add(it) }
            active?.let { versions.add(it) }
            previous?.let { versions.add(it) }
            val packDir = packDir(packId)
            if (Files.isDirectory(packDir, LinkOption.NOFOLLOW_LINKS)) {
                runCatching {
                    Files.list(packDir).use { stream ->
                        var seen = 0
                        val it = stream.iterator()
                        while (it.hasNext()) {
                            val p = it.next()
                            if (++seen > catalog.limits.maxFiles * 8 + 64) break
                            val name = p.fileName?.toString() ?: continue
                            if (PackVersions.isValid(name) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) versions.add(name)
                        }
                    }
                }
            }
            val integrityIssue = activation?.let { activationIntegrityIssue(packId, it) }
            for (version in versions) {
                val verify = verifyVersionLocked(packId, version, env)
                val manifest = verify.manifest ?: catalog.manifest(packId, version)
                val receipt = verify.receipt ?: readReceipt(packId, version)
                val isActive = version == active
                val isPrevious = version == previous
                val pendingCleanup = version in cleanupVersions
                var health = verify.health
                var message = verify.message
                if (pendingCleanup) {
                    health = PackHealth.PENDING_REMOVAL
                    message = "uninstall cleanup is pending for $packId@$version"
                } else if ((isActive || isPrevious) && integrityIssue != null) {
                    health = PackHealth.CORRUPT
                    message = integrityIssue.message
                } else if (isActive && activation != null) {
                    when {
                        activation.disabled -> {
                            health = PackHealth.DISABLED
                            message = "pack is disabled"
                        }
                        activation.tombstoned -> {
                            health = PackHealth.TOMBSTONED
                            message = "pack is tombstoned"
                        }
                    }
                    if (health == PackHealth.READY && manifest != null) {
                        profileAdmissionIssue(packId, manifest)?.let { issue ->
                            health = if (issue.code == PackFailureCode.TOMBSTONED) PackHealth.TOMBSTONED else PackHealth.DISABLED
                            message = issue.message
                        }
                    }
                }
                var closureBroken = false
                if (health == PackHealth.READY && manifest != null) {
                    dependencyClosureIssue(manifest, env, HashSet(), LinkedHashSet())?.let { issue ->
                        health = issue.health
                        message = issue.message
                        closureBroken = true
                    }
                }
                val profileOk = if (isActive && manifest != null) profileAdmissionIssue(packId, manifest) == null else false
                val enabled = isActive && activation != null && !activation.disabled && !activation.tombstoned &&
                    !pendingCleanup && profileOk && !closureBroken
                records.add(
                    PackInstalledRecord(
                        packId = packId,
                        version = version,
                        manifest = manifest,
                        active = isActive,
                        previous = isPrevious,
                        enabled = enabled,
                        tombstoned = activation?.tombstoned == true,
                        pendingCleanup = pendingCleanup,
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

    fun recover(): PackRecoveryReport = runBlocking {
        coordinator.withExclusive { synchronized(stateLock) { recoverLocked() } }
    }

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
            val tmpChildren = ArrayList<Path>()
            runCatching {
                Files.list(tmpRoot).use { stream ->
                    val it = stream.iterator()
                    var seen = 0
                    while (it.hasNext()) {
                        val child = it.next()
                        if (++seen > catalog.limits.maxFiles * 8 + 64) break
                        tmpChildren.add(child)
                    }
                }
            }
            for (child in tmpChildren) {
                val name = child.fileName?.toString() ?: continue
                if (PackFiles.isLinkOrReparsePoint(child)) continue
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS)) {
                    val stagingMarker = PackMarkerCodec.read(child.resolve(PackFiles.STAGING_MARKER))
                    val ownerMarker = if (stagingMarker == null) {
                        PackMarkerCodec.read(child.resolve(PackFiles.OWNER_MARKER))
                    } else {
                        null
                    }
                    val marker = stagingMarker ?: ownerMarker
                    val ownedStaging = (stagingMarker != null && stagingMarker.kind == "staging") ||
                        (ownerMarker != null && ownerMarker.kind == "installed")
                    // Never delete a staging transaction that is still live in this process.
                    val liveTransaction = marker != null && coordinator.isTransactionLive(marker.txId)
                    if (ownedStaging && !liveTransaction) {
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
                    val it = stream.iterator()
                    var seen = 0
                    while (it.hasNext()) {
                        val p = it.next()
                        if (++seen > catalog.limits.maxFiles * 8 + 64) break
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
            val pendingVersions = activation?.cleanupVersions.orEmpty()
            val cleanupPending = activation != null && (pendingVersions.isNotEmpty() || activation.pendingCleanup)
            val keep = HashSet<String>()
            activation?.activeVersion?.let { keep.add(it) }
            activation?.previousVersion?.let { keep.add(it) }
            if (activation?.pendingCleanup == true || pendingVersions.isNotEmpty()) {
                activation?.cleanupVersions?.forEach { keep.add(it) }
            }
            // Orphan owned version directories.
            val versionDirs = ArrayList<Path>()
            runCatching {
                Files.list(packDir).use { stream ->
                    val it = stream.iterator()
                    var seen = 0
                    while (it.hasNext()) {
                        val p = it.next()
                        if (++seen > catalog.limits.maxFiles * 8 + 64) break
                        val name = p.fileName?.toString()
                        if (name != null && PackVersions.isValid(name) && Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) {
                            versionDirs.add(p)
                        }
                    }
                }
            }
            val versionsWithDirs = HashSet<String>()
            for (vdir in versionDirs) {
                val version = vdir.fileName.toString()
                versionsWithDirs.add(version)
                if (version in keep) continue
                if (coordinator.hasLease(packId, version)) {
                    keep.add(version)
                    continue
                }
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
                if (removed) removedOrphans.add("$packId/$version") else errors.add("failed to remove orphan $packId/$version")
            }
            // Pending cleanup drains for unleased versions; failed removals remain durable.
            val activationSnapshot = activation
            if (activationSnapshot != null && cleanupPending) {
                val remaining = ArrayList<String>()
                for (version in activationSnapshot.cleanupVersions) {
                    if (coordinator.hasLease(packId, version)) {
                        remaining.add(version)
                        continue
                    }
                    if (!removeOwnedVersionLocked(packId, version)) remaining.add(version)
                }
                val updated = activationSnapshot.copy(
                    pendingCleanup = remaining.isNotEmpty(),
                    cleanupVersions = remaining,
                    updatedEpochMs = nowProvider(),
                )
                if (commitActivation(updated, activationSnapshot.generation) != null) {
                    if (remaining.isEmpty()) completedCleanups.add(packId) else errors.add("owned cleanup for '$packId' left pending versions: ${remaining.joinToString(",")}")
                } else {
                    errors.add("cannot persist cleanup state for '$packId'")
                }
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
        if (manifest.releaseSequence != receipt.releaseSequence) {
            return VersionVerification(PackHealth.CORRUPT, "receipt release sequence does not match signed manifest", manifest, receipt)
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
        // Detect unlisted files/symlinks inside the installed version directory with bounded streaming.
        val maxVisited = catalog.limits.maxFiles * 8 + 1024
        val maxWalkDepth = (catalog.limits.maxPathLength / 2).coerceAtLeast(8)
        val walkResult = runCatching {
            Files.walk(vdir, maxWalkDepth).use { stream ->
                val it = stream.iterator()
                var visited = 0
                while (it.hasNext()) {
                    val p = it.next()
                    if (++visited > maxVisited) return@use false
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
            return VersionVerification(PackHealth.CORRUPT, "installed directory contains unlisted files or links or exceeds traversal budget", manifest, receipt)
        }
        return VersionVerification(PackHealth.READY, "verified", manifest, receipt)
    }

    // ---------------------------------------------------------------------------------------------
    // Activation integrity, profile admission, dependency closure and transactional commits
    // ---------------------------------------------------------------------------------------------

    private fun acceptedSequenceFloor(packId: String, activation: PackActivation?): Long {
        var floor = activation?.highestAcceptedSequence ?: 0L
        activation?.activeVersion?.let { v -> readReceipt(packId, v)?.let { floor = maxOf(floor, it.releaseSequence) } }
        activation?.previousVersion?.let { v -> readReceipt(packId, v)?.let { floor = maxOf(floor, it.releaseSequence) } }
        activation?.cleanupVersions?.forEach { v -> readReceipt(packId, v)?.let { floor = maxOf(floor, it.releaseSequence) } }
        return floor
    }

    private fun activationIntegrityIssue(packId: String, activation: PackActivation): PackIssue? {
        val active = activation.activeVersion
        if (active != null) {
            val receipt = readReceipt(packId, active)
                ?: return PackIssue(PackFailureCode.IO_ERROR, PackHealth.CORRUPT, "activation references $packId@$active but its receipt is missing/corrupt")
            if (activation.activeManifestSha256 == null ||
                !Sha256.constantTimeEqualsHex(activation.activeManifestSha256, receipt.manifestSha256)
            ) {
                return PackIssue(PackFailureCode.CONFLICTING_IDENTITY, PackHealth.CORRUPT, "activation recorded manifest digest for $packId@$active does not match the signed receipt")
            }
            if (activation.highestAcceptedSequence < receipt.releaseSequence) {
                return PackIssue(PackFailureCode.CONFLICTING_IDENTITY, PackHealth.CORRUPT, "activation release-sequence floor is below the recorded active receipt sequence")
            }
        }
        val previous = activation.previousVersion
        if (previous != null) {
            val receipt = readReceipt(packId, previous)
                ?: return PackIssue(PackFailureCode.IO_ERROR, PackHealth.CORRUPT, "activation references previous $packId@$previous but its receipt is missing/corrupt")
            if (activation.previousManifestSha256 == null ||
                !Sha256.constantTimeEqualsHex(activation.previousManifestSha256, receipt.manifestSha256)
            ) {
                return PackIssue(PackFailureCode.CONFLICTING_IDENTITY, PackHealth.CORRUPT, "activation recorded previous manifest digest for $packId@$previous does not match the signed receipt")
            }
        }
        return null
    }

    private fun profileAdmissionIssue(packId: String, manifest: PackManifest): PackIssue? {
        val store = selectionStore
            ?: return PackIssue(PackFailureCode.CONSENT_REQUIRED, PackHealth.DISABLED, "no profile selection store is configured")
        val choice = store.choice(packId)
            ?: return PackIssue(PackFailureCode.CONSENT_REQUIRED, PackHealth.DISABLED, "pack '$packId' is not admitted for this profile")
        if (!PackSelectionStore.isValidPurpose(choice.purpose) || choice.purpose != PackSelectionStore.DEFAULT_PURPOSE) {
            return PackIssue(PackFailureCode.CONSENT_REQUIRED, PackHealth.DISABLED, "profile consent purpose is not valid for pack admission")
        }
        if (choice.tombstoned) {
            return PackIssue(PackFailureCode.TOMBSTONED, PackHealth.TOMBSTONED, "pack is disabled/tombstoned for this profile")
        }
        if (!choice.enabled) {
            return PackIssue(PackFailureCode.TOMBSTONED, PackHealth.DISABLED, "pack is disabled for this profile")
        }
        if (choice.selectedVersion != null && choice.selectedVersion != manifest.version) {
            return PackIssue(PackFailureCode.NOT_INSTALLED, PackHealth.DISABLED, "profile selects '${choice.selectedVersion}', not '${manifest.version}'")
        }
        val fingerprint = manifest.consentFingerprint()
        val consented = choice.consentFingerprint == fingerprint || choice.consents[manifest.version] == fingerprint
        if (!consented) {
            return PackIssue(PackFailureCode.CONSENT_REQUIRED, PackHealth.DISABLED, "explicit purpose-scoped profile consent is required for $packId@${manifest.version}")
        }
        return null
    }

    private fun dependencyClosureIssue(
        manifest: PackManifest,
        env: PackEnvironment,
        visited: MutableSet<String>,
        stack: MutableSet<String>,
    ): PackIssue? {
        if (!stack.add(manifest.id)) {
            return PackIssue(PackFailureCode.DEPENDENCY_CYCLE, PackHealth.INCOMPATIBLE, "dependency cycle involving '${manifest.id}'")
        }
        try {
            for (dep in manifest.requiredDependencies()) {
                val depActivation = readActivation(dep.id)
                    ?: return PackIssue(PackFailureCode.MISSING_DEPENDENCY, PackHealth.MISSING, "required dependency '${dep.id}' is not installed")
                if (depActivation.pendingCleanup || depActivation.cleanupVersions.isNotEmpty()) {
                    return PackIssue(PackFailureCode.MISSING_DEPENDENCY, PackHealth.MISSING, "required dependency '${dep.id}' is pending removal")
                }
                val depVersion = depActivation.activeVersion
                    ?: return PackIssue(PackFailureCode.MISSING_DEPENDENCY, PackHealth.MISSING, "required dependency '${dep.id}' has no active version")
                if (depActivation.disabled || depActivation.tombstoned) {
                    return PackIssue(PackFailureCode.MISSING_DEPENDENCY, PackHealth.DISABLED, "required dependency '${dep.id}' is not active")
                }
                if (!dep.range.contains(depVersion)) {
                    return PackIssue(
                        PackFailureCode.INCOMPATIBLE_DEPENDENCY,
                        PackHealth.INCOMPATIBLE,
                        "dependency '${dep.id}' version '$depVersion' is outside ${dep.range.describe()}",
                    )
                }
                activationIntegrityIssue(dep.id, depActivation)?.let { issue ->
                    return PackIssue(PackFailureCode.INCOMPATIBLE_DEPENDENCY, PackHealth.CORRUPT, "dependency '${dep.id}' activation is inconsistent: ${issue.message}")
                }
                val depVerify = verifyVersionLocked(dep.id, depVersion, env)
                val depManifest = depVerify.manifest
                if (depVerify.health != PackHealth.READY || depManifest == null) {
                    return PackIssue(
                        PackFailureCode.INCOMPATIBLE_DEPENDENCY,
                        PackHealth.INCOMPATIBLE,
                        "dependency '${dep.id}@$depVersion' is not ready: ${depVerify.message}",
                    )
                }
                profileAdmissionIssue(dep.id, depManifest)?.let { issue ->
                    val code = if (issue.code == PackFailureCode.CONSENT_REQUIRED) PackFailureCode.CONSENT_REQUIRED else PackFailureCode.MISSING_DEPENDENCY
                    return PackIssue(code, issue.health, "dependency '${dep.id}': ${issue.message}")
                }
                if (dep.id !in visited) {
                    visited.add(dep.id)
                    dependencyClosureIssue(depManifest, env, visited, stack)?.let { nested ->
                        return PackIssue(nested.code, nested.health, "dependency '${dep.id}': ${nested.message}")
                    }
                }
            }
        } finally {
            stack.remove(manifest.id)
        }
        return null
    }

    private fun commitActivation(next: PackActivation, expectedGeneration: Long): PackActivation? {
        if (!PackPathRules.validatePackId(next.packId).ok) return null
        val target = activationPath(next.packId)
        if (PackFiles.hasReparsePointUnder(normalizedRoot, target)) return null
        val exists = activationFileExists(next.packId)
        val currentGeneration = if (exists) {
            readActivation(next.packId)?.generation ?: return null
        } else {
            0L
        }
        if (currentGeneration != expectedGeneration) return null
        val updated = next.copy(generation = expectedGeneration + 1)
        val written = PackFiles.writeAtomic(target, PackActivationCodec.encode(updated)) { source, destination ->
            faults.beforeAtomicMove(source, destination)
        }
        return if (written) updated else null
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
                val it = stream.iterator()
                var seen = 0
                while (it.hasNext()) {
                    val p = it.next()
                    if (++seen > MAX_PACK_DIRECTORIES + 16) break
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
        if (message.contains("more than") || message.contains("traversal exceeds") || message.contains("maxdepth")) {
            return PackFailureCode.LIMIT_EXCEEDED
        }
        return PackFailureCode.IO_ERROR
    }

    companion object {
        private const val MAX_PACK_DIRECTORIES = 4096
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
