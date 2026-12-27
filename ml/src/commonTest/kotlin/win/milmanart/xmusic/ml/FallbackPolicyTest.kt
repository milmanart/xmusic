package win.milmanart.xmusic.ml

import win.milmanart.xmusic.capability.CapabilityRegistry
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FallbackPolicyTest {

    private fun cpuDevice(id: String = "dev-cpu", memoryLimitBytes: Long? = 2L * 1024 * 1024 * 1024): ComputeDevice =
        testDevice(id = id, accelerator = Accelerator.CPU, backend = Backend.ORT_XNNPACK, memoryLimitBytes = memoryLimitBytes)

    private fun npuDevice(id: String = "dev-npu"): ComputeDevice =
        testDevice(id = id, accelerator = Accelerator.NPU, backend = Backend.ORT_QNN_HTP)

    private fun gpuDevice(id: String = "dev-gpu"): ComputeDevice =
        testDevice(id = id, accelerator = Accelerator.GPU, backend = Backend.ORT_DML)

    private fun verifiedPlacement(device: ComputeDevice, strict: Boolean = false): PlacementReport {
        val requested = RequestedPlacement(device.id, device.accelerator, device.backend, device.backend.provider, strict)
        return when (device.accelerator) {
            Accelerator.CPU -> PlacementReport.assess(
                requested,
                ActualPlacement(listOf(ProviderAssignment(device.backend.provider, Accelerator.CPU, nodeCount = 8, nodeFraction = 1.0))),
                listOf(PlacementEvidence(PlacementEvidenceKind.LOAD_SUCCEEDED, "loaded")),
            )
            Accelerator.NPU, Accelerator.GPU -> PlacementReport.assess(
                requested,
                ActualPlacement(listOf(ProviderAssignment(device.backend.provider, device.accelerator, nodeCount = 8, nodeFraction = 1.0))),
                listOf(PlacementEvidence(PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT, "profiler node assignment")),
            )
        }
    }

    private fun mixedNpuPlacement(device: ComputeDevice): PlacementReport {
        val requested = RequestedPlacement(device.id, Accelerator.NPU, Backend.ORT_QNN_HTP, Backend.ORT_QNN_HTP.provider, strict = false)
        return PlacementReport.assess(
            requested,
            ActualPlacement(
                listOf(
                    ProviderAssignment("QnnExecutionProvider", Accelerator.NPU, nodeCount = 6, nodeFraction = 0.6),
                    ProviderAssignment("CPUExecutionProvider", Accelerator.CPU, nodeCount = 4, nodeFraction = 0.4),
                )
            ),
            listOf(PlacementEvidence(PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT, "ORT profile: partial CPU fallback")),
        )
    }

    private fun weakNpuPlacement(device: ComputeDevice, strict: Boolean = false): PlacementReport {
        val requested = RequestedPlacement(device.id, Accelerator.NPU, Backend.ORT_QNN_HTP, Backend.ORT_QNN_HTP.provider, strict)
        return PlacementReport.assess(
            requested,
            ActualPlacement(),
            listOf(
                PlacementEvidence(PlacementEvidenceKind.PROVIDER_AVAILABLE, "QNN EP available"),
                PlacementEvidence(PlacementEvidenceKind.SOC_DETECTED, "Snapdragon"),
                PlacementEvidence(PlacementEvidenceKind.LOAD_SUCCEEDED, "loaded"),
            ),
        )
    }

    private fun failedPlacement(device: ComputeDevice, strict: Boolean = false): PlacementReport {
        val requested = RequestedPlacement(device.id, device.accelerator, device.backend, device.backend.provider, strict)
        return PlacementReport.failed(requested, PlacementReasons.FAILED_CPU_FALLBACK, "placement failed: CPU fallback")
    }

    private fun candidate(
        device: ComputeDevice,
        descriptor: ModelDescriptor = testDescriptor(),
        mode: ExecutionMode = ExecutionMode.HYBRID,
        quality: Double = 1.0,
        rtf: Double? = 0.5,
        placement: PlacementReport? = null,
        consent: ConsentDecision = ConsentDecision.GRANTED,
        memory: Long? = null,
        cpuFallback: Boolean = false,
        label: String = device.accelerator.name.lowercase(),
        benchmark: BenchmarkResult? = null,
    ): ModelCandidate = ModelCandidate(
        descriptor = descriptor,
        device = device,
        mode = mode,
        qualityScore = quality,
        benchmark = benchmark ?: rtf?.let { sampleBenchmark(it, deviceId = device.id, backend = device.backend) },
        placement = placement,
        consent = consent,
        estimatedMemoryBytes = memory,
        isCpuFallback = cpuFallback,
        label = label,
    )

    @Test
    fun strictVerifiedNpuIsSelectedFirst() {
        val npu = npuDevice()
        val gpu = gpuDevice()
        val cpu = cpuDevice()
        val strict = candidate(
            npu, mode = ExecutionMode.STRICT_ACCELERATOR, placement = verifiedPlacement(npu, strict = true), label = "strict-npu"
        )
        val hybrid = candidate(npu, mode = ExecutionMode.HYBRID, placement = mixedNpuPlacement(npu), label = "hybrid-npu")
        val cpuCand = candidate(cpu, label = "cpu")
        val decision = FallbackPolicy().select(listOf(strict, hybrid, cpuCand))
        val selected = assertIs<FallbackDecision.Selected>(decision)
        assertEquals("strict-npu", selected.selection.candidate.label)
        assertEquals(PlacementStatus.Verified, selected.selection.placementStatus)
        assertFalse(selected.selection.slowMode)
        assertTrue(selected.selection.fallbackChain.isEmpty())
        assertTrue(selected.selection.verdict!!.withinBudget)

        // Strict evidence (no CPU fallback) is sufficient for strict NPU, even without profiler assignments.
        val strictEvidencePlacement = PlacementReport.assess(
            RequestedPlacement(npu.id, Accelerator.NPU, Backend.ORT_QNN_HTP, Backend.ORT_QNN_HTP.provider, strict = true),
            ActualPlacement(),
            listOf(PlacementEvidence(PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK, "strict run completed")),
        )
        assertEquals(PlacementStatus.Verified, strictEvidencePlacement.status)
        val strictByEvidence = candidate(
            npu, mode = ExecutionMode.STRICT_ACCELERATOR, placement = strictEvidencePlacement, label = "strict-evidence"
        )
        val selectedEvidence = assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(strictByEvidence)))
        assertEquals("strict-evidence", selectedEvidence.selection.candidate.label)
        assertEquals(PlacementStatus.Verified, selectedEvidence.selection.placementStatus)

        // A hybrid candidate must not be treated as verified by strict evidence alone.
        val hybridStrictEvidencePlacement = PlacementReport.assess(
            RequestedPlacement(npu.id, Accelerator.NPU, Backend.ORT_QNN_HTP, Backend.ORT_QNN_HTP.provider, strict = false),
            ActualPlacement(),
            listOf(PlacementEvidence(PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK, "strict run completed")),
        )
        assertEquals(PlacementStatus.Unknown, hybridStrictEvidencePlacement.status)
        val hybridWithStrictEvidence = candidate(npu, mode = ExecutionMode.HYBRID, placement = hybridStrictEvidencePlacement)
        val rejectedHybrid = assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(hybridWithStrictEvidence)))
        assertEquals(RejectionReasons.PLACEMENT_NOT_VERIFIED, rejectedHybrid.reasonCode)

        // GPU also requires strong evidence; verified GPU placement is selectable.
        val gpuVerified = candidate(
            gpu, mode = ExecutionMode.HYBRID, placement = verifiedPlacement(gpu, strict = false), label = "gpu-dml"
        )
        val selectedGpu = assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(gpuVerified)))
        assertEquals("gpu-dml", selectedGpu.selection.candidate.label)
        assertEquals(PlacementStatus.Verified, selectedGpu.selection.placementStatus)
    }

    @Test
    fun strictFailsThenHybridMixedIsSelected() {
        val npu = npuDevice()
        val cpu = cpuDevice()
        val strict = candidate(
            npu,
            mode = ExecutionMode.STRICT_ACCELERATOR,
            placement = failedPlacement(npu, strict = true),
            label = "strict-npu",
        )
        val hybrid = candidate(npu, mode = ExecutionMode.HYBRID, placement = mixedNpuPlacement(npu), label = "hybrid-npu")
        val cpuCand = candidate(cpu, label = "cpu")
        val selected = assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(strict, hybrid, cpuCand)))
        assertEquals("hybrid-npu", selected.selection.candidate.label)
        assertEquals(PlacementStatus.Mixed, selected.selection.placementStatus)
        assertEquals(1, selected.selection.fallbackChain.size)
        assertEquals(RejectionReasons.PLACEMENT_FAILED, selected.selection.fallbackChain.single().reasonCode)
        assertFalse(selected.selection.placement.isVerified)
    }

    @Test
    fun strictToMixedToCpuCascade() {
        val npu = npuDevice()
        val cpu = cpuDevice()
        val strictFailed = candidate(
            npu,
            mode = ExecutionMode.STRICT_ACCELERATOR,
            placement = failedPlacement(npu, strict = true),
            label = "strict-npu",
        )
        val hybridSlow = candidate(
            npu,
            mode = ExecutionMode.HYBRID,
            placement = mixedNpuPlacement(npu),
            rtf = 1.2,
            label = "hybrid-npu-slow",
        )
        val cpuOk = candidate(cpu, label = "cpu-fallback", rtf = 0.5)
        val selected = assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(strictFailed, hybridSlow, cpuOk)))
        assertEquals("cpu-fallback", selected.selection.candidate.label)
        assertEquals(PlacementStatus.Verified, selected.selection.placementStatus)
        assertEquals(
            listOf(RejectionReasons.PLACEMENT_FAILED, RejectionReasons.TOO_SLOW),
            selected.selection.fallbackChain.map { it.reasonCode },
        )
        assertFalse(selected.selection.placement.requested.strict)
    }

    @Test
    fun npuWithoutStrongEvidenceIsRejectedAsUnverified() {
        val npu = npuDevice()
        val cpu = cpuDevice()
        val falseNpu = candidate(npu, placement = weakNpuPlacement(npu), label = "npu-weak")
        val cpuOk = candidate(cpu, label = "cpu")
        val selected = assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(falseNpu, cpuOk)))
        assertEquals("cpu", selected.selection.candidate.label)
        assertEquals(RejectionReasons.PLACEMENT_NOT_VERIFIED, selected.selection.fallbackChain.single().reasonCode)
        assertFalse(selected.selection.placement.requested.accelerator == Accelerator.NPU)

        val onlyNpu = assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(falseNpu)))
        assertEquals(RejectionReasons.PLACEMENT_NOT_VERIFIED, onlyNpu.reasonCode)

        // Even a self-reported NPU assignment without profiler/strict evidence is not selectable.
        val selfReported = PlacementReport.assess(
            RequestedPlacement(npu.id, Accelerator.NPU, Backend.ORT_QNN_HTP, strict = false),
            ActualPlacement(listOf(ProviderAssignment("QnnExecutionProvider", Accelerator.NPU, nodeCount = 12))),
            emptyList(),
        )
        assertEquals(PlacementStatus.Unknown, selfReported.status)
        val selfReportedCand = candidate(npu, placement = selfReported, label = "npu-self-report")
        assertEquals(
            RejectionReasons.PLACEMENT_NOT_VERIFIED,
            assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(selfReportedCand))).reasonCode,
        )
    }

    @Test
    fun slowModesAreRejectedOrExplicitlyFlagged() {
        val cpu = cpuDevice()
        val slow = candidate(cpu, rtf = 1.2, label = "slow-cpu")
        val rejected = assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(slow)))
        assertEquals(RejectionReasons.TOO_SLOW, rejected.reasonCode)
        assertTrue(rejected.rejections.single().message.contains("rtf="))

        val allowSlow = FallbackPolicy(FallbackPolicyConfig(allowSlowMode = true))
        val selected = assertIs<FallbackDecision.Selected>(allowSlow.select(listOf(slow)))
        assertTrue(selected.selection.slowMode)
        assertTrue(selected.selection.verdict!!.slowMode)
        assertEquals(1.2, selected.selection.realtimeFactor!!, 1e-3)

        // Errors dominate speed: never selected even with allowSlowMode.
        val errored = candidate(cpu, rtf = 0.5, benchmark = sampleBenchmark(0.5, errors = listOf("session crashed")))
        assertEquals(
            RejectionReasons.BENCHMARK_ERRORS,
            assertIs<FallbackDecision.Unavailable>(allowSlow.select(listOf(errored))).reasonCode,
        )

        // Missing benchmark rejected unless policy explicitly allows unbenchmarked candidates.
        val unbenchmarked = candidate(cpu, rtf = null, placement = verifiedPlacement(cpu), label = "unbenchmarked")
        assertEquals(
            RejectionReasons.BENCHMARK_MISSING,
            assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(unbenchmarked))).reasonCode,
        )
        val allowUnbenchmarked = FallbackPolicy(FallbackPolicyConfig(allowUnbenchmarkedCandidates = true))
        val selectedUnbenchmarked = assertIs<FallbackDecision.Selected>(allowUnbenchmarked.select(listOf(unbenchmarked)))
        assertNull(selectedUnbenchmarked.selection.verdict)
        assertFalse(selectedUnbenchmarked.selection.slowMode)
    }

    @Test
    fun batteryAndThermalPolicyGates() {
        val cpu = cpuDevice()
        val fastCpu = candidate(cpu, rtf = 0.4, label = "cpu-fast")
        assertEquals(
            "cpu-fast",
            assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(fastCpu))).selection.candidate.label,
        )
        // Battery: CPU fallback disallowed by default.
        val battery = DeviceConditions(powerSource = PowerSource.BATTERY)
        assertEquals(
            RejectionReasons.BATTERY_POLICY,
            assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(fastCpu), battery)).reasonCode,
        )
        // Battery: CPU allowed, but stricter RTF cap 0.6 applies.
        val allowBatteryCpu = FallbackPolicy(FallbackPolicyConfig(allowCpuOnBattery = true))
        assertIs<FallbackDecision.Selected>(allowBatteryCpu.select(listOf(fastCpu), battery))
        val mediumCpu = candidate(cpu, rtf = 0.7, label = "cpu-medium")
        // 0.7 passes the normal budget (< 0.87) on AC, fails the battery cap (0.6).
        assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(mediumCpu)))
        val batterySlow = assertIs<FallbackDecision.Unavailable>(allowBatteryCpu.select(listOf(mediumCpu), battery))
        assertEquals(RejectionReasons.TOO_SLOW, batterySlow.reasonCode)
        assertTrue(batterySlow.message.contains(BenchmarkReasons.MEDIAN_RTF_EXCEEDED))

        // Thermal SERIOUS: CPU fallback disallowed unless configured; CRITICAL blocks everything.
        val serious = DeviceConditions(thermal = ThermalLevel.SERIOUS)
        assertEquals(
            RejectionReasons.THERMAL_POLICY,
            assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(fastCpu), serious)).reasonCode,
        )
        val allowThermalCpu = FallbackPolicy(FallbackPolicyConfig(allowCpuUnderThermalPressure = true))
        assertIs<FallbackDecision.Selected>(allowThermalCpu.select(listOf(fastCpu), serious))

        val npu = npuDevice()
        val npuVerified = candidate(
            npu, mode = ExecutionMode.STRICT_ACCELERATOR, placement = verifiedPlacement(npu, strict = true), label = "npu"
        )
        // SERIOUS still allows accelerated NPU, CRITICAL rejects all ML work.
        assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(npuVerified), serious))
        val critical = DeviceConditions(thermal = ThermalLevel.CRITICAL)
        val criticalDecision = assertIs<FallbackDecision.Unavailable>(
            FallbackPolicy(FallbackPolicyConfig(allowCpuUnderThermalPressure = true)).select(listOf(npuVerified, fastCpu), critical)
        )
        assertEquals(RejectionReasons.THERMAL_POLICY, criticalDecision.reasonCode)
        assertEquals(2, criticalDecision.rejections.size)
    }

    @Test
    fun consentGatesYieldNeedsConsentAndNeverAutoDownload() {
        val cpu = cpuDevice()
        val descriptor = testDescriptor()
        val notAsked = candidate(cpu, descriptor = descriptor, consent = ConsentDecision.NOT_ASKED, label = "cpu-consent")
        val decision = assertIs<FallbackDecision.NeedsConsent>(FallbackPolicy().select(listOf(notAsked)))
        assertEquals("cpu-consent", decision.candidate.label)
        assertEquals(descriptor.sizeBytes, decision.requiredBytes)
        assertTrue(decision.offerSummary.contains(descriptor.id))
        assertTrue(decision.offerSummary.contains("8 B"))
        assertEquals(listOf(RejectionReasons.CONSENT_NOT_ASKED), decision.rejections.map { it.reasonCode })

        val denied = candidate(cpu, consent = ConsentDecision.DENIED, label = "cpu-denied")
        val deniedDecision = assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(denied)))
        assertEquals(RejectionReasons.CONSENT_DENIED, deniedDecision.reasonCode)

        // Unconsented candidate fails compatibility first -> plain rejection, not a consent offer.
        val incompatible = candidate(
            cpu,
            descriptor = descriptor.copy(allowedDevices = setOf("other-device")),
            consent = ConsentDecision.NOT_ASKED,
            label = "cpu-incompatible",
        )
        val incompatibleDecision = assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(incompatible)))
        assertEquals(RejectionReasons.INCOMPATIBLE, incompatibleDecision.reasonCode)

        // Granted working candidate is selected even if an earlier candidate needs consent.
        val granted = candidate(cpu, label = "cpu-granted")
        val selected = assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(notAsked, granted)))
        assertEquals("cpu-granted", selected.selection.candidate.label)
        assertEquals(listOf(RejectionReasons.CONSENT_NOT_ASKED), selected.selection.fallbackChain.map { it.reasonCode })

        // If every other candidate fails, the unconsented candidate still produces a consent offer.
        val tooSlowGranted = candidate(cpu, rtf = 2.0, label = "cpu-too-slow")
        val needs = assertIs<FallbackDecision.NeedsConsent>(FallbackPolicy().select(listOf(notAsked, tooSlowGranted)))
        assertEquals("cpu-consent", needs.candidate.label)
        assertEquals(
            listOf(RejectionReasons.CONSENT_NOT_ASKED, RejectionReasons.TOO_SLOW),
            needs.rejections.map { it.reasonCode },
        )
    }

    @Test
    fun qualityMemoryAndCompatibilityGates() {
        val cpu = cpuDevice()
        val lowQuality = candidate(cpu, quality = 0.4, label = "low-q")
        val policy = FallbackPolicy(FallbackPolicyConfig(minQualityScore = 0.5))
        assertEquals(
            RejectionReasons.QUALITY_TOO_LOW,
            assertIs<FallbackDecision.Unavailable>(policy.select(listOf(lowQuality))).reasonCode,
        )

        val heavy = candidate(cpu, memory = 500L * 1024 * 1024, label = "heavy")
        assertEquals(
            RejectionReasons.MEMORY_INSUFFICIENT,
            assertIs<FallbackDecision.Unavailable>(
                FallbackPolicy().select(listOf(heavy), DeviceConditions(availableMemoryBytes = 100L * 1024 * 1024))
            ).reasonCode,
        )
        val smallDevice = cpuDevice(memoryLimitBytes = 200L * 1024 * 1024)
        val heavyOnSmall = candidate(smallDevice, memory = 500L * 1024 * 1024, label = "heavy-small")
        assertEquals(
            RejectionReasons.MEMORY_INSUFFICIENT,
            assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(heavyOnSmall))).reasonCode,
        )
        val capPolicy = FallbackPolicy(FallbackPolicyConfig(maxMemoryBytes = 100L * 1024 * 1024))
        assertEquals(
            RejectionReasons.MEMORY_INSUFFICIENT,
            assertIs<FallbackDecision.Unavailable>(capPolicy.select(listOf(heavy))).reasonCode,
        )
        // Memory within limits passes.
        val light = candidate(cpu, memory = 50L * 1024 * 1024, label = "light")
        assertIs<FallbackDecision.Selected>(FallbackPolicy().select(listOf(light), DeviceConditions(availableMemoryBytes = 100L * 1024 * 1024)))

        val incompatible = candidate(cpu, descriptor = testDescriptor(allowedDevices = setOf("other")), label = "incompat")
        assertEquals(
            RejectionReasons.INCOMPATIBLE,
            assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(listOf(incompatible))).reasonCode,
        )
    }

    @Test
    fun cancellationPreventsAnyModelStart() {
        val cpu = cpuDevice()
        val valid = listOf(
            candidate(cpu, label = "cpu"),
            candidate(cpu, consent = ConsentDecision.NOT_ASKED, label = "needs-consent"),
        )
        val decision = assertIs<FallbackDecision.Cancelled>(FallbackPolicy().select(valid, cancelled = true))
        assertTrue(decision.rejections.isEmpty())
        // Cancelled is returned even with otherwise perfect or consent-pending candidates; callers
        // must not start a model or ask for consent after cancellation.
        assertTrue(FallbackPolicy().select(valid, cancelled = true) is FallbackDecision.Cancelled)

        val empty = assertIs<FallbackDecision.Unavailable>(FallbackPolicy().select(emptyList()))
        assertEquals(RejectionReasons.NO_CANDIDATES, empty.reasonCode)
    }

    @Test
    fun pinCacheInvalidatesOnAnyFingerprintComponent() {
        val bytes = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val pluginA = ModelFile("plugin.so", ArtifactRole.RUNTIME_PLUGIN, 2L, Sha256.hex(byteArrayOf(1, 2)))
        val pluginB = ModelFile("plugin.so", ArtifactRole.RUNTIME_PLUGIN, 2L, Sha256.hex(byteArrayOf(3, 4)))
        val descriptor = testDescriptor(bytes = bytes, extraFiles = listOf(pluginA))
        val device = testDevice(driverVersion = "1.0.0", runtimeVersion = "1.0.0", fingerprint = "fp-a")
        val options = LoadOptions(executionMode = ExecutionMode.STRICT_ACCELERATOR, threadCount = 4)
        val placement = verifiedPlacement(device, strict = true)
        val benchmark = sampleBenchmark(0.5, deviceId = device.id)
        val cache = PlacementPinCache()

        assertIs<PinLookup.Missing>(cache.lookup(descriptor, device, options))
        val key = PlacementPinKey.of(descriptor, device, options)
        cache.pin(key, placement, benchmark, slowMode = false, pinnedAtEpochMs = 123L)
        val valid = assertIs<PinLookup.Valid>(cache.lookup(descriptor, device, options))
        assertEquals(123L, valid.pin.pinnedAtEpochMs)
        assertEquals(placement, valid.pin.placement)
        assertEquals(benchmark, valid.pin.benchmark)
        assertEquals(1, cache.size())

        // Helper that pins the base fingerprint consistently for each mutation scenario.
        fun scenario(
            expectedField: String,
            newDescriptor: ModelDescriptor = descriptor,
            newDevice: ComputeDevice = device,
            newOptions: LoadOptions = options,
        ) {
            // Reset and pin using the original fingerprint, then lookup with the mutated one.
            cache.clear()
            val baseKey = PlacementPinKey.of(descriptor, device, options)
            cache.pin(baseKey, placement, benchmark)
            val changedKey = PlacementPinKey.of(newDescriptor, newDevice, newOptions)
            assertEquals(listOf(expectedField), baseKey.diff(changedKey), "diff for $expectedField")
            val invalidated = assertIs<PinLookup.Invalidated>(cache.lookup(newDescriptor, newDevice, newOptions))
            assertEquals(listOf(expectedField), invalidated.changedFields)
            assertIs<PinLookup.Missing>(cache.lookup(newDescriptor, newDevice, newOptions))
            assertEquals(0, cache.size())
        }

        scenario("driverVersion", newDevice = device.copy(driverVersion = "2.0.0"))
        scenario("deviceFingerprint", newDevice = device.copy(fingerprint = "fp-b"))
        scenario("runtimeVersion", newDevice = device.copy(runtimeVersion = "2.0.0"))
        scenario("os", newDevice = device.copy(os = "windows-12"))
        scenario("arch", newDevice = device.copy(arch = "arm64-v8a"))
        scenario("precision", newDescriptor = descriptor.copy(precision = Precision.FP16))
        scenario("preprocessingVersion", newDescriptor = descriptor.copy(preprocessingVersion = "prep-2"))
        scenario("executionMode", newOptions = options.copy(executionMode = ExecutionMode.HYBRID))
        scenario("threadCount", newOptions = options.copy(threadCount = 8))
        scenario("backend", newOptions = options.copy(backend = Backend.ORT_CPU))

        // New model bytes change both primary hash and bundle fingerprint.
        val otherBytes = testDescriptor(bytes = byteArrayOf(9, 9, 9)).copy(files = emptyList())
        cache.clear()
        cache.pin(PlacementPinKey.of(descriptor, device, options), placement, benchmark)
        val changedModel = assertIs<PinLookup.Invalidated>(cache.lookup(otherBytes, device, options))
        assertTrue("modelSha256" in changedModel.changedFields)
        assertTrue("bundleFingerprint" in changedModel.changedFields)

        // Changing only a plugin file hash changes the bundle fingerprint but not the model sha.
        val pluginChanged = descriptor.copy(files = listOf(descriptor.effectiveFiles().first { it.role == ArtifactRole.MODEL }, pluginB))
        cache.clear()
        cache.pin(PlacementPinKey.of(descriptor, device, options), placement, benchmark)
        val changedPlugin = assertIs<PinLookup.Invalidated>(cache.lookup(pluginChanged, device, options))
        assertEquals(listOf("bundleFingerprint"), changedPlugin.changedFields)

        // Manual recheck drops the pin so the next evaluation re-probes and re-benchmarks.
        cache.clear()
        cache.pin(PlacementPinKey.of(descriptor, device, options), placement, benchmark)
        assertTrue(cache.manualRecheck(descriptor, device))
        assertFalse(cache.manualRecheck(descriptor, device))
        assertIs<PinLookup.Missing>(cache.lookup(descriptor, device, options))
        cache.pin(PlacementPinKey.of(descriptor, device, options), placement, benchmark)
        assertEquals(1, cache.all().size)
        assertTrue(cache.invalidate(descriptor.id, device.id))
        assertEquals(0, cache.size())
    }

    @Test
    fun capabilityStatesMappingKeepsNpuHonestAndPublishesToRegistry() {
        val npu = npuDevice()
        val cpu = cpuDevice()
        val mixedPlacement = mixedNpuPlacement(npu)
        val verifiedNpuPlacement = verifiedPlacement(npu, strict = true)
        val unknownPlacement = weakNpuPlacement(npu)
        val failedNpuPlacement = PlacementReport.failed(
            RequestedPlacement(npu.id, Accelerator.NPU, Backend.ORT_QNN_HTP, strict = true),
            PlacementReasons.FAILED_CPU_FALLBACK,
            "CPU fallback",
        )

        val verifiedState = assertIs<FeatureState.Ready>(MlCapabilityStates.forPlacement(verifiedNpuPlacement, "NPU (QNN)"))
        assertEquals("NPU (QNN)", verifiedState.detail)
        val mixedState = assertIs<FeatureState.Degraded>(MlCapabilityStates.forPlacement(mixedPlacement, "NPU+CPU"))
        assertEquals(ReasonCode.PLACEMENT_UNVERIFIED, mixedState.reasonCode)
        assertFalse(mixedState.isReady)
        val unknownState = assertIs<FeatureState.Degraded>(MlCapabilityStates.forPlacement(unknownPlacement, "NPU"))
        assertEquals(ReasonCode.PLACEMENT_UNVERIFIED, unknownState.reasonCode)
        assertFalse(unknownState.isReady)
        val failedState = assertIs<FeatureState.Unavailable>(MlCapabilityStates.forPlacement(failedNpuPlacement))
        assertEquals(ReasonCode.FALLBACK_ACTIVE, failedState.reasonCode)

        // Selected verified NPU decision -> FOCUS_LOCAL Ready + FOCUS_NPU Ready.
        val npuCand = candidate(
            npu, mode = ExecutionMode.STRICT_ACCELERATOR, placement = verifiedNpuPlacement, label = "NPU (QNN strict)"
        )
        val npuDecision = FallbackPolicy().select(listOf(npuCand))
        val npuStates = MlCapabilityStates.forDecision(npuDecision)
        assertEquals(FeatureKey.FOCUS_LOCAL, FeatureKey.FOCUS_LOCAL)
        assertTrue(npuStates.getValue(FeatureKey.FOCUS_LOCAL).isReady)
        assertTrue(npuStates.getValue(FeatureKey.FOCUS_NPU).isReady)
        assertFalse(FeatureKey.FOCUS_GPU in npuStates)

        // Selected mixed NPU -> FOCUS_NPU Degraded (never Ready).
        val mixedCand = candidate(npu, placement = mixedPlacement, label = "NPU hybrid")
        val mixedDecision = FallbackPolicy().select(listOf(mixedCand))
        val mixedStates = MlCapabilityStates.forDecision(mixedDecision)
        assertTrue(mixedStates.getValue(FeatureKey.FOCUS_LOCAL).isReady)
        val npuDegraded = assertIs<FeatureState.Degraded>(mixedStates.getValue(FeatureKey.FOCUS_NPU))
        assertEquals(ReasonCode.PLACEMENT_UNVERIFIED, npuDegraded.reasonCode)

        // Unknown NPU -> reviewer invariant: never Ready.
        val unknownStates = MlCapabilityStates.forPlacement(unknownPlacement)
        assertFalse(unknownStates.isReady)

        // Selected CPU candidate -> local Ready, no NPU/GPU capability claimed.
        val cpuCand = candidate(cpu, label = "CPU (XNNPACK)")
        val cpuDecision = FallbackPolicy().select(listOf(cpuCand))
        val cpuStates = MlCapabilityStates.forDecision(cpuDecision)
        assertTrue(cpuStates.getValue(FeatureKey.FOCUS_LOCAL).isReady)
        assertFalse(FeatureKey.FOCUS_NPU in cpuStates)
        assertFalse(FeatureKey.FOCUS_GPU in cpuStates)

        // Slow mode selected -> local Degraded SLOW_DEVICE.
        val slowCand = candidate(cpu, rtf = 1.2, label = "CPU slow")
        val slowDecision = FallbackPolicy(FallbackPolicyConfig(allowSlowMode = true)).select(listOf(slowCand))
        val slowState = assertIs<FeatureState.Degraded>(MlCapabilityStates.forDecision(slowDecision).getValue(FeatureKey.FOCUS_LOCAL))
        assertEquals(ReasonCode.SLOW_DEVICE, slowState.reasonCode)

        // NeedsConsent decision summary flows into FOCUS_LOCAL NeedsConsent.
        val consentDecision = FallbackPolicy().select(listOf(candidate(cpu, consent = ConsentDecision.NOT_ASKED)))
        val consentStates = MlCapabilityStates.forDecision(consentDecision)
        assertIs<FeatureState.NeedsConsent>(consentStates.getValue(FeatureKey.FOCUS_LOCAL))

        // Unavailable decision maps reasons honestly.
        val unavailableDecision = FallbackPolicy().select(listOf(candidate(cpu, rtf = 2.0)))
        val unavailableStates = MlCapabilityStates.forDecision(unavailableDecision)
        assertEquals(ReasonCode.SLOW_DEVICE, assertIs<FeatureState.Unavailable>(unavailableStates.getValue(FeatureKey.FOCUS_LOCAL)).reasonCode)

        // Cancelled decision publishes nothing.
        assertTrue(MlCapabilityStates.forDecision(FallbackDecision.Cancelled()).isEmpty())

        // Publish to CapabilityRegistry: listeners receive both states in one revision.
        val registry = CapabilityRegistry()
        val events = mutableListOf<Pair<FeatureKey, FeatureState>>()
        registry.addListener { key, state, _ -> events.add(key to state) }
        assertTrue(registry.setAll(npuStates))
        assertEquals(1L, registry.snapshot.value.revision)
        assertTrue(registry.get(FeatureKey.FOCUS_NPU).isReady)
        assertEquals(2, events.size)
        assertEquals(setOf(FeatureKey.FOCUS_LOCAL, FeatureKey.FOCUS_NPU), events.map { it.first }.toSet())

        // Publishing cancelled states is a no-op (revision unchanged).
        assertFalse(registry.setAll(MlCapabilityStates.forDecision(FallbackDecision.Cancelled())))
        assertEquals(1L, registry.snapshot.value.revision)
    }

    @Test
    fun inconsistentDeviceBackendAcceleratorIsRejected() {
        val mismatch = testDevice(id = "bad-device", accelerator = Accelerator.NPU, backend = Backend.ORT_DML)
        val compat = MlCompatibility.check(testDescriptor(), mismatch)
        assertFalse(compat.compatible)
        assertTrue(compat.issues.any { it.failure == ArtifactFailure.INVALID_DEVICE }, compat.summary())
        val decision = FallbackPolicy(FallbackPolicyConfig(allowUnbenchmarkedCandidates = true)).select(
            listOf(candidate(mismatch, rtf = 0.5)),
        )
        val unavailable = assertIs<FallbackDecision.Unavailable>(decision)
        assertEquals(RejectionReasons.INCOMPATIBLE, unavailable.reasonCode)
    }

    @Test
    fun zeroFractionNpuAssignmentIsNeverVerifiedAndMismatchedPlacementIsRejected() {
        val npu = npuDevice()
        val hybrid = RequestedPlacement(npu.id, Accelerator.NPU, Backend.ORT_QNN_HTP, Backend.ORT_QNN_HTP.provider, strict = false)
        val zeroFraction = ActualPlacement(
            listOf(ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = null, nodeFraction = 0.0))
        )
        val report = PlacementReport.assess(
            hybrid, zeroFraction, listOf(PlacementEvidence(PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT, "profiler")),
        )
        assertEquals(PlacementStatus.Unknown, report.status)
        assertFalse(report.isVerified)
        val mapped = MlCapabilityStates.forPlacement(report)
        assertIs<FeatureState.Degraded>(mapped)

        // A placement report for another device/accelerator must not be accepted for this candidate.
        val cpu = cpuDevice()
        val wrongPlacement = verifiedPlacement(cpu)
        val policy = FallbackPolicy(FallbackPolicyConfig(allowUnbenchmarkedCandidates = true))
        val decision = policy.select(listOf(candidate(npu, rtf = 0.5, placement = wrongPlacement)))
        val unavailable = assertIs<FallbackDecision.Unavailable>(decision)
        assertTrue(unavailable.rejections.first().message.contains("does not match"))
    }
}
