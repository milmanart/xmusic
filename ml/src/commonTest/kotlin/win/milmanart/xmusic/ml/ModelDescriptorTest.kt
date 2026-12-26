package win.milmanart.xmusic.ml

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ModelDescriptorTest {

    @Test
    fun defaultDescriptorIsValidAndUsesImplicitPrimaryFile() {
        val descriptor = testDescriptor()
        assertEquals(emptyList(), descriptor.structuralErrors())
        assertEquals(emptyList(), ArtifactVerifier().validateDescriptor(descriptor))
        val files = descriptor.effectiveFiles()
        assertEquals(1, files.size)
        assertEquals("model.onnx", files.single().name)
        assertEquals(ArtifactRole.MODEL, files.single().role)
        assertEquals(descriptor.sha256, descriptor.primaryModelFile()?.sha256)
    }

    @Test
    fun descriptorWithPluginAndDerivedCacheValidates() {
        val model = byteArrayOf(1, 2, 3, 4)
        val plugin = byteArrayOf(9, 9, 9)
        val cache = byteArrayOf(5, 5)
        val descriptor = testDescriptor(
            bytes = model,
            extraFiles = listOf(
                ModelFile("libQnnHtpV73Skel.so", ArtifactRole.RUNTIME_PLUGIN, plugin.size.toLong(), Sha256.hex(plugin), arch = "73"),
                ModelFile("focus.ctx.bin", ArtifactRole.DERIVED_CACHE, cache.size.toLong(), Sha256.hex(cache), optional = true),
            ),
            dependencies = listOf("qnn-plugin:2.8.0", "qnn-runtime:2.52.0"),
            audio = AudioSpec.Mdx48k,
            io = testIo(),
        )
        assertEquals(emptyList(), descriptor.structuralErrors())
        val files = descriptor.effectiveFiles()
        assertEquals(3, files.size)
        assertTrue(files.first { it.role == ArtifactRole.DERIVED_CACHE }.role == ArtifactRole.DERIVED_CACHE)
        assertFalse(files.first { it.role == ArtifactRole.DERIVED_CACHE }.required)
        assertTrue(files.first { it.role == ArtifactRole.RUNTIME_PLUGIN }.required)

        val device73 = testDevice(arch = "arm64-v8a", npuArch = "73")
        val required73 = ArtifactVerifier().requiredFiles(descriptor, device73)
        assertEquals(setOf("model.onnx", "libQnnHtpV73Skel.so"), required73.map { it.name }.toSet())
        val device68 = testDevice(arch = "arm64-v8a", npuArch = "68")
        assertEquals(setOf("model.onnx"), ArtifactVerifier().requiredFiles(descriptor, device68).map { it.name }.toSet())
        // A device with no matching plugin still has the generic model file; plugin mismatch is a compatibility issue.
        val compat = MlCompatibility.check(descriptor, device68)
        assertFalse(compat.compatible)
        assertEquals(ArtifactFailure.NO_APPLICABLE_MODEL_FILE, compat.issues.first { it.message.contains("runtime plugin") }.failure)
    }

    @Test
    fun structuralErrorsCoverIdentityHashSizeFormatPrecisionAndDependencies() {
        val good = testDescriptor()
        assertEquals(
            true,
            good.copy(id = "bad id").structuralErrors().any { it.contains("id") },
        )
        assertEquals(
            true,
            good.copy(version = "../1").structuralErrors().any { it.contains("version") },
        )
        assertEquals(
            true,
            good.copy(sha256 = "ABC").structuralErrors().any { it.contains("sha256") },
        )
        assertEquals(
            true,
            good.copy(sizeBytes = 0).structuralErrors().any { it.contains("sizeBytes") },
        )
        assertEquals(
            true,
            good.copy(format = ModelFormat.UNKNOWN).structuralErrors().any { it.contains("format") },
        )
        assertEquals(
            true,
            good.copy(precision = Precision.UNKNOWN).structuralErrors().any { it.contains("precision") },
        )
        assertEquals(
            true,
            good.copy(allowedAccelerators = emptySet()).structuralErrors().any { it.contains("allowedAccelerators") },
        )
        assertEquals(
            true,
            good.copy(dependencies = listOf("ok", " ")).structuralErrors().any { it.contains("dependencies") },
        )
        assertEquals(
            true,
            good.copy(preprocessingVersion = " ").structuralErrors().any { it.contains("preprocessingVersion") },
        )
    }

    @Test
    fun fileListRulesRejectDuplicatesMismatchMissingPrimaryAndWrongExtension() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val good = testDescriptor(bytes = bytes)
        val modelSha = Sha256.hex(bytes)
        val pluginSha = Sha256.hex(byteArrayOf(7, 7))

        // Wrong primary hash in files list.
        val wrongSha = good.copy(
            files = listOf(ModelFile("model.onnx", ArtifactRole.MODEL, bytes.size.toLong(), "0".repeat(64)))
        )
        assertTrue(wrongSha.structuralErrors().any { it.contains("does not match descriptor sha256") })

        // Two MODEL entries are ambiguous.
        val twoModels = good.copy(
            files = good.effectiveFiles() + ModelFile("model2.onnx", ArtifactRole.MODEL, bytes.size.toLong(), modelSha)
        )
        assertTrue(twoModels.structuralErrors().any { it.contains("exactly one MODEL") })

        // No MODEL entry when files are explicit.
        val noModel = good.copy(
            files = listOf(ModelFile("plugin.so", ArtifactRole.RUNTIME_PLUGIN, 2L, pluginSha))
        )
        assertTrue(noModel.structuralErrors().any { it.contains("exactly one MODEL") })

        // Format/extension mismatch (ONNX descriptor with a .tflite model file).
        val wrongExt = good.copy(
            files = listOf(ModelFile("model.tflite", ArtifactRole.MODEL, bytes.size.toLong(), modelSha))
        )
        assertTrue(wrongExt.structuralErrors().any { it.contains("extension is incompatible") })

        // Duplicate names case-insensitively (Windows file system is case-insensitive).
        val duplicates = good.copy(
            files = good.effectiveFiles() + ModelFile("MODEL.ONNX", ArtifactRole.RUNTIME_PLUGIN, 2L, pluginSha)
        )
        assertTrue(duplicates.structuralErrors().any { it.contains("duplicate file name") })

        // Optional primary model file is not allowed.
        val optionalPrimary = good.copy(
            files = listOf(ModelFile("model.onnx", ArtifactRole.MODEL, bytes.size.toLong(), modelSha, optional = true))
        )
        assertTrue(optionalPrimary.structuralErrors().any { it.contains("must not be optional") })
    }

    @Test
    fun ioSpecStructuralValidation() {
        assertTrue(IoSpec().structuralErrors().any { it.contains("no inputs") })
        assertTrue(testIo().structuralErrors().isEmpty())
        val blank = testIo().let { it.copy(inputs = listOf(it.inputs.single().copy(name = " "))) }
        assertTrue(blank.structuralErrors().any { it.contains("empty tensor name") })
        val duplicate = testIo().let { it.copy(inputs = it.inputs + it.inputs.single()) }
        assertTrue(duplicate.structuralErrors().any { it.contains("duplicate") })
        val unknownDtype = testIo().let { it.copy(outputs = listOf(it.outputs.single().copy(dtype = DataType.UNKNOWN))) }
        assertTrue(unknownDtype.structuralErrors().any { it.contains("UNKNOWN dtype") })
        val badShape = testIo().let { it.copy(inputs = listOf(it.inputs.single().copy(shape = listOf(1, 0, 2)))) }
        assertTrue(badShape.structuralErrors().any { it.contains("invalid shape") })
        val negative = testIo().let { it.copy(inputs = listOf(it.inputs.single().copy(shape = listOf(-1, 4)))) }
        assertTrue(negative.structuralErrors().isEmpty())
        assertNull(TensorSpec("x", DataType.FLOAT32, listOf(-1, 4)).elementCountOrNull())
        assertEquals(32, TensorSpec("x", DataType.FLOAT32, listOf(1, 4, 8)).elementCountOrNull())
        assertEquals(emptyList(), testIo().structuralErrors())
    }

    @Test
    fun audioSpecMdxGridValidation() {
        val mdx = AudioSpec.Mdx48k
        assertEquals(48_000, mdx.sampleRate)
        assertEquals(2, mdx.channels)
        assertEquals(284_214, mdx.windowFrames)
        assertEquals(278_640, mdx.stepFrames)
        assertEquals(2_787, mdx.trimStartFrames)
        assertEquals(2_787, mdx.trimEndFrames)
        assertEquals(284_214, mdx.stepFrames + mdx.trimStartFrames + mdx.trimEndFrames)
        assertEquals(emptyList(), mdx.structuralErrors())
        assertTrue(mdx.copy(sampleRate = 0).structuralErrors().any { it.contains("sampleRate") })
        assertTrue(mdx.copy(channels = 9).structuralErrors().any { it.contains("channels") })
        assertTrue(mdx.copy(stepFrames = mdx.windowFrames + 1).structuralErrors().any { it.contains("stepFrames") })
        assertTrue(mdx.copy(trimStartFrames = -1).structuralErrors().any { it.contains("trimStartFrames") })
        assertTrue(mdx.copy(trimStartFrames = 200_000, trimEndFrames = 100_000).structuralErrors().any { it.contains("trims") })
    }

    @Test
    fun runtimeConstraintsValidationAndVersionComparison() {
        assertEquals(0, MlVersion.compare("1.2.3", "1.2.3"))
        assertTrue(MlVersion.compare("1.10.0", "1.9.9") > 0)
        assertEquals(0, MlVersion.compare("2.8.0", "2.8"))
        assertEquals(0, MlVersion.compare("v1.2.3", "1.2.3"))
        assertEquals(0, MlVersion.compare("2.8.0-rc1", "2.8.0"))
        assertTrue(MlVersion.compare("2.0", "10.0") < 0)

        val invalidRange = RuntimeConstraints(minRuntimeVersion = "2.0", maxRuntimeVersion = "1.9")
        assertTrue(invalidRange.structuralErrors().any { it.contains("minRuntimeVersion") })
        assertTrue(RuntimeConstraints(minMemoryBytes = 0).structuralErrors().any { it.contains("minMemoryBytes") })
        assertTrue(RuntimeConstraints(os = setOf(" ")).structuralErrors().any { it.contains("os") })
    }

    @Test
    fun artifactNameSafetyRejectsTraversalZipSlipAndDeviceNames() {
        val unsafe = listOf(
            "",
            "../evil.so",
            "..",
            "a/b",
            "a\\b",
            "C:\\windows\\evil.dll",
            "C:evil",
            "foo..bar",
            "bad\u0000name",
            "bad%2e%2e%2f",
            ".hidden",
            "trailing.",
            "trailing ",
            "CON",
            "con.txt",
            "NUL",
            "COM1",
            "LPT9.log",
            "name with space",
            "юникод.onnx",
            "a".repeat(129),
        )
        for (name in unsafe) {
            assertFalse(ArtifactNames.isSafe(name), "expected unsafe: '$name'")
            assertNotNull(ArtifactNames.problem(name), "expected problem for '$name'")
        }
        val safe = listOf(
            "model.onnx",
            "model.tflite",
            "inst_hq_4_qnn_u16u8.qa.onnx",
            "libQnnHtpV73Skel.so",
            "focus-pack-v2.bin",
        )
        for (name in safe) {
            assertTrue(ArtifactNames.isSafe(name), "expected safe: '$name'")
            assertNull(ArtifactNames.problem(name))
        }
        assertTrue(ArtifactNames.problem("abc", maxLength = 2) != null)
        assertTrue(ArtifactNames.isSafe("abc", maxLength = 3))
    }

    @Test
    fun verifierReportsUnsafePathAndLimits() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val malicious = testDescriptor(bytes = bytes).let { d ->
            d.copy(files = listOf(ModelFile("../evil.onnx", ArtifactRole.MODEL, 4L, Sha256.hex(bytes))))
        }
        val violations = ArtifactVerifier().validateDescriptor(malicious)
        assertTrue(violations.any { it.failure == ArtifactFailure.UNSAFE_PATH })
        assertTrue(malicious.structuralErrors().any { it.startsWith("unsafe file name") })

        val limits = ArtifactLimits(maxFileBytes = 3, maxBundleBytes = 3, maxFiles = 1)
        val tooLarge = ArtifactVerifier(limits).validateDescriptor(testDescriptor(bytes = bytes))
        assertTrue(tooLarge.any { it.failure == ArtifactFailure.FILE_TOO_LARGE })
        assertTrue(tooLarge.any { it.failure == ArtifactFailure.BUNDLE_TOO_LARGE })

        val plugin = ModelFile("plugin.so", ArtifactRole.RUNTIME_PLUGIN, 2L, Sha256.hex(byteArrayOf(1, 2)))
        val tooMany = ArtifactVerifier(ArtifactLimits(maxFiles = 1, maxFileBytes = 4_096, maxBundleBytes = 4_096))
            .validateDescriptor(testDescriptor(bytes = bytes, extraFiles = listOf(plugin)))
        assertTrue(tooMany.any { it.failure == ArtifactFailure.TOO_MANY_FILES })
    }

    @Test
    fun manifestJsonRoundTripAndFindLatest() {
        val v1 = testDescriptor(version = "1.9.0")
        val v2 = testDescriptor(version = "1.10.0", bytes = byteArrayOf(5, 6, 7))
        val manifest = ModelManifest(
            models = listOf(v1, v2, testDescriptor(id = "other", version = "0.1.0")),
            schemaVersion = 1,
        )
        assertEquals(emptyList(), manifest.structuralErrors())
        val json = ModelManifest.encode(manifest)
        assertTrue(json.contains("\"schemaVersion\":1"))
        val parsed = ModelManifest.parse(json)
        assertEquals(manifest, parsed)
        assertEquals(v2, parsed.find("focus-mdx", "1.10.0"))
        assertNull(parsed.find("focus-mdx", "2.0.0"))
        assertEquals(listOf("1.9.0", "1.10.0"), parsed.versions("focus-mdx").map { it.version })
        assertEquals("1.10.0", parsed.latest("focus-mdx")?.version)
        assertEquals(listOf("other"), parsed.versions("other").map { it.id })

        // Unknown JSON keys are ignored (forward compatibility), defaults are applied.
        val minimal = """
            {
              "schemaVersion": 1,
              "unknownTopLevel": {"a": 1},
              "models": [{
                "id": "m", "version": "1.0", "task": "VOCAL_SEPARATION", "format": "ONNX",
                "precision": "FP16", "sizeBytes": 4, "sha256": "${
            Sha256.hex(byteArrayOf(1, 2, 3, 4))
        }",
                "io": {
                  "inputs": [{"name": "input", "dtype": "FLOAT32", "shape": [1, 4, 8, 8], "layout": "NCHW"}],
                  "outputs": [{"name": "output", "dtype": "FLOAT32", "shape": [1, 4, 8, 8], "layout": "NCHW"}]
                },
                "futureField": "ignored"
              }]
            }
        """.trimIndent()
        val parsedMinimal = ModelManifest.parse(minimal)
        val model = parsedMinimal.find("m", "1.0")
        assertNotNull(model)
        assertEquals(Precision.FP16, model.precision)
        assertEquals("model.onnx", model.effectiveFiles().single().name)
        assertEquals(1, model.io.inputs.size)
        assertEquals(emptyList(), model.structuralErrors())
    }

    @Test
    fun manifestStructuralErrorsReportDuplicatesAndInvalidSchema() {
        val d = testDescriptor()
        val dup = ModelManifest(models = listOf(d, d))
        assertTrue(dup.structuralErrors().any { it.contains("duplicate model") })
        val badSchema = ModelManifest(schemaVersion = 99, models = listOf(d))
        assertTrue(badSchema.structuralErrors().any { it.contains("schemaVersion") })
        val badModel = ModelManifest(models = listOf(d.copy(sha256 = "bad")))
        assertTrue(badModel.structuralErrors().any { it.contains("sha256") })
        assertTrue(ModelFormat.ONNX.acceptsFileName("inst_hq_4_qnn_u16u8.qa.onnx"))
        assertFalse(ModelFormat.ONNX.acceptsFileName("model.tflite"))
        assertTrue(ModelFormat.OTHER.acceptsFileName("anything.bin"))
    }
}
