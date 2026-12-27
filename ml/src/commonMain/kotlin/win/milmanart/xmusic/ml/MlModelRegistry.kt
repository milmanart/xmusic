package win.milmanart.xmusic.ml

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.platformLocked
import kotlin.math.round

/**
 * Versioned blob store used by [MlModelRegistry].
 *
 * Staging contract: [writeStaged] writes files under an isolated staging namespace; [commitStaged]
 * atomically replaces all installed files of `(modelId, version)` with the staged set (a previous
 * working copy of the same key must remain intact if commit fails); [abortStaged] drops staged
 * data after failure/cancellation. [InMemoryArtifactStore] is the deterministic reference
 * implementation for tests and contract demos; a durable platform adapter would wrap the app's
 * private files directory (temp files + atomic rename) behind the same interface.
 */
interface ArtifactStore {
    suspend fun writeStaged(modelId: String, version: String, stagingId: String, name: String, bytes: ByteArray)
    suspend fun commitStaged(modelId: String, version: String, stagingId: String)
    suspend fun abortStaged(modelId: String, version: String, stagingId: String)
    suspend fun listInstalled(modelId: String, version: String): List<String>
    suspend fun readInstalled(modelId: String, version: String, name: String): ByteArray?
    suspend fun deleteInstalled(modelId: String, version: String)

    /**
     * Durable install receipt (the exact set of files committed for `(modelId, version)`).
     * Implementations MUST persist it alongside the installed files so a fresh registry instance
     * can verify that no required file was lost; [deleteInstalled] must remove it too.
     */
    suspend fun writeReceipt(modelId: String, version: String, receipt: String)
    suspend fun readReceipt(modelId: String, version: String): String?

    /**
     * Commits the staged files and their install receipt as one unit. Stores should override this to
     * publish both atomically; the default keeps older stores source-compatible.
     */
    suspend fun commitStagedWithReceipt(
        modelId: String,
        version: String,
        stagingId: String,
        receipt: String,
    ) {
        commitStaged(modelId, version, stagingId)
        writeReceipt(modelId, version, receipt)
    }
}

/**
 * Thread-safe in-memory [ArtifactStore] for tests, fakes and contract demos. Stores copies of byte
 * arrays; commit swaps the whole installed file map atomically under a lock.
 */
class InMemoryArtifactStore : ArtifactStore {
    private val lock = Any()
    private val installed = LinkedHashMap<Pair<String, String>, Map<String, ByteArray>>()
    private val receipts = LinkedHashMap<Pair<String, String>, String>()
    private val staged = LinkedHashMap<Triple<String, String, String>, MutableMap<String, ByteArray>>()

    override suspend fun writeStaged(modelId: String, version: String, stagingId: String, name: String, bytes: ByteArray) {
        platformLocked(lock) {
            staged.getOrPut(Triple(modelId, version, stagingId)) { LinkedHashMap() }[name] = bytes.copyOf()
        }
    }

    override suspend fun commitStaged(modelId: String, version: String, stagingId: String) {
        platformLocked(lock) {
            val files = staged.remove(Triple(modelId, version, stagingId))
                ?: throw MlArtifactException("nothing staged for $modelId@$version staging=$stagingId")
            installed[modelId to version] = files.mapValues { it.value.copyOf() }
        }
    }

    override suspend fun abortStaged(modelId: String, version: String, stagingId: String) {
        platformLocked(lock) { staged.remove(Triple(modelId, version, stagingId)); Unit }
    }

    override suspend fun listInstalled(modelId: String, version: String): List<String> =
        platformLocked(lock) { installed[modelId to version]?.keys?.toList().orEmpty() }

    override suspend fun readInstalled(modelId: String, version: String, name: String): ByteArray? =
        platformLocked(lock) { installed[modelId to version]?.get(name)?.copyOf() }

    override suspend fun deleteInstalled(modelId: String, version: String) {
        platformLocked(lock) {
            installed.remove(modelId to version)
            receipts.remove(modelId to version)
            Unit
        }
    }

    override suspend fun writeReceipt(modelId: String, version: String, receipt: String) {
        platformLocked(lock) { receipts[modelId to version] = receipt }
    }

    override suspend fun readReceipt(modelId: String, version: String): String? =
        platformLocked(lock) { receipts[modelId to version] }

    override suspend fun commitStagedWithReceipt(
        modelId: String,
        version: String,
        stagingId: String,
        receipt: String,
    ) {
        platformLocked(lock) {
            val files = staged.remove(Triple(modelId, version, stagingId))
                ?: throw MlArtifactException("nothing staged for $modelId@$version staging=$stagingId")
            installed[modelId to version] = files.mapValues { it.value.copyOf() }
            receipts[modelId to version] = receipt
        }
    }

    /** Test hook: number of files currently sitting in staging namespaces (must be 0 after abort/commit). */
    internal fun stagedFileCount(): Int = platformLocked(lock) { staged.values.sumOf { it.size } }

    /** Test hook: simulate on-disk corruption/tampering of an installed file. */
    internal fun tamperInstalled(modelId: String, version: String, name: String, transform: (ByteArray) -> ByteArray) {
        platformLocked(lock) {
            val files = installed[modelId to version] ?: error("not installed: $modelId@$version")
            val copy = LinkedHashMap(files)
            val current = copy[name] ?: error("no installed file '$name'")
            copy[name] = transform(current.copyOf())
            installed[modelId to version] = copy
        }
    }

    /** Test hook: overwrite installed files without touching staging (e.g. remove a plugin file). */
    internal fun removeInstalled(modelId: String, version: String, name: String) {
        platformLocked(lock) {
            val files = installed[modelId to version] ?: error("not installed: $modelId@$version")
            val copy = LinkedHashMap(files)
            copy.remove(name)
            installed[modelId to version] = copy
        }
    }
}

/** One verified artifact file of a [VerifiedModel]. [locator] is an opaque handle for runtime adapters. */
@ConsistentCopyVisibility
data class VerifiedArtifact internal constructor(
    val name: String,
    val role: ArtifactRole,
    val sizeBytes: Long,
    val sha256: String,
    val locator: String,
)

/**
 * Proof that a trusted descriptor's artifacts were size- and SHA-256-verified and installed by
 * [MlModelRegistry]. Constructor is module-internal so other modules cannot forge a verified model:
 * obtain one from [MlModelRegistry.resolve], [MlModelRegistry.install] or [MlModelRegistry.activate].
 */
@ConsistentCopyVisibility
data class VerifiedModel internal constructor(
    val descriptor: ModelDescriptor,
    val artifacts: List<VerifiedArtifact>,
) {
    val modelId: String get() = descriptor.id
    val version: String get() = descriptor.version

    /** Primary model artifact file. Always present for a model built by the registry. */
    val modelArtifact: VerifiedArtifact
        get() = artifacts.firstOrNull { it.role == ArtifactRole.MODEL }
            ?: error("verified model ${descriptor.id}@${descriptor.version} has no MODEL artifact")

    val totalBytes: Long get() = artifacts.sumOf { it.sizeBytes }

    fun artifact(name: String): VerifiedArtifact? = artifacts.firstOrNull { it.name == name }
}

/** Consent summary for a model download; mirrors [win.milmanart.xmusic.capability.FeatureState.NeedsConsent]. */
data class ConsentOffer(
    val modelId: String,
    val version: String,
    val requiredBytes: Long,
    val fileCount: Int,
    val summary: String,
)

/** Progress of a consented install; [bytesDone]/[bytesTotal] count verified bytes across files. */
data class InstallProgress(
    val modelId: String,
    val version: String,
    val fileName: String,
    val bytesDone: Long,
    val bytesTotal: Long,
)

/** Result of [MlModelRegistry.install]. */
sealed interface InstallResult {
    data class Installed(val model: VerifiedModel) : InstallResult
    data class NeedsConsent(val offer: ConsentOffer) : InstallResult
    data class Rejected(val failure: ArtifactFailure, val message: String, val file: String? = null) : InstallResult
}

/** Result of verifying an installed version's files against the trusted manifest. */
sealed interface VerificationResult {
    val modelId: String
    val version: String

    data class Valid(
        override val modelId: String,
        override val version: String,
        val fileCount: Int,
        val totalBytes: Long,
    ) : VerificationResult

    data class Invalid(
        override val modelId: String,
        override val version: String,
        val failure: ArtifactFailure,
        val message: String,
        val file: String? = null,
    ) : VerificationResult
}

/** Result of [MlModelRegistry.activate] and [MlModelRegistry.rollback]. */
sealed interface ActivationResult {
    data class Activated(val model: VerifiedModel) : ActivationResult
    data class Rejected(val failure: ArtifactFailure, val message: String) : ActivationResult
}

/** Result of [MlModelRegistry.resolve]. */
sealed interface ResolveResult {
    /** Active version is installed and verified. */
    data class Ready(val model: VerifiedModel) : ResolveResult

    /**
     * Active version was corrupted, so the registry atomically fell back to the previous verified
     * version (which becomes active). [corruptedVersion] and [failure] explain what was rejected.
     */
    data class FellBack(
        val model: VerifiedModel,
        val corruptedVersion: String,
        val failure: ArtifactFailure,
        val message: String,
    ) : ResolveResult

    data class NotInstalled(val modelId: String) : ResolveResult

    /** Active version is corrupted and no previous verified version exists. */
    data class Corrupted(
        val modelId: String,
        val version: String,
        val failure: ArtifactFailure,
        val message: String,
    ) : ResolveResult
}

/** Entry of [MlModelRegistry.list]. */
data class ModelListing(
    val descriptor: ModelDescriptor,
    val installed: Boolean,
    val active: Boolean,
    val previous: Boolean,
)

/**
 * Trusted model registry: resolves trusted manifest descriptors, verifies and installs artifacts
 * atomically, tracks active/previous versions and supports activate/rollback/list/resolve.
 *
 * Consent / zero-I/O guarantee: [install] performs no store or source access when `consent` is
 * false — it validates the descriptor/compatibility in memory and returns [InstallResult.NeedsConsent]
 * with a [ConsentOffer]. [ArtifactSource.open] is only called after consent is granted explicitly.
 *
 * Integrity guarantee: files are streamed and verified (declared size is a hard byte cap, SHA-256
 * computed incrementally) into a staging namespace; only after every required file verifies is the
 * staging set committed and the active version switched. Any failure or cancellation aborts staging
 * and leaves the previous active version untouched. [resolve] re-verifies installed bytes and falls
 * back to the previous verified version if the active copy was corrupted.
 *
 * This class performs no platform I/O itself and has no Android/JVM dependencies.
 */
class MlModelRegistry(
    manifest: ModelManifest,
    private val store: ArtifactStore = InMemoryArtifactStore(),
    private val verifier: ArtifactVerifier = ArtifactVerifier(),
) {
    private val lock = Any()
    private val lifecycleMutex = Mutex()
    private val limits: ArtifactLimits = verifier.limits
    private val manifestErrors: List<String> = manifest.structuralErrors()
    private val trusted: Map<Pair<String, String>, ModelDescriptor>
    private val invalidEntries: Map<Pair<String, String>, ArtifactViolation>
    private val activeVersions = LinkedHashMap<String, String>()
    private val previousVersions = LinkedHashMap<String, String>()
    /** Set of files installed for each version by this registry instance (receipt for re-verification). */
    private val installedFiles = LinkedHashMap<Pair<String, String>, Set<String>>()
    private var stagingCounter = 0L

    init {
        val map = LinkedHashMap<Pair<String, String>, ModelDescriptor>()
        val invalid = LinkedHashMap<Pair<String, String>, ArtifactViolation>()
        if (manifest.schemaVersion == ModelManifest.SCHEMA_VERSION) {
            val counts = manifest.models.groupingBy { it.id to it.version }.eachCount()
            for (d in manifest.models) {
                val key = d.id to d.version
                if (counts[key] != 1) continue // ambiguous duplicates are never trusted
                val violations = verifier.validateDescriptor(d)
                if (violations.isEmpty()) {
                    map[key] = d
                } else {
                    invalid[key] = violations.first()
                }
            }
        }
        trusted = map
        invalidEntries = invalid
    }

    private fun untrustedRejection(modelId: String, version: String): Pair<ArtifactFailure, String> {
        val invalid = invalidEntries[modelId to version]
        return if (invalid != null) {
            invalid.failure to invalid.message
        } else {
            ArtifactFailure.UNTRUSTED_DESCRIPTOR to "model $modelId@$version is not in the trusted manifest"
        }
    }

    /** Structural errors found in the manifest passed to the constructor (empty = clean manifest). */
    fun structuralErrors(): List<String> = manifestErrors

    /** Trusted descriptors in manifest order. Invalid/duplicate entries are excluded. */
    val descriptors: List<ModelDescriptor> get() = trusted.values.toList()

    fun descriptor(modelId: String, version: String): ModelDescriptor? = trusted[modelId to version]

    /** Trusted versions of [modelId], ascending by [MlVersion]. */
    fun versions(modelId: String): List<ModelDescriptor> =
        trusted.values.filter { it.id == modelId }.sortedWith { a, b -> MlVersion.compare(a.version, b.version) }

    fun latest(modelId: String): ModelDescriptor? = versions(modelId).lastOrNull()

    /** Compatibility of a trusted descriptor with [device]; untrusted descriptors report [ArtifactFailure.UNTRUSTED_DESCRIPTOR]. */
    fun compatibility(modelId: String, version: String, device: ComputeDevice): CompatibilityResult {
        val descriptor = descriptor(modelId, version)
            ?: return CompatibilityResult(
                listOf(CompatibilityIssue(ArtifactFailure.UNTRUSTED_DESCRIPTOR, "model $modelId@$version is not in the trusted manifest"))
            )
        return MlCompatibility.check(descriptor, device, limits)
    }

    /**
     * Builds the consent offer (required bytes/files) without any I/O. Returns `null` for an
     * untrusted descriptor. When [device] is provided only files applicable to it are counted.
     */
    fun consentOffer(modelId: String, version: String, device: ComputeDevice? = null): ConsentOffer? {
        val descriptor = descriptor(modelId, version) ?: return null
        val files = verifier.requiredFiles(descriptor, device)
        val bytes = files.sumOf { it.sizeBytes }
        return ConsentOffer(
            modelId = modelId,
            version = version,
            requiredBytes = bytes,
            fileCount = files.size,
            summary = "Download ${formatByteCount(bytes)} ($modelId $version)",
        )
    }

    fun activeVersion(modelId: String): String? = platformLocked(lock) { activeVersions[modelId] }

    fun previousVersion(modelId: String): String? = platformLocked(lock) { previousVersions[modelId] }

    /**
     * Installs [modelId]/[version] for [device] from [source] into [store].
     *
     * Order of checks: trusted descriptor → structural/limits validation → device compatibility →
     * consent. With `consent = false` this returns [InstallResult.NeedsConsent] and touches neither
     * [source] nor [store]. With `consent = true` every required file is streamed, size/SHA-256
     * verified, staged, committed atomically and activated. Previous active version is preserved on
     * any rejection, mismatch or cancellation ([CancellationException] is rethrown after cleanup).
     */
    suspend fun install(
        modelId: String,
        version: String,
        device: ComputeDevice,
        consent: Boolean,
        source: ArtifactSource,
        stagingId: String = newStagingId(),
        onProgress: (InstallProgress) -> Unit = {},
    ): InstallResult {
        val descriptor = descriptor(modelId, version)
        if (descriptor == null) {
            val (failure, message) = untrustedRejection(modelId, version)
            val file = invalidEntries[modelId to version]?.file
            return InstallResult.Rejected(failure, message, file)
        }
        val violations = verifier.validateDescriptor(descriptor)
        if (violations.isNotEmpty()) {
            val v = violations.first()
            return InstallResult.Rejected(v.failure, v.message, v.file)
        }
        val compat = MlCompatibility.check(descriptor, device, limits)
        if (!compat.compatible) {
            val issue = compat.issues.first()
            return InstallResult.Rejected(issue.failure, issue.message, issue.file)
        }
        val files = verifier.requiredFiles(descriptor, device)
        val totalBytes = files.sumOf { it.sizeBytes }
        val offer = ConsentOffer(
            modelId = modelId,
            version = version,
            requiredBytes = totalBytes,
            fileCount = files.size,
            summary = "Download ${formatByteCount(totalBytes)} ($modelId $version)",
        )
        if (!consent) return InstallResult.NeedsConsent(offer)

        // From here on explicit consent exists: source and store may be used.
        var done = 0L
        val verified = ArrayList<Pair<ModelFile, ByteArray>>(files.size)
        try {
            for (file in files) {
                val before = done
                val result = verifier.fetchAndVerify(descriptor, file, source) { n ->
                    onProgress(InstallProgress(modelId, version, file.name, before + n, totalBytes))
                }
                when (result) {
                    is FetchResult.Failed -> {
                        abortQuietly(modelId, version, stagingId)
                        return InstallResult.Rejected(result.failure, result.message, file.name)
                    }
                    is FetchResult.Ok -> {
                        verified.add(file to result.bytes)
                        done += file.sizeBytes
                        onProgress(InstallProgress(modelId, version, file.name, done, totalBytes))
                    }
                }
            }
            for ((file, bytes) in verified) {
                store.writeStaged(modelId, version, stagingId, file.name, bytes)
            }
            store.commitStagedWithReceipt(modelId, version, stagingId, encodeReceipt(files.map { it.name }))
        } catch (e: CancellationException) {
            withContext(NonCancellable) { abortQuietly(modelId, version, stagingId) }
            throw e
        } catch (t: Throwable) {
            abortQuietly(modelId, version, stagingId)
            return InstallResult.Rejected(
                ArtifactFailure.IO_ERROR,
                "install of $modelId@$version failed: ${t.message ?: t::class.simpleName}",
            )
        }

        val artifacts = verified.map { (file, _) ->
            VerifiedArtifact(
                name = file.name,
                role = file.role,
                sizeBytes = file.sizeBytes,
                sha256 = file.sha256,
                locator = artifactLocator(descriptor.id, version, file.name),
            )
        }
        val model = VerifiedModel(descriptor, artifacts)
        lifecycleMutex.lock()
        try {
            platformLocked(lock) { installedFiles[modelId to version] = files.map { it.name }.toSet() }
            activateLocked(modelId, version)
        } finally {
            lifecycleMutex.unlock()
        }
        return InstallResult.Installed(model)
    }

    /**
     * Verifies the installed files of [modelId]/[version] against the trusted manifest (size + SHA-256).
     * When [device] is given, also checks compatibility and that all files required for that device
     * (e.g. its architecture-specific plugin) are installed.
     */
    suspend fun verifyInstalled(
        modelId: String,
        version: String,
        device: ComputeDevice? = null,
    ): VerificationResult {
        val descriptor = descriptor(modelId, version)
            ?: return VerificationResult.Invalid(
                modelId, version, ArtifactFailure.UNTRUSTED_DESCRIPTOR,
                "model $modelId@$version is not in the trusted manifest",
            )
        val violations = verifier.validateDescriptor(descriptor)
        if (violations.isNotEmpty()) {
            val v = violations.first()
            return VerificationResult.Invalid(modelId, version, v.failure, v.message, v.file)
        }
        if (device != null) {
            val compat = MlCompatibility.check(descriptor, device, limits)
            if (!compat.compatible) {
                val issue = compat.issues.first()
                return VerificationResult.Invalid(modelId, version, issue.failure, issue.message, issue.file)
            }
        }
        val installed = try {
            store.listInstalled(modelId, version)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return VerificationResult.Invalid(
                modelId, version, ArtifactFailure.IO_ERROR,
                "cannot list installed files of $modelId@$version: ${t.message ?: t::class.simpleName}",
            )
        }
        if (installed.isEmpty()) {
            return VerificationResult.Invalid(
                modelId, version, ArtifactFailure.MISSING_FILE,
                "model $modelId@$version is not installed",
            )
        }
        val installedSet = installed.toSet()
        val expected = descriptor.effectiveFiles().filter { it.role != ArtifactRole.DERIVED_CACHE && !it.optional }
        val expectedNames = expected.map { it.name }.toSet()
        val receiptRaw = try {
            store.readReceipt(modelId, version)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return VerificationResult.Invalid(
                modelId, version, ArtifactFailure.IO_ERROR,
                "cannot read install receipt of $modelId@$version: ${t.message ?: t::class.simpleName}",
            )
        }
        val storedReceipt = if (receiptRaw == null) null else decodeReceipt(receiptRaw)
        if (receiptRaw != null && storedReceipt == null) {
            return VerificationResult.Invalid(
                modelId, version, ArtifactFailure.MISSING_FILE,
                "install receipt of $modelId@$version is malformed",
            )
        }
        val memoryReceipt = platformLocked(lock) { installedFiles[modelId to version] }
        val receipt = storedReceipt ?: memoryReceipt
        val primary = descriptor.primaryModelFile()
        if (primary == null || primary.name !in installedSet) {
            return VerificationResult.Invalid(
                modelId, version, ArtifactFailure.MISSING_FILE,
                "primary model file '${primary?.name ?: "?"}' is missing from installed $modelId@$version",
                primary?.name,
            )
        }
        if (receipt != null) {
            for (name in receipt) {
                if (name !in installedSet) {
                    return VerificationResult.Invalid(
                        modelId, version, ArtifactFailure.MISSING_FILE,
                        "installed file '$name' is missing from $modelId@$version",
                        name,
                    )
                }
                if (name !in expectedNames) {
                    return VerificationResult.Invalid(
                        modelId, version, ArtifactFailure.MISSING_FILE,
                        "install receipt lists unknown or optional file '$name' for $modelId@$version",
                        name,
                    )
                }
            }
            val coverageError = receiptCoverageError(descriptor, expected, receipt)
            if (coverageError != null) {
                return VerificationResult.Invalid(modelId, version, ArtifactFailure.MISSING_FILE, coverageError)
            }
        } else {
            // No durable or in-memory receipt (e.g. a fresh registry instance): be conservative and
            // require every mandatory non-optional file of the descriptor to be present. Ambiguous
            // arch-specific subsets are rejected instead of silently treated as a complete install.
            for (file in expected) {
                if (file.name !in installedSet) {
                    return VerificationResult.Invalid(
                        modelId, version, ArtifactFailure.MISSING_FILE,
                        "required file '${file.name}' is missing from $modelId@$version (no install receipt)",
                        file.name,
                    )
                }
            }
        }
        if (device != null) {
            for (file in verifier.requiredFiles(descriptor, device)) {
                if (file.name !in installedSet || (receipt != null && file.name !in receipt)) {
                    return VerificationResult.Invalid(
                        modelId, version, ArtifactFailure.MISSING_FILE,
                        "required file '${file.name}' is missing for device ${device.id}",
                        file.name,
                    )
                }
            }
        }
        val filesToVerify = if (receipt != null) {
            expected.filter { it.name in receipt }
        } else {
            expected
        }
        var verifiedFiles = 0
        var totalBytes = 0L
        for (file in filesToVerify) {
            if (file.name !in installedSet) continue
            val bytes = try {
                store.readInstalled(modelId, version, file.name)
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                return VerificationResult.Invalid(
                    modelId, version, ArtifactFailure.IO_ERROR,
                    "cannot read installed file '${file.name}': ${t.message ?: t::class.simpleName}",
                    file.name,
                )
            }
            when (val check = verifier.verifyInstalledBytes(file, bytes)) {
                is FileCheck.Failed -> return VerificationResult.Invalid(modelId, version, check.failure, check.message, file.name)
                FileCheck.Ok -> {
                    verifiedFiles++
                    totalBytes += file.sizeBytes
                }
            }
        }
        return VerificationResult.Valid(modelId, version, verifiedFiles, totalBytes)
    }

    /**
     * Verifies [modelId]/[version] is installed (and compatible with [device] if given), makes it
     * active and remembers the previously active version as rollback target.
     */
    suspend fun activate(
        modelId: String,
        version: String,
        device: ComputeDevice? = null,
    ): ActivationResult {
        lifecycleMutex.lock()
        try {
            if (descriptor(modelId, version) == null) {
                val (failure, message) = untrustedRejection(modelId, version)
                return ActivationResult.Rejected(failure, message)
            }
            if (device != null) {
                val compat = compatibility(modelId, version, device)
                if (!compat.compatible) {
                    val issue = compat.issues.first()
                    return ActivationResult.Rejected(issue.failure, issue.message)
                }
            }
            val check = verifyInstalled(modelId, version, device)
            if (check is VerificationResult.Invalid) return ActivationResult.Rejected(check.failure, check.message)
            val model = buildVerified(modelId, version)
                ?: return ActivationResult.Rejected(
                    ArtifactFailure.NOT_INSTALLED,
                    "installed files of $modelId@$version cannot be resolved",
                )
            activateLocked(modelId, version)
            return ActivationResult.Activated(model)
        } finally {
            lifecycleMutex.unlock()
        }
    }

    /**
     * Switches [modelId] back to its previous version if that version is installed and still
     * verifies. Leaves the active version untouched when there is no usable previous version.
     */
    suspend fun rollback(modelId: String): ActivationResult {
        lifecycleMutex.lock()
        try {
            val (active, target) = platformLocked(lock) { activeVersions[modelId] to previousVersions[modelId] }
            if (target == null || target == active) {
                return ActivationResult.Rejected(
                    ArtifactFailure.NO_PREVIOUS_VERSION,
                    "model $modelId has no previous version to roll back to",
                )
            }
            val check = verifyInstalled(modelId, target)
            if (check is VerificationResult.Invalid) {
                return ActivationResult.Rejected(
                    check.failure,
                    "previous version $target is not usable: ${check.message}",
                )
            }
            val model = buildVerified(modelId, target)
                ?: return ActivationResult.Rejected(
                    ArtifactFailure.NOT_INSTALLED,
                    "installed files of $modelId@$target cannot be resolved",
                )
            platformLocked(lock) {
                // Re-check under the lock: a concurrent activation cannot slip in while lifecycleMutex is held,
                // but keep the CAS guard for defensive correctness.
                if (activeVersions[modelId] == active) {
                    val current = activeVersions[modelId]
                    if (current != null && current != target) previousVersions[modelId] = current
                    activeVersions[modelId] = target
                }
            }
            if (platformLocked(lock) { activeVersions[modelId] } != target) {
                return ActivationResult.Rejected(
                    ArtifactFailure.IO_ERROR,
                    "active version of $modelId changed while rolling back",
                )
            }
            return ActivationResult.Activated(model)
        } finally {
            lifecycleMutex.unlock()
        }
    }

    /**
     * Resolves the active verified model for [modelId], re-verifying installed bytes. If the active
     * copy is corrupted but the previous version still verifies, the registry rolls back to it and
     * returns [ResolveResult.FellBack]; otherwise [ResolveResult.Corrupted]. Never performs I/O
     * beyond reading installed files from [store].
     */
    suspend fun resolve(modelId: String): ResolveResult {
        lifecycleMutex.lock()
        try {
            val (active, previous) = platformLocked(lock) { activeVersions[modelId] to previousVersions[modelId] }
            if (active == null) return ResolveResult.NotInstalled(modelId)
            val activeCheck = verifyInstalled(modelId, active)
            if (activeCheck is VerificationResult.Valid) {
                val model = buildVerified(modelId, active)
                if (model != null) return ResolveResult.Ready(model)
            }
            val invalid = activeCheck as? VerificationResult.Invalid
            val failure = invalid?.failure ?: ArtifactFailure.IO_ERROR
            val message = invalid?.message ?: "installed files of $modelId@$active cannot be resolved"
            if (previous != null && previous != active) {
                val previousCheck = verifyInstalled(modelId, previous)
                if (previousCheck is VerificationResult.Valid) {
                    val previousModel = buildVerified(modelId, previous)
                    if (previousModel != null) {
                        val swapped = platformLocked(lock) {
                            if (activeVersions[modelId] == active) {
                                activeVersions[modelId] = previous
                                previousVersions.remove(modelId)
                                true
                            } else {
                                false
                            }
                        }
                        if (swapped) {
                            return ResolveResult.FellBack(
                                model = previousModel,
                                corruptedVersion = active,
                                failure = failure,
                                message = message,
                            )
                        }
                        return ResolveResult.Corrupted(
                            modelId, active, failure,
                            "active version of $modelId changed concurrently while resolving",
                        )
                    }
                }
            }
            return ResolveResult.Corrupted(modelId, active, failure, message)
        } finally {
            lifecycleMutex.unlock()
        }
    }

    /** Lists every trusted descriptor with its installed/active/previous status. */
    suspend fun list(): List<ModelListing> {
        val (active, previous, descriptors) = platformLocked(lock) {
            Triple(activeVersions.toMap(), previousVersions.toMap(), trusted.values.toList())
        }
        return descriptors.map { d ->
            val installed = try {
                store.listInstalled(d.id, d.version).isNotEmpty()
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                false
            }
            ModelListing(
                descriptor = d,
                installed = installed,
                active = active[d.id] == d.version,
                previous = previous[d.id] == d.version,
            )
        }
    }

    private fun activateLocked(modelId: String, version: String) {
        platformLocked(lock) {
            val current = activeVersions[modelId]
            if (current != null && current != version) previousVersions[modelId] = current
            activeVersions[modelId] = version
        }
    }

    private suspend fun buildVerified(modelId: String, version: String): VerifiedModel? {
        val descriptor = descriptor(modelId, version) ?: return null
        val installed = try {
            store.listInstalled(modelId, version).toSet()
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            return null
        }
        val storedRaw = try {
            store.readReceipt(modelId, version)
        } catch (t: Throwable) {
            if (t is CancellationException) throw t
            null
        }
        val receipt = if (storedRaw != null) {
            decodeReceipt(storedRaw) ?: return null
        } else {
            platformLocked(lock) { installedFiles[modelId to version] }
        }
        val expected = descriptor.effectiveFiles().filter { it.role != ArtifactRole.DERIVED_CACHE && !it.optional }
        if (receipt == null && expected.any { it.name !in installed }) return null
        if (receipt != null && receiptCoverageError(descriptor, expected, receipt) != null) return null
        val files = expected
            .filter { it.name in installed }
            .filter { receipt == null || it.name in receipt }
        if (files.none { it.role == ArtifactRole.MODEL }) return null
        val artifacts = files.map { file ->
            VerifiedArtifact(
                name = file.name,
                role = file.role,
                sizeBytes = file.sizeBytes,
                sha256 = file.sha256,
                locator = artifactLocator(descriptor.id, version, file.name),
            )
        }
        return VerifiedModel(descriptor, artifacts)
    }

    /**
     * A durable receipt records the exact required files installed for one device. For device-less
     * verification it must cover every mandatory arch-neutral file and exactly one complete
     * architecture group (when the descriptor has arch-specific mandatory files); a partial or
     * ambiguous arch subset is rejected.
     */
    private fun receiptCoverageError(
        descriptor: ModelDescriptor,
        expected: List<ModelFile>,
        receipt: Set<String>,
    ): String? {
        val byArch = LinkedHashMap<String, MutableList<ModelFile>>()
        for (file in expected) {
            if (file.arch == null) {
                if (file.name !in receipt) {
                    return "required file '${file.name}' is missing from the install receipt of " +
                        "${descriptor.id}@${descriptor.version}"
                }
            } else {
                byArch.getOrPut(file.arch.lowercase()) { ArrayList() }.add(file)
            }
        }
        if (byArch.isEmpty()) return null
        val touched = byArch.filterValues { group -> group.any { it.name in receipt } }
        if (touched.isEmpty()) {
            return "install receipt of ${descriptor.id}@${descriptor.version} has no complete architecture group"
        }
        if (touched.size > 1) {
            return "install receipt of ${descriptor.id}@${descriptor.version} mixes architectures " +
                touched.keys.sorted().joinToString(", ")
        }
        val (arch, group) = touched.entries.single()
        for (file in group) {
            if (file.name !in receipt) {
                return "required file '${file.name}' for architecture $arch is missing from the install " +
                    "receipt of ${descriptor.id}@${descriptor.version}"
            }
        }
        return null
    }

    private fun encodeReceipt(names: Collection<String>): String =
        RECEIPT_HEADER + "\n" + names.sorted().joinToString("\n")

    /** Returns the listed names, or null when the receipt is malformed. Caller treats null raw as absent. */
    private fun decodeReceipt(raw: String): Set<String>? {
        val lines = raw.split('\n')
        if (lines.isEmpty() || lines[0] != RECEIPT_HEADER) return null
        val names = lines.drop(1).map { it.trimEnd('\r') }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return null
        return names.toSet()
    }

    private fun newStagingId(): String = platformLocked(lock) { "staging-${++stagingCounter}" }

    private companion object {
        const val RECEIPT_HEADER = "xmusic-ml-receipt-v1"
    }

    private suspend fun abortQuietly(modelId: String, version: String, stagingId: String) {
        try {
            store.abortStaged(modelId, version, stagingId)
        } catch (e: CancellationException) {
            // Best-effort cleanup on an already cancelled coroutine; caller wraps in NonCancellable.
        } catch (_: Throwable) {
            // Aborting staging must never hide the original failure.
        }
    }

    private fun artifactLocator(modelId: String, version: String, name: String): String =
        "artifact://$modelId/$version/$name"
}

/** Human-readable byte count using 1024-based units (deterministic, locale-independent). */
fun formatByteCount(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return "${trim1(kb)} KB"
    val mb = kb / 1024.0
    if (mb < 1024.0) return "${trim1(mb)} MB"
    return "${trim1(mb / 1024.0)} GB"
}

private fun trim1(value: Double): String {
    val rounded = round(value * 10.0) / 10.0
    val asLong = rounded.toLong()
    return if (rounded == asLong.toDouble()) asLong.toString() else rounded.toString()
}
