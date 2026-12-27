package win.milmanart.xmusic.ml

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import win.milmanart.xmusic.platformLocked
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ArtifactAndRegistryTest {

    private fun registryWith(
        vararg descriptors: ModelDescriptor,
        store: ArtifactStore = InMemoryArtifactStore(),
        limits: ArtifactLimits = ArtifactLimits(),
    ): MlModelRegistry = MlModelRegistry(
        manifest = ModelManifest(models = descriptors.toList()),
        store = store,
        verifier = ArtifactVerifier(limits),
    )

    @Test
    fun consentFalsePerformsZeroIoAndReturnsOffer() = runSuspend {
        val modelBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val pluginBytes = byteArrayOf(9, 9)
        val descriptor = testDescriptor(
            bytes = modelBytes,
            extraFiles = listOf(
                ModelFile("libQnnHtpV73Skel.so", ArtifactRole.RUNTIME_PLUGIN, pluginBytes.size.toLong(), Sha256.hex(pluginBytes), arch = "73")
            ),
        )
        val device = testDevice(arch = "arm64-v8a", npuArch = "73")
        val store = CountingStore()
        val source = CountingSource(mapOf("model.onnx" to modelBytes, "libQnnHtpV73Skel.so" to pluginBytes))
        val registry = registryWith(descriptor, store = store)

        val offer = registry.consentOffer(descriptor.id, descriptor.version, device)
        assertNotNull(offer)
        assertEquals((modelBytes.size + pluginBytes.size).toLong(), offer.requiredBytes)
        assertEquals(2, offer.fileCount)
        assertTrue(offer.summary.contains(descriptor.id))
        assertEquals(0, source.openCalls)
        assertEquals(0, store.totalCalls)

        val result = registry.install(descriptor.id, descriptor.version, device, consent = false, source = source)
        val needs = assertIs<InstallResult.NeedsConsent>(result)
        assertEquals(offer, needs.offer)
        assertEquals(0, source.openCalls, "source must not be opened without consent")
        assertEquals(0, store.totalCalls, "store must not be touched without consent")
        assertNull(registry.activeVersion(descriptor.id))
        assertTrue(store.memory.listInstalled(descriptor.id, descriptor.version).isEmpty())
        assertIs<ResolveResult.NotInstalled>(registry.resolve(descriptor.id))
        assertNull(registry.consentOffer("missing", "1.0"))
    }

    @Test
    fun installsSelectsArchPluginAndResolvesVerifiedModel() = runSuspend {
        val modelBytes = byteArrayOf(1, 2, 3, 4)
        val plugin68Bytes = byteArrayOf(6, 8)
        val plugin73Bytes = byteArrayOf(7, 3, 1)
        val descriptor = testDescriptor(
            bytes = modelBytes,
            extraFiles = listOf(
                ModelFile("libQnnHtpV68Skel.so", ArtifactRole.RUNTIME_PLUGIN, plugin68Bytes.size.toLong(), Sha256.hex(plugin68Bytes), arch = "68"),
                ModelFile("libQnnHtpV73Skel.so", ArtifactRole.RUNTIME_PLUGIN, plugin73Bytes.size.toLong(), Sha256.hex(plugin73Bytes), arch = "73"),
                ModelFile("focus.ctx.bin", ArtifactRole.DERIVED_CACHE, 2L, Sha256.hex(byteArrayOf(1, 2)), optional = true),
            ),
            audio = AudioSpec.Mdx48k,
        )
        val device = testDevice(id = "android:npu:qnn:htp73", accelerator = Accelerator.NPU, backend = Backend.ORT_QNN_HTP, arch = "arm64-v8a", os = "android-15", npuArch = "73")
        val store = CountingStore()
        val source = CountingSource(
            mapOf(
                "model.onnx" to modelBytes,
                "libQnnHtpV68Skel.so" to plugin68Bytes,
                "libQnnHtpV73Skel.so" to plugin73Bytes,
                "focus.ctx.bin" to byteArrayOf(1, 2),
            )
        )
        val registry = registryWith(descriptor, store = store)
        val progress = mutableListOf<InstallProgress>()

        val result = registry.install(descriptor.id, descriptor.version, device, consent = true, source = source) {
            progress.add(it)
        }
        val installed = assertIs<InstallResult.Installed>(result)
        assertEquals(setOf("model.onnx", "libQnnHtpV73Skel.so"), installed.model.artifacts.map { it.name }.toSet())
        assertEquals(ArtifactRole.MODEL, installed.model.modelArtifact.role)
        assertEquals((modelBytes.size + plugin73Bytes.size).toLong(), installed.model.artifacts.sumOf { it.sizeBytes })
        assertEquals(2, store.writeCalls)
        assertEquals(1, store.commitCalls)
        assertEquals(0, store.abortCalls)
        assertEquals(0, store.memory.stagedFileCount())
        assertEquals(listOf("model.onnx", "libQnnHtpV73Skel.so"), store.memory.listInstalled(descriptor.id, descriptor.version))
        assertTrue(progress.isNotEmpty())
        assertEquals(progress.last().bytesDone, progress.last().bytesTotal)
        assertEquals(progress.last().bytesTotal, (modelBytes.size + plugin73Bytes.size).toLong())

        assertEquals(descriptor.version, registry.activeVersion(descriptor.id))
        val resolved = assertIs<ResolveResult.Ready>(registry.resolve(descriptor.id))
        assertEquals(installed.model, resolved.model)

        val verification = registry.verifyInstalled(descriptor.id, descriptor.version, device)
        val valid = assertIs<VerificationResult.Valid>(verification)
        assertEquals(2, valid.fileCount)
        assertEquals((modelBytes.size + plugin73Bytes.size).toLong(), valid.totalBytes)
        // Wrong device arch: required plugin for that device is missing from the installed copy.
        val device68 = device.copy(id = "android:npu:qnn:htp68", extra = mapOf(ComputeDevice.NPU_ARCH_KEY to "68"))
        val wrongArch = assertIs<VerificationResult.Invalid>(registry.verifyInstalled(descriptor.id, descriptor.version, device68))
        assertEquals(ArtifactFailure.MISSING_FILE, wrongArch.failure)

        val listed = registry.list()
        assertEquals(1, listed.size)
        assertTrue(listed.single().installed)
        assertTrue(listed.single().active)
        assertFalse(listed.single().previous)

        // Verified model loads into a runtime.
        val runtime = FakeMlRuntime(probeDevices = listOf(device))
        val session = runtime.load(installed.model, device)
        val input = FloatArray(TEST_ELEMENTS) { it.toFloat() }
        val output = FloatArray(TEST_ELEMENTS)
        val report = session.run(mapOf("input" to input), mapOf("output" to output), epoch = 0)
        assertEquals(0L, report.epoch)
        assertEquals(input.toList(), output.toList())
        session.release()
    }

    @Test
    fun shaMismatchIsRejectedAndPreviousVersionStaysActive() = runSuspend {
        val v1Bytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val v2Bytes = byteArrayOf(8, 7, 6, 5, 4, 3, 2, 1)
        val v1 = testDescriptor(version = "1.0.0", bytes = v1Bytes)
        val v2 = testDescriptor(version = "2.0.0", bytes = v2Bytes)
        val device = testDevice()
        val store = CountingStore()
        val registry = registryWith(v1, v2, store = store)
        assertIs<InstallResult.Installed>(registry.install(v1.id, v1.version, device, true, CountingSource(mapOf("model.onnx" to v1Bytes))))

        val corrupted = v2Bytes.copyOf().also { it[3] = (it[3].toInt() xor 0x55).toByte() }
        val result = registry.install(v2.id, v2.version, device, true, CountingSource(mapOf("model.onnx" to corrupted)))
        val rejected = assertIs<InstallResult.Rejected>(result)
        assertEquals(ArtifactFailure.SHA256_MISMATCH, rejected.failure)
        assertEquals("model.onnx", rejected.file)
        assertTrue(rejected.message.contains("SHA-256"))
        assertEquals(0, store.memory.stagedFileCount())
        assertTrue(store.abortCalls >= 1)
        assertEquals("1.0.0", registry.activeVersion(v2.id))
        assertTrue(store.memory.listInstalled(v2.id, v2.version).isEmpty())
        val resolved = assertIs<ResolveResult.Ready>(registry.resolve(v2.id))
        assertEquals("1.0.0", resolved.model.version)
        assertEquals(1, registry.list().count { it.installed })
    }

    @Test
    fun sizeMismatchShortAndLongAreRejected() = runSuspend {
        val good = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val descriptor = testDescriptor(bytes = good)
        val device = testDevice()
        val store = CountingStore()
        val registry = registryWith(descriptor, store = store)

        val short = good.copyOf(6)
        val shortRes = assertIs<InstallResult.Rejected>(
            registry.install(descriptor.id, descriptor.version, device, true, CountingSource(mapOf("model.onnx" to short)))
        )
        assertEquals(ArtifactFailure.SIZE_MISMATCH, shortRes.failure)
        assertEquals(0, store.memory.stagedFileCount())

        val long = good + byteArrayOf(9, 9)
        val longRes = assertIs<InstallResult.Rejected>(
            registry.install(descriptor.id, descriptor.version, device, true, CountingSource(mapOf("model.onnx" to long)))
        )
        assertEquals(ArtifactFailure.SIZE_MISMATCH, longRes.failure)
        assertNull(registry.activeVersion(descriptor.id))
        assertEquals(0, store.writeCalls)
        assertEquals(0, store.commitCalls)
        assertEquals(0, store.memory.stagedFileCount())

        val file = descriptor.effectiveFiles().single()
        assertIs<FileCheck.Failed>(ArtifactVerifier().verifyBytes(file, short))
        assertIs<FileCheck.Ok>(ArtifactVerifier().verifyBytes(file, good))
    }

    @Test
    fun missingArtifactFromSourceFailsCleanly() = runSuspend {
        val modelBytes = byteArrayOf(1, 2, 3, 4)
        val pluginBytes = byteArrayOf(5, 6)
        val descriptor = testDescriptor(
            bytes = modelBytes,
            extraFiles = listOf(
                ModelFile("plugin.so", ArtifactRole.RUNTIME_PLUGIN, pluginBytes.size.toLong(), Sha256.hex(pluginBytes))
            ),
        )
        val device = testDevice()
        val store = CountingStore()
        val registry = registryWith(descriptor, store = store)
        val result = registry.install(descriptor.id, descriptor.version, device, true, CountingSource(mapOf("model.onnx" to modelBytes)))
        val rejected = assertIs<InstallResult.Rejected>(result)
        assertEquals(ArtifactFailure.IO_ERROR, rejected.failure)
        assertEquals("plugin.so", rejected.file)
        assertEquals(0, store.writeCalls)
        assertEquals(0, store.memory.stagedFileCount())
        assertNull(registry.activeVersion(descriptor.id))
    }

    @Test
    fun wrongAbiFormatPrecisionIoAndConstraintsAreRejectedBeforeIo() = runSuspend {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val device = testDevice() // x86_64 windows, FP32/FP16, ONNX/TFLITE, ORT_XNNPACK
        val store = CountingStore()
        val source = CountingSource(mapOf("model.onnx" to bytes, "model.tflite" to bytes))

        suspend fun check(descriptor: ModelDescriptor, expected: ArtifactFailure, deviceForCheck: ComputeDevice = device) {
            assertEquals(false, MlCompatibility.check(descriptor, deviceForCheck).compatible)
            val compat = MlCompatibility.check(descriptor, deviceForCheck)
            assertTrue(compat.issues.any { it.failure == expected }, "expected $expected in ${compat.issues.map { it.failure }}: ${compat.summary()}")
            val registry = registryWith(descriptor, store = store)
            val beforeSource = source.openCalls
            val beforeStore = store.totalCalls
            val res = registry.install(descriptor.id, descriptor.version, deviceForCheck, consent = true, source = source)
            val rejected = assertIs<InstallResult.Rejected>(res)
            assertEquals(expected, rejected.failure, rejected.message)
            assertEquals(beforeSource, source.openCalls, "no I/O on rejected compatibility")
            assertEquals(beforeStore, store.totalCalls, "no store I/O on rejected compatibility")
        }

        // Wrong ABI via runtime constraints.
        check(testDescriptor(bytes = bytes, constraints = RuntimeConstraints(abis = setOf("arm64-v8a"))), ArtifactFailure.UNSUPPORTED_ABI)

        // Wrong ABI via file arch tag (model itself is for another arch).
        val armTagged = testDescriptor(bytes = bytes).let { d ->
            d.copy(files = listOf(ModelFile("model.onnx", ArtifactRole.MODEL, 4L, Sha256.hex(bytes), arch = "arm64-v8a")))
        }
        check(armTagged, ArtifactFailure.NO_APPLICABLE_MODEL_FILE)

        // Wrong plugin arch only.
        val plugin = ModelFile("skel68.so", ArtifactRole.RUNTIME_PLUGIN, 2L, Sha256.hex(byteArrayOf(1, 2)), arch = "68")
        check(testDescriptor(bytes = bytes, extraFiles = listOf(plugin)), ArtifactFailure.NO_APPLICABLE_MODEL_FILE, testDevice(npuArch = "73"))

        // Wrong format support by device.
        check(
            testDescriptor(bytes = bytes, format = ModelFormat.TFLITE, fileName = "model.tflite"),
            ArtifactFailure.UNSUPPORTED_FORMAT,
            device.copy(supportedFormats = setOf(ModelFormat.ONNX)),
        )

        // Descriptor claims ONNX but primary file is .tflite.
        check(testDescriptor(bytes = bytes, format = ModelFormat.ONNX, fileName = "model.tflite"), ArtifactFailure.INVALID_DESCRIPTOR)

        // Wrong precision.
        check(testDescriptor(bytes = bytes, precision = Precision.FP16), ArtifactFailure.UNSUPPORTED_PRECISION, device.copy(supportedPrecisions = setOf(Precision.FP32)))

        // Accelerator/backend/device restrictions.
        check(testDescriptor(bytes = bytes, allowedAccelerators = setOf(Accelerator.CPU)), ArtifactFailure.UNSUPPORTED_ACCELERATOR, testDevice(accelerator = Accelerator.GPU, backend = Backend.ORT_DML))
        check(testDescriptor(bytes = bytes, allowedBackends = setOf(Backend.ORT_DML)), ArtifactFailure.UNSUPPORTED_BACKEND)
        check(testDescriptor(bytes = bytes, allowedDevices = setOf("other:device")), ArtifactFailure.UNSUPPORTED_DEVICE)

        // Runtime constraints: name, min/max version, OS, memory.
        check(testDescriptor(bytes = bytes, constraints = RuntimeConstraints(runtime = "litert")), ArtifactFailure.UNSUPPORTED_RUNTIME)
        check(testDescriptor(bytes = bytes, constraints = RuntimeConstraints(runtime = "onnxruntime", minRuntimeVersion = "2.0.0")), ArtifactFailure.UNSUPPORTED_RUNTIME)
        check(testDescriptor(bytes = bytes, constraints = RuntimeConstraints(maxRuntimeVersion = "1.0.0")), ArtifactFailure.UNSUPPORTED_RUNTIME, device.copy(runtimeVersion = "1.10.0"))
        check(testDescriptor(bytes = bytes, constraints = RuntimeConstraints(os = setOf("ios"))), ArtifactFailure.UNSUPPORTED_OS)
        check(
            testDescriptor(bytes = bytes, constraints = RuntimeConstraints(minMemoryBytes = 8L * 1024 * 1024 * 1024)),
            ArtifactFailure.INSUFFICIENT_MEMORY,
        )

        // Runtime constraints that should pass, including numeric version comparison (1.10.0 > 1.9.0) and OS prefix matching.
        val okConstraints = testDescriptor(
            bytes = bytes,
            constraints = RuntimeConstraints(
                runtime = "onnxruntime",
                minRuntimeVersion = "1.9.0",
                maxRuntimeVersion = "1.10.0",
                os = setOf("windows"),
                abis = setOf("x86_64"),
                minMemoryBytes = 1024L,
            ),
        ).copy(precision = Precision.FP16)
        val okDevice = device.copy(runtimeVersion = "1.10.0", os = "windows-11")
        assertEquals(emptyList(), MlCompatibility.check(okConstraints, okDevice).issues)

        // Invalid I/O contract.
        val badIo = testIo().let { io -> io.copy(inputs = io.inputs + io.inputs.single(), outputs = io.outputs) }
        check(testDescriptor(bytes = bytes, io = badIo), ArtifactFailure.INVALID_IO)
    }

    @Test
    fun untrustedOrInvalidManifestEntriesCannotInstallOrDoIo() = runSuspend {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val valid = testDescriptor(bytes = bytes)
        val invalid = testDescriptor(id = "broken", bytes = bytes).copy(sha256 = "0".repeat(64))
        val store = CountingStore()
        val source = CountingSource(mapOf("model.onnx" to bytes))

        // Descriptor absent from manifest.
        val registry = registryWith(valid, store = store)
        assertEquals(ArtifactFailure.UNTRUSTED_DESCRIPTOR, assertIs<InstallResult.Rejected>(
            registry.install("not-in-manifest", "1.0.0", testDevice(), true, source)
        ).failure)
        assertEquals(0, store.totalCalls)
        assertEquals(0, source.openCalls)

        // Manifest contains an invalid descriptor: excluded from trusted descriptors and install rejected
        // with a structural failure code (not trusted, never installed).
        val withInvalid = registryWith(valid, invalid, store = store)
        assertEquals(listOf("focus-mdx"), withInvalid.descriptors.map { it.id })
        assertTrue(withInvalid.structuralErrors().isNotEmpty())
        assertEquals(ArtifactFailure.INVALID_DESCRIPTOR, assertIs<InstallResult.Rejected>(
            withInvalid.install("broken", "1.0.0", testDevice(), true, source)
        ).failure)
        assertEquals(ArtifactFailure.INVALID_DESCRIPTOR, assertIs<ActivationResult.Rejected>(
            withInvalid.activate("broken", "1.0.0")
        ).failure)
        assertEquals(0, store.totalCalls)

        // Ambiguous duplicates are untrusted (neither copy is trusted).
        val duplicateManifest = MlModelRegistry(ModelManifest(models = listOf(valid, valid)), store, ArtifactVerifier())
        assertTrue(duplicateManifest.descriptors.isEmpty())
        assertTrue(duplicateManifest.structuralErrors().any { it.contains("duplicate model") })
        assertEquals(ArtifactFailure.UNTRUSTED_DESCRIPTOR, assertIs<InstallResult.Rejected>(
            duplicateManifest.install(valid.id, valid.version, testDevice(), true, source)
        ).failure)

        // Unsupported schema version trusts nothing.
        val badSchema = MlModelRegistry(ModelManifest(schemaVersion = 2, models = listOf(valid)), store, ArtifactVerifier())
        assertTrue(badSchema.descriptors.isEmpty())
        assertEquals(ArtifactFailure.UNTRUSTED_DESCRIPTOR, assertIs<ActivationResult.Rejected>(
            badSchema.activate(valid.id, valid.version)
        ).failure)
        assertEquals(0, store.totalCalls)
    }

    @Test
    fun cancelledInstallAbortsStagingAndKeepsPreviousVersion() = runSuspend {
        val v1Bytes = byteArrayOf(1, 2, 3, 4)
        val v2Bytes = byteArrayOf(4, 3, 2, 1)
        val v1 = testDescriptor(version = "1.0.0", bytes = v1Bytes)
        val v2 = testDescriptor(version = "2.0.0", bytes = v2Bytes)
        val device = testDevice()
        val store = CountingStore()
        val registry = registryWith(v1, v2, store = store)
        assertIs<InstallResult.Installed>(
            registry.install(v1.id, v1.version, device, true, CountingSource(mapOf("model.onnx" to v1Bytes)))
        )

        val started = CompletableDeferred<Unit>()
        val slowSource = object : ArtifactSource {
            override suspend fun open(descriptor: ModelDescriptor, file: ModelFile): ArtifactStream {
                started.complete(Unit)
                return object : ArtifactStream {
                    private var sent = false
                    override suspend fun read(buffer: ByteArray, offset: Int, max: Int): Int {
                        if (!sent) {
                            sent = true
                            buffer[offset] = v2Bytes[0]
                            return 1
                        }
                        awaitCancellation()
                    }
                }
            }
        }
        val abortsBefore = store.abortCalls
        val writesBefore = store.writeCalls
        val resultHolder = arrayOfNulls<InstallResult>(1)
        val job = launch {
            resultHolder[0] = registry.install(v2.id, v2.version, device, true, slowSource)
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertNull(resultHolder[0])
        assertTrue(store.abortCalls > abortsBefore)
        assertEquals(0, store.memory.stagedFileCount())
        assertEquals(writesBefore, store.writeCalls)
        assertEquals("1.0.0", registry.activeVersion(v2.id))
        assertEquals(emptyList(), store.memory.listInstalled(v2.id, v2.version))
        val resolved = assertIs<ResolveResult.Ready>(registry.resolve(v2.id))
        assertEquals("1.0.0", resolved.model.version)
    }

    @Test
    fun commitFailureAbortsStagingAndLeavesNothingActive() = runSuspend {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val descriptor = testDescriptor(bytes = bytes)
        val delegate = InMemoryArtifactStore()
        val store = FailingCommitStore(delegate)
        val registry = MlModelRegistry(ModelManifest(models = listOf(descriptor)), store, ArtifactVerifier())
        val result = registry.install(descriptor.id, descriptor.version, testDevice(), true, CountingSource(mapOf("model.onnx" to bytes)))
        val rejected = assertIs<InstallResult.Rejected>(result)
        assertEquals(ArtifactFailure.IO_ERROR, rejected.failure)
        assertEquals(1, store.abortCalls)
        assertEquals(0, delegate.stagedFileCount())
        assertTrue(delegate.listInstalled(descriptor.id, descriptor.version).isEmpty())
        assertNull(registry.activeVersion(descriptor.id))
        assertIs<ResolveResult.NotInstalled>(registry.resolve(descriptor.id))
    }

    @Test
    fun activateAndRollbackAcrossVersions() = runSuspend {
        val v1Bytes = byteArrayOf(1, 2, 3, 4)
        val v2Bytes = byteArrayOf(5, 6, 7, 8)
        val v1 = testDescriptor(version = "1.0.0", bytes = v1Bytes)
        val v2 = testDescriptor(version = "2.0.0", bytes = v2Bytes)
        val device = testDevice()
        val store = InMemoryArtifactStore()
        val registry = registryWith(v1, v2, store = store)
        assertIs<InstallResult.Installed>(registry.install(v1.id, v1.version, device, true, CountingSource(mapOf("model.onnx" to v1Bytes))))
        assertIs<InstallResult.Installed>(registry.install(v2.id, v2.version, device, true, CountingSource(mapOf("model.onnx" to v2Bytes))))
        assertEquals("2.0.0", registry.activeVersion(v2.id))
        assertEquals("1.0.0", registry.previousVersion(v2.id))

        val rolled = assertIs<ActivationResult.Activated>(registry.rollback(v2.id))
        assertEquals("1.0.0", rolled.model.version)
        assertEquals("1.0.0", registry.activeVersion(v2.id))
        assertEquals("2.0.0", registry.previousVersion(v2.id))

        val activated = assertIs<ActivationResult.Activated>(registry.activate(v2.id, "2.0.0", device))
        assertEquals("2.0.0", activated.model.version)
        assertEquals("2.0.0", registry.activeVersion(v2.id))
        assertEquals("1.0.0", registry.previousVersion(v2.id))

        // Corrupt previous version: rollback is rejected and active stays untouched.
        store.tamperInstalled(v2.id, "1.0.0", "model.onnx") { it.copyOf().also { b -> b[0] = 99 } }
        val badRollback = assertIs<ActivationResult.Rejected>(registry.rollback(v2.id))
        assertEquals(ArtifactFailure.SHA256_MISMATCH, badRollback.failure)
        assertEquals("2.0.0", registry.activeVersion(v2.id))
        assertEquals("1.0.0", registry.previousVersion(v2.id))

        // Activating an unknown/untrusted version is rejected.
        assertEquals(ArtifactFailure.UNTRUSTED_DESCRIPTOR, assertIs<ActivationResult.Rejected>(
            registry.activate(v2.id, "9.9.9")
        ).failure)
        assertEquals(ArtifactFailure.NO_PREVIOUS_VERSION, assertIs<ActivationResult.Rejected>(
            registry.rollback("other-model")
        ).failure)
    }

    @Test
    fun corruptedActiveFallsBackToPreviousVerifiedVersion() = runSuspend {
        val v1Bytes = byteArrayOf(1, 2, 3, 4)
        val v2Bytes = byteArrayOf(5, 6, 7, 8)
        val v1 = testDescriptor(version = "1.0.0", bytes = v1Bytes)
        val v2 = testDescriptor(version = "2.0.0", bytes = v2Bytes)
        val device = testDevice()
        val store = InMemoryArtifactStore()
        val registry = registryWith(v1, v2, store = store)
        assertIs<InstallResult.Installed>(registry.install(v1.id, v1.version, device, true, CountingSource(mapOf("model.onnx" to v1Bytes))))
        assertIs<InstallResult.Installed>(registry.install(v2.id, v2.version, device, true, CountingSource(mapOf("model.onnx" to v2Bytes))))

        // Corrupt active v2 (same length, wrong bytes -> SHA-256 mismatch).
        store.tamperInstalled(v2.id, "2.0.0", "model.onnx") { it.copyOf().also { b -> b[1] = 42 } }
        val fellBack = assertIs<ResolveResult.FellBack>(registry.resolve(v2.id))
        assertEquals("1.0.0", fellBack.model.version)
        assertEquals("2.0.0", fellBack.corruptedVersion)
        assertEquals(ArtifactFailure.SHA256_MISMATCH, fellBack.failure)
        assertEquals("1.0.0", registry.activeVersion(v2.id))
        assertNull(registry.previousVersion(v2.id))
        // Next resolve is clean on v1.
        assertEquals("1.0.0", assertIs<ResolveResult.Ready>(registry.resolve(v2.id)).model.version)
        // Tampered v2 is not listable as installed? It is still stored physically, but verifyInstalled fails.
        assertEquals(ArtifactFailure.SHA256_MISMATCH, assertIs<VerificationResult.Invalid>(registry.verifyInstalled(v2.id, "2.0.0")).failure)
    }

    @Test
    fun corruptedActiveWithoutUsablePreviousReportsCorrupted() = runSuspend {
        val v1Bytes = byteArrayOf(1, 2, 3, 4)
        val v2Bytes = byteArrayOf(5, 6, 7, 8)
        val v1 = testDescriptor(version = "1.0.0", bytes = v1Bytes)
        val v2 = testDescriptor(version = "2.0.0", bytes = v2Bytes)
        val device = testDevice()
        val store = InMemoryArtifactStore()
        val registry = registryWith(v1, v2, store = store)
        assertIs<InstallResult.Installed>(registry.install(v1.id, v1.version, device, true, CountingSource(mapOf("model.onnx" to v1Bytes))))
        assertIs<InstallResult.Installed>(registry.install(v2.id, v2.version, device, true, CountingSource(mapOf("model.onnx" to v2Bytes))))
        store.tamperInstalled(v2.id, "2.0.0", "model.onnx") { it.copyOf().also { b -> b[0] = 77 } }
        store.tamperInstalled(v2.id, "1.0.0", "model.onnx") { it.copyOf().also { b -> b[0] = 77 } }
        val corrupted = assertIs<ResolveResult.Corrupted>(registry.resolve(v2.id))
        assertEquals("2.0.0", corrupted.version)
        assertEquals(ArtifactFailure.SHA256_MISMATCH, corrupted.failure)
        assertEquals("2.0.0", registry.activeVersion(v2.id))
    }

    @Test
    fun missingInstalledPluginIsDetectedViaReceipt() = runSuspend {
        val modelBytes = byteArrayOf(1, 2, 3, 4)
        val pluginBytes = byteArrayOf(9, 9)
        val descriptor = testDescriptor(
            bytes = modelBytes,
            extraFiles = listOf(
                ModelFile("plugin.so", ArtifactRole.RUNTIME_PLUGIN, pluginBytes.size.toLong(), Sha256.hex(pluginBytes))
            ),
        )
        val device = testDevice()
        val store = InMemoryArtifactStore()
        val registry = registryWith(descriptor, store = store)
        assertIs<InstallResult.Installed>(
            registry.install(descriptor.id, descriptor.version, device, true, CountingSource(mapOf("model.onnx" to modelBytes, "plugin.so" to pluginBytes)))
        )
        store.removeInstalled(descriptor.id, descriptor.version, "plugin.so")
        val invalid = assertIs<VerificationResult.Invalid>(registry.verifyInstalled(descriptor.id, descriptor.version))
        assertEquals(ArtifactFailure.MISSING_FILE, invalid.failure)
        assertEquals("plugin.so", invalid.file)
        val corrupted = assertIs<ResolveResult.Corrupted>(registry.resolve(descriptor.id))
        assertEquals(ArtifactFailure.MISSING_FILE, corrupted.failure)
    }

    @Test
    fun freshRegistryUsesDurableReceiptAndRejectsIncompleteReceiptlessInstall() = runSuspend {
        val modelBytes = byteArrayOf(1, 2, 3, 4)
        val pluginBytes = byteArrayOf(9, 9)
        val descriptor = testDescriptor(
            bytes = modelBytes,
            extraFiles = listOf(
                ModelFile("plugin.so", ArtifactRole.RUNTIME_PLUGIN, pluginBytes.size.toLong(), Sha256.hex(pluginBytes))
            ),
        )
        val device = testDevice()
        val store = InMemoryArtifactStore()
        val first = registryWith(descriptor, store = store)
        assertIs<InstallResult.Installed>(
            first.install(
                descriptor.id, descriptor.version, device, true,
                CountingSource(mapOf("model.onnx" to modelBytes, "plugin.so" to pluginBytes)),
            )
        )
        // A brand-new registry instance sees the durable receipt in the store and verifies the install.
        val fresh = registryWith(descriptor, store = store)
        val valid = assertIs<VerificationResult.Valid>(fresh.verifyInstalled(descriptor.id, descriptor.version))
        assertEquals(2, valid.fileCount)

        // Receipt-less partial install (only model, mandatory plugin missing) must be rejected, not activated.
        val partialStore = InMemoryArtifactStore()
        partialStore.writeStaged(descriptor.id, descriptor.version, "legacy-staging", "model.onnx", modelBytes)
        partialStore.commitStaged(descriptor.id, descriptor.version, "legacy-staging")
        val partialRegistry = registryWith(descriptor, store = partialStore)
        val invalid = assertIs<VerificationResult.Invalid>(partialRegistry.verifyInstalled(descriptor.id, descriptor.version))
        assertEquals(ArtifactFailure.MISSING_FILE, invalid.failure)
        assertEquals("plugin.so", invalid.file)
        val activation = assertIs<ActivationResult.Rejected>(partialRegistry.activate(descriptor.id, descriptor.version))
        assertEquals(ArtifactFailure.MISSING_FILE, activation.failure)
        assertNull(partialRegistry.activeVersion(descriptor.id))

        // Even a receipt that only lists the model does not make an incomplete package valid.
        partialStore.writeReceipt(descriptor.id, descriptor.version, "xmusic-ml-receipt-v1\nmodel.onnx\n")
        val invalidReceipt = assertIs<VerificationResult.Invalid>(
            partialRegistry.verifyInstalled(descriptor.id, descriptor.version),
        )
        assertEquals(ArtifactFailure.MISSING_FILE, invalidReceipt.failure)
        assertTrue(invalidReceipt.message.contains("plugin.so"), invalidReceipt.message)
    }

    @Test
    fun receiptCoverageHandlesArchitectureDimensionsAndRejectsAmbiguity() = runSuspend {
        val modelBytes = byteArrayOf(1, 2, 3, 4)
        val x86Plugin = byteArrayOf(5, 5)
        val armPlugin = byteArrayOf(6, 6)
        val x86 = ModelFile("plugin-x86.so", ArtifactRole.RUNTIME_PLUGIN, x86Plugin.size.toLong(), Sha256.hex(x86Plugin), arch = "x86_64")
        val arm = ModelFile("plugin-arm.so", ArtifactRole.RUNTIME_PLUGIN, armPlugin.size.toLong(), Sha256.hex(armPlugin), arch = "arm64-v8a")
        val descriptor = testDescriptor(bytes = modelBytes, extraFiles = listOf(x86, arm))
        val x86Device = testDevice()
        val store = InMemoryArtifactStore()
        val registry = registryWith(descriptor, store = store)
        assertIs<InstallResult.Installed>(
            registry.install(
                descriptor.id, descriptor.version, x86Device, true,
                CountingSource(mapOf("model.onnx" to modelBytes, x86.name to x86Plugin)),
            )
        )
        // Fresh registry sees the durable receipt: model + the complete x86_64 group is valid.
        val fresh = registryWith(descriptor, store = store)
        assertIs<VerificationResult.Valid>(fresh.verifyInstalled(descriptor.id, descriptor.version))
        assertIs<VerificationResult.Valid>(fresh.verifyInstalled(descriptor.id, descriptor.version, x86Device))

        // Verifying the x86 receipt against an arm64 device is rejected (required arm plugin missing).
        val armDevice = testDevice(id = "arm", arch = "arm64-v8a", os = "android-15")
        val wrongDevice = assertIs<VerificationResult.Invalid>(
            fresh.verifyInstalled(descriptor.id, descriptor.version, armDevice),
        )
        assertEquals(ArtifactFailure.MISSING_FILE, wrongDevice.failure)

        // A legitimate Android device can match both its CPU ABI and its NPU architecture tags.
        val dspPlugin = byteArrayOf(7, 7)
        val armPluginFile = ModelFile("plugin-arm64.so", ArtifactRole.RUNTIME_PLUGIN, armPlugin.size.toLong(), Sha256.hex(armPlugin), arch = "arm64-v8a")
        val htpPluginFile = ModelFile("plugin-htp73.so", ArtifactRole.RUNTIME_PLUGIN, dspPlugin.size.toLong(), Sha256.hex(dspPlugin), arch = "73")
        val multiTag = testDescriptor(id = "multi-tag", bytes = modelBytes, extraFiles = listOf(armPluginFile, htpPluginFile))
        val androidDevice = testDevice(id = "and", arch = "arm64-v8a", os = "android-15", npuArch = "73")
        val androidStore = InMemoryArtifactStore()
        val androidRegistry = registryWith(multiTag, store = androidStore)
        assertIs<InstallResult.Installed>(
            androidRegistry.install(
                multiTag.id, multiTag.version, androidDevice, true,
                CountingSource(mapOf("model.onnx" to modelBytes, armPluginFile.name to armPlugin, htpPluginFile.name to dspPlugin)),
            )
        )
        val androidFresh = registryWith(multiTag, store = androidStore)
        assertIs<VerificationResult.Valid>(androidFresh.verifyInstalled(multiTag.id, multiTag.version))
        assertIs<VerificationResult.Valid>(androidFresh.verifyInstalled(multiTag.id, multiTag.version, androidDevice))

        // Receiptless install with both complete architecture groups is ambiguous and rejected.
        val mixedStore = InMemoryArtifactStore()
        mixedStore.writeStaged(descriptor.id, descriptor.version, "m", "model.onnx", modelBytes)
        mixedStore.writeStaged(descriptor.id, descriptor.version, "m", x86.name, x86Plugin)
        mixedStore.writeStaged(descriptor.id, descriptor.version, "m", arm.name, armPlugin)
        mixedStore.commitStaged(descriptor.id, descriptor.version, "m")
        val mixedRegistry = registryWith(descriptor, store = mixedStore)
        val mixed = assertIs<VerificationResult.Invalid>(
            mixedRegistry.verifyInstalled(descriptor.id, descriptor.version),
        )
        assertEquals(ArtifactFailure.MISSING_FILE, mixed.failure)
        assertTrue(mixed.message.contains("mix architectures"), mixed.message)

        // A receipt with only the arch-neutral model selects no architecture group.
        val noneStore = InMemoryArtifactStore()
        noneStore.writeStaged(descriptor.id, descriptor.version, "m", "model.onnx", modelBytes)
        noneStore.commitStaged(descriptor.id, descriptor.version, "m")
        val noneRegistry = registryWith(descriptor, store = noneStore)
        val none = assertIs<VerificationResult.Invalid>(
            noneRegistry.verifyInstalled(descriptor.id, descriptor.version),
        )
        assertEquals(ArtifactFailure.MISSING_FILE, none.failure)
        assertTrue(none.message.contains("architecture-specific"), none.message)

        // Malformed receipt with duplicate archive dimension lines is rejected.
        val malformedStore = InMemoryArtifactStore()
        malformedStore.writeStaged(descriptor.id, descriptor.version, "m", "model.onnx", modelBytes)
        malformedStore.commitStaged(descriptor.id, descriptor.version, "m")
        malformedStore.writeReceipt(
            descriptor.id, descriptor.version,
            "xmusic-ml-receipt-v2\narch=x86_64\narch=arm64-v8a\nnpu=\nsoc=\nfile=model.onnx\n",
        )
        assertIs<VerificationResult.Invalid>(
            registryWith(descriptor, store = malformedStore).verifyInstalled(descriptor.id, descriptor.version),
        )
    }

    private class GatedCommitStore : ArtifactStore {
        val memory = InMemoryArtifactStore()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var aborts = 0
        override suspend fun writeStaged(modelId: String, version: String, stagingId: String, name: String, bytes: ByteArray) =
            memory.writeStaged(modelId, version, stagingId, name, bytes)
        override suspend fun commitStaged(modelId: String, version: String, stagingId: String) =
            memory.commitStaged(modelId, version, stagingId)
        override suspend fun abortStaged(modelId: String, version: String, stagingId: String) {
            aborts++
            memory.abortStaged(modelId, version, stagingId)
        }
        override suspend fun listInstalled(modelId: String, version: String) = memory.listInstalled(modelId, version)
        override suspend fun readInstalled(modelId: String, version: String, name: String) = memory.readInstalled(modelId, version, name)
        override suspend fun deleteInstalled(modelId: String, version: String) = memory.deleteInstalled(modelId, version)
        override suspend fun writeReceipt(modelId: String, version: String, receipt: String) = memory.writeReceipt(modelId, version, receipt)
        override suspend fun readReceipt(modelId: String, version: String) = memory.readReceipt(modelId, version)
        override suspend fun commitStagedWithReceipt(modelId: String, version: String, stagingId: String, receipt: String) {
            if (!entered.isCompleted) {
                entered.complete(Unit)
                release.await()
            }
            memory.commitStagedWithReceipt(modelId, version, stagingId, receipt)
        }
    }

    @Test
    fun cancelledInstallWaitingForLifecycleMutexAbortsStagingWithoutTouchingCommittedInstall() = runSuspend {
        val bytes = byteArrayOf(1, 2, 3, 4)
        val descriptor = testDescriptor(bytes = bytes)
        val device = testDevice()
        val store = GatedCommitStore()
        val registry = registryWith(descriptor, store = store)
        val first = launch {
            registry.install(descriptor.id, descriptor.version, device, true, CountingSource(mapOf("model.onnx" to bytes)))
        }
        store.entered.await()
        val second = launch {
            registry.install(descriptor.id, descriptor.version, device, true, CountingSource(mapOf("model.onnx" to bytes)))
        }
        // Give the second install time to stage its files and block on lifecycleMutex.
        kotlinx.coroutines.delay(80)
        second.cancelAndJoin()
        assertTrue(second.isCancelled)
        assertTrue(store.aborts >= 1, "cancelled waiting install must abort its staging")
        store.release.complete(Unit)
        first.join()
        assertEquals(0, store.memory.stagedFileCount(), "no staging namespaces may remain after both installs")
        val fresh = registryWith(descriptor, store = store.memory)
        assertIs<VerificationResult.Valid>(fresh.verifyInstalled(descriptor.id, descriptor.version, device))
    }
}
