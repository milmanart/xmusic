package win.milmanart.xmusic.desktop.packs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import win.milmanart.xmusic.ml.Sha256
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature

class PackTestSigner(val keyId: String) {
    private val pair: KeyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val publicKey: ByteArray = pair.public.encoded.takeLast(32).toByteArray()

    fun sign(message: ByteArray): ByteArray {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(pair.private)
        signer.update(message)
        return signer.sign()
    }

    fun trustedKey(
        validFrom: Long = 0L,
        validUntil: Long = Long.MAX_VALUE,
        status: PackKeyStatus = PackKeyStatus.ACTIVE,
    ): PackTrustedKey = PackTrustedKey(keyId, publicKey, validFrom, validUntil, status)

    fun release(manifestJson: String, signerKeyId: String = keyId): SignedPackRelease {
        val bytes = manifestJson.toByteArray(Charsets.UTF_8)
        return SignedPackRelease(bytes, signerKeyId, sign(bytes))
    }

    fun rotation(
        toKeyId: String,
        newPublicKey: ByteArray,
        effectiveEpochMs: Long,
        validUntil: Long = Long.MAX_VALUE,
        signerKeyId: String = keyId,
    ): PackKeyRotation {
        val unsigned = PackKeyRotation(
            fromKeyId = signerKeyId,
            toKeyId = toKeyId,
            newPublicKey = newPublicKey,
            effectiveEpochMs = effectiveEpochMs,
            newKeyValidUntilEpochMs = validUntil,
            signature = ByteArray(64) { 1 },
        )
        val sig = sign(unsigned.signingPayload())
        return unsigned.copy(signature = sig)
    }
}

object PackTestFixtures {
    data class DepSpec(
        val id: String,
        val minInclusive: String? = "1.0.0",
        val maxExclusive: String? = "2.0.0",
    )

    data class Built(
        val json: String,
        val files: Map<String, ByteArray>,
    )

    fun build(
        id: String = "core",
        version: String = "1.0.0",
        role: String = "data",
        sequence: Long = 1,
        notBefore: Long = 1_000L,
        notAfter: Long = 10_000_000_000_000L,
        appMin: String = "1.0.0",
        appMaxExclusive: String = "4.0.0",
        os: List<String> = listOf("windows"),
        arch: List<String> = listOf("x86_64"),
        minAbi: Int = 1,
        maxAbi: Int = 3,
        modelSchema: String = "mdx-v1",
        dependencies: List<DepSpec> = emptyList(),
        sources: List<Pair<String, String>> = listOf("upstream-model" to "MIT"),
        files: Map<String, ByteArray> = linkedMapOf("model.onnx" to "hello-model".toByteArray(Charsets.UTF_8)),
        entrypoint: String = files.keys.first(),
        downloadSizeBytes: Long? = null,
        expandedSizeBytes: Long? = null,
        includeCritical: Boolean = true,
    ): Built {
        val total = files.values.sumOf { it.size.toLong() }
        val json = buildJsonObject {
            put("schemaVersion", 1)
            put("id", id)
            put("version", version)
            put("role", role)
            put("releaseSequence", sequence)
            put("notBeforeEpochMs", notBefore)
            put("notAfterEpochMs", notAfter)
            putJsonObject("appRange") {
                put("minInclusive", appMin)
                put("maxExclusive", appMaxExclusive)
            }
            putJsonArray("os") { os.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("arch") { arch.forEach { add(JsonPrimitive(it)) } }
            put("minAbiProtocol", minAbi)
            put("maxAbiProtocol", maxAbi)
            put("modelSchema", modelSchema)
            putJsonArray("dependencies") {
                for (dep in dependencies) {
                    add(
                        buildJsonObject {
                            put("id", dep.id)
                            putJsonObject("range") {
                                if (dep.minInclusive != null) put("minInclusive", dep.minInclusive)
                                if (dep.maxExclusive != null) put("maxExclusive", dep.maxExclusive)
                            }
                        }
                    )
                }
            }
            putJsonArray("sources") {
                for ((name, license) in sources) {
                    add(
                        buildJsonObject {
                            put("name", name)
                            put("license", license)
                            put("url", "https://example.invalid/$id/$version/$name")
                        }
                    )
                }
            }
            put("downloadSizeBytes", downloadSizeBytes ?: total)
            put("expandedSizeBytes", expandedSizeBytes ?: total)
            putJsonArray("files") {
                for ((path, bytes) in files) {
                    add(
                        buildJsonObject {
                            put("path", path)
                            put("sizeBytes", bytes.size.toLong())
                            put("sha256", Sha256.hex(bytes))
                        }
                    )
                }
            }
            put("entrypoint", entrypoint)
            if (includeCritical) {
                putJsonObject("critical") { put("packFormat", "v1") }
            }
        }.toString()
        return Built(json, files)
    }

    fun withField(json: String, key: String, value: JsonElement): String {
        val obj = Json.parseToJsonElement(json) as JsonObject
        val map = LinkedHashMap<String, JsonElement>(obj)
        map[key] = value
        return JsonObject(map).toString()
    }

    fun withoutField(json: String, key: String): String {
        val obj = Json.parseToJsonElement(json) as JsonObject
        val map = LinkedHashMap<String, JsonElement>(obj)
        map.remove(key)
        return JsonObject(map).toString()
    }

    fun replaceField(json: String, key: String, value: JsonElement): String = withField(json, key, value)

    fun withFileEntry(json: String, index: Int, transform: (JsonObject) -> JsonObject): String {
        val obj = Json.parseToJsonElement(json) as JsonObject
        val files = (obj["files"] as JsonArray).mapIndexed { i, el ->
            if (i == index) transform(el as JsonObject) else el
        }
        val map = LinkedHashMap<String, JsonElement>(obj)
        map["files"] = JsonArray(files)
        return JsonObject(map).toString()
    }

    fun env(
        appVersion: String = "1.5.0",
        os: String = "windows",
        arch: String = "x86_64",
        abiProtocol: Int = 2,
        modelSchema: String = "mdx-v1",
        nowEpochMs: Long = 2_000L,
    ): PackEnvironment = PackEnvironment(appVersion, os, arch, abiProtocol, modelSchema, nowEpochMs)

    fun tempDir(prefix: String = "xmusic-pack-test-"): Path = Files.createTempDirectory(prefix)

    fun deleteTree(path: Path) {
        runCatching {
            Files.walk(path).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
            }
        }
    }

    fun markerJson(kind: String, packId: String, version: String, manifestSha256: String, txId: String): String =
        """{"kind":"$kind","packId":"$packId","version":"$version","manifestSha256":"$manifestSha256","txId":"$txId"}"""

    val acceptingProbe: PackExecutableProbe = object : PackExecutableProbe {
        override suspend fun probe(manifest: PackManifest, executable: java.nio.file.Path, sha256: String): PackValidationResult =
            PackValidationResult(true)
    }

    fun executableValidator(
        roles: Set<PackRole> = setOf(PackRole.FOCUS_RUNTIME, PackRole.RTC_WORKER, PackRole.SOLVER),
        probe: PackExecutableProbe = acceptingProbe,
    ): PackPostInstallValidator = ExecutablePackValidator(probe, roles)
}
