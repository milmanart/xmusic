package win.milmanart.xmusic.ml

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.platformLocked
import java.nio.file.Path

/** Stable remediation hints for path-free UI views (UI maps these to localized actions). */
enum class FocusModelRemediation(val code: String) {
    NONE("none"),
    REQUEST_CONSENT("request_consent"),
    INSTALL_FROM_APPROVED_SOURCE("install_from_approved_source"),
    REPAIR_ARTIFACT("repair_artifact"),
    ROLLBACK_VERSION("rollback_version"),
    UPDATE_APP_OR_RUNTIME("update_app_or_runtime"),
}

/** Lifecycle/verification state of one Focus model version in the managed store. */
enum class FocusModelState {
    /** Descriptor is not trusted by the manifest/verifier (duplicate, malformed, unsafe path...). */
    UNTRUSTED,
    /** Trusted descriptor but its model/schema/audio contract is not supported by this bridge. */
    UNSUPPORTED_SCHEMA,
    /** Structurally valid but incompatible with the current device (ABI/runtime/precision/memory). */
    INCOMPATIBLE,
    /** Trusted, compatible, not installed: requires explicit consent before any source is opened. */
    NEEDS_CONSENT,
    /** Installed and hash-verified, not currently active. */
    INSTALLED,
    /** Active version, installed and hash-verified. */
    ACTIVE,
    /** Previous rollback version, installed and hash-verified. */
    PREVIOUS,
    /** Installed files failed verification (missing/tampered). */
    CORRUPTED,
}

enum class FocusModelVerification { NOT_INSTALLED, VERIFIED, INVALID }

/** Path-free consent offer view for one model version. */
data class FocusModelConsentView(
    val modelId: String,
    val version: String,
    val requiredBytes: Long,
    val fileCount: Int,
    val summary: String,
)

/** Path-free model descriptor/state view. Never contains filesystem paths or raw installation roots. */
data class FocusModelView(
    val packId: String,
    val packVersion: String,
    val modelId: String,
    val version: String,
    val task: ModelTask,
    val format: ModelFormat,
    val precision: Precision,
    val sizeBytes: Long,
    val sha256: String,
    val schema: String,
    val audioGrid: String?,
    val installed: Boolean,
    val active: Boolean,
    val previous: Boolean,
    val rollbackAvailable: Boolean,
    val compatible: Boolean,
    val compatibilityIssues: List<String>,
    val verification: FocusModelVerification,
    val state: FocusModelState,
    val failure: ArtifactFailure?,
    val reasonCode: ReasonCode?,
    val remediation: FocusModelRemediation,
    val consent: FocusModelConsentView?,
    val message: String,
)

/** Path-free pack summary. */
data class FocusPackView(
    val packId: String,
    val packVersion: String,
    val enabled: Boolean,
    val modelCount: Int,
    val trustedModelCount: Int,
    val structuralErrors: List<String>,
)

/** Complete path-free inventory for one device profile. */
data class FocusModelInventory(
    val deviceId: String,
    val deviceLabel: String,
    val packs: List<FocusPackView>,
    val models: List<FocusModelView>,
    val activeModelId: String?,
    val activeVersion: String?,
    val activeUsable: Boolean,
    val structuralErrors: List<String>,
) {
    fun activeView(): FocusModelView? = models.firstOrNull { it.active }

    fun compatibleConsentCandidates(): List<FocusModelView> =
        models.filter { it.state == FocusModelState.NEEDS_CONSENT && it.compatible && it.consent != null }
}

/**
 * One local pack entry that contributes model descriptors. Packs are discovered/installed by the
 * host pack catalog (Wave 4a-P) or embedded as app assets; this catalog only validates/verifies
 * their model manifest and never downloads or opens a network source on its own.
 */
data class FocusModelPack(
    val packId: String,
    val packVersion: String,
    val manifest: ModelManifest,
    val enabled: Boolean = true,
    /** Path-free provenance label for diagnostics (e.g. "bundled", "managed-pack"). */
    val provenance: String = "managed-pack",
)

sealed interface FocusModelInstallOutcome {
    data class Installed(val model: VerifiedModel) : FocusModelInstallOutcome
    data class NeedsConsent(val offer: FocusModelConsentView) : FocusModelInstallOutcome
    data class Rejected(
        val failure: ArtifactFailure,
        val message: String,
        val remediation: FocusModelRemediation = FocusModelRemediation.NONE,
    ) : FocusModelInstallOutcome
}

sealed interface FocusModelResolveOutcome {
    data class Ready(val model: VerifiedModel) : FocusModelResolveOutcome
    data class FellBack(
        val model: VerifiedModel,
        val corruptedVersion: String,
        val failure: ArtifactFailure,
        val message: String,
    ) : FocusModelResolveOutcome

    data class NotInstalled(val modelId: String) : FocusModelResolveOutcome
    data class Corrupted(
        val modelId: String,
        val version: String,
        val failure: ArtifactFailure,
        val message: String,
    ) : FocusModelResolveOutcome
}

/**
 * Desktop Focus model catalog over the managed [FileArtifactStore]/[MlModelRegistry].
 *
 * Guarantees:
 * - inventory/verification has zero network access and never opens an [ArtifactSource];
 * - installation without `consent = true` returns [FocusModelInstallOutcome.NeedsConsent] before any
 *   source/store access; installation with consent requires an explicit caller-supplied source
 *   (there is no implicit downloader in this class);
 * - descriptors are validated for trust, model schema, Focus audio grid, task, ABI/precision and
 *   runtime compatibility before being offered;
 * - views and remediation strings are path-free; raw filesystem roots never leave the catalog.
 */
class DesktopFocusModelCatalog(
    packs: List<FocusModelPack>,
    storeRoot: Path,
    private val verifier: ArtifactVerifier = ArtifactVerifier(),
    private val store: ArtifactStore = FileArtifactStore(storeRoot),
    private val supportedSchemas: Set<String> = setOf(FOCUS_WORKER_MODEL_SCHEMA),
    private val supportedAudioSpec: AudioSpec = AudioSpec.Mdx48k,
    private val clock: MonoClock = { Platform.monoMs() },
) {
    val packs: List<FocusModelPack> = packs.toList()
    private val root: Path = storeRoot.toAbsolutePath().normalize()
    private val lock = Any()

    private val manifest: ModelManifest = ModelManifest(
        schemaVersion = ModelManifest.SCHEMA_VERSION,
        models = this.packs.flatMap { it.manifest.models },
    )
    private val registry: MlModelRegistry = MlModelRegistry(manifest, store, verifier)
    private val duplicateKeys: Set<Pair<String, String>> = run {
        val counts = manifest.models.groupingBy { it.id to it.version }.eachCount()
        counts.filter { it.value > 1 }.keys.toSet()
    }

    init {
        require(supportedSchemas.isNotEmpty()) { "supportedSchemas must not be empty" }
        val audioErrors = supportedAudioSpec.structuralErrors()
        require(audioErrors.isEmpty()) { "supportedAudioSpec is structurally invalid: ${audioErrors.joinToString("; ")}" }
    }

    /** Structural errors of the combined manifest plus pack-level validation problems (path-free). */
    fun structuralErrors(): List<String> {
        val out = ArrayList<String>()
        out.addAll(registry.structuralErrors().map { sanitizePublic(it) })
        for (pack in packs) {
            if (pack.packId.isBlank() || pack.packVersion.isBlank()) {
                out.add("pack entry has a blank id or version")
            }
            val manifestErrors = pack.manifest.structuralErrors()
            if (manifestErrors.isNotEmpty()) {
                out.addAll(manifestErrors.map { "pack ${pack.packId}@${pack.packVersion}: ${sanitizePublic(it)}" })
            }
        }
        for (key in duplicateKeys.sortedWith { a, b -> (a.first + a.second).compareTo(b.first + b.second) }) {
            out.add("duplicate model ${key.first}@${key.second} is not trusted")
        }
        return out
    }

    fun packViews(): List<FocusPackView> = packs.map { pack ->
        FocusPackView(
            packId = pack.packId,
            packVersion = pack.packVersion,
            enabled = pack.enabled,
            modelCount = pack.manifest.models.size,
            trustedModelCount = pack.manifest.models.count { registry.descriptor(it.id, it.version) != null },
            structuralErrors = pack.manifest.structuralErrors().map { sanitizePublic(it) },
        )
    }

    /**
     * Discovers and verifies every descriptor from enabled packs into path-free views for [device].
     * Reads the managed store (verification hashes installed files) but performs no network access
     * and never opens an artifact source. When [device] is null the catalog's neutral view runs
     * schema/structure checks only; ABI/precision compatibility needs a probed device.
     */
    suspend fun inventory(device: ComputeDevice? = null): FocusModelInventory = withContext(Dispatchers.IO) {
        val listings = try {
            registry.list().associateBy { it.descriptor.id to it.descriptor.version }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            emptyMap()
        }
        val views = ArrayList<FocusModelView>()
        var activeModelId: String? = null
        var activeVersion: String? = null
        var activeUsable = false
        for (pack in packs) {
            for (descriptor in pack.manifest.models) {
                val key = descriptor.id to descriptor.version
                val listing = listings[key]
                val trusted = registry.descriptor(descriptor.id, descriptor.version) != null && key !in duplicateKeys
                val schema = declaredSchema(descriptor)
                val audioGrid = descriptor.audio?.let { audioGridLabel(it) }
                val schemaProblem = schemaProblem(schema)
                val taskProblem = taskProblem(descriptor)
                val audioProblem = audioProblem(descriptor)
                val compat = if (device != null && trusted) MlCompatibility.check(descriptor, device, verifier.limits) else null
                val compatIssues = compat?.issues.orEmpty().map { sanitizePublic(it.message) }
                val installed = listing?.installed == true
                val active = listing?.active == true
                val previous = listing?.previous == true
                val hasRollbackTarget = active && listings.values.any {
                    it.descriptor.id == descriptor.id && it.previous && it.installed &&
                        registry.descriptor(it.descriptor.id, it.descriptor.version) != null
                }
                val enabled = pack.enabled
                val compatible = trusted && schemaProblem == null && taskProblem == null && audioProblem == null &&
                    enabled && (compat == null || compat.compatible)
                var verification = FocusModelVerification.NOT_INSTALLED
                var failure: ArtifactFailure? = null
                var state: FocusModelState = FocusModelState.INCOMPATIBLE
                var reason: ReasonCode? = null
                var remediation = FocusModelRemediation.NONE
                var consent: FocusModelConsentView? = null
                var message = ""

                if (!trusted) {
                    state = FocusModelState.UNTRUSTED
                    failure = if (key in duplicateKeys) ArtifactFailure.UNTRUSTED_DESCRIPTOR else firstDescriptorFailure(descriptor)
                    reason = ReasonCode.ARTIFACT_CORRUPT
                    remediation = FocusModelRemediation.UPDATE_APP_OR_RUNTIME
                    message = "model descriptor is not trusted by the app manifest"
                } else if (!enabled) {
                    state = FocusModelState.INSTALLED.takeIf { installed } ?: FocusModelState.INCOMPATIBLE
                    reason = ReasonCode.MODEL_MISSING
                    remediation = FocusModelRemediation.NONE
                    message = "pack ${pack.packId}@${pack.packVersion} is disabled"
                } else if (schemaProblem != null) {
                    state = FocusModelState.UNSUPPORTED_SCHEMA
                    failure = ArtifactFailure.UNSUPPORTED_FORMAT
                    reason = ReasonCode.ABI_INCOMPATIBLE
                    remediation = FocusModelRemediation.UPDATE_APP_OR_RUNTIME
                    message = schemaProblem
                } else if (taskProblem != null) {
                    state = FocusModelState.UNSUPPORTED_SCHEMA
                    failure = ArtifactFailure.UNSUPPORTED_FORMAT
                    reason = ReasonCode.ABI_INCOMPATIBLE
                    remediation = FocusModelRemediation.UPDATE_APP_OR_RUNTIME
                    message = taskProblem
                } else if (audioProblem != null) {
                    state = FocusModelState.UNSUPPORTED_SCHEMA
                    failure = ArtifactFailure.UNSUPPORTED_FORMAT
                    reason = ReasonCode.ABI_INCOMPATIBLE
                    remediation = FocusModelRemediation.UPDATE_APP_OR_RUNTIME
                    message = audioProblem
                } else if (installed) {
                    val check = try {
                        registry.verifyInstalled(descriptor.id, descriptor.version, null)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (t: Throwable) {
                        VerificationResult.Invalid(
                            descriptor.id,
                            descriptor.version,
                            ArtifactFailure.IO_ERROR,
                            "cannot verify installed model files: ${sanitizePublic(t.message ?: t::class.simpleName ?: "error")}",
                        )
                    }
                    when (check) {
                        is VerificationResult.Valid -> {
                            verification = FocusModelVerification.VERIFIED
                            if (compat != null && !compat.compatible) {
                                state = FocusModelState.INCOMPATIBLE
                                failure = compat.first?.failure
                                reason = reasonForFailure(failure)
                                remediation = FocusModelRemediation.UPDATE_APP_OR_RUNTIME
                                message = compatIssues.firstOrNull() ?: "model is incompatible with this device"
                            } else {
                                state = when {
                                    active -> FocusModelState.ACTIVE
                                    previous -> FocusModelState.PREVIOUS
                                    else -> FocusModelState.INSTALLED
                                }
                                if (state == FocusModelState.ACTIVE) {
                                    activeModelId = descriptor.id
                                    activeVersion = descriptor.version
                                    activeUsable = true
                                }
                                remediation = FocusModelRemediation.NONE
                                message = when (state) {
                                    FocusModelState.ACTIVE -> "active and hash-verified; runtime inference proof is still required for Ready"
                                    FocusModelState.PREVIOUS -> "previous rollback version, available for rollback"
                                    else -> "installed and hash-verified; activate it to use"
                                }
                            }
                        }
                        is VerificationResult.Invalid -> {
                            verification = FocusModelVerification.INVALID
                            state = FocusModelState.CORRUPTED
                            failure = check.failure
                            reason = reasonForFailure(check.failure)
                            remediation = if (hasRollbackTarget) FocusModelRemediation.ROLLBACK_VERSION else FocusModelRemediation.REPAIR_ARTIFACT
                            message = sanitizePublic(check.message) + if (hasRollbackTarget) " (previous version available for rollback)" else ""
                        }
                    }
                } else if (compat != null && !compat.compatible) {
                    state = FocusModelState.INCOMPATIBLE
                    failure = compat.first?.failure
                    reason = reasonForFailure(failure)
                    remediation = FocusModelRemediation.UPDATE_APP_OR_RUNTIME
                    message = compatIssues.firstOrNull() ?: "model is incompatible with this device"
                } else {
                    state = FocusModelState.NEEDS_CONSENT
                    val offer = registry.consentOffer(descriptor.id, descriptor.version, device)
                    if (offer != null) {
                        consent = FocusModelConsentView(
                            modelId = offer.modelId,
                            version = offer.version,
                            requiredBytes = offer.requiredBytes,
                            fileCount = offer.fileCount,
                            summary = sanitizePublic(offer.summary),
                        )
                    }
                    reason = ReasonCode.CONSENT_REQUIRED
                    remediation = FocusModelRemediation.REQUEST_CONSENT
                    message = consent?.summary ?: "model files are not installed; explicit consent is required"
                }
                views.add(
                    FocusModelView(
                        packId = pack.packId,
                        packVersion = pack.packVersion,
                        modelId = descriptor.id,
                        version = descriptor.version,
                        task = descriptor.task,
                        format = descriptor.format,
                        precision = descriptor.precision,
                        sizeBytes = descriptor.sizeBytes,
                        sha256 = descriptor.sha256,
                        schema = schema,
                        audioGrid = audioGrid,
                        installed = installed,
                        active = active,
                        previous = previous,
                        rollbackAvailable = hasRollbackTarget,
                        compatible = compatible,
                        compatibilityIssues = compatIssues,
                        verification = verification,
                        state = state,
                        failure = failure,
                        reasonCode = reason,
                        remediation = remediation,
                        consent = consent,
                        message = message,
                    ),
                )
            }
        }
        FocusModelInventory(
            deviceId = device?.id ?: "",
            deviceLabel = device?.let { "${it.accelerator} (${it.backend.displayName})" } ?: "unprobed",
            packs = packViews(),
            models = views,
            activeModelId = activeModelId,
            activeVersion = activeVersion,
            activeUsable = activeUsable,
            structuralErrors = structuralErrors(),
        )
    }

    suspend fun versions(modelId: String, device: ComputeDevice? = null): List<FocusModelView> =
        inventory(device).models.filter { it.modelId == modelId }

    /**
     * Installs [modelId]/[version] from an explicit [source] after consent. With `consent = false`
     * this returns [FocusModelInstallOutcome.NeedsConsent] without opening the source or store;
     * with `source = null` nothing is downloaded and the install is rejected honestly.
     */
    suspend fun install(
        modelId: String,
        version: String,
        device: ComputeDevice,
        consent: Boolean,
        source: ArtifactSource?,
        onProgress: (InstallProgress) -> Unit = {},
        stagingId: String? = null,
    ): FocusModelInstallOutcome {
        val descriptor = registry.descriptor(modelId, version)
            ?: return FocusModelInstallOutcome.Rejected(
                if ((modelId to version) in duplicateKeys) ArtifactFailure.UNTRUSTED_DESCRIPTOR else ArtifactFailure.UNTRUSTED_DESCRIPTOR,
                "model $modelId@$version is not in the trusted manifest",
                FocusModelRemediation.UPDATE_APP_OR_RUNTIME,
            )
        val schema = declaredSchema(descriptor)
        schemaProblem(schema)?.let {
            return FocusModelInstallOutcome.Rejected(ArtifactFailure.UNSUPPORTED_FORMAT, it, FocusModelRemediation.UPDATE_APP_OR_RUNTIME)
        }
        taskProblem(descriptor)?.let {
            return FocusModelInstallOutcome.Rejected(ArtifactFailure.UNSUPPORTED_FORMAT, it, FocusModelRemediation.UPDATE_APP_OR_RUNTIME)
        }
        audioProblem(descriptor)?.let {
            return FocusModelInstallOutcome.Rejected(ArtifactFailure.UNSUPPORTED_FORMAT, it, FocusModelRemediation.UPDATE_APP_OR_RUNTIME)
        }
        val dummySource = object : ArtifactSource {
            override suspend fun open(descriptor: ModelDescriptor, file: ModelFile): ArtifactStream {
                throw MlArtifactException("no artifact source is allowed for a consent/validation-only call")
            }
        }
        if (!consent) {
            val result = try {
                registry.install(modelId, version, device, consent = false, source = dummySource)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                return FocusModelInstallOutcome.Rejected(
                    ArtifactFailure.IO_ERROR,
                    "install validation failed: ${sanitizePublic(t.message ?: t::class.simpleName ?: "error")}",
                )
            }
            return when (result) {
                is InstallResult.NeedsConsent -> FocusModelInstallOutcome.NeedsConsent(
                    FocusModelConsentView(
                        modelId = result.offer.modelId,
                        version = result.offer.version,
                        requiredBytes = result.offer.requiredBytes,
                        fileCount = result.offer.fileCount,
                        summary = sanitizePublic(result.offer.summary),
                    ),
                )
                is InstallResult.Rejected -> FocusModelInstallOutcome.Rejected(
                    result.failure,
                    sanitizePublic(result.message),
                    remediationForFailure(result.failure),
                )
                is InstallResult.Installed -> FocusModelInstallOutcome.Installed(result.model)
            }
        }
        val approvedSource = source ?: return FocusModelInstallOutcome.Rejected(
            ArtifactFailure.IO_ERROR,
            "no approved artifact source is configured; nothing was downloaded",
            FocusModelRemediation.INSTALL_FROM_APPROVED_SOURCE,
        )
        val result = try {
            if (stagingId != null) {
                registry.install(
                    modelId, version, device, consent = true, source = approvedSource,
                    stagingId = stagingId, onProgress = onProgress,
                )
            } else {
                registry.install(
                    modelId, version, device, consent = true, source = approvedSource,
                    onProgress = onProgress,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return FocusModelInstallOutcome.Rejected(
                ArtifactFailure.IO_ERROR,
                "install failed: ${sanitizePublic(t.message ?: t::class.simpleName ?: "error")}",
                FocusModelRemediation.INSTALL_FROM_APPROVED_SOURCE,
            )
        }
        return when (result) {
            is InstallResult.Installed -> FocusModelInstallOutcome.Installed(result.model)
            is InstallResult.NeedsConsent -> FocusModelInstallOutcome.NeedsConsent(
                FocusModelConsentView(
                    modelId = result.offer.modelId,
                    version = result.offer.version,
                    requiredBytes = result.offer.requiredBytes,
                    fileCount = result.offer.fileCount,
                    summary = sanitizePublic(result.offer.summary),
                ),
            )
            is InstallResult.Rejected -> FocusModelInstallOutcome.Rejected(
                result.failure,
                sanitizePublic(result.message),
                remediationForFailure(result.failure),
            )
        }
    }

    suspend fun activate(modelId: String, version: String, device: ComputeDevice? = null): ActivationResult {
        val descriptor = registry.descriptor(modelId, version)
            ?: return ActivationResult.Rejected(
                ArtifactFailure.UNTRUSTED_DESCRIPTOR,
                "model $modelId@$version is not in the trusted manifest",
            )
        declaredSchema(descriptor).let { schema ->
            schemaProblem(schema)?.let { return ActivationResult.Rejected(ArtifactFailure.UNSUPPORTED_FORMAT, it) }
        }
        taskProblem(descriptor)?.let { return ActivationResult.Rejected(ArtifactFailure.UNSUPPORTED_FORMAT, it) }
        audioProblem(descriptor)?.let { return ActivationResult.Rejected(ArtifactFailure.UNSUPPORTED_FORMAT, it) }
        return try {
            val result = registry.activate(modelId, version, device)
            when (result) {
                is ActivationResult.Activated -> result
                is ActivationResult.Rejected -> ActivationResult.Rejected(result.failure, sanitizePublic(result.message))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            ActivationResult.Rejected(
                ArtifactFailure.IO_ERROR,
                "activation failed: ${sanitizePublic(t.message ?: t::class.simpleName ?: "error")}",
            )
        }
    }

    suspend fun rollback(modelId: String): ActivationResult = try {
        val result = registry.rollback(modelId)
        when (result) {
            is ActivationResult.Activated -> result
            is ActivationResult.Rejected -> ActivationResult.Rejected(result.failure, sanitizePublic(result.message))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        ActivationResult.Rejected(
            ArtifactFailure.IO_ERROR,
            "rollback failed: ${sanitizePublic(t.message ?: t::class.simpleName ?: "error")}",
        )
    }

    suspend fun verify(modelId: String, version: String, device: ComputeDevice? = null): VerificationResult =
        try {
            val result = registry.verifyInstalled(modelId, version, device)
            when (result) {
                is VerificationResult.Valid -> result
                is VerificationResult.Invalid -> VerificationResult.Invalid(
                    result.modelId, result.version, result.failure, sanitizePublic(result.message), result.file,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            VerificationResult.Invalid(
                modelId, version, ArtifactFailure.IO_ERROR,
                "verification failed: ${sanitizePublic(t.message ?: t::class.simpleName ?: "error")}",
            )
        }

    /** Resolves the active verified model, falling back to a verified previous version if needed. */
    suspend fun resolve(modelId: String): FocusModelResolveOutcome = try {
        when (val result = registry.resolve(modelId)) {
            is ResolveResult.Ready -> FocusModelResolveOutcome.Ready(result.model)
            is ResolveResult.FellBack -> FocusModelResolveOutcome.FellBack(
                result.model, result.corruptedVersion, result.failure, sanitizePublic(result.message),
            )
            is ResolveResult.NotInstalled -> FocusModelResolveOutcome.NotInstalled(result.modelId)
            is ResolveResult.Corrupted -> FocusModelResolveOutcome.Corrupted(
                result.modelId, result.version, result.failure, sanitizePublic(result.message),
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        FocusModelResolveOutcome.Corrupted(
            modelId, "", ArtifactFailure.IO_ERROR,
            "resolve failed: ${sanitizePublic(t.message ?: t::class.simpleName ?: "error")}",
        )
    }

    /**
     * Candidate for activation after a restart: picks the highest installed version of [modelId]
     * that verifies for [device], activates it and returns the registry result. Never downloads.
     */
    suspend fun restoreActiveSelection(modelId: String, device: ComputeDevice? = null): ActivationResult? {
        val candidates = versions(modelId, device)
            .filter { it.installed && it.verification == FocusModelVerification.VERIFIED && it.compatible }
            .sortedWith { a, b -> MlVersion.compare(a.version, b.version) }
        val best = candidates.lastOrNull() ?: return null
        return activate(modelId, best.version, device)
    }

    /**
     * Truthful model catalog capability projection for Focus. It never reports Ready: a verified
     * runtime load + successful inference + placement report is required from the runtime bridge.
     * Missing compatible models surface NeedsConsent with a path-free offer summary.
     */
    suspend fun capabilityStates(device: ComputeDevice? = null): Map<FeatureKey, FeatureState> {
        val inv = inventory(device)
        val active = inv.models.firstOrNull { it.active }
        val local: FeatureState = when {
            active != null && active.state == FocusModelState.CORRUPTED -> FeatureState.Unavailable(
                ReasonCode.ARTIFACT_CORRUPT,
                active.message.ifBlank { "Active Focus model failed integrity verification" },
            )
            active != null && active.state == FocusModelState.INCOMPATIBLE -> FeatureState.Unavailable(
                active.reasonCode ?: ReasonCode.ABI_INCOMPATIBLE,
                active.message.ifBlank { "Active Focus model is incompatible with this device" },
            )
            active != null && active.state == FocusModelState.ACTIVE && active.verification == FocusModelVerification.VERIFIED ->
                FeatureState.Unavailable(
                    ReasonCode.BENCHMARK_PENDING,
                    "Focus model is installed and verified; runtime load, inference and placement proof are still required",
                )
            inv.compatibleConsentCandidates().isNotEmpty() -> {
                val best = inv.compatibleConsentCandidates().sortedWith { a, b -> MlVersion.compare(a.version, b.version) }.last()
                FeatureState.NeedsConsent(best.consent?.summary ?: "Focus model requires explicit download consent")
            }
            inv.models.any { it.installed && it.compatible } -> FeatureState.Unavailable(
                ReasonCode.MODEL_MISSING,
                "Focus model is installed but no active version is selected",
            )
            inv.models.isNotEmpty() && inv.models.all { !it.compatible } -> FeatureState.Unavailable(
                inv.models.first().reasonCode ?: ReasonCode.ABI_INCOMPATIBLE,
                inv.models.first().message.ifBlank { "No Focus model is compatible with this device" },
            )
            inv.models.isNotEmpty() && inv.models.all { it.state == FocusModelState.CORRUPTED } -> FeatureState.Unavailable(
                ReasonCode.ARTIFACT_CORRUPT,
                "Installed Focus model failed integrity verification",
            )
            else -> FeatureState.Unavailable(
                ReasonCode.MODEL_MISSING,
                "No verified Focus model is available",
            )
        }
        val npu = FeatureState.Unavailable(
            ReasonCode.PLATFORM_UNSUPPORTED,
            "NPU acceleration is not part of the Windows DirectML adapter",
        )
        return linkedMapOf(
            FeatureKey.FOCUS_LOCAL to local,
            FeatureKey.FOCUS_GPU to FeatureState.Unavailable(
                ReasonCode.PLACEMENT_UNVERIFIED,
                "GPU placement is verified by the runtime bridge after actual inference",
            ),
            FeatureKey.FOCUS_NPU to npu,
        )
    }

    private fun declaredSchema(descriptor: ModelDescriptor): String {
        val explicit = descriptor.metadata["modelSchema"] ?: descriptor.metadata["schema"]
        return explicit?.trim()?.ifEmpty { "" } ?: supportedSchemas.first()
    }

    private fun schemaProblem(schema: String): String? {
        if (schema.isBlank()) return "model schema metadata is empty"
        if (schema !in supportedSchemas) {
            return "model schema '$schema' is not supported (supported: ${supportedSchemas.sorted().joinToString(", ")})"
        }
        return null
    }

    private fun taskProblem(descriptor: ModelDescriptor): String? {
        if (descriptor.task != ModelTask.VOCAL_SEPARATION) {
            return "model task ${descriptor.task} is not supported by the Focus catalog (expected VOCAL_SEPARATION)"
        }
        return null
    }

    private fun audioProblem(descriptor: ModelDescriptor): String? {
        val audio = descriptor.audio ?: return null
        val errors = audio.structuralErrors()
        if (errors.isNotEmpty()) return "model audio spec is invalid: ${errors.joinToString("; ")}"
        if (audio != supportedAudioSpec) {
            return "model audio grid is not the supported 48 kHz MDX grid " +
                "(window=${supportedAudioSpec.windowFrames}, step=${supportedAudioSpec.stepFrames}, trim=${supportedAudioSpec.trimStartFrames}/${supportedAudioSpec.trimEndFrames})"
        }
        return null
    }

    private fun audioGridLabel(spec: AudioSpec): String =
        "${spec.sampleRate}/${spec.channels}/${spec.windowFrames}/${spec.stepFrames}/${spec.trimStartFrames}/${spec.trimEndFrames}"

    private fun firstDescriptorFailure(descriptor: ModelDescriptor): ArtifactFailure {
        val violations = verifier.validateDescriptor(descriptor)
        return violations.firstOrNull()?.failure ?: ArtifactFailure.INVALID_DESCRIPTOR
    }

    private fun reasonForFailure(failure: ArtifactFailure?): ReasonCode = when (failure) {
        ArtifactFailure.UNSUPPORTED_OS, ArtifactFailure.UNSUPPORTED_ABI -> ReasonCode.ABI_INCOMPATIBLE
        ArtifactFailure.UNSUPPORTED_FORMAT, ArtifactFailure.UNSUPPORTED_PRECISION -> ReasonCode.ABI_INCOMPATIBLE
        ArtifactFailure.UNSUPPORTED_RUNTIME, ArtifactFailure.UNSUPPORTED_BACKEND,
        ArtifactFailure.UNSUPPORTED_ACCELERATOR, ArtifactFailure.UNSUPPORTED_DEVICE -> ReasonCode.DRIVER_INCOMPATIBLE
        ArtifactFailure.INSUFFICIENT_MEMORY, ArtifactFailure.INVALID_DEVICE -> ReasonCode.HARDWARE_MISSING
        ArtifactFailure.MISSING_FILE, ArtifactFailure.SIZE_MISMATCH, ArtifactFailure.SHA256_MISMATCH,
        ArtifactFailure.TOO_MANY_FILES, ArtifactFailure.FILE_TOO_LARGE, ArtifactFailure.BUNDLE_TOO_LARGE,
        ArtifactFailure.UNSAFE_PATH, ArtifactFailure.UNTRUSTED_DESCRIPTOR, ArtifactFailure.INVALID_DESCRIPTOR ->
            ReasonCode.ARTIFACT_CORRUPT
        ArtifactFailure.CONSENT_REQUIRED -> ReasonCode.CONSENT_REQUIRED
        ArtifactFailure.NOT_INSTALLED, ArtifactFailure.NO_APPLICABLE_MODEL_FILE,
        ArtifactFailure.NO_PREVIOUS_VERSION -> ReasonCode.MODEL_MISSING
        ArtifactFailure.INVALID_IO, ArtifactFailure.IO_ERROR -> ReasonCode.IO_ERROR
        null -> ReasonCode.ARTIFACT_CORRUPT
    }

    private fun remediationForFailure(failure: ArtifactFailure): FocusModelRemediation = when (failure) {
        ArtifactFailure.CONSENT_REQUIRED -> FocusModelRemediation.REQUEST_CONSENT
        ArtifactFailure.MISSING_FILE, ArtifactFailure.SIZE_MISMATCH, ArtifactFailure.SHA256_MISMATCH,
        ArtifactFailure.IO_ERROR, ArtifactFailure.INVALID_IO, ArtifactFailure.NO_APPLICABLE_MODEL_FILE ->
            FocusModelRemediation.REPAIR_ARTIFACT
        ArtifactFailure.UNSUPPORTED_OS, ArtifactFailure.UNSUPPORTED_ABI, ArtifactFailure.UNSUPPORTED_RUNTIME,
        ArtifactFailure.UNSUPPORTED_FORMAT, ArtifactFailure.UNSUPPORTED_PRECISION,
        ArtifactFailure.UNSUPPORTED_ACCELERATOR, ArtifactFailure.UNSUPPORTED_BACKEND,
        ArtifactFailure.UNSUPPORTED_DEVICE, ArtifactFailure.INSUFFICIENT_MEMORY ->
            FocusModelRemediation.UPDATE_APP_OR_RUNTIME
        else -> FocusModelRemediation.NONE
    }

    /** Removes accidental path-like tokens and caps messages for diagnostics/UI. */
    private fun sanitizePublic(raw: String): String {
        val rootText = runCatching { root.toString() }.getOrNull().orEmpty()
        var text = raw
        if (rootText.isNotEmpty()) text = text.replace(rootText, "[redacted]")
        val tokens = text.split(' ', '\t', '\n', '\r')
        val out = ArrayList<String>(tokens.size)
        for (token in tokens) {
            if (token.isEmpty()) continue
            val pathLike = token.contains('/') || token.contains('\\') ||
                (token.length >= 2 && token[1] == ':' && token[0].isLetter()) ||
                token.contains(".onnx")
            out.add(if (pathLike) "[redacted]" else token.filter { it.code in 0x20..0x7e })
        }
        return out.joinToString(" ").take(300)
    }
}
