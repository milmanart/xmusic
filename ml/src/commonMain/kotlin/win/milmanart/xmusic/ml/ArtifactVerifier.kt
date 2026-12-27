package win.milmanart.xmusic.ml

import kotlinx.coroutines.CancellationException

/** Resource limits enforced for model bundles before any download and while streaming artifacts. */
data class ArtifactLimits(
    val maxFileBytes: Long = 512L * 1024 * 1024,
    val maxBundleBytes: Long = 1024L * 1024 * 1024,
    val maxFiles: Int = 64,
    val maxFileNameLength: Int = 128,
)

/**
 * Stable failure codes for verification, compatibility, installation and activation.
 * UI maps these to localized reasons; see also [win.milmanart.xmusic.capability.ReasonCode].
 */
enum class ArtifactFailure {
    CONSENT_REQUIRED,
    UNTRUSTED_DESCRIPTOR,
    INVALID_DESCRIPTOR,
    INVALID_IO,
    UNSAFE_PATH,
    INVALID_DEVICE,
    TOO_MANY_FILES,
    FILE_TOO_LARGE,
    BUNDLE_TOO_LARGE,
    UNSUPPORTED_OS,
    UNSUPPORTED_ABI,
    UNSUPPORTED_RUNTIME,
    UNSUPPORTED_FORMAT,
    UNSUPPORTED_PRECISION,
    UNSUPPORTED_ACCELERATOR,
    UNSUPPORTED_BACKEND,
    UNSUPPORTED_DEVICE,
    INSUFFICIENT_MEMORY,
    NO_APPLICABLE_MODEL_FILE,
    MISSING_FILE,
    SIZE_MISMATCH,
    SHA256_MISMATCH,
    IO_ERROR,
    NOT_INSTALLED,
    NO_PREVIOUS_VERSION,
}

/** One validation problem found in a descriptor or manifest. */
data class ArtifactViolation(
    val failure: ArtifactFailure,
    val message: String,
    val file: String? = null,
)

/**
 * File-name safety rules against path traversal / zip-slip / Windows device names.
 *
 * Bundle file names must be flat names (no directories): ASCII letters, digits, `.`, `_`, `-`,
 * starting with an alphanumeric character. Names containing `/`, `\`, `..`, `:`, NUL, control
 * characters, percent-encoded tricks (any `%`), trailing dots/spaces or Windows reserved device
 * names (`CON`, `NUL`, `COM1`, ...) are rejected.
 */
object ArtifactNames {
    private val SAFE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]*$")
    private val RESERVED = HashSet<String>().apply {
        addAll(listOf("CON", "PRN", "AUX", "NUL"))
        for (i in 1..9) {
            add("COM$i")
            add("LPT$i")
        }
    }

    /** Returns a human-readable problem description, or `null` when [name] is a safe flat name. */
    fun problem(name: String, maxLength: Int = 128): String? {
        if (name.isEmpty()) return "file name is empty"
        if (name.length > maxLength) return "file name '$name' exceeds $maxLength characters"
        if (name.contains('/') || name.contains('\\')) return "path separators are not allowed in '$name'"
        if (name.contains("..")) return "parent traversal '..' is not allowed in '$name'"
        if (name.contains(':') || name.any { it.code < 0x20 || it.code == 0x7f }) {
            return "drive letters, stream separators and control characters are not allowed in '$name'"
        }
        if (name.endsWith(".") || name.endsWith(" ")) return "file name '$name' must not end with a dot or space"
        if (!SAFE.matches(name)) return "file name '$name' contains unsupported characters"
        val stem = name.substringBefore('.').uppercase()
        if (stem in RESERVED) return "file name '$name' is a reserved device name"
        return null
    }

    fun isSafe(name: String, maxLength: Int = 128): Boolean = problem(name, maxLength) == null
}

/** Raised by [ArtifactSource] implementations when an artifact cannot be provided. */
class MlArtifactException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Streaming reader over one artifact. [read] may suspend; it returns `-1` at EOF and must never
 * return more than `max` bytes. Default [close] is a no-op.
 */
interface ArtifactStream : AutoCloseable {
    suspend fun read(buffer: ByteArray, offset: Int, max: Int): Int
    override fun close() {}
}

/**
 * Provider of artifact bytes (network, bundled asset, local cache).
 *
 * Contract: [open] is the ONLY method allowed to perform I/O and it is called by [MlModelRegistry]
 * exclusively after explicit user consent (`consent = true`). Merely constructing a source,
 * listing a manifest, or asking for a consent offer must perform zero network/disk access.
 */
interface ArtifactSource {
    suspend fun open(descriptor: ModelDescriptor, file: ModelFile): ArtifactStream
}

/** In-memory [ArtifactStream] over a byte array (tests, bundled assets). */
class ByteArrayArtifactStream(private val data: ByteArray) : ArtifactStream {
    private var position = 0

    override suspend fun read(buffer: ByteArray, offset: Int, max: Int): Int {
        require(offset >= 0 && max >= 0 && offset + max <= buffer.size) {
            "invalid buffer slice offset=$offset max=$max size=${buffer.size}"
        }
        if (max == 0) return 0
        if (position >= data.size) return -1
        val n = minOf(max, data.size - position)
        data.copyInto(buffer, offset, position, position + n)
        position += n
        return n
    }
}

/** Simple [ArtifactSource] backed by a map keyed by [ModelFile.name] (tests, fixtures). */
class MapArtifactSource(private val files: Map<String, ByteArray>) : ArtifactSource {
    override suspend fun open(descriptor: ModelDescriptor, file: ModelFile): ArtifactStream {
        val bytes = files[file.name]
            ?: throw MlArtifactException("artifact source has no payload for '${file.name}' (${descriptor.id}@${descriptor.version})")
        return ByteArrayArtifactStream(bytes)
    }
}

/** Result of checking one file's bytes against its declared size and SHA-256. */
sealed interface FileCheck {
    data object Ok : FileCheck
    data class Failed(val failure: ArtifactFailure, val message: String) : FileCheck
}

/** Result of streaming + verifying one artifact from an [ArtifactSource]. */
sealed interface FetchResult {
    data class Ok(val bytes: ByteArray) : FetchResult
    data class Failed(val failure: ArtifactFailure, val message: String) : FetchResult
}

/**
 * Verifies model descriptors and artifact bytes against the trusted manifest: structural/path/
 * byte-limit constraints, streaming size + pure-Kotlin SHA-256, installed-file checks.
 *
 * Stateless and deterministic (no I/O of its own besides reading from a caller-provided source
 * after consent).
 */
class ArtifactVerifier(val limits: ArtifactLimits = ArtifactLimits()) {

    /** Validates a descriptor including bundle limits. Empty list = valid. */
    fun validateDescriptor(descriptor: ModelDescriptor): List<ArtifactViolation> {
        val out = ArrayList<ArtifactViolation>()
        for (msg in descriptor.structuralErrors()) {
            val failure = when {
                msg.startsWith("unsafe file name") -> ArtifactFailure.UNSAFE_PATH
                msg.startsWith("io:") -> ArtifactFailure.INVALID_IO
                else -> ArtifactFailure.INVALID_DESCRIPTOR
            }
            out.add(ArtifactViolation(failure, msg))
        }
        val files = descriptor.effectiveFiles()
        if (files.size > limits.maxFiles) {
            out.add(ArtifactViolation(ArtifactFailure.TOO_MANY_FILES, "bundle has ${files.size} files, limit ${limits.maxFiles}"))
        }
        var total = 0L
        var overflow = false
        for (f in files) {
            val nameProblem = ArtifactNames.problem(f.name, limits.maxFileNameLength)
            if (nameProblem != null) out.add(ArtifactViolation(ArtifactFailure.UNSAFE_PATH, nameProblem, f.name))
            if (f.sizeBytes > limits.maxFileBytes) {
                out.add(
                    ArtifactViolation(
                        ArtifactFailure.FILE_TOO_LARGE,
                        "file '${f.name}' declares ${f.sizeBytes} bytes, limit ${limits.maxFileBytes}",
                        f.name,
                    )
                )
            }
            if (f.role != ArtifactRole.DERIVED_CACHE) {
                if (f.sizeBytes > Long.MAX_VALUE - total) {
                    overflow = true
                } else {
                    total += f.sizeBytes
                }
            }
        }
        if (overflow || total > limits.maxBundleBytes) {
            out.add(
                ArtifactViolation(
                    ArtifactFailure.BUNDLE_TOO_LARGE,
                    "bundle declares ${if (overflow) "overflowing" else total.toString()} bytes, limit ${limits.maxBundleBytes}",
                )
            )
        }
        return out
    }

    /** Files applicable to [device] (architecture-tagged files filtered); all files when device is null. */
    fun applicableFiles(descriptor: ModelDescriptor, device: ComputeDevice?): List<ModelFile> {
        val files = descriptor.effectiveFiles()
        if (device == null) return files
        return files.filter { device.matchesFileArch(it.arch) }
    }

    /**
     * Files an install must fetch, verify and store for [device]: applicable, non-derived, required
     * files (the primary model file plus required runtime plugins). Derived caches and optional
     * files are never downloaded. When [device] is null, all required files are returned.
     */
    fun requiredFiles(descriptor: ModelDescriptor, device: ComputeDevice?): List<ModelFile> =
        applicableFiles(descriptor, device).filter { it.required }

    /** Verifies in-memory bytes against [file]'s declared size and SHA-256. */
    fun verifyBytes(file: ModelFile, bytes: ByteArray, limits: ArtifactLimits = this.limits): FileCheck {
        if (file.sizeBytes <= 0L) {
            return FileCheck.Failed(ArtifactFailure.INVALID_DESCRIPTOR, "file '${file.name}' declares non-positive size")
        }
        if (file.sizeBytes > limits.maxFileBytes) {
            return FileCheck.Failed(ArtifactFailure.FILE_TOO_LARGE, "file '${file.name}' exceeds limit ${limits.maxFileBytes}")
        }
        if (bytes.size.toLong() != file.sizeBytes) {
            return FileCheck.Failed(
                ArtifactFailure.SIZE_MISMATCH,
                "file '${file.name}' is ${bytes.size} bytes, declared ${file.sizeBytes}",
            )
        }
        val actual = Sha256.hex(bytes)
        if (!Sha256.constantTimeEqualsHex(actual, file.sha256)) {
            return FileCheck.Failed(ArtifactFailure.SHA256_MISMATCH, "file '${file.name}' SHA-256 mismatch")
        }
        return FileCheck.Ok
    }

    /** Verifies a file read back from an installed copy; `null` bytes mean the file is missing. */
    fun verifyInstalledBytes(file: ModelFile, bytes: ByteArray?): FileCheck {
        if (bytes == null) {
            return FileCheck.Failed(ArtifactFailure.MISSING_FILE, "installed file '${file.name}' is missing")
        }
        return verifyBytes(file, bytes)
    }

    /**
     * Streams one artifact from [source], enforcing [ModelFile.sizeBytes] as a hard byte limit and
     * computing SHA-256 incrementally. Never allocates more than the declared size. The stream is
     * always closed. [CancellationException] is rethrown; source/stream errors become [FetchResult.Failed].
     */
    suspend fun fetchAndVerify(
        descriptor: ModelDescriptor,
        file: ModelFile,
        source: ArtifactSource,
        onProgress: ((Long) -> Unit)? = null,
    ): FetchResult {
        val nameProblem = ArtifactNames.problem(file.name, limits.maxFileNameLength)
        if (nameProblem != null) return FetchResult.Failed(ArtifactFailure.UNSAFE_PATH, nameProblem)
        if (file.sizeBytes <= 0L) {
            return FetchResult.Failed(ArtifactFailure.INVALID_DESCRIPTOR, "file '${file.name}' declares non-positive size")
        }
        if (file.sizeBytes > limits.maxFileBytes || file.sizeBytes > Int.MAX_VALUE) {
            return FetchResult.Failed(
                ArtifactFailure.FILE_TOO_LARGE,
                "file '${file.name}' declares ${file.sizeBytes} bytes, limit ${limits.maxFileBytes}",
            )
        }
        val stream = try {
            source.open(descriptor, file)
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return FetchResult.Failed(ArtifactFailure.IO_ERROR, "cannot open '${file.name}': ${t.message ?: t::class.simpleName}")
        }
        val digest = Sha256()
        val chunks = ArrayList<ByteArray>()
        var total = 0L
        try {
            val buffer = ByteArray(READ_CHUNK)
            while (true) {
                val n = stream.read(buffer, 0, buffer.size)
                if (n < 0) break
                if (n == 0) continue
                if (n > buffer.size) {
                    return FetchResult.Failed(ArtifactFailure.IO_ERROR, "stream for '${file.name}' returned $n bytes into ${buffer.size}-byte buffer")
                }
                if (total + n > file.sizeBytes) {
                    return FetchResult.Failed(
                        ArtifactFailure.SIZE_MISMATCH,
                        "file '${file.name}' exceeds declared ${file.sizeBytes} bytes",
                    )
                }
                val chunk = buffer.copyOf(n)
                chunks.add(chunk)
                digest.update(chunk, 0, n)
                total += n
                onProgress?.invoke(total)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            return FetchResult.Failed(ArtifactFailure.IO_ERROR, "cannot read '${file.name}': ${t.message ?: t::class.simpleName}")
        } finally {
            try {
                stream.close()
            } catch (_: Throwable) {
                // Closing a failed stream must not mask the verification verdict.
            }
        }
        if (total != file.sizeBytes) {
            return FetchResult.Failed(
                ArtifactFailure.SIZE_MISMATCH,
                "file '${file.name}' is $total bytes, declared ${file.sizeBytes}",
            )
        }
        val actual = digest.digestHex()
        if (!Sha256.constantTimeEqualsHex(actual, file.sha256)) {
            return FetchResult.Failed(ArtifactFailure.SHA256_MISMATCH, "file '${file.name}' SHA-256 mismatch")
        }
        val out = ByteArray(total.toInt())
        var pos = 0
        for (chunk in chunks) {
            chunk.copyInto(out, pos)
            pos += chunk.size
        }
        return FetchResult.Ok(out)
    }

    private companion object {
        const val READ_CHUNK = 64 * 1024
    }
}

/** One compatibility problem between a descriptor and a compute device. */
data class CompatibilityIssue(
    val failure: ArtifactFailure,
    val message: String,
    val file: String? = null,
)

/** Result of [MlCompatibility.check]. */
data class CompatibilityResult(val issues: List<CompatibilityIssue>) {
    val compatible: Boolean get() = issues.isEmpty()
    val first: CompatibilityIssue? get() = issues.firstOrNull()
    fun summary(): String = issues.joinToString("; ") { it.message }
}

/**
 * Compatibility checks performed BEFORE any download/install and again BEFORE a runtime load:
 * descriptor structure/IO/paths/limits, format & precision support, allowed accelerators/backends/
 * devices, runtime name/version range, OS, ABI, memory limit and architecture-specific model/plugin
 * availability. Pure and deterministic (no I/O).
 */
object MlCompatibility {
    fun check(
        descriptor: ModelDescriptor,
        device: ComputeDevice,
        limits: ArtifactLimits = ArtifactLimits(),
    ): CompatibilityResult {
        val issues = ArrayList<CompatibilityIssue>()
        val verifier = ArtifactVerifier(limits)
        for (v in verifier.validateDescriptor(descriptor)) {
            issues.add(CompatibilityIssue(v.failure, v.message, v.file))
        }
        if (device.id.isBlank()) {
            issues.add(CompatibilityIssue(ArtifactFailure.INVALID_DEVICE, "device id is blank"))
        }
        if (device.backend == Backend.UNKNOWN) {
            issues.add(CompatibilityIssue(ArtifactFailure.UNSUPPORTED_BACKEND, "device '${device.id}' has UNKNOWN backend"))
        } else if (device.backend.accelerator != device.accelerator) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.INVALID_DEVICE,
                    "device '${device.id}' declares accelerator ${device.accelerator}, but backend " +
                        "${device.backend.displayName} targets ${device.backend.accelerator}",
                )
            )
        }
        if (descriptor.format !in device.supportedFormats) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.UNSUPPORTED_FORMAT,
                    "device '${device.id}' (${device.backend.displayName}) does not support format ${descriptor.format}; supported: ${device.supportedFormats}",
                )
            )
        }
        if (descriptor.precision !in device.supportedPrecisions) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.UNSUPPORTED_PRECISION,
                    "device '${device.id}' does not support precision ${descriptor.precision}; supported: ${device.supportedPrecisions}",
                )
            )
        }
        if (device.accelerator !in descriptor.allowedAccelerators) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.UNSUPPORTED_ACCELERATOR,
                    "accelerator ${device.accelerator} is not allowed by model ${descriptor.id}@${descriptor.version}; allowed: ${descriptor.allowedAccelerators}",
                )
            )
        }
        if (descriptor.allowedBackends.isNotEmpty() && device.backend !in descriptor.allowedBackends) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.UNSUPPORTED_BACKEND,
                    "backend ${device.backend} is not allowed by model ${descriptor.id}@${descriptor.version}; allowed: ${descriptor.allowedBackends}",
                )
            )
        }
        if (descriptor.allowedDevices.isNotEmpty() && device.id !in descriptor.allowedDevices) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.UNSUPPORTED_DEVICE,
                    "device '${device.id}' is not in allowedDevices of model ${descriptor.id}@${descriptor.version}",
                )
            )
        }

        val rc = descriptor.runtimeConstraints
        if (rc.os.isNotEmpty()) {
            val os = device.os.trim().lowercase()
            val baseOs = os.substringBefore('-')
            val ok = rc.os.any { c ->
                val normalized = c.trim().lowercase()
                normalized == os || (baseOs.isNotEmpty() && normalized == baseOs)
            }
            if (!ok) {
                issues.add(
                    CompatibilityIssue(
                        ArtifactFailure.UNSUPPORTED_OS,
                        "OS '${device.os}' is not supported by model ${descriptor.id}@${descriptor.version}; supported: ${rc.os}",
                    )
                )
            }
        }
        if (rc.abis.isNotEmpty() && rc.abis.none { it.trim().equals(device.arch.trim(), ignoreCase = true) }) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.UNSUPPORTED_ABI,
                    "ABI/arch '${device.arch}' is not supported by model ${descriptor.id}@${descriptor.version}; supported: ${rc.abis}",
                )
            )
        }
        if (rc.runtime.isNotBlank()) {
            val wanted = rc.runtime.trim()
            val provider = device.backend.provider
            val runtimeName = device.extra[RUNTIME_EXTRA_KEY].orEmpty()
            val matches = provider.contains(wanted, ignoreCase = true) ||
                runtimeName.isNotBlank() && runtimeName.contains(wanted, ignoreCase = true)
            if (!matches) {
                issues.add(
                    CompatibilityIssue(
                        ArtifactFailure.UNSUPPORTED_RUNTIME,
                        "runtime '$provider' does not satisfy required runtime '$wanted' for model ${descriptor.id}@${descriptor.version}",
                    )
                )
            }
        }
        if (rc.minRuntimeVersion.isNotBlank() || rc.maxRuntimeVersion.isNotBlank()) {
            val actual = device.runtimeVersion.trim()
            val tooOld = rc.minRuntimeVersion.isNotBlank() &&
                (actual.isEmpty() || MlVersion.compare(actual, rc.minRuntimeVersion) < 0)
            val tooNew = rc.maxRuntimeVersion.isNotBlank() &&
                (actual.isEmpty() || MlVersion.compare(actual, rc.maxRuntimeVersion) > 0)
            if (tooOld || tooNew) {
                issues.add(
                    CompatibilityIssue(
                        ArtifactFailure.UNSUPPORTED_RUNTIME,
                        "runtime version '$actual' is outside [${rc.minRuntimeVersion}, ${rc.maxRuntimeVersion}] required by model ${descriptor.id}@${descriptor.version}",
                    )
                )
            }
        }
        if (rc.minMemoryBytes != null) {
            val limit = device.memoryLimitBytes
            if (limit != null && limit < rc.minMemoryBytes) {
                issues.add(
                    CompatibilityIssue(
                        ArtifactFailure.INSUFFICIENT_MEMORY,
                        "device '${device.id}' memory limit $limit bytes < required ${rc.minMemoryBytes} bytes",
                    )
                )
            }
        }

        val allFiles = descriptor.effectiveFiles()
        val applicable = verifier.applicableFiles(descriptor, device)
        if (applicable.none { it.role == ArtifactRole.MODEL && !it.optional }) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.NO_APPLICABLE_MODEL_FILE,
                    "no model file of ${descriptor.id}@${descriptor.version} matches device '${device.id}' (arch='${device.arch}', npu.arch='${device.extra[ComputeDevice.NPU_ARCH_KEY].orEmpty()}')",
                )
            )
        }
        val anyPluginDeclared = allFiles.any { it.role == ArtifactRole.RUNTIME_PLUGIN && it.required }
        val anyPluginApplicable = verifier.requiredFiles(descriptor, device).any { it.role == ArtifactRole.RUNTIME_PLUGIN }
        if (anyPluginDeclared && !anyPluginApplicable) {
            issues.add(
                CompatibilityIssue(
                    ArtifactFailure.NO_APPLICABLE_MODEL_FILE,
                    "no runtime plugin of ${descriptor.id}@${descriptor.version} matches device '${device.id}'",
                )
            )
        }
        return CompatibilityResult(issues)
    }

    /** Key in [ComputeDevice.extra] holding an explicit runtime family name for constraint checks. */
    const val RUNTIME_EXTRA_KEY: String = "runtime"
}
