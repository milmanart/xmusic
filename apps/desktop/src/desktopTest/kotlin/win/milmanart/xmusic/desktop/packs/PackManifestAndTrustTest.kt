package win.milmanart.xmusic.desktop.packs

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PackManifestAndTrustTest {
    private fun parse(json: String, limits: PackLimits = PackLimits()): PackManifestParseResult =
        PackManifestParser.parse(json.toByteArray(Charsets.UTF_8), limits)

    private fun parseValid(json: String, limits: PackLimits = PackLimits()): PackManifest =
        when (val r = parse(json, limits)) {
            is PackManifestParseResult.Valid -> r.manifest
            is PackManifestParseResult.Invalid -> error("expected valid manifest, got ${r.code}: ${r.message}")
        }

    private fun assertInvalid(json: String, expected: PackFailureCode, limits: PackLimits = PackLimits()) {
        val result = parse(json, limits)
        assertIs<PackManifestParseResult.Invalid>(result, "expected invalid manifest")
        assertEquals(expected, result.code, "unexpected failure code: ${result.message}")
    }

    @Test
    fun validManifestParsesAndVerifiesExactSignedBytes() {
        val built = PackTestFixtures.build(
            id = "focus-model",
            role = "focus-model",
            dependencies = listOf(PackTestFixtures.DepSpec("focus-runtime", "1.0.0", "2.0.0")),
            files = linkedMapOf(
                "bin/entry.exe" to "entry-bytes".toByteArray(),
                "model/model.onnx" to "onnx-bytes".toByteArray(),
            ),
            entrypoint = "bin/entry.exe",
        )
        val manifest = parseValid(built.json)
        assertEquals("focus-model", manifest.id)
        assertEquals("1.0.0", manifest.version)
        assertEquals(PackRole.FOCUS_MODEL, manifest.role)
        assertEquals(1L, manifest.releaseSequence)
        assertEquals(2, manifest.files.size)
        assertEquals("bin/entry.exe", manifest.entrypoint)
        assertEquals("v1", manifest.criticalPackFormat)
        assertEquals(1, manifest.dependencies.size)
        assertEquals(1, manifest.sources.size)

        val signer = PackTestSigner("release-1")
        val release = signer.release(built.json)
        val ring = PackKeyRing(listOf(signer.trustedKey()))
        val verifier = PackVerifier(ring)
        assertIs<PackSignatureCheck.Valid>(verifier.verifySignature(release, 2_000L))
        val admitted = verifier.verifyForAdmission(release, 2_000L)
        assertIs<PackAdmissionResult.Accepted>(admitted)
        assertEquals(release.manifestSha256(), admitted.manifestSha256)

        // Exact bytes are signed: changing whitespace/bytes invalidates the signature.
        val tamperedBytes = built.json.replace("\"id\":\"focus-model\"", "\"id\":\"focus-model\" ").toByteArray()
        val tampered = SignedPackRelease(tamperedBytes, release.keyId, release.signature)
        val tamperedResult = verifier.verifySignature(tampered, 2_000L)
        assertIs<PackSignatureCheck.Rejected>(tamperedResult)
        assertEquals(PackFailureCode.BAD_SIGNATURE, tamperedResult.code)

        val badSignature = SignedPackRelease(release.manifestBytes, release.keyId, ByteArray(64) { 7 })
        val badResult = verifier.verifySignature(badSignature, 2_000L)
        assertIs<PackSignatureCheck.Rejected>(badResult)
        assertEquals(PackFailureCode.BAD_SIGNATURE, badResult.code)

        val unknownKey = SignedPackRelease(release.manifestBytes, "other-key", release.signature)
        val unknownResult = verifier.verifySignature(unknownKey, 2_000L)
        assertIs<PackSignatureCheck.Rejected>(unknownResult)
        assertEquals(PackFailureCode.UNTRUSTED_KEY, unknownResult.code)

        // Envelope preserves exact bytes and rejects unknown fields.
        val envelope = PackEnvelopeCodec.encode(release)
        val decoded = PackEnvelopeCodec.decode(envelope)
        assertIs<PackEnvelopeResult.Decoded>(decoded)
        assertTrue(decoded.release.manifestBytes.contentEquals(release.manifestBytes))
        assertEquals(release.keyId, decoded.release.keyId)
        assertTrue(decoded.release.signature.contentEquals(release.signature))
        val badEnvelope = PackTestFixtures.withField(
            String(envelope, Charsets.UTF_8),
            "unknown",
            JsonPrimitive("x"),
        ).toByteArray()
        val badEnvelopeResult = PackEnvelopeCodec.decode(badEnvelope)
        assertIs<PackEnvelopeResult.Invalid>(badEnvelopeResult)
        assertEquals(PackFailureCode.UNKNOWN_FIELD, badEnvelopeResult.code)
    }

    @Test
    fun rejectsMalformedUnknownCriticalOverflowAndInvalidFields() {
        val base = PackTestFixtures.build().json
        assertInvalid("", PackFailureCode.MANIFEST_TOO_LARGE)
        assertInvalid("{", PackFailureCode.MALFORMED_JSON)
        assertInvalid("[]", PackFailureCode.MALFORMED_JSON)
        assertInvalid(PackTestFixtures.withField(base, "extra", JsonPrimitive(1)), PackFailureCode.UNKNOWN_FIELD)
        assertInvalid(PackTestFixtures.withField(base, "criticalFoo", JsonPrimitive(1)), PackFailureCode.UNKNOWN_CRITICAL_FIELD)
        assertInvalid(
            PackTestFixtures.withField(base, "critical", buildJsonObject {
                put("packFormat", "v1")
                put("futureRequiredThing", "yes")
            }),
            PackFailureCode.UNKNOWN_CRITICAL_FIELD,
        )
        assertInvalid(
            PackTestFixtures.withField(base, "critical", buildJsonObject { put("packFormat", "v2") }),
            PackFailureCode.UNKNOWN_CRITICAL_FIELD,
        )
        assertInvalid(PackTestFixtures.withoutField(base, "files"), PackFailureCode.MISSING_FIELD)
        assertInvalid(
            PackTestFixtures.replaceField(base, "schemaVersion", Json.parseToJsonElement("2")),
            PackFailureCode.LIMIT_EXCEEDED,
        )
        assertInvalid(
            PackTestFixtures.replaceField(base, "downloadSizeBytes", Json.parseToJsonElement("999999999999999999999999")),
            PackFailureCode.INVALID_FIELD,
        )
        assertInvalid(
            PackTestFixtures.replaceField(base, "downloadSizeBytes", Json.parseToJsonElement("-1")),
            PackFailureCode.LIMIT_EXCEEDED,
        )
        assertInvalid(
            PackTestFixtures.replaceField(base, "expandedSizeBytes", Json.parseToJsonElement("999")),
            PackFailureCode.SIZE_MISMATCH,
        )
        assertInvalid(
            PackTestFixtures.replaceField(base, "notAfterEpochMs", Json.parseToJsonElement("1000")),
            PackFailureCode.INVALID_VALIDITY,
        )
        assertInvalid(
            PackTestFixtures.replaceField(base, "minAbiProtocol", Json.parseToJsonElement("5")),
            PackFailureCode.INVALID_ABI_RANGE,
        )
        assertInvalid(
            PackTestFixtures.replaceField(base, "appRange", Json.parseToJsonElement("""{"minInclusive":"3.0.0","maxExclusive":"2.0.0"}""")),
            PackFailureCode.INVALID_RANGE,
        )
        assertInvalid(
            PackTestFixtures.replaceField(base, "os", Json.parseToJsonElement("[]")),
            PackFailureCode.INVALID_FIELD,
        )
        assertInvalid(
            PackTestFixtures.withField(base, "role", JsonPrimitive("unknown-role")),
            PackFailureCode.INVALID_ROLE,
        )
        assertInvalid(
            PackTestFixtures.withFileEntry(base, 0) { it.withReplaced("sha256", JsonPrimitive("abc")) },
            PackFailureCode.INVALID_HASH,
        )
        assertInvalid(
            PackTestFixtures.withField(base, "entrypoint", JsonPrimitive("missing.onnx")),
            PackFailureCode.INVALID_ENTRYPOINT,
        )

        // Plain overflow in the sum of file sizes.
        val bigFiles = PackTestFixtures.build(
            files = linkedMapOf(
                "a.bin" to ByteArray(0),
                "b.bin" to ByteArray(0),
            ),
            entrypoint = "a.bin",
        )
        val hugeSizes = Json.parseToJsonElement(bigFiles.json) as JsonObject
        val filesArr = hugeSizes["files"] as kotlinx.serialization.json.JsonArray
        val changed = filesArr.mapIndexed { idx, el ->
            val obj = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(el as JsonObject)
            obj["sizeBytes"] = Json.parseToJsonElement(if (idx == 0) "9223372036854775807" else "10")
            JsonObject(obj)
        }
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(hugeSizes)
        map["files"] = kotlinx.serialization.json.JsonArray(changed)
        map["downloadSizeBytes"] = Json.parseToJsonElement("1")
        map["expandedSizeBytes"] = Json.parseToJsonElement("9223372036854775807")
        val overflow = parse(
            JsonObject(map).toString(),
            PackLimits(maxFileBytes = Long.MAX_VALUE, maxExpandedBytes = Long.MAX_VALUE),
        )
        assertIs<PackManifestParseResult.Invalid>(overflow)
        assertEquals(PackFailureCode.SIZE_OVERFLOW, overflow.code)
    }

    private fun JsonObject.withReplaced(key: String, value: kotlinx.serialization.json.JsonElement): JsonObject {
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(this)
        map[key] = value
        return JsonObject(map)
    }

    @Test
    fun rejectsUnsafeDuplicateAndCaseEquivalentPaths() {
        val attacks = listOf(
            "/rooted/model.onnx" to PackFailureCode.ROOTED_PATH,
            "C:/model.onnx" to PackFailureCode.ROOTED_PATH,
            "\\\\server\\share\\model.onnx" to PackFailureCode.ROOTED_PATH,
            "../escape.onnx" to PackFailureCode.PATH_TRAVERSAL,
            "dir/../model.onnx" to PackFailureCode.PATH_TRAVERSAL,
            "dir//model.onnx" to PackFailureCode.PATH_TRAVERSAL,
            "./model.onnx" to PackFailureCode.PATH_TRAVERSAL,
            "dir\\model.onnx" to PackFailureCode.INVALID_PATH,
            "CON" to PackFailureCode.RESERVED_NAME,
            "dir/NUL.txt" to PackFailureCode.RESERVED_NAME,
            "dir/COM1" to PackFailureCode.RESERVED_NAME,
            "model.onnx:stream" to PackFailureCode.ALTERNATE_STREAM,
            "trailing./model.onnx" to PackFailureCode.INVALID_PATH,
        )
        for ((path, code) in attacks) {
            val built = PackTestFixtures.build(
                files = linkedMapOf(path to "x".toByteArray()),
                entrypoint = path,
            )
            assertInvalid(built.json, code)
        }

        val duplicateCase = PackTestFixtures.build(
            files = linkedMapOf(
                "Model.onnx" to "a".toByteArray(),
                "model.onnx" to "b".toByteArray(),
            ),
            entrypoint = "Model.onnx",
        )
        assertInvalid(duplicateCase.json, PackFailureCode.DUPLICATE_PATH)

        val prefixConflict = PackTestFixtures.build(
            files = linkedMapOf(
                "dir" to "a".toByteArray(),
                "dir/file.onnx" to "b".toByteArray(),
            ),
            entrypoint = "dir",
        )
        assertInvalid(prefixConflict.json, PackFailureCode.PATH_CONFLICT)

        val tooMany = PackTestFixtures.build(
            files = linkedMapOf(
                "a.onnx" to "1".toByteArray(),
                "b.onnx" to "2".toByteArray(),
            ),
            entrypoint = "a.onnx",
        )
        assertInvalid(tooMany.json, PackFailureCode.LIMIT_EXCEEDED, PackLimits(maxFiles = 1))
    }

    @Test
    fun dependencyValidationAndCycleRejection() {
        val self = PackTestFixtures.build(dependencies = listOf(PackTestFixtures.DepSpec("core")))
        assertInvalid(self.json, PackFailureCode.DEPENDENCY_CYCLE)

        val duplicate = PackTestFixtures.build(
            dependencies = listOf(
                PackTestFixtures.DepSpec("dep-a"),
                PackTestFixtures.DepSpec("dep-a"),
            ),
        )
        assertInvalid(duplicate.json, PackFailureCode.INVALID_DEPENDENCY)

        val a = PackTestFixtures.build(
            id = "a",
            version = "1.0.0",
            sequence = 1,
            dependencies = listOf(PackTestFixtures.DepSpec("b")),
        )
        val b = PackTestFixtures.build(
            id = "b",
            version = "1.0.0",
            sequence = 1,
            files = linkedMapOf("b.onnx" to "b".toByteArray()),
            entrypoint = "b.onnx",
            dependencies = listOf(PackTestFixtures.DepSpec("a")),
        )
        val signer = PackTestSigner("cycle-key")
        val catalog = VerifiedPackCatalog(PackKeyRing(listOf(signer.trustedKey())))
        assertIs<PackAdmissionResult.Accepted>(catalog.admit(signer.release(a.json), 2_000L))
        val rejected = catalog.admit(signer.release(b.json), 2_000L)
        assertIs<PackAdmissionResult.Rejected>(rejected)
        assertEquals(PackFailureCode.DEPENDENCY_CYCLE, rejected.code)
        assertNotNull(PackDependencyGraph.findCycle(mapOf("a" to setOf("b"), "b" to setOf("a"))))
    }

    @Test
    fun signatureRotationRevocationAndStaleReleases() {
        val manifest = PackTestFixtures.build(notBefore = 5_000L, notAfter = 6_000L)
        val oldSigner = PackTestSigner("release-old")
        val newSigner = PackTestSigner("release-new")
        val ring = PackKeyRing(listOf(oldSigner.trustedKey()))
        val oldRelease = oldSigner.release(manifest.json)
        val verifier = PackVerifier(ring)

        val early = verifier.verifyForAdmission(oldRelease, 4_999L)
        assertIs<PackAdmissionResult.Rejected>(early)
        assertEquals(PackFailureCode.NOT_YET_VALID, early.code)
        val stale = verifier.verifyForAdmission(oldRelease, 6_000L)
        assertIs<PackAdmissionResult.Rejected>(stale)
        assertEquals(PackFailureCode.STALE_RELEASE, stale.code)
        assertIs<PackAdmissionResult.Accepted>(verifier.verifyForAdmission(oldRelease, 5_500L))

        val rotation = oldSigner.rotation("release-new", newSigner.publicKey, 5_100L)
        val rotatedRing = ring.applyRotation(rotation, Ed25519PackSignatureVerifier, 5_200L)
        assertEquals(PackKeyStatus.ROTATED, rotatedRing.key("release-old")?.status)
        assertEquals(PackKeyStatus.ACTIVE, rotatedRing.key("release-new")?.status)

        val rotatedVerifier = PackVerifier(rotatedRing)
        val oldAfterRotation = rotatedVerifier.verifyForAdmission(oldRelease, 5_500L)
        assertIs<PackAdmissionResult.Rejected>(oldAfterRotation)
        assertEquals(PackFailureCode.KEY_ROTATED, oldAfterRotation.code)
        val oldRevalidated = rotatedVerifier.verifyForAdmission(oldRelease, 5_500L, allowRotatedKey = true)
        assertIs<PackAdmissionResult.Accepted>(oldRevalidated)

        val newManifest = PackTestFixtures.build(version = "1.1.0", sequence = 2)
        val newRelease = newSigner.release(newManifest.json)
        val newAdmission = rotatedVerifier.verifyForAdmission(newRelease, 5_500L)
        assertIs<PackAdmissionResult.Accepted>(newAdmission)
        assertEquals("release-new", newAdmission.keyId)

        val oldSignedNew = oldSigner.release(newManifest.json)
        val staleKeyAdmission = rotatedVerifier.verifyForAdmission(oldSignedNew, 5_500L)
        assertIs<PackAdmissionResult.Rejected>(staleKeyAdmission)
        assertEquals(PackFailureCode.KEY_ROTATED, staleKeyAdmission.code)

        val revokedRing = rotatedRing.withRevocation("release-new")
        val revokedVerifier = PackVerifier(revokedRing)
        val revoked = revokedVerifier.verifyForAdmission(newRelease, 5_500L)
        assertIs<PackAdmissionResult.Rejected>(revoked)
        assertEquals(PackFailureCode.KEY_REVOKED, revoked.code)
        val revokedOnRevalidate = revokedVerifier.verifyForAdmission(newRelease, 5_500L, allowRotatedKey = true)
        assertIs<PackAdmissionResult.Rejected>(revokedOnRevalidate)
        assertEquals(PackFailureCode.KEY_REVOKED, revokedOnRevalidate.code)

        val wrongSigner = PackTestSigner("attacker")
        val badRotation = oldSigner.rotation("evil", newSigner.publicKey, 5_100L)
        val signature = wrongSigner.sign(badRotation.signingPayload())
        val forged = badRotation.copy(signature = signature)
        assertFailsWith<PackTrustException> {
            ring.applyRotation(forged, Ed25519PackSignatureVerifier, 5_200L)
        }
        val futureRotation = oldSigner.rotation("future", newSigner.publicKey, 6_000L)
        assertFailsWith<PackTrustException> {
            ring.applyRotation(futureRotation, Ed25519PackSignatureVerifier, 5_200L)
        }
        val futureKeyRing = PackKeyRing(listOf(oldSigner.trustedKey(validFrom = 7_000L)))
        val keyNotValid = PackVerifier(futureKeyRing).verifyForAdmission(oldRelease, 5_500L)
        assertIs<PackAdmissionResult.Rejected>(keyNotValid)
        assertEquals(PackFailureCode.KEY_NOT_VALID, keyNotValid.code)
    }

    @Test
    fun catalogRejectsConflictingIdentitiesAndReportsCompatibility() {
        val signer = PackTestSigner("catalog-key")
        val catalog = VerifiedPackCatalog(PackKeyRing(listOf(signer.trustedKey())))
        val first = PackTestFixtures.build(id = "core", version = "1.0.0", sequence = 1)
        val release = signer.release(first.json)
        assertIs<PackAdmissionResult.Accepted>(catalog.admit(release, 2_000L))
        // Same identity/content is idempotent.
        assertIs<PackAdmissionResult.Accepted>(catalog.admit(release, 2_000L))

        val conflictingContent = PackTestFixtures.build(
            id = "core",
            version = "1.0.0",
            sequence = 1,
            files = linkedMapOf("model.onnx" to "different-model".toByteArray()),
            entrypoint = "model.onnx",
        )
        val conflict = catalog.admit(signer.release(conflictingContent.json), 2_000L)
        assertIs<PackAdmissionResult.Rejected>(conflict)
        assertEquals(PackFailureCode.CONFLICTING_IDENTITY, conflict.code)

        val conflictingSequence = PackTestFixtures.build(id = "core", version = "2.0.0", sequence = 1)
        val sequenceConflict = catalog.admit(signer.release(conflictingSequence.json), 2_000L)
        assertIs<PackAdmissionResult.Rejected>(sequenceConflict)
        assertEquals(PackFailureCode.CONFLICTING_IDENTITY, sequenceConflict.code)
        assertTrue(catalog.catalogErrors().isNotEmpty())

        val manifest = catalog.manifest("core", "1.0.0")!!
        assertTrue(manifest.checkCompatibility(PackTestFixtures.env(appVersion = "5.0.0")).issues.any { it.code == PackFailureCode.UNSUPPORTED_APP })
        assertTrue(manifest.checkCompatibility(PackTestFixtures.env(os = "linux")).issues.any { it.code == PackFailureCode.UNSUPPORTED_OS })
        assertTrue(manifest.checkCompatibility(PackTestFixtures.env(arch = "arm64")).issues.any { it.code == PackFailureCode.UNSUPPORTED_ARCH })
        assertTrue(manifest.checkCompatibility(PackTestFixtures.env(abiProtocol = 9)).issues.any { it.code == PackFailureCode.UNSUPPORTED_ABI })
        assertTrue(manifest.checkCompatibility(PackTestFixtures.env(modelSchema = "other-v1")).issues.any { it.code == PackFailureCode.UNSUPPORTED_MODEL_SCHEMA })
        assertTrue(manifest.checkCompatibility(PackTestFixtures.env(nowEpochMs = 100L)).issues.any { it.code == PackFailureCode.NOT_YET_VALID })
        assertTrue(manifest.checkCompatibility(PackTestFixtures.env(nowEpochMs = 10_000_000_000_000L)).issues.any { it.code == PackFailureCode.STALE_RELEASE })
    }

    @Test
    fun allowlistAndLimitsAreEnforced() {
        val allow = PackAllowlist(
            allowedRoles = setOf(PackRole.DATA),
            allowedPackIds = setOf("core"),
            allowedDependencyIds = setOf("dep"),
            allowedEntrypointExtensions = setOf("onnx"),
        )
        // Allowed identity, disallowed role.
        val roleDenied = PackTestFixtures.build(id = "core", role = "focus-model")
        val denied = PackManifestParser.parse(roleDenied.json.toByteArray(), PackLimits(), allow)
        assertIs<PackManifestParseResult.Invalid>(denied)
        assertEquals(PackFailureCode.INVALID_ROLE, denied.code)

        // Allowed role, disallowed pack id.
        val idDenied = PackTestFixtures.build(id = "focus-model", role = "data")
        val deniedId = PackManifestParser.parse(idDenied.json.toByteArray(), PackLimits(), allow)
        assertIs<PackManifestParseResult.Invalid>(deniedId)
        assertEquals(PackFailureCode.INVALID_ID, deniedId.code)

        val huge = ByteArray(64) { ' '.code.toByte() }
        assertInvalid(String(huge), PackFailureCode.MANIFEST_TOO_LARGE, PackLimits(maxManifestBytes = 16))
    }
}
