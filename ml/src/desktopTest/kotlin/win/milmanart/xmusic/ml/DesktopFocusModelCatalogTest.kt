package win.milmanart.xmusic.ml

import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopFocusModelCatalogTest {

    private val modelBytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)

    private fun focusDescriptor(
        id: String = "focus-mdx",
        version: String = "1.0.0",
        metadata: Map<String, String> = mapOf("modelSchema" to "mdx-v1"),
        audio: AudioSpec? = AudioSpec.Mdx48k,
        constraints: RuntimeConstraints = RuntimeConstraints(),
        precision: Precision = Precision.FP32,
        task: ModelTask = ModelTask.VOCAL_SEPARATION,
        bytes: ByteArray? = null,
    ): ModelDescriptor = testDescriptor(
        id = id,
        version = version,
        bytes = bytes ?: modelBytes,
        metadata = metadata,
        audio = audio,
        constraints = constraints,
        precision = precision,
        task = task,
    )

    private fun tempRoot(): Path = Files.createTempDirectory("xmusic-catalog-test-")

    private fun deleteTree(root: Path) {
        runCatching {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { p -> runCatching { Files.deleteIfExists(p) } }
            }
        }
    }

    private fun cpuDevice(): ComputeDevice = testDevice(
        id = "test:cpu:0",
        accelerator = Accelerator.CPU,
        backend = Backend.ORT_CPU,
        precisions = setOf(Precision.FP32),
        formats = setOf(ModelFormat.ONNX),
    )

    private fun pack(
        manifest: ModelManifest,
        packId: String = "focus-pack",
        packVersion: String = "1.0.0",
        enabled: Boolean = true,
    ): FocusModelPack = FocusModelPack(packId, packVersion, manifest, enabled = enabled)

    @Test
    fun inventoryDiscoveryConsentAndNoImplicitDownload(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val descriptor = focusDescriptor()
            val catalog = DesktopFocusModelCatalog(
                packs = listOf(pack(ModelManifest(models = listOf(descriptor)))),
                storeRoot = root,
            )
            assertTrue(catalog.structuralErrors().isEmpty())
            assertEquals(1, catalog.packViews().size)
            assertEquals(1, catalog.packViews()[0].trustedModelCount)

            val inventory = catalog.inventory(cpuDevice())
            assertEquals("test:cpu:0", inventory.deviceId)
            assertEquals(1, inventory.models.size)
            val view = inventory.models[0]
            assertEquals(FocusModelState.NEEDS_CONSENT, view.state)
            assertFalse(view.installed)
            assertTrue(view.compatible)
            assertTrue(view.compatibilityIssues.isEmpty())
            assertEquals(FocusModelRemediation.REQUEST_CONSENT, view.remediation)
            assertEquals(ReasonCode.CONSENT_REQUIRED, view.reasonCode)
            assertEquals("Download 8 B (focus-mdx 1.0.0)", view.consent?.summary)
            assertEquals(8L, view.consent?.requiredBytes)
            assertEquals(1, view.consent?.fileCount)
            assertFalse(inventory.activeUsable)
            assertNull(inventory.activeModelId)

            // Path-free views must never leak the managed store root.
            assertPathFree(view, root)
            assertPathFreePacks(inventory.packs, root)
            assertPathFreeErrors(catalog.structuralErrors(), root)

            val needsConsent = assertIs<FeatureState.NeedsConsent>(
                catalog.capabilityStates(cpuDevice()).getValue(FeatureKey.FOCUS_LOCAL),
            )
            assertTrue(needsConsent.summary.contains("focus-mdx"))
            assertFalse(catalog.capabilityStates(cpuDevice()).getValue(FeatureKey.FOCUS_GPU).isReady)
            val npu = assertIs<FeatureState.Unavailable>(
                catalog.capabilityStates(cpuDevice()).getValue(FeatureKey.FOCUS_NPU),
            )
            assertEquals(ReasonCode.PLATFORM_UNSUPPORTED, npu.reasonCode)

            // consent = false returns NeedsConsent before touching the source/store.
            val source = CountingSource(mapOf("model.onnx" to modelBytes))
            val declined = catalog.install(descriptor.id, descriptor.version, cpuDevice(), consent = false, source = source)
            assertIs<FocusModelInstallOutcome.NeedsConsent>(declined)
            assertEquals(0, source.openCalls)
            assertFalse(Files.exists(root.resolve("installed/focus-mdx/1.0.0")))

            // consent = true without an approved source must not download implicitly.
            val noSource = catalog.install(descriptor.id, descriptor.version, cpuDevice(), consent = true, source = null)
            val rejected = assertIs<FocusModelInstallOutcome.Rejected>(noSource)
            assertEquals(FocusModelRemediation.INSTALL_FROM_APPROVED_SOURCE, rejected.remediation)
            assertTrue(rejected.message.contains("nothing was downloaded"))
            assertFalse(Files.exists(root.resolve("installed/focus-mdx/1.0.0")))

            // Explicit consent + source installs and activates.
            val installed = catalog.install(descriptor.id, descriptor.version, cpuDevice(), consent = true, source = source)
            val installedOk = assertIs<FocusModelInstallOutcome.Installed>(installed)
            assertEquals("focus-mdx", installedOk.model.modelId)
            assertEquals(1, source.openCalls)

            val afterInstall = catalog.inventory(cpuDevice())
            val active = afterInstall.models[0]
            assertEquals(FocusModelState.ACTIVE, active.state)
            assertEquals(FocusModelVerification.VERIFIED, active.verification)
            assertTrue(active.installed && active.active)
            assertTrue(afterInstall.activeUsable)
            assertEquals("focus-mdx", afterInstall.activeModelId)
            assertEquals("1.0.0", afterInstall.activeVersion)
            assertPathFree(active, root)

            // Installing/verifying a model still never publishes Ready (runtime proof is required).
            val states = catalog.capabilityStates(cpuDevice())
            val local = assertIs<FeatureState.Unavailable>(states.getValue(FeatureKey.FOCUS_LOCAL))
            assertEquals(ReasonCode.BENCHMARK_PENDING, local.reasonCode)
            for (state in states.values) assertFalse(state.isReady)
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun versionsActivationRollbackCorruptionAndResolveFallback(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val v1 = focusDescriptor(version = "1.0.0", bytes = byteArrayOf(1, 2, 3))
            val v2 = focusDescriptor(version = "2.0.0", bytes = byteArrayOf(4, 5, 6, 7))
            val manifest = ModelManifest(models = listOf(v1, v2))
            val catalog = DesktopFocusModelCatalog(listOf(pack(manifest)), root)
            val device = cpuDevice()
            val source = CountingSource(mapOf("model.onnx" to byteArrayOf(1, 2, 3)))

            assertIs<FocusModelInstallOutcome.Installed>(
                catalog.install("focus-mdx", "1.0.0", device, true, source),
            )
            assertIs<FocusModelInstallOutcome.Installed>(
                catalog.install(
                    "focus-mdx", "2.0.0", device, true,
                    CountingSource(mapOf("model.onnx" to byteArrayOf(4, 5, 6, 7))),
                ),
            )
            var inventory = catalog.inventory(device)
            assertEquals(setOf("1.0.0", "2.0.0"), inventory.models.map { it.version }.toSet())
            val active2 = inventory.models.first { it.version == "2.0.0" }
            assertEquals(FocusModelState.ACTIVE, active2.state)
            val previous1 = inventory.models.first { it.version == "1.0.0" }
            assertEquals(FocusModelState.PREVIOUS, previous1.state)
            assertTrue(previous1.previous)
            assertTrue(previous1.rollbackAvailable.not())

            // Rollback switches to v1 and remembers v2 as the rollback target.
            val rolled = catalog.rollback("focus-mdx")
            val activated = assertIs<ActivationResult.Activated>(rolled)
            assertEquals("1.0.0", activated.model.version)
            inventory = catalog.inventory(device)
            assertEquals("1.0.0", inventory.activeVersion)
            assertEquals(FocusModelState.ACTIVE, inventory.models.first { it.version == "1.0.0" }.state)
            assertEquals(FocusModelState.PREVIOUS, inventory.models.first { it.version == "2.0.0" }.state)
            val res = assertIs<FocusModelResolveOutcome.Ready>(catalog.resolve("focus-mdx"))
            assertEquals("1.0.0", res.model.version)

            // Corrupt the active version: inventory and capabilities report honest corruption
            // with rollback remediation; resolve falls back to the verified previous version.
            val activeFile = root.resolve("installed/focus-mdx/1.0.0/model.onnx")
            Files.write(activeFile, byteArrayOf(9, 9, 9))
            inventory = catalog.inventory(device)
            val corrupted = inventory.models.first { it.version == "1.0.0" }
            assertEquals(FocusModelState.CORRUPTED, corrupted.state)
            assertEquals(FocusModelVerification.INVALID, corrupted.verification)
            assertEquals(ArtifactFailure.SHA256_MISMATCH, corrupted.failure)
            assertEquals(FocusModelRemediation.ROLLBACK_VERSION, corrupted.remediation)
            assertTrue(corrupted.rollbackAvailable)
            assertTrue(corrupted.message.contains("rollback"))
            assertPathFree(corrupted, root)
            assertFalse(inventory.activeUsable)
            val corruptState = assertIs<FeatureState.Unavailable>(
                catalog.capabilityStates(device).getValue(FeatureKey.FOCUS_LOCAL),
            )
            assertEquals(ReasonCode.ARTIFACT_CORRUPT, corruptState.reasonCode)

            val fellBack = assertIs<FocusModelResolveOutcome.FellBack>(catalog.resolve("focus-mdx"))
            assertEquals("2.0.0", fellBack.model.version)
            assertEquals("1.0.0", fellBack.corruptedVersion)
            assertEquals(ArtifactFailure.SHA256_MISMATCH, fellBack.failure)
            inventory = catalog.inventory(device)
            assertEquals("2.0.0", inventory.activeVersion)
            assertTrue(inventory.activeUsable)

            // Fresh catalog over the same store discovers installed versions but needs explicit
            // activation selection (no persisted active marker in FileArtifactStore).
            val fresh = DesktopFocusModelCatalog(listOf(pack(manifest)), root)
            val discovered = fresh.inventory(device)
            assertNull(discovered.activeVersion)
            assertTrue(discovered.models.any { it.version == "2.0.0" && it.installed })
            val restored = fresh.restoreActiveSelection("focus-mdx", device)
            val restoredOk = assertIs<ActivationResult.Activated>(restored)
            assertEquals("2.0.0", restoredOk.model.version)
            assertEquals("2.0.0", fresh.inventory(device).activeVersion)
            assertIs<FocusModelResolveOutcome.NotInstalled>(fresh.resolve("missing-model"))
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun schemaTaskAudioAbiPrecisionAndPackValidation(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val cpu = cpuDevice()
            val badSchema = focusDescriptor(
                id = "focus-badschema",
                metadata = mapOf("modelSchema" to "mdx-v9"),
            )
            val badTask = focusDescriptor(id = "focus-badtask", task = ModelTask.AUDIO_MOOD)
            val badAudio = focusDescriptor(
                id = "focus-badaudio",
                audio = AudioSpec(
                    sampleRate = 44_100,
                    channels = 2,
                    windowFrames = 1024,
                    stepFrames = 512,
                    trimStartFrames = 16,
                    trimEndFrames = 16,
                ),
            )
            val badAbi = focusDescriptor(
                id = "focus-badabi",
                constraints = RuntimeConstraints(abis = setOf("arm64")),
            )
            val badPrecision = focusDescriptor(
                id = "focus-badprecision",
                precision = Precision.FP16,
            )
            val good = focusDescriptor(id = "focus-good")
            val manifest = ModelManifest(models = listOf(badSchema, badTask, badAudio, badAbi, badPrecision, good))
            val catalog = DesktopFocusModelCatalog(listOf(pack(manifest)), root)
            val inventory = catalog.inventory(cpu)
            fun view(id: String) = inventory.models.first { it.modelId == id }

            assertEquals(FocusModelState.UNSUPPORTED_SCHEMA, view("focus-badschema").state)
            assertEquals(FocusModelState.UNSUPPORTED_SCHEMA, view("focus-badtask").state)
            assertEquals(FocusModelState.UNSUPPORTED_SCHEMA, view("focus-badaudio").state)
            assertEquals(FocusModelState.NEEDS_CONSENT, view("focus-good").state)
            val abiView = view("focus-badabi")
            assertEquals(FocusModelState.INCOMPATIBLE, abiView.state)
            assertEquals(ArtifactFailure.UNSUPPORTED_ABI, abiView.failure)
            assertEquals(ReasonCode.ABI_INCOMPATIBLE, abiView.reasonCode)
            assertEquals(FocusModelRemediation.UPDATE_APP_OR_RUNTIME, abiView.remediation)
            val precisionView = view("focus-badprecision")
            assertEquals(FocusModelState.INCOMPATIBLE, precisionView.state)
            assertEquals(ArtifactFailure.UNSUPPORTED_PRECISION, precisionView.failure)
            assertEquals(ReasonCode.ABI_INCOMPATIBLE, precisionView.reasonCode)
            assertTrue(precisionView.compatibilityIssues.isNotEmpty())
            assertFalse(abiView.compatible)

            // Unsupported schema/audio/task descriptors are rejected before any consent/download.
            val source = CountingSource(mapOf("model.onnx" to modelBytes))
            val rejectedSchema = assertIs<FocusModelInstallOutcome.Rejected>(
                catalog.install("focus-badschema", "1.0.0", cpu, true, source),
            )
            assertEquals(ArtifactFailure.UNSUPPORTED_FORMAT, rejectedSchema.failure)
            val rejectedAudio = assertIs<FocusModelInstallOutcome.Rejected>(
                catalog.install("focus-badaudio", "1.0.0", cpu, true, source),
            )
            assertEquals(ArtifactFailure.UNSUPPORTED_FORMAT, rejectedAudio.failure)
            assertEquals(0, source.openCalls)
            val rejectedTask = assertIs<FocusModelInstallOutcome.Rejected>(
                catalog.install("focus-badtask", "1.0.0", cpu, true, source),
            )
            assertEquals(ArtifactFailure.UNSUPPORTED_FORMAT, rejectedTask.failure)

            // Disabled pack and duplicate descriptors are never offered as installable.
            val disabled = DesktopFocusModelCatalog(
                listOf(pack(ModelManifest(models = listOf(good)), packId = "disabled-pack", enabled = false)),
                root,
            )
            val disabledView = disabled.inventory(cpu).models.first()
            assertFalse(disabledView.compatible)
            assertFalse(disabled.packViews()[0].enabled)
            assertEquals(FocusModelState.INCOMPATIBLE, disabledView.state)

            val duplicate = DesktopFocusModelCatalog(
                listOf(
                    pack(ModelManifest(models = listOf(good)), packId = "pack-a"),
                    pack(ModelManifest(models = listOf(good)), packId = "pack-b"),
                ),
                root,
            )
            val errors = duplicate.structuralErrors()
            assertTrue(errors.any { it.contains("duplicate model focus-good@1.0.0") })
            val duplicateViews = duplicate.inventory(cpu).models
            assertEquals(2, duplicateViews.size)
            assertTrue(duplicateViews.all { it.state == FocusModelState.UNTRUSTED })
            assertTrue(duplicateViews.all { it.failure == ArtifactFailure.UNTRUSTED_DESCRIPTOR })
            val dupInstall = assertIs<FocusModelInstallOutcome.Rejected>(
                duplicate.install("focus-good", "1.0.0", cpu, true, source),
            )
            assertEquals(ArtifactFailure.UNTRUSTED_DESCRIPTOR, dupInstall.failure)
            assertIs<FocusModelResolveOutcome.NotInstalled>(duplicate.resolve("focus-good"))
        } finally {
            deleteTree(root)
        }
    }

    @Test
    fun installFailureIsPathFreeAndRepairable(): Unit = runBlocking {
        val root = tempRoot()
        try {
            val descriptor = focusDescriptor()
            val catalog = DesktopFocusModelCatalog(
                packs = listOf(pack(ModelManifest(models = listOf(descriptor)))),
                storeRoot = root,
            )
            val device = cpuDevice()
            val source = MapArtifactSource(emptyMap())
            val failed = assertIs<FocusModelInstallOutcome.Rejected>(
                catalog.install(descriptor.id, descriptor.version, device, true, source),
            )
            assertEquals(ArtifactFailure.IO_ERROR, failed.failure)
            assertEquals(FocusModelRemediation.REPAIR_ARTIFACT, failed.remediation)
            assertFalse(failed.message.contains(root.toString()))
            assertFalse(failed.message.contains("${root}"))
            assertFalse(catalog.inventory(device).models.first().installed)
        } finally {
            deleteTree(root)
        }
    }

    private fun assertPathFree(view: FocusModelView, root: Path) {
        val rootText = root.toAbsolutePath().normalize().toString()
        val strings = listOf(
            view.packId, view.packVersion, view.modelId, view.version, view.sha256, view.schema,
            view.audioGrid.orEmpty(), view.message, view.failure?.name.orEmpty(), view.remediation.code,
            view.consent?.summary.orEmpty(),
        )
        for (s in strings) {
            assertFalse(s.contains(rootText), "view leaked root path: $s")
            assertFalse(s.contains("artifact://"), "view leaked locator: $s")
        }
        for (issue in view.compatibilityIssues) assertFalse(issue.contains(rootText))
    }

    private fun assertPathFreePacks(packs: List<FocusPackView>, root: Path) {
        val rootText = root.toAbsolutePath().normalize().toString()
        for (p in packs) {
            assertFalse(p.packId.contains(rootText))
            assertFalse(p.packVersion.contains(rootText))
            assertFalse(p.structuralErrors.any { it.contains(rootText) })
        }
    }

    private fun assertPathFreeErrors(errors: List<String>, root: Path) {
        val rootText = root.toAbsolutePath().normalize().toString()
        assertFalse(errors.any { it.contains(rootText) })
    }
}
