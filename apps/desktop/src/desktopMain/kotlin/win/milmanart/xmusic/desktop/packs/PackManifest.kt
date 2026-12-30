package win.milmanart.xmusic.desktop.packs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import win.milmanart.xmusic.ml.Sha256
import java.nio.charset.StandardCharsets
import java.util.Locale

/** Stable failure codes shared by manifest verification, catalog selection and installation. */
enum class PackFailureCode {
    MANIFEST_TOO_LARGE,
    MALFORMED_JSON,
    UNKNOWN_FIELD,
    UNKNOWN_CRITICAL_FIELD,
    MISSING_FIELD,
    INVALID_FIELD,
    INVALID_ROLE,
    INVALID_ID,
    INVALID_VERSION,
    INVALID_SEQUENCE,
    INVALID_VALIDITY,
    INVALID_RANGE,
    INVALID_ABI_RANGE,
    INVALID_PATH,
    ROOTED_PATH,
    PATH_TRAVERSAL,
    RESERVED_NAME,
    ALTERNATE_STREAM,
    DUPLICATE_PATH,
    PATH_CONFLICT,
    INVALID_HASH,
    INVALID_ENTRYPOINT,
    SIZE_OVERFLOW,
    LIMIT_EXCEEDED,
    SIZE_MISMATCH,
    HASH_MISMATCH,
    CONSENT_REQUIRED,
    UNLISTED_FILE,
    MISSING_FILE,
    INVALID_DEPENDENCY,
    DEPENDENCY_CYCLE,
    INVALID_SOURCE,
    CONFLICTING_IDENTITY,
    NOT_YET_VALID,
    STALE_RELEASE,
    UNTRUSTED_KEY,
    KEY_REVOKED,
    KEY_ROTATED,
    KEY_NOT_VALID,
    BAD_SIGNATURE,
    INVALID_KEY,
    UNSUPPORTED_APP,
    UNSUPPORTED_OS,
    UNSUPPORTED_ARCH,
    UNSUPPORTED_ABI,
    UNSUPPORTED_MODEL_SCHEMA,
    MISSING_DEPENDENCY,
    INCOMPATIBLE_DEPENDENCY,
    LOCKED,
    TOMBSTONED,
    NOT_INSTALLED,
    NO_PREVIOUS_VERSION,
    PROBE_FAILED,
    DISK_FULL,
    IO_ERROR,
    UNSAFE_PATH,
    UNSUPPORTED_SOURCE,
    CANCELLED,
}

data class PackLimits(
    val maxManifestBytes: Int = 512 * 1024,
    val maxFiles: Int = 256,
    val maxFileBytes: Long = 512L * 1024 * 1024,
    val maxExpandedBytes: Long = 2L * 1024 * 1024 * 1024,
    val maxDownloadBytes: Long = 2L * 1024 * 1024 * 1024,
    val maxPathLength: Int = 240,
    val maxDependencies: Int = 32,
    val maxSources: Int = 16,
) {
    init {
        require(maxManifestBytes > 0) { "maxManifestBytes must be positive" }
        require(maxFiles > 0) { "maxFiles must be positive" }
        require(maxFileBytes > 0) { "maxFileBytes must be positive" }
        require(maxExpandedBytes > 0) { "maxExpandedBytes must be positive" }
        require(maxDownloadBytes > 0) { "maxDownloadBytes must be positive" }
        require(maxPathLength > 0) { "maxPathLength must be positive" }
        require(maxDependencies > 0) { "maxDependencies must be positive" }
        require(maxSources > 0) { "maxSources must be positive" }
    }
}

enum class PackRole(val wire: String) {
    FOCUS_MODEL("focus-model"),
    FOCUS_RUNTIME("focus-runtime"),
    RTC_WORKER("rtc-worker"),
    SOLVER("solver"),
    DATA("data");

    companion object {
        fun fromWire(raw: String): PackRole? = entries.firstOrNull { it.wire == raw }
    }
}

/** Allowlist of roles, pack ids, dependency ids and entrypoint extensions. */
data class PackAllowlist(
    val allowedRoles: Set<PackRole> = PackRole.entries.toSet(),
    val allowedPackIds: Set<String>? = null,
    val allowedDependencyIds: Set<String>? = null,
    val allowedEntrypointExtensions: Set<String> = setOf(
        "exe", "dll", "onnx", "bin", "dat", "json", "js", "wasm", "tflite", "pt",
    ),
) {
    fun allows(manifest: PackManifest): PackFailureCode? {
        if (manifest.role !in allowedRoles) return PackFailureCode.INVALID_ROLE
        if (allowedPackIds != null && manifest.id !in allowedPackIds) return PackFailureCode.INVALID_ID
        if (allowedDependencyIds != null) {
            for (dep in manifest.dependencies) {
                if (dep.id !in allowedDependencyIds) return PackFailureCode.INVALID_DEPENDENCY
            }
        }
        val ext = manifest.entrypoint.substringAfterLast('.', "").lowercase(Locale.ROOT)
        if (ext.isEmpty() || ext !in allowedEntrypointExtensions) return PackFailureCode.INVALID_ENTRYPOINT
        return null
    }
}

/** Strict numeric dotted version comparison and validation for packs. */
object PackVersions {
    private val VERSION = Regex("^[0-9]+(\\.[0-9]+){0,3}([-+][A-Za-z0-9.-]+)?$")

    fun parse(raw: String): List<Long>? {
        if (raw.isEmpty() || raw.length > 64 || !VERSION.matches(raw)) return null
        val core = raw.substringBefore('-').substringBefore('+')
        val parts = core.split('.')
        if (parts.size > 4) return null
        val out = ArrayList<Long>(parts.size)
        for (part in parts) {
            if (part.isEmpty() || part.length > 9) return null
            val value = part.toLongOrNull() ?: return null
            out.add(value)
        }
        return out
    }

    fun isValid(raw: String): Boolean = parse(raw) != null

    fun compare(a: String, b: String): Int {
        val pa = parse(a) ?: emptyList()
        val pb = parse(b) ?: emptyList()
        val n = maxOf(pa.size, pb.size)
        for (i in 0 until n) {
            val x = pa.getOrElse(i) { 0L }
            val y = pb.getOrElse(i) { 0L }
            if (x != y) return if (x < y) -1 else 1
        }
        return 0
    }
}

/** Inclusive lower / exclusive upper version bound; either side may be open. */
data class PackVersionRange(
    val minInclusive: String? = null,
    val maxExclusive: String? = null,
) {
    fun structuralErrors(): List<String> {
        val errors = ArrayList<String>()
        if (minInclusive == null && maxExclusive == null) errors.add("range must declare a lower or upper bound")
        if (minInclusive != null && !PackVersions.isValid(minInclusive)) errors.add("invalid minimum version '$minInclusive'")
        if (maxExclusive != null && !PackVersions.isValid(maxExclusive)) errors.add("invalid maximum version '$maxExclusive'")
        if (minInclusive != null && maxExclusive != null && PackVersions.isValid(minInclusive) && PackVersions.isValid(maxExclusive) &&
            PackVersions.compare(minInclusive, maxExclusive) >= 0
        ) {
            errors.add("minimum version '$minInclusive' must be lower than maximum '$maxExclusive'")
        }
        return errors
    }

    fun contains(version: String): Boolean {
        if (!PackVersions.isValid(version)) return false
        if (minInclusive != null && PackVersions.compare(version, minInclusive) < 0) return false
        if (maxExclusive != null && PackVersions.compare(version, maxExclusive) >= 0) return false
        return true
    }

    fun describe(): String = "${minInclusive ?: "*"}..<${maxExclusive ?: "*"}"

    companion object {
        fun parseText(raw: String): PackVersionRange? {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("[") || !trimmed.endsWith(")")) return null
            val inner = trimmed.substring(1, trimmed.length - 1)
            val comma = inner.indexOf(',')
            if (comma < 0) return null
            val min = inner.substring(0, comma).trim().takeIf { it.isNotEmpty() }
            val max = inner.substring(comma + 1).trim().takeIf { it.isNotEmpty() }
            val range = PackVersionRange(min, max)
            return if (range.structuralErrors().isEmpty()) range else null
        }
    }
}

data class PackDependency(
    val id: String,
    val range: PackVersionRange,
    val optional: Boolean = false,
)

data class PackSource(
    val name: String,
    val license: String,
    val url: String = "",
)

data class PackFile(
    val path: String,
    val sizeBytes: Long,
    val sha256: String,
)

data class PackManifest(
    val schemaVersion: Int = 1,
    val id: String,
    val version: String,
    val role: PackRole,
    val releaseSequence: Long,
    val notBeforeEpochMs: Long,
    val notAfterEpochMs: Long,
    val appRange: PackVersionRange,
    val os: Set<String>,
    val arch: Set<String>,
    val minAbiProtocol: Int,
    val maxAbiProtocol: Int,
    val modelSchema: String,
    val dependencies: List<PackDependency>,
    val sources: List<PackSource>,
    val downloadSizeBytes: Long,
    val expandedSizeBytes: Long,
    val files: List<PackFile>,
    val entrypoint: String,
    val criticalPackFormat: String? = null,
) {
    fun requiredDependencies(): List<PackDependency> = dependencies.filter { !it.optional }

    fun consentFingerprint(): String {
        val sb = StringBuilder()
        sb.append("xmusic-pack-consent-v1\n")
        sb.append("id=").append(id).append('\n')
        sb.append("version=").append(version).append('\n')
        sb.append("role=").append(role.wire).append('\n')
        sb.append("sequence=").append(releaseSequence).append('\n')
        sb.append("download=").append(downloadSizeBytes).append('\n')
        sb.append("expanded=").append(expandedSizeBytes).append('\n')
        sb.append("entrypoint=").append(entrypoint).append('\n')
        for (dep in dependencies) {
            sb.append("dep=").append(dep.id).append(':').append(dep.range.describe()).append(':').append(dep.optional).append('\n')
        }
        for (source in sources) {
            sb.append("source=").append(source.name).append(':').append(source.license).append(':').append(source.url).append('\n')
        }
        val sorted = files.sortedBy { it.path.lowercase(Locale.ROOT) }
        for (file in sorted) {
            sb.append("file=").append(file.path).append(':').append(file.sizeBytes).append(':').append(file.sha256).append('\n')
        }
        return Sha256.hex(sb.toString().toByteArray(StandardCharsets.UTF_8))
    }

    fun checkCompatibility(env: PackEnvironment): PackCompatibility {
        val issues = ArrayList<PackCompatibilityIssue>()
        if (env.nowEpochMs < notBeforeEpochMs) {
            issues.add(PackCompatibilityIssue(PackFailureCode.NOT_YET_VALID, "release $id@$version is not valid before $notBeforeEpochMs"))
        }
        if (env.nowEpochMs >= notAfterEpochMs) {
            issues.add(PackCompatibilityIssue(PackFailureCode.STALE_RELEASE, "release $id@$version expired at $notAfterEpochMs"))
        }
        if (!PackVersions.isValid(env.appVersion) || !appRange.contains(env.appVersion)) {
            issues.add(
                PackCompatibilityIssue(
                    PackFailureCode.UNSUPPORTED_APP,
                    "app version '${env.appVersion}' is outside ${appRange.describe()} required by $id@$version",
                )
            )
        }
        if (os.none { it.equals(env.os.trim(), ignoreCase = true) }) {
            issues.add(PackCompatibilityIssue(PackFailureCode.UNSUPPORTED_OS, "OS '${env.os}' is not supported by $id@$version ($os)"))
        }
        if (arch.none { it.equals(env.arch.trim(), ignoreCase = true) }) {
            issues.add(PackCompatibilityIssue(PackFailureCode.UNSUPPORTED_ARCH, "arch '${env.arch}' is not supported by $id@$version ($arch)"))
        }
        if (env.abiProtocol < minAbiProtocol || env.abiProtocol > maxAbiProtocol) {
            issues.add(
                PackCompatibilityIssue(
                    PackFailureCode.UNSUPPORTED_ABI,
                    "ABI protocol ${env.abiProtocol} is outside [$minAbiProtocol, $maxAbiProtocol] required by $id@$version",
                )
            )
        }
        if (modelSchema != env.modelSchema) {
            issues.add(
                PackCompatibilityIssue(
                    PackFailureCode.UNSUPPORTED_MODEL_SCHEMA,
                    "model schema '${env.modelSchema}' does not match '${modelSchema}' required by $id@$version",
                )
            )
        }
        return PackCompatibility(issues)
    }

    companion object {
        const val SCHEMA_VERSION = 1
    }
}

data class PackCompatibilityIssue(val code: PackFailureCode, val message: String)

data class PackCompatibility(val issues: List<PackCompatibilityIssue>) {
    val compatible: Boolean get() = issues.isEmpty()
    fun summary(): String = issues.joinToString("; ") { it.message }
}

data class PackEnvironment(
    val appVersion: String,
    val os: String,
    val arch: String,
    val abiProtocol: Int,
    val modelSchema: String,
    val nowEpochMs: Long,
)

sealed interface PackManifestParseResult {
    data class Valid(val manifest: PackManifest) : PackManifestParseResult
    data class Invalid(val code: PackFailureCode, val message: String) : PackManifestParseResult
}

/** Safe relative path validation for pack files, including Windows-specific hazards. */
object PackPathRules {
    data class Check(val ok: Boolean, val code: PackFailureCode? = null, val message: String = "")

    private val ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")
    private val RESERVED = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).map { "COM$it" } + (1..9).map { "LPT$it" }
    private val FORBIDDEN_CHARS = setOf('<', '>', ':', '"', '|', '?', '*')

    fun validateRelative(raw: String, maxLength: Int = 240): Check {
        if (raw.isEmpty()) return Check(false, PackFailureCode.INVALID_PATH, "path is empty")
        if (raw.length > maxLength) return Check(false, PackFailureCode.INVALID_PATH, "path exceeds $maxLength characters")
        if (raw.any { it.code < 0x20 || it.code == 0x7f }) {
            return Check(false, PackFailureCode.ALTERNATE_STREAM, "control characters are not allowed in path")
        }
        if (raw.startsWith("/") || raw.startsWith("\\")) {
            return Check(false, PackFailureCode.ROOTED_PATH, "rooted paths are not allowed")
        }
        if (raw.length >= 2 && raw[1] == ':') {
            return Check(false, PackFailureCode.ROOTED_PATH, "drive-rooted paths are not allowed")
        }
        if (raw.contains(':')) return Check(false, PackFailureCode.ALTERNATE_STREAM, "alternate data streams are not allowed")
        if (raw.contains('\\')) return Check(false, PackFailureCode.INVALID_PATH, "backslashes are not allowed; use '/'")
        if (raw.any { it.code > 0x7e }) return Check(false, PackFailureCode.INVALID_PATH, "non-ASCII characters are not allowed")
        val parts = raw.split('/')
        for (part in parts) {
            if (part.isEmpty() || part == "." || part == "..") {
                return Check(false, PackFailureCode.PATH_TRAVERSAL, "empty, '.' or '..' path segments are not allowed")
            }
            if (part.length > 128) return Check(false, PackFailureCode.INVALID_PATH, "path segment exceeds 128 characters")
            if (part.endsWith(".") || part.endsWith(" ")) {
                return Check(false, PackFailureCode.INVALID_PATH, "path segment must not end with a dot or space")
            }
            if (part.any { it in FORBIDDEN_CHARS }) {
                return Check(false, PackFailureCode.INVALID_PATH, "forbidden characters in path segment '$part'")
            }
            val stem = part.substringBefore('.').uppercase(Locale.ROOT)
            if (stem in RESERVED) {
                return Check(false, PackFailureCode.RESERVED_NAME, "reserved Windows device name '$part'")
            }
        }
        return Check(true)
    }

    fun caseKey(path: String): String = path.lowercase(Locale.ROOT)

    fun validatePackId(id: String): Check {
        if (id.isEmpty() || id.length > 64 || !ID_REGEX.matches(id) || id.contains("..") || id.endsWith(".")) {
            return Check(false, PackFailureCode.INVALID_ID, "invalid pack id '$id'")
        }
        return Check(true)
    }
}

private class PackParseFailure(val code: PackFailureCode, message: String) : Exception(message)

/** Strict, bounded parser for exact manifest bytes. No signature trust is implied by parsing. */
object PackManifestParser {
    const val CRITICAL_PACK_FORMAT_KEY = "packFormat"
    const val CRITICAL_PACK_FORMAT_VALUE = "v1"

    private val TOP_LEVEL = setOf(
        "schemaVersion", "id", "version", "role", "releaseSequence", "notBeforeEpochMs", "notAfterEpochMs",
        "appRange", "os", "arch", "minAbiProtocol", "maxAbiProtocol", "modelSchema", "dependencies", "sources",
        "downloadSizeBytes", "expandedSizeBytes", "files", "entrypoint", "critical",
    )
    private val FILE_KEYS = setOf("path", "sizeBytes", "sha256")
    private val DEP_KEYS = setOf("id", "range", "optional")
    private val SOURCE_KEYS = setOf("name", "license", "url")
    private val RANGE_KEYS = setOf("minInclusive", "maxExclusive")
    private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    private val MODEL_SCHEMA_REGEX = Regex("^[a-z0-9][a-z0-9._:-]{0,63}$")
    private val OS_ARCH_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,31}$")

    fun parse(bytes: ByteArray, limits: PackLimits = PackLimits(), allowlist: PackAllowlist = PackAllowlist()): PackManifestParseResult {
        if (bytes.isEmpty()) return PackManifestParseResult.Invalid(PackFailureCode.MANIFEST_TOO_LARGE, "manifest is empty")
        if (bytes.size > limits.maxManifestBytes) {
            return PackManifestParseResult.Invalid(PackFailureCode.MANIFEST_TOO_LARGE, "manifest is ${bytes.size} bytes, limit ${limits.maxManifestBytes}")
        }
        return try {
            val text = String(bytes, StandardCharsets.UTF_8)
            val element = try {
                Json.parseToJsonElement(text)
            } catch (t: Throwable) {
                throw PackParseFailure(PackFailureCode.MALFORMED_JSON, "manifest is not valid JSON")
            }
            val obj = element as? JsonObject
                ?: throw PackParseFailure(PackFailureCode.MALFORMED_JSON, "manifest root must be a JSON object")
            PackManifestParseResult.Valid(parseObject(obj, limits, allowlist))
        } catch (failure: PackParseFailure) {
            PackManifestParseResult.Invalid(failure.code, failure.message ?: "invalid manifest")
        } catch (t: Throwable) {
            PackManifestParseResult.Invalid(PackFailureCode.MALFORMED_JSON, "manifest parse failed: ${t::class.simpleName}")
        }
    }

    fun parseOrThrow(bytes: ByteArray, limits: PackLimits = PackLimits(), allowlist: PackAllowlist = PackAllowlist()): PackManifest {
        return when (val result = parse(bytes, limits, allowlist)) {
            is PackManifestParseResult.Valid -> result.manifest
            is PackManifestParseResult.Invalid -> throw IllegalArgumentException("${result.code}: ${result.message}")
        }
    }

    private fun fail(code: PackFailureCode, message: String): Nothing = throw PackParseFailure(code, message)

    private fun parseObject(obj: JsonObject, limits: PackLimits, allowlist: PackAllowlist): PackManifest {
        for (key in obj.keys) {
            if (key !in TOP_LEVEL) {
                val code = if (key.startsWith("critical", ignoreCase = true)) PackFailureCode.UNKNOWN_CRITICAL_FIELD else PackFailureCode.UNKNOWN_FIELD
                fail(code, "unknown manifest field '$key'")
            }
        }
        val schemaVersion = reqInt(obj, "schemaVersion", 1, 1)
        val id = reqString(obj, "id", 64)
        if (!PackPathRules.validatePackId(id).ok) fail(PackFailureCode.INVALID_ID, "invalid pack id '$id'")
        if (allowlist.allowedPackIds != null && id !in allowlist.allowedPackIds) fail(PackFailureCode.INVALID_ID, "pack id '$id' is not allowed")
        val version = reqString(obj, "version", 64)
        if (!PackVersions.isValid(version)) fail(PackFailureCode.INVALID_VERSION, "invalid version '$version'")
        val roleRaw = reqString(obj, "role", 32)
        val role = PackRole.fromWire(roleRaw) ?: fail(PackFailureCode.INVALID_ROLE, "unknown pack role '$roleRaw'")
        if (role !in allowlist.allowedRoles) fail(PackFailureCode.INVALID_ROLE, "role '${role.wire}' is not allowed")

        val releaseSequence = reqLong(obj, "releaseSequence", 1L, Long.MAX_VALUE)
        val notBefore = reqLong(obj, "notBeforeEpochMs", 0L, Long.MAX_VALUE)
        val notAfter = reqLong(obj, "notAfterEpochMs", 0L, Long.MAX_VALUE)
        if (notAfter <= notBefore) fail(PackFailureCode.INVALID_VALIDITY, "notAfterEpochMs must be greater than notBeforeEpochMs")
        val appRange = parseRange(obj["appRange"], "appRange")
        val os = parseStringSet(obj, "os", 8, OS_ARCH_REGEX, PackFailureCode.INVALID_FIELD)
        val arch = parseStringSet(obj, "arch", 8, OS_ARCH_REGEX, PackFailureCode.INVALID_FIELD)
        val minAbi = reqInt(obj, "minAbiProtocol", 1, 1_000_000)
        val maxAbi = reqInt(obj, "maxAbiProtocol", 1, 1_000_000)
        if (minAbi > maxAbi) fail(PackFailureCode.INVALID_ABI_RANGE, "minAbiProtocol exceeds maxAbiProtocol")
        val modelSchema = reqString(obj, "modelSchema", 64)
        if (!MODEL_SCHEMA_REGEX.matches(modelSchema)) fail(PackFailureCode.INVALID_FIELD, "invalid modelSchema '$modelSchema'")

        val depsEl = obj["dependencies"] ?: fail(PackFailureCode.MISSING_FIELD, "missing field 'dependencies'")
        val depsArr = depsEl as? JsonArray ?: fail(PackFailureCode.INVALID_FIELD, "dependencies must be an array")
        if (depsArr.size > limits.maxDependencies) fail(PackFailureCode.LIMIT_EXCEEDED, "too many dependencies (${depsArr.size})")
        val dependencies = ArrayList<PackDependency>(depsArr.size)
        val seenDeps = HashSet<String>()
        for (el in depsArr) {
            val depObj = el as? JsonObject ?: fail(PackFailureCode.INVALID_DEPENDENCY, "dependency must be an object")
            rejectUnknown(depObj, DEP_KEYS, "dependency")
            val depId = reqString(depObj, "id", 64)
            if (!PackPathRules.validatePackId(depId).ok) fail(PackFailureCode.INVALID_DEPENDENCY, "invalid dependency id '$depId'")
            if (depId == id) fail(PackFailureCode.DEPENDENCY_CYCLE, "pack '$id' cannot depend on itself")
            if (!seenDeps.add(depId)) fail(PackFailureCode.INVALID_DEPENDENCY, "duplicate dependency '$depId'")
            if (allowlist.allowedDependencyIds != null && depId !in allowlist.allowedDependencyIds) {
                fail(PackFailureCode.INVALID_DEPENDENCY, "dependency '$depId' is not allowed")
            }
            val depRange = parseRange(depObj["range"], "dependency range")
            val optional = depObj["optional"]?.let { parseBool(it, "optional") } ?: false
            dependencies.add(PackDependency(depId, depRange, optional))
        }

        val sourcesEl = obj["sources"] ?: fail(PackFailureCode.MISSING_FIELD, "missing field 'sources'")
        val sourcesArr = sourcesEl as? JsonArray ?: fail(PackFailureCode.INVALID_FIELD, "sources must be an array")
        if (sourcesArr.isEmpty() || sourcesArr.size > limits.maxSources) {
            fail(PackFailureCode.INVALID_SOURCE, "sources must contain 1..${limits.maxSources} entries")
        }
        val sources = ArrayList<PackSource>(sourcesArr.size)
        for (el in sourcesArr) {
            val srcObj = el as? JsonObject ?: fail(PackFailureCode.INVALID_SOURCE, "source entry must be an object")
            rejectUnknown(srcObj, SOURCE_KEYS, "source")
            val name = reqString(srcObj, "name", 128)
            val license = reqString(srcObj, "license", 128)
            val url = if (srcObj.containsKey("url")) reqString(srcObj, "url", 512) else ""
            if (url.isNotEmpty()) {
                if (!url.startsWith("https://") || url.any { it.isWhitespace() || it.code < 0x20 }) {
                    fail(PackFailureCode.INVALID_SOURCE, "source url must be an https URL without whitespace")
                }
            }
            sources.add(PackSource(name, license, url))
        }

        val downloadBytes = reqLong(obj, "downloadSizeBytes", 1L, limits.maxDownloadBytes)
        val expandedBytes = reqLong(obj, "expandedSizeBytes", 1L, limits.maxExpandedBytes)

        val filesEl = obj["files"] ?: fail(PackFailureCode.MISSING_FIELD, "missing field 'files'")
        val filesArr = filesEl as? JsonArray ?: fail(PackFailureCode.INVALID_FIELD, "files must be an array")
        if (filesArr.isEmpty()) fail(PackFailureCode.INVALID_FIELD, "files must not be empty")
        if (filesArr.size > limits.maxFiles) fail(PackFailureCode.LIMIT_EXCEEDED, "too many files (${filesArr.size}), limit ${limits.maxFiles}")
        val files = ArrayList<PackFile>(filesArr.size)
        val seenCase = HashSet<String>()
        var sum = 0L
        for (el in filesArr) {
            val fileObj = el as? JsonObject ?: fail(PackFailureCode.INVALID_FIELD, "file entry must be an object")
            rejectUnknown(fileObj, FILE_KEYS, "file")
            val rawPath = reqString(fileObj, "path", limits.maxPathLength)
            val check = PackPathRules.validateRelative(rawPath, limits.maxPathLength)
            if (!check.ok) fail(check.code ?: PackFailureCode.INVALID_PATH, check.message)
            val caseKey = PackPathRules.caseKey(rawPath)
            if (!seenCase.add(caseKey)) fail(PackFailureCode.DUPLICATE_PATH, "duplicate or case-equivalent path '$rawPath'")
            val size = reqLong(fileObj, "sizeBytes", 0L, limits.maxFileBytes)
            val sha = reqString(fileObj, "sha256", 64)
            if (!SHA256_REGEX.matches(sha)) fail(PackFailureCode.INVALID_HASH, "file '$rawPath' has an invalid SHA-256")
            if (size > Long.MAX_VALUE - sum) fail(PackFailureCode.SIZE_OVERFLOW, "declared file sizes overflow")
            sum += size
            if (sum > limits.maxExpandedBytes) fail(PackFailureCode.LIMIT_EXCEEDED, "expanded file bytes exceed limit")
            files.add(PackFile(rawPath, size, sha))
        }
        // A path cannot be both a file and a directory prefix of another file.
        for (path in files.map { PackPathRules.caseKey(it.path) }) {
            for (other in files.map { PackPathRules.caseKey(it.path) }) {
                if (path != other && other.startsWith("$path/")) {
                    fail(PackFailureCode.PATH_CONFLICT, "file path collides with directory prefix: '$path'")
                }
            }
        }
        if (sum != expandedBytes) {
            fail(PackFailureCode.SIZE_MISMATCH, "sum of file sizes $sum does not equal expandedSizeBytes $expandedBytes")
        }

        val entrypoint = reqString(obj, "entrypoint", limits.maxPathLength)
        val epCheck = PackPathRules.validateRelative(entrypoint, limits.maxPathLength)
        if (!epCheck.ok) fail(PackFailureCode.INVALID_ENTRYPOINT, epCheck.message)
        val epFile = files.firstOrNull { it.path == entrypoint }
            ?: fail(PackFailureCode.INVALID_ENTRYPOINT, "entrypoint '$entrypoint' is not listed in files")

        var criticalFormat: String? = null
        val criticalEl = obj["critical"]
        if (criticalEl != null) {
            val criticalObj = criticalEl as? JsonObject ?: fail(PackFailureCode.UNKNOWN_CRITICAL_FIELD, "critical must be an object")
            for (key in criticalObj.keys) {
                if (key != CRITICAL_PACK_FORMAT_KEY) fail(PackFailureCode.UNKNOWN_CRITICAL_FIELD, "unknown critical field '$key'")
            }
            val format = reqString(criticalObj, CRITICAL_PACK_FORMAT_KEY, 16)
            if (format != CRITICAL_PACK_FORMAT_VALUE) fail(PackFailureCode.UNKNOWN_CRITICAL_FIELD, "unsupported critical packFormat '$format'")
            criticalFormat = format
        }

        val manifest = PackManifest(
            schemaVersion = schemaVersion,
            id = id,
            version = version,
            role = role,
            releaseSequence = releaseSequence,
            notBeforeEpochMs = notBefore,
            notAfterEpochMs = notAfter,
            appRange = appRange,
            os = os,
            arch = arch,
            minAbiProtocol = minAbi,
            maxAbiProtocol = maxAbi,
            modelSchema = modelSchema,
            dependencies = dependencies,
            sources = sources,
            downloadSizeBytes = downloadBytes,
            expandedSizeBytes = expandedBytes,
            files = files,
            entrypoint = epFile.path,
            criticalPackFormat = criticalFormat,
        )
        val allowed = allowlist.allows(manifest)
        if (allowed != null) fail(allowed, "manifest is not permitted by the pack allowlist")
        return manifest
    }

    private fun rejectUnknown(obj: JsonObject, allowed: Set<String>, label: String) {
        for (key in obj.keys) {
            if (key !in allowed) {
                val code = if (key.startsWith("critical", ignoreCase = true)) PackFailureCode.UNKNOWN_CRITICAL_FIELD else PackFailureCode.UNKNOWN_FIELD
                fail(code, "unknown $label field '$key'")
            }
        }
    }

    private fun reqString(obj: JsonObject, key: String, maxLen: Int): String {
        val el = obj[key] ?: fail(PackFailureCode.MISSING_FIELD, "missing field '$key'")
        val prim = el as? JsonPrimitive ?: fail(PackFailureCode.INVALID_FIELD, "field '$key' must be a string")
        if (!prim.isString) fail(PackFailureCode.INVALID_FIELD, "field '$key' must be a string")
        val value = prim.content
        if (value.isEmpty() || value.length > maxLen) fail(PackFailureCode.INVALID_FIELD, "field '$key' length is out of bounds")
        if (value.any { it.code < 0x20 || it.code == 0x7f }) fail(PackFailureCode.INVALID_FIELD, "field '$key' contains control characters")
        return value
    }

    private fun reqInt(obj: JsonObject, key: String, min: Int, max: Int): Int {
        val value = reqLong(obj, key, min.toLong(), max.toLong())
        return value.toInt()
    }

    private fun reqLong(obj: JsonObject, key: String, min: Long, max: Long): Long {
        val el = obj[key] ?: fail(PackFailureCode.MISSING_FIELD, "missing field '$key'")
        val prim = el as? JsonPrimitive ?: fail(PackFailureCode.INVALID_FIELD, "field '$key' must be an integer")
        if (prim.isString) fail(PackFailureCode.INVALID_FIELD, "field '$key' must be an integer")
        val value = prim.content.toLongOrNull() ?: fail(PackFailureCode.INVALID_FIELD, "field '$key' is not a bounded integer")
        if (value < min || value > max) fail(PackFailureCode.LIMIT_EXCEEDED, "field '$key' value $value is out of range [$min, $max]")
        return value
    }

    private fun parseBool(el: JsonElement, label: String): Boolean {
        val prim = el as? JsonPrimitive ?: fail(PackFailureCode.INVALID_FIELD, "$label must be a boolean")
        if (prim.isString) fail(PackFailureCode.INVALID_FIELD, "$label must be a boolean")
        return prim.booleanOrNull ?: fail(PackFailureCode.INVALID_FIELD, "$label must be a boolean")
    }

    private fun parseStringSet(
        obj: JsonObject,
        key: String,
        maxSize: Int,
        regex: Regex,
        code: PackFailureCode,
    ): Set<String> {
        val el = obj[key] ?: fail(PackFailureCode.MISSING_FIELD, "missing field '$key'")
        val arr = el as? JsonArray ?: fail(code, "$key must be an array")
        if (arr.isEmpty() || arr.size > maxSize) fail(code, "$key must contain 1..$maxSize entries")
        val out = LinkedHashSet<String>()
        for (item in arr) {
            val prim = item as? JsonPrimitive ?: fail(code, "$key entries must be strings")
            if (!prim.isString) fail(code, "$key entries must be strings")
            val value = prim.content.lowercase(Locale.ROOT)
            if (!regex.matches(value)) fail(code, "invalid $key entry '${prim.content}'")
            if (!out.add(value)) fail(code, "duplicate $key entry '${prim.content}'")
        }
        return out
    }

    private fun parseRange(el: JsonElement?, label: String): PackVersionRange {
        if (el == null) fail(PackFailureCode.MISSING_FIELD, "missing range '$label'")
        if (el is JsonPrimitive && el.isString) {
            return PackVersionRange.parseText(el.content) ?: fail(PackFailureCode.INVALID_RANGE, "invalid $label '${el.content}'")
        }
        val obj = el as? JsonObject ?: fail(PackFailureCode.INVALID_RANGE, "$label must be an object or range string")
        rejectUnknown(obj, RANGE_KEYS, label)
        val min = obj["minInclusive"]?.let { primitiveString(it, "$label.minInclusive") }
        val max = obj["maxExclusive"]?.let { primitiveString(it, "$label.maxExclusive") }
        val range = PackVersionRange(min, max)
        val errors = range.structuralErrors()
        if (errors.isNotEmpty()) fail(PackFailureCode.INVALID_RANGE, errors.joinToString("; "))
        return range
    }

    private fun primitiveString(el: JsonElement, label: String): String {
        val prim = el as? JsonPrimitive ?: fail(PackFailureCode.INVALID_RANGE, "$label must be a string")
        if (!prim.isString) fail(PackFailureCode.INVALID_RANGE, "$label must be a string")
        if (prim.content.isEmpty() || prim.content.length > 64) fail(PackFailureCode.INVALID_RANGE, "$label is out of bounds")
        return prim.content
    }
}

/** Dependency-cycle detection over pack ids. */
object PackDependencyGraph {
    fun findCycle(edges: Map<String, Set<String>>): List<String>? {
        val state = HashMap<String, Int>() // 0 unvisited, 1 visiting, 2 done
        val stack = ArrayList<String>()
        fun dfs(node: String): List<String>? {
            state[node] = 1
            stack.add(node)
            for (next in edges[node].orEmpty().sorted()) {
                when (state[next] ?: 0) {
                    1 -> {
                        val start = stack.indexOf(next)
                        if (start >= 0) return stack.subList(start, stack.size).toList() + next
                    }
                    0 -> {
                        val cycle = dfs(next)
                        if (cycle != null) return cycle
                    }
                }
            }
            stack.removeAt(stack.size - 1)
            state[node] = 2
            return null
        }
        for (node in edges.keys.sorted()) {
            if ((state[node] ?: 0) == 0) {
                val cycle = dfs(node)
                if (cycle != null) return cycle
            }
        }
        return null
    }

    fun edgesOf(manifests: Collection<PackManifest>): Map<String, Set<String>> {
        val edges = LinkedHashMap<String, MutableSet<String>>()
        for (m in manifests) {
            val set = edges.getOrPut(m.id) { LinkedHashSet() }
            for (dep in m.requiredDependencies()) {
                set.add(dep.id)
                edges.getOrPut(dep.id) { LinkedHashSet() }
            }
        }
        return edges.mapValues { it.value.toSet() }
    }
}
