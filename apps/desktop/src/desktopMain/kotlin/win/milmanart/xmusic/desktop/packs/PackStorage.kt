package win.milmanart.xmusic.desktop.packs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import win.milmanart.xmusic.ml.Sha256
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.Locale
import java.util.UUID

/** Per-profile pack choices persisted separately from activation receipts and family preferences. */
data class PackChoice(
    val packId: String,
    val selectedVersion: String? = null,
    val consentFingerprint: String? = null,
    val enabled: Boolean = true,
    val tombstoned: Boolean = false,
    val consentedAtEpochMs: Long = 0L,
    val purpose: String = PackSelectionStore.DEFAULT_PURPOSE,
    /** Per-version granted consent fingerprints; rollback/compatibility fallback never fabricates consent. */
    val consents: Map<String, String> = emptyMap(),
)

/**
 * Versioned, purpose-scoped pack selection store. It never writes telemetry, training, hosting,
 * presence or upload preferences; those remain owned by their own feature stores.
 */
class PackSelectionStore(file: Path) {
    private val target: Path = file.toAbsolutePath().normalize()
    private val lock = Any()

    init {
        require(target.fileName != null) { "selection store requires a file path" }
    }

    fun all(): Map<String, PackChoice> = synchronized(lock) { loadLocked() }

    fun choice(packId: String): PackChoice? = synchronized(lock) { loadLocked()[packId] }

    fun save(choice: PackChoice): Boolean = synchronized(lock) {
        if (!PackPathRules.validatePackId(choice.packId).ok) return false
        if (!isValidPurpose(choice.purpose)) return false
        if (choice.consents.size > 64) return false
        val map = LinkedHashMap(loadLocked())
        map[choice.packId] = choice
        writeLocked(map)
    }

    fun remove(packId: String): Boolean = synchronized(lock) {
        val map = LinkedHashMap(loadLocked())
        if (map.remove(packId) == null) return true
        writeLocked(map)
    }

    private fun loadLocked(): Map<String, PackChoice> {
        try {
            val bytes = PackFiles.readBounded(target, MAX_BYTES) ?: return emptyMap()
            val root = Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)) as? JsonObject ?: return emptyMap()
            val schema = (root["schemaVersion"] as? JsonPrimitive)?.let { if (it.isString) null else it.content.toIntOrNull() } ?: return emptyMap()
            if (schema != SCHEMA_VERSION) return emptyMap()
            val choices = root["choices"] as? JsonObject ?: return emptyMap()
            val out = LinkedHashMap<String, PackChoice>()
            for ((id, el) in choices) {
                if (!PackPathRules.validatePackId(id).ok) continue
                val obj = el as? JsonObject ?: continue
                val selectedVersion = optionalString(obj["selectedVersion"])
                val fingerprint = optionalString(obj["consentFingerprint"])
                val enabled = booleanField(obj["enabled"]) ?: continue
                val tombstoned = booleanField(obj["tombstoned"]) ?: false
                val consentedAt = longField(obj["consentedAtEpochMs"]) ?: 0L
                val purpose = optionalString(obj["purpose"]) ?: DEFAULT_PURPOSE
                if (selectedVersion != null && !PackVersions.isValid(selectedVersion)) continue
                val consents = LinkedHashMap<String, String>()
                (obj["consents"] as? JsonObject)?.let { consentObj ->
                    if (consentObj.size <= 64) {
                        for ((version, value) in consentObj) {
                            if (!PackVersions.isValid(version)) continue
                            val granted = optionalString(value) ?: continue
                            consents[version] = granted
                        }
                    }
                }
                out[id] = PackChoice(id, selectedVersion, fingerprint, enabled, tombstoned, consentedAt, purpose, consents)
            }
            return out
        } catch (_: Throwable) {
            return emptyMap()
        }
    }

    private fun writeLocked(map: Map<String, PackChoice>): Boolean {
        val json = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            putJsonObject("choices") {
                for ((id, choice) in map.toSortedMap()) {
                    putJsonObject(id) {
                        if (choice.selectedVersion == null) put("selectedVersion", JsonNull)
                        else put("selectedVersion", choice.selectedVersion)
                        if (choice.consentFingerprint == null) put("consentFingerprint", JsonNull)
                        else put("consentFingerprint", choice.consentFingerprint)
                        put("enabled", choice.enabled)
                        put("tombstoned", choice.tombstoned)
                        put("consentedAtEpochMs", choice.consentedAtEpochMs)
                        put("purpose", choice.purpose)
                        putJsonObject("consents") {
                            for ((version, fingerprint) in choice.consents.toSortedMap()) {
                                put(version, fingerprint)
                            }
                        }
                    }
                }
            }
        }
        return PackFiles.writeAtomic(target, json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun optionalString(el: Any?): String? {
        if (el == null || el is JsonNull) return null
        val prim = el as? JsonPrimitive ?: return null
        if (!prim.isString) return null
        if (prim.content.isEmpty() || prim.content.length > 256) return null
        return prim.content
    }

    private fun booleanField(el: Any?): Boolean? {
        val prim = el as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.booleanOrNull
    }

    private fun longField(el: Any?): Long? {
        val prim = el as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.content.toLongOrNull()
    }

    companion object {
        const val SCHEMA_VERSION = 1
        const val DEFAULT_PURPOSE = "pack.install"
        const val MAX_BYTES = 64 * 1024

        fun isValidPurpose(purpose: String): Boolean =
            purpose.isNotEmpty() && purpose.length <= 64 && purpose.all { it.code in 0x21..0x7e }
    }
}

data class PackReceiptFile(
    val path: String,
    val sizeBytes: Long,
    val sha256: String,
)

/** Durable install receipt with the exact signed release for later revalidation. */
data class PackReceipt(
    val schemaVersion: Int = 1,
    val packId: String,
    val version: String,
    val manifestSha256: String,
    val releaseSequence: Long,
    val entrypoint: String,
    val downloadSizeBytes: Long,
    val expandedSizeBytes: Long,
    val consentFingerprint: String,
    val files: List<PackReceiptFile>,
    val release: SignedPackRelease,
) {
    companion object {
        const val SCHEMA_VERSION = 1
        const val MAX_BYTES = 1024 * 1024
    }
}

object PackReceiptCodec {
    private val KEYS = setOf(
        "schemaVersion", "packId", "version", "manifestSha256", "releaseSequence", "entrypoint",
        "downloadSizeBytes", "expandedSizeBytes", "consentFingerprint", "files", "keyId", "signature", "manifest",
    )
    private val FILE_KEYS = setOf("path", "sizeBytes", "sha256")

    fun encode(receipt: PackReceipt): ByteArray {
        val json = buildJsonObject {
            put("schemaVersion", receipt.schemaVersion)
            put("packId", receipt.packId)
            put("version", receipt.version)
            put("manifestSha256", receipt.manifestSha256)
            put("releaseSequence", receipt.releaseSequence)
            put("entrypoint", receipt.entrypoint)
            put("downloadSizeBytes", receipt.downloadSizeBytes)
            put("expandedSizeBytes", receipt.expandedSizeBytes)
            put("consentFingerprint", receipt.consentFingerprint)
            putJsonArray("files") {
                for (file in receipt.files) {
                    add(
                        buildJsonObject {
                            put("path", file.path)
                            put("sizeBytes", file.sizeBytes)
                            put("sha256", file.sha256)
                        }
                    )
                }
            }
            put("keyId", receipt.release.keyId)
            put("signature", Base64.getEncoder().encodeToString(receipt.release.signature))
            put("manifest", Base64.getEncoder().encodeToString(receipt.release.manifestBytes))
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decode(bytes: ByteArray): PackReceipt? {
        if (bytes.isEmpty() || bytes.size > PackReceipt.MAX_BYTES) return null
        return try {
            val root = Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)) as? JsonObject ?: return null
            if (root.keys.any { it !in KEYS }) return null
            val schema = intField(root["schemaVersion"]) ?: return null
            if (schema != PackReceipt.SCHEMA_VERSION) return null
            val packId = stringField(root["packId"], 64) ?: return null
            if (!PackPathRules.validatePackId(packId).ok) return null
            val version = stringField(root["version"], 64) ?: return null
            if (!PackVersions.isValid(version)) return null
            val manifestSha = stringField(root["manifestSha256"], 64) ?: return null
            val seq = longField(root["releaseSequence"], 1L, Long.MAX_VALUE) ?: return null
            val entrypoint = stringField(root["entrypoint"], 240) ?: return null
            if (!PackPathRules.validateRelative(entrypoint).ok) return null
            val download = longField(root["downloadSizeBytes"], 0L, Long.MAX_VALUE) ?: return null
            val expanded = longField(root["expandedSizeBytes"], 0L, Long.MAX_VALUE) ?: return null
            val fingerprint = stringField(root["consentFingerprint"], 64) ?: return null
            val filesArr = root["files"] as? JsonArray ?: return null
            if (filesArr.isEmpty() || filesArr.size > 4096) return null
            val files = ArrayList<PackReceiptFile>(filesArr.size)
            for (el in filesArr) {
                val obj = el as? JsonObject ?: return null
                if (obj.keys.any { it !in FILE_KEYS }) return null
                val path = stringField(obj["path"], 240) ?: return null
                if (!PackPathRules.validateRelative(path).ok) return null
                val size = longField(obj["sizeBytes"], 0L, Long.MAX_VALUE) ?: return null
                val sha = stringField(obj["sha256"], 64) ?: return null
                if (!SHA256.matches(sha)) return null
                files.add(PackReceiptFile(path, size, sha))
            }
            val keyId = stringField(root["keyId"], 64) ?: return null
            if (!PackTrustedKey.KEY_ID.matches(keyId)) return null
            val sigText = stringField(root["signature"], 4096) ?: return null
            val manifestText = stringField(root["manifest"], PackReceipt.MAX_BYTES) ?: return null
            val signature = Base64.getDecoder().decode(sigText)
            val manifest = Base64.getDecoder().decode(manifestText)
            if (manifest.isEmpty() || signature.isEmpty()) return null
            PackReceipt(
                schemaVersion = schema,
                packId = packId,
                version = version,
                manifestSha256 = manifestSha,
                releaseSequence = seq,
                entrypoint = entrypoint,
                downloadSizeBytes = download,
                expandedSizeBytes = expanded,
                consentFingerprint = fingerprint,
                files = files,
                release = SignedPackRelease(manifest, keyId, signature),
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun stringField(el: Any?, maxLen: Int): String? {
        val prim = el as? JsonPrimitive ?: return null
        if (!prim.isString) return null
        val value = prim.content
        if (value.isEmpty() || value.length > maxLen) return null
        return value
    }

    private fun intField(el: Any?): Int? {
        val prim = el as? JsonPrimitive ?: return null
        if (prim.isString) return null
        return prim.content.toIntOrNull()
    }

    private fun longField(el: Any?, min: Long, max: Long): Long? {
        val prim = el as? JsonPrimitive ?: return null
        if (prim.isString) return null
        val value = prim.content.toLongOrNull() ?: return null
        if (value < min || value > max) return null
        return value
    }

    private val SHA256 = Regex("^[0-9a-f]{64}$")
}

/** Atomic active/previous/tombstone receipt; mutated only after verification. */
data class PackActivation(
    val schemaVersion: Int = 1,
    val packId: String,
    val activeVersion: String? = null,
    val previousVersion: String? = null,
    val activeManifestSha256: String? = null,
    val previousManifestSha256: String? = null,
    val disabled: Boolean = false,
    val tombstoned: Boolean = false,
    val pendingCleanup: Boolean = false,
    val cleanupVersions: List<String> = emptyList(),
    val updatedEpochMs: Long = 0L,
    val generation: Long = 0L,
    val highestAcceptedSequence: Long = 0L,
) {
    companion object {
        const val SCHEMA_VERSION = 1
    }
}

object PackActivationCodec {
    private val KEYS = setOf(
        "schemaVersion", "packId", "activeVersion", "previousVersion", "activeManifestSha256",
        "previousManifestSha256", "disabled", "tombstoned", "pendingCleanup", "cleanupVersions", "updatedEpochMs",
        "generation", "highestAcceptedSequence",
    )

    fun encode(activation: PackActivation): ByteArray {
        val json = buildJsonObject {
            put("schemaVersion", activation.schemaVersion)
            put("packId", activation.packId)
            if (activation.activeVersion == null) put("activeVersion", JsonNull) else put("activeVersion", activation.activeVersion)
            if (activation.previousVersion == null) put("previousVersion", JsonNull) else put("previousVersion", activation.previousVersion)
            if (activation.activeManifestSha256 == null) put("activeManifestSha256", JsonNull) else put("activeManifestSha256", activation.activeManifestSha256)
            if (activation.previousManifestSha256 == null) put("previousManifestSha256", JsonNull) else put("previousManifestSha256", activation.previousManifestSha256)
            put("disabled", activation.disabled)
            put("tombstoned", activation.tombstoned)
            put("pendingCleanup", activation.pendingCleanup)
            putJsonArray("cleanupVersions") {
                for (version in activation.cleanupVersions) add(JsonPrimitive(version))
            }
            put("updatedEpochMs", activation.updatedEpochMs)
            put("generation", activation.generation)
            put("highestAcceptedSequence", activation.highestAcceptedSequence)
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decode(bytes: ByteArray): PackActivation? {
        if (bytes.isEmpty() || bytes.size > 64 * 1024) return null
        return try {
            val root = Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)) as? JsonObject ?: return null
            if (root.keys.any { it !in KEYS }) return null
            val schema = (root["schemaVersion"] as? JsonPrimitive)?.let { if (it.isString) null else it.content.toIntOrNull() } ?: return null
            if (schema != PackActivation.SCHEMA_VERSION) return null
            val packId = (root["packId"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (!PackPathRules.validatePackId(packId).ok) return null
            fun optVersion(key: String): String? {
                val el = root[key]
                if (el == null || el is JsonNull) return null
                val value = (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                return if (PackVersions.isValid(value)) value else null
            }
            fun optHash(key: String): String? {
                val el = root[key]
                if (el == null || el is JsonNull) return null
                val value = (el as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                return if (Regex("^[0-9a-f]{64}$").matches(value)) value else null
            }
            val disabled = (root["disabled"] as? JsonPrimitive)?.let { if (it.isString) null else it.booleanOrNull } ?: return null
            val tombstoned = (root["tombstoned"] as? JsonPrimitive)?.let { if (it.isString) null else it.booleanOrNull } ?: return null
            val pending = (root["pendingCleanup"] as? JsonPrimitive)?.let { if (it.isString) null else it.booleanOrNull } ?: return null
            val versions = (root["cleanupVersions"] as? JsonArray)?.mapNotNull { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { PackVersions.isValid(it) }
            } ?: emptyList()
            val updated = (root["updatedEpochMs"] as? JsonPrimitive)?.let { if (it.isString) null else it.content.toLongOrNull() } ?: 0L
            val generation = (root["generation"] as? JsonPrimitive)?.let { if (it.isString) null else it.content.toLongOrNull() } ?: 0L
            val highestSequence = (root["highestAcceptedSequence"] as? JsonPrimitive)?.let { if (it.isString) null else it.content.toLongOrNull() } ?: 0L
            if (generation < 0L || highestSequence < 0L) return null
            PackActivation(
                schemaVersion = schema,
                packId = packId,
                activeVersion = optVersion("activeVersion"),
                previousVersion = optVersion("previousVersion"),
                activeManifestSha256 = optHash("activeManifestSha256"),
                previousManifestSha256 = optHash("previousManifestSha256"),
                disabled = disabled,
                tombstoned = tombstoned,
                pendingCleanup = pending,
                cleanupVersions = versions,
                updatedEpochMs = updated,
                generation = generation,
                highestAcceptedSequence = highestSequence,
            )
        } catch (_: Throwable) {
            null
        }
    }
}

internal object PackFiles {
    const val STAGING_MARKER = ".xmusic-pack-staging.json"
    const val OWNER_MARKER = ".xmusic-pack-owner.json"
    private const val TEMP_PREFIX = ".xmusic-pack-tmp-"
    private const val MARKER_MAX = 16 * 1024

    fun isLinkOrReparsePoint(path: Path): Boolean {
        return try {
            if (Files.isSymbolicLink(path)) return true
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            attrs.isSymbolicLink || attrs.isOther
        } catch (_: NoSuchFileException) {
            false
        } catch (_: IOException) {
            true
        }
    }

    /** Checks [path] and every existing ancestor down to [root] (inclusive) for links/reparse points. */
    fun hasReparsePointUnder(root: Path, path: Path): Boolean {
        val normalizedRoot = root.toAbsolutePath().normalize()
        var current = path.toAbsolutePath().normalize()
        if (!current.startsWith(normalizedRoot)) return true
        var guard = 0
        while (guard++ < 128) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && isLinkOrReparsePoint(current)) return true
            if (current == normalizedRoot) break
            val parent = current.parent ?: break
            current = parent
            if (!current.startsWith(normalizedRoot)) return true
        }
        return false
    }

    fun readBounded(path: Path, maxBytes: Int): ByteArray? {
        if (maxBytes <= 0) return null
        return try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || isLinkOrReparsePoint(path)) return null
            val size = Files.size(path)
            if (size < 0 || size > maxBytes) return null
            val bytes = Files.readAllBytes(path)
            if (bytes.size > maxBytes) null else bytes
        } catch (_: Throwable) {
            null
        }
    }

    fun writeAtomic(
        target: Path,
        bytes: ByteArray,
        onBeforeMove: ((source: Path, target: Path) -> Unit)? = null,
    ): Boolean {
        val normalized = target.toAbsolutePath().normalize()
        val parent = normalized.parent ?: return false
        var temp: Path? = null
        return try {
            Files.createDirectories(parent)
            if (isLinkOrReparsePoint(parent)) return false
            temp = parent.resolve(TEMP_PREFIX + UUID.randomUUID().toString())
            Files.write(temp, bytes)
            onBeforeMove?.invoke(temp, normalized)
            // A non-atomic replacement fallback is forbidden: callers rely on the previous
            // receipt remaining readable until the complete new receipt is atomically installed.
            Files.move(temp, normalized, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            temp = null
            true
        } catch (_: AtomicMoveNotSupportedException) {
            false
        } catch (_: Throwable) {
            false
        } finally {
            if (temp != null) runCatching { Files.deleteIfExists(temp!!) }
        }
    }

    fun isOwnTempFile(name: String): Boolean = name.startsWith(TEMP_PREFIX)

    fun sha256File(path: Path, maxBytes: Long = Long.MAX_VALUE): String? {
        return try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || isLinkOrReparsePoint(path)) return null
            val size = Files.size(path)
            if (size < 0 || size > maxBytes) return null
            val digest = Sha256()
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (n == 0) continue
                    digest.update(buffer, 0, n)
                }
            }
            digest.digestHex()
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteTree(path: Path): Boolean {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return true
        return try {
            Files.walk(path).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p ->
                    runCatching { Files.deleteIfExists(p) }
                }
            }
            !Files.exists(path, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Throwable) {
            false
        }
    }

    fun isValidHash(value: String): Boolean = value.length == 64 && value.all { it in "0123456789abcdef" }

    fun pathKey(path: Path): String = path.toAbsolutePath().normalize().toString().lowercase(Locale.ROOT)
}

internal data class PackMarker(
    val kind: String,
    val packId: String,
    val version: String,
    val manifestSha256: String,
    val txId: String,
)

internal object PackMarkerCodec {
    fun encode(marker: PackMarker): ByteArray {
        val json = buildJsonObject {
            put("kind", marker.kind)
            put("packId", marker.packId)
            put("version", marker.version)
            put("manifestSha256", marker.manifestSha256)
            put("txId", marker.txId)
        }
        return json.toString().toByteArray(StandardCharsets.UTF_8)
    }

    fun decode(bytes: ByteArray?): PackMarker? {
        if (bytes == null || bytes.isEmpty() || bytes.size > 16 * 1024) return null
        return try {
            val root = Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)) as? JsonObject ?: return null
            val keys = setOf("kind", "packId", "version", "manifestSha256", "txId")
            if (root.keys.any { it !in keys }) return null
            fun str(key: String): String? = (root[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val kind = str("kind") ?: return null
            val packId = str("packId") ?: return null
            val version = str("version") ?: return null
            val sha = str("manifestSha256") ?: return null
            val txId = str("txId") ?: return null
            if (!PackPathRules.validatePackId(packId).ok || !PackVersions.isValid(version)) return null
            if (!PackFiles.isValidHash(sha) || txId.isEmpty() || txId.length > 128) return null
            PackMarker(kind, packId, version, sha, txId)
        } catch (_: Throwable) {
            null
        }
    }

    fun read(path: Path): PackMarker? = decode(PackFiles.readBounded(path, 16 * 1024))
}
