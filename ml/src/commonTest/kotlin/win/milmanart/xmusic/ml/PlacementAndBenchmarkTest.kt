package win.milmanart.xmusic.ml

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlacementAndBenchmarkTest {

    private fun requested(
        accelerator: Accelerator,
        backend: Backend,
        strict: Boolean = false,
        deviceId: String = "dev",
    ) = RequestedPlacement(deviceId, accelerator, backend, backend.provider, strict)

    private val weakEvidence = listOf(
        PlacementEvidence(PlacementEvidenceKind.PROVIDER_AVAILABLE, "EP listed by runtime"),
        PlacementEvidence(PlacementEvidenceKind.SOC_DETECTED, "SM8550 recognized"),
        PlacementEvidence(PlacementEvidenceKind.LOAD_SUCCEEDED, "session loaded"),
    )

    private fun profilerEvidence() = listOf(PlacementEvidence(PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT, "ORT profile"))
    private fun strictEvidence() = listOf(PlacementEvidence(PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK, "strict run"))

    @Test
    fun falseNpuDetectionIsUnknownNeverVerified() {
        val hybrid = requested(Accelerator.NPU, Backend.ORT_QNN_HTP, strict = false)
        val strict = requested(Accelerator.NPU, Backend.ORT_QNN_HTP, strict = true)

        // Provider available + SoC detected + load succeeded, no assignments.
        val weakHybrid = PlacementReport.assess(hybrid, ActualPlacement(), weakEvidence)
        assertEquals(PlacementStatus.Unknown, weakHybrid.status)
        assertEquals(PlacementReasons.UNKNOWN_NOT_PROVEN, weakHybrid.reasonCode)
        assertFalse(weakHybrid.isVerified)

        val weakStrict = PlacementReport.assess(strict, ActualPlacement(), weakEvidence)
        assertEquals(PlacementStatus.Unknown, weakStrict.status)

        // Self-reported NPU assignment without profiler/strict evidence is still not proof.
        val selfReported = ActualPlacement(listOf(ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = 10)))
        val selfReportedHybrid = PlacementReport.assess(hybrid, selfReported, weakEvidence)
        assertEquals(PlacementStatus.Unknown, selfReportedHybrid.status)
        assertFalse(selfReportedHybrid.isVerified)
        val selfReportedNoEvidence = PlacementReport.assess(hybrid, selfReported, emptyList())
        assertEquals(PlacementStatus.Unknown, selfReportedNoEvidence.status)

        // Strict no-CPU-fallback evidence only counts when strict placement was requested.
        val strictEvidenceOnly = PlacementReport.assess(hybrid, ActualPlacement(), strictEvidence())
        assertEquals(PlacementStatus.Unknown, strictEvidenceOnly.status)
        val strictEvidenceStrict = PlacementReport.assess(strict, ActualPlacement(), strictEvidence())
        assertEquals(PlacementStatus.Verified, strictEvidenceStrict.status)
        assertEquals(PlacementReasons.VERIFIED, strictEvidenceStrict.reasonCode)

        // GPU follows the same evidence rule.
        val gpuWeak = PlacementReport.assess(requested(Accelerator.GPU, Backend.ORT_DML), ActualPlacement(), weakEvidence)
        assertEquals(PlacementStatus.Unknown, gpuWeak.status)
    }

    @Test
    fun profilerEvidenceDistinguishesVerifiedMixedAndFailed() {
        val hybrid = requested(Accelerator.NPU, Backend.ORT_QNN_HTP, strict = false)
        val strict = requested(Accelerator.NPU, Backend.ORT_QNN_HTP, strict = true)

        val npuOnly = ActualPlacement(
            listOf(ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = 42, nodeFraction = 1.0))
        )
        val verified = PlacementReport.assess(hybrid, npuOnly, profilerEvidence())
        assertEquals(PlacementStatus.Verified, verified.status)
        assertEquals(PlacementReasons.VERIFIED, verified.reasonCode)
        assertTrue(verified.isVerified)

        val mixedActual = ActualPlacement(
            listOf(
                ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = 30, nodeFraction = 0.7),
                ProviderAssignment("CPUExecutionProvider", Accelerator.CPU, nodeCount = 12, nodeFraction = 0.3),
            )
        )
        val mixed = PlacementReport.assess(hybrid, mixedActual, profilerEvidence())
        assertEquals(PlacementStatus.Mixed, mixed.status)
        assertEquals(PlacementReasons.MIXED_PARTIAL_FALLBACK, mixed.reasonCode)
        assertFalse(mixed.isVerified)

        // Strict mode with any CPU assignment is a strict violation.
        val strictMixed = PlacementReport.assess(strict, mixedActual, profilerEvidence())
        assertEquals(PlacementStatus.Failed, strictMixed.status)
        assertEquals(PlacementReasons.FAILED_STRICT_VIOLATION, strictMixed.reasonCode)

        val cpuOnly = ActualPlacement(listOf(ProviderAssignment("CPUExecutionProvider", Accelerator.CPU, nodeCount = 42, nodeFraction = 1.0)))
        val failedHybrid = PlacementReport.assess(hybrid, cpuOnly, profilerEvidence())
        assertEquals(PlacementStatus.Failed, failedHybrid.status)
        assertEquals(PlacementReasons.FAILED_CPU_FALLBACK, failedHybrid.reasonCode)

        val failedStrict = PlacementReport.assess(strict, cpuOnly, profilerEvidence())
        assertEquals(PlacementStatus.Failed, failedStrict.status)
        assertEquals(PlacementReasons.FAILED_STRICT_VIOLATION, failedStrict.reasonCode)

        // Strong profiler evidence with no assignments is not enough unless strict evidence is present.
        val profilerNoAssignments = PlacementReport.assess(hybrid, ActualPlacement(), profilerEvidence())
        assertEquals(PlacementStatus.Unknown, profilerNoAssignments.status)
        val strictNoAssignments = PlacementReport.assess(strict, ActualPlacement(), strictEvidence())
        assertEquals(PlacementStatus.Verified, strictNoAssignments.status)
    }

    @Test
    fun weakEvidenceWithFallbackAssignmentsIsMixedOrFailed() {
        val hybrid = requested(Accelerator.NPU, Backend.ORT_QNN_HTP, strict = false)
        val cpuOnly = ActualPlacement(listOf(ProviderAssignment("CPUExecutionProvider", Accelerator.CPU, nodeCount = 5)))
        val failed = PlacementReport.assess(hybrid, cpuOnly, weakEvidence)
        assertEquals(PlacementStatus.Failed, failed.status)
        assertEquals(PlacementReasons.FAILED_CPU_FALLBACK, failed.reasonCode)

        val mixedActual = ActualPlacement(
            listOf(
                ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = 3),
                ProviderAssignment("CPUExecutionProvider", Accelerator.CPU, nodeCount = 2),
            )
        )
        val mixed = PlacementReport.assess(hybrid, mixedActual, weakEvidence)
        assertEquals(PlacementStatus.Mixed, mixed.status)

        // Zero-node assignments do not count.
        val zeroNode = ActualPlacement(
            listOf(
                ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = 0),
                ProviderAssignment("CPUExecutionProvider", Accelerator.CPU, nodeCount = 5),
            )
        )
        assertEquals(PlacementStatus.Failed, PlacementReport.assess(hybrid, zeroNode, profilerEvidence()).status)
    }

    @Test
    fun cpuPlacementAndExplicitFactories() {
        val cpuReq = requested(Accelerator.CPU, Backend.ORT_XNNPACK)
        assertEquals(
            PlacementStatus.Verified,
            PlacementReport.assess(cpuReq, ActualPlacement(), listOf(PlacementEvidence(PlacementEvidenceKind.LOAD_SUCCEEDED))).status,
        )
        assertEquals(PlacementStatus.Unknown, PlacementReport.assess(cpuReq, ActualPlacement(), emptyList()).status)
        val gpuActual = ActualPlacement(listOf(ProviderAssignment("DmlExecutionProvider", Accelerator.GPU, nodeCount = 4)))
        assertEquals(PlacementStatus.Mixed, PlacementReport.assess(cpuReq, gpuActual, emptyList()).status)

        val failed = PlacementReport.failed(cpuReq, PlacementReasons.FAILED_LOAD, "load crashed")
        assertEquals(PlacementStatus.Failed, failed.status)
        assertEquals(PlacementReasons.FAILED_LOAD, failed.reasonCode)
        val unknown = PlacementReport.unknown(cpuReq, PlacementReasons.UNKNOWN_NO_EVIDENCE, "no probe")
        assertEquals(PlacementStatus.Unknown, unknown.status)
        val gpuActual2 = ActualPlacement(listOf(ProviderAssignment("CoreML", Accelerator.GPU, nodeCount = 4)))
        assertEquals(
            PlacementStatus.Verified,
            PlacementReport.assess(requested(Accelerator.GPU, Backend.COREML_GPU), gpuActual2, profilerEvidence()).status,
        )
    }

    @Test
    fun contradictoryAssignmentsAndMutableInputsCannotForgeVerified() {
        val hybrid = requested(Accelerator.NPU, Backend.ORT_QNN_HTP, strict = false)
        val strict = requested(Accelerator.NPU, Backend.ORT_QNN_HTP, strict = true)
        // nodeCount=1 and nodeFraction=0 are contradictory: never silently ignore the CPU report.
        val contradictory = ActualPlacement(
            listOf(
                ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = 42, nodeFraction = 1.0),
                ProviderAssignment("CPUExecutionProvider", Accelerator.CPU, nodeCount = 1, nodeFraction = 0.0),
            )
        )
        val contradictoryReport = PlacementReport.assess(hybrid, contradictory, profilerEvidence())
        assertEquals(PlacementStatus.Unknown, contradictoryReport.status)
        assertFalse(contradictoryReport.isVerified)
        val strictReport = PlacementReport.assess(strict, contradictory, profilerEvidence())
        assertEquals(PlacementStatus.Failed, strictReport.status)
        assertFalse(strictReport.isVerified)

        // A report snapshots caller-owned lists; mutating them afterwards cannot change facts.
        val evidenceList = mutableListOf(PlacementEvidence(PlacementEvidenceKind.PROFILER_NODE_ASSIGNMENT, "profiler"))
        val assignmentList = mutableListOf(
            ProviderAssignment("QNNExecutionProvider", Accelerator.NPU, nodeCount = 42, nodeFraction = 1.0)
        )
        val report = PlacementReport.assess(hybrid, ActualPlacement(assignmentList), evidenceList)
        assertTrue(report.isVerified)
        evidenceList.clear()
        assignmentList.clear()
        assertTrue(report.evidence.isNotEmpty(), "evidence must be snapshotted")
        assertEquals(1, report.actual.assignments.size, "assignments must be snapshotted")
        assertEquals(PlacementStatus.Verified, report.recomputedStatus())
    }

    @Test
    fun benchmarkPercentilesRealtimeFactorAndGuidelineThreshold() {
        val result = BenchmarkResult(
            modelId = "focus-mdx",
            modelVersion = "1.0.0",
            deviceId = "dev",
            backend = Backend.ORT_QNN_HTP,
            coldCompileMs = 1200L,
            warmupMs = listOf(900L, 700L),
            sampleMs = listOf(400L, 100L, 300L, 200L),
            audioMs = 5805.0,
            memoryBytes = 256L * 1024 * 1024,
        )
        assertEquals(4, result.sampleCount)
        assertEquals(200.0, result.p50Ms)
        assertEquals(200.0, result.medianMs)
        assertEquals(400.0, result.p95Ms)
        assertEquals(200.0 / 5805.0, result.realtimeFactor!!, 1e-12)
        assertEquals(5805.0 / 200.0, result.speedRatio!!, 1e-12)
        assertEquals(400.0 / 5805.0, result.p95RealtimeFactor!!, 1e-12)
        assertNull(result.copy(sampleMs = emptyList()).p50Ms)
        assertEquals(1200L, result.coldCompileMs)

        // 5805 ms useful audio per STEP_48 at 48 kHz; guideline p50 <= ~5047.8 ms (speed >= 1.15x).
        val fast = result.copy(sampleMs = listOf(5047L))
        val fastVerdict = BenchmarkEvaluator.evaluate(fast)
        assertTrue(fastVerdict.withinBudget, "verdict=$fastVerdict")
        assertFalse(fastVerdict.slowMode)
        assertEquals(emptyList(), fastVerdict.reasons)
        assertTrue(fastVerdict.speedRatio!! >= 1.15)

        val slow = result.copy(sampleMs = listOf(5049L))
        val slowVerdict = BenchmarkEvaluator.evaluate(slow)
        assertFalse(slowVerdict.withinBudget)
        assertTrue(slowVerdict.slowMode)
        assertTrue(BenchmarkReasons.MEDIAN_RTF_EXCEEDED in slowVerdict.reasons)
        assertTrue(BenchmarkReasons.SPEED_RATIO_BELOW_MIN in slowVerdict.reasons)
        assertFalse(BenchmarkReasons.P95_RTF_EXCEEDED in slowVerdict.reasons)
    }

    @Test
    fun benchmarkFlagsP95TailErrorsAndMissingSamples() {
        val tail = BenchmarkResult(sampleMs = listOf(1000L, 1000L, 1000L, 9000L), audioMs = 5805.0)
        val tailVerdict = BenchmarkEvaluator.evaluate(tail)
        assertFalse(tailVerdict.withinBudget)
        assertTrue(tailVerdict.slowMode)
        assertEquals(listOf(BenchmarkReasons.P95_RTF_EXCEEDED), tailVerdict.reasons)
        assertTrue(tailVerdict.realtimeFactor!! < 1.0)
        assertTrue(tailVerdict.p95RealtimeFactor!! > 1.0)

        val errors = BenchmarkResult(sampleMs = listOf(500L), audioMs = 5805.0, errors = listOf("ORT session crashed"))
        val errorsVerdict = BenchmarkEvaluator.evaluate(errors)
        assertFalse(errorsVerdict.withinBudget)
        assertFalse(errorsVerdict.slowMode)
        assertTrue(BenchmarkReasons.RUNTIME_ERRORS in errorsVerdict.reasons)

        val noSamples = BenchmarkResult(sampleMs = emptyList(), audioMs = 5805.0)
        val noSamplesVerdict = BenchmarkEvaluator.evaluate(noSamples)
        assertFalse(noSamplesVerdict.withinBudget)
        assertFalse(noSamplesVerdict.slowMode)
        assertEquals(listOf(BenchmarkReasons.NO_SAMPLES), noSamplesVerdict.reasons)
        assertNull(noSamplesVerdict.realtimeFactor)

        val badAudio = BenchmarkResult(sampleMs = listOf(500L), audioMs = 0.0)
        val badAudioVerdict = BenchmarkEvaluator.evaluate(badAudio)
        assertEquals(listOf(BenchmarkReasons.INVALID_AUDIO_DURATION), badAudioVerdict.reasons)
        assertFalse(badAudioVerdict.withinBudget)

        // Custom budget: rtf ok but minSpeedRatio stricter than measured -> rejected without slowMode.
        val strictBudget = PerformanceBudget(minSpeedRatio = 2.0)
        val strictVerdict = BenchmarkEvaluator.evaluate(BenchmarkResult(sampleMs = listOf(5047L), audioMs = 5805.0), strictBudget)
        assertFalse(strictVerdict.withinBudget)
        assertTrue(BenchmarkReasons.SPEED_RATIO_BELOW_MIN in strictVerdict.reasons)
        assertFalse(strictVerdict.slowMode)
    }

    private fun sine(size: Int = 1024): FloatArray = FloatArray(size) { sin(2.0 * PI * it / 64.0).toFloat() }

    @Test
    fun fidelityPassesForCloseOutput() {
        val reference = sine()
        val actual = FloatArray(reference.size) { i -> reference[i] + (if (i % 2 == 0) 1e-6f else -1e-6f) }
        val report = FidelityEvaluator.evaluate(reference, actual)
        assertTrue(report.passed, "failures=${report.failureCodes} report=$report")
        assertNull(report.failure)
        assertTrue(report.finite)
        assertTrue(report.lengthMatches)
        assertEquals(reference.size, report.expectedLength)
        assertEquals(reference.size, report.actualLength)
        assertEquals(reference.size, report.comparedSamples)
        assertEquals(0, report.nonFiniteCount)
        assertTrue(report.maxAbsError <= 1.1e-6)
        assertTrue(report.rmsError <= 1.1e-6)
        assertTrue(abs(report.meanOffset) <= 1e-6)
        assertTrue(report.correlation > 0.999999)
        assertTrue(report.maxAbsError <= report.tolerance.maxAbsError)
        assertTrue(report.rmsError <= report.tolerance.maxRmsError)
        assertTrue(report.correlation >= report.tolerance.minCorrelation)
    }

    @Test
    fun fidelityRejectsNanAndInfValues() {
        val reference = sine()
        val nanActual = reference.copyOf().also { it[10] = Float.NaN }
        val nanReport = FidelityEvaluator.evaluate(reference, nanActual)
        assertFalse(nanReport.passed)
        assertFalse(nanReport.finite)
        assertEquals(1, nanReport.nonFiniteCount)
        assertEquals(FidelityFailures.NON_FINITE, nanReport.failure)
        assertEquals(0, nanReport.comparedSamples)

        val infActual = reference.copyOf().also { it[20] = Float.POSITIVE_INFINITY; it[21] = Float.NEGATIVE_INFINITY }
        val infReport = FidelityEvaluator.evaluate(reference, infActual)
        assertFalse(infReport.passed)
        assertEquals(2, infReport.nonFiniteCount)
        assertEquals(FidelityFailures.NON_FINITE, infReport.failure)

        // Both length mismatch and NaN are reported.
        val shortNan = reference.copyOf(512).also { it[0] = Float.NaN }
        val both = FidelityEvaluator.evaluate(reference, shortNan)
        assertTrue(FidelityFailures.NON_FINITE in both.failureCodes)
        assertTrue(FidelityFailures.LENGTH_MISMATCH in both.failureCodes)
    }

    @Test
    fun fidelityRejectsLengthAmplitudeOffsetAndCorrelationFailures() {
        val reference = sine()

        val shorter = reference.copyOf(reference.size - 10)
        val lengthReport = FidelityEvaluator.evaluate(reference, shorter)
        assertFalse(lengthReport.passed)
        assertTrue(FidelityFailures.LENGTH_MISMATCH in lengthReport.failureCodes)
        assertFalse(lengthReport.lengthMatches)
        // Allowing the delta fixes only the length failure.
        val allowedDelta = FidelityEvaluator.evaluate(
            reference,
            reference.copyOf(reference.size - 1),
            FidelityTolerance(maxLengthDelta = 1),
        )
        assertTrue(allowedDelta.passed, "failures=${allowedDelta.failureCodes}")

        val scaled = FloatArray(reference.size) { reference[it] * 1.5f }
        val scaledReport = FidelityEvaluator.evaluate(reference, scaled)
        assertFalse(scaledReport.passed)
        assertTrue(FidelityFailures.MAX_ABS_EXCEEDED in scaledReport.failureCodes)
        assertTrue(FidelityFailures.RMS_EXCEEDED in scaledReport.failureCodes)
        assertTrue(scaledReport.correlation > 0.999)
        assertTrue(scaledReport.maxAbsError > 0.4)
        assertTrue(scaledReport.rmsError > 0.1)

        val shifted = FloatArray(reference.size) { reference[it] + 0.05f }
        val shiftedReport = FidelityEvaluator.evaluate(reference, shifted)
        assertFalse(shiftedReport.passed)
        assertTrue(FidelityFailures.OFFSET_EXCEEDED in shiftedReport.failureCodes)
        assertEquals(0.05, shiftedReport.meanOffset, 1e-3)
        assertTrue(abs(shiftedReport.meanOffset) > shiftedReport.tolerance.maxMeanOffset)

        val inverted = FloatArray(reference.size) { -reference[it] }
        val invertedReport = FidelityEvaluator.evaluate(reference, inverted)
        assertFalse(invertedReport.passed)
        assertTrue(FidelityFailures.CORRELATION_LOW in invertedReport.failureCodes)
        assertEquals(-1.0, invertedReport.correlation, 1e-6)
    }

    @Test
    fun fidelityHandlesConstantSignalsEmptyInputsAndPrecisionTolerances() {
        val zeros = FloatArray(128)
        val constActual = FloatArray(128) { 1.0f }
        val zeroCompare = FidelityEvaluator.evaluate(zeros, zeros.copyOf())
        assertTrue(zeroCompare.passed, "failures=${zeroCompare.failureCodes}")
        assertEquals(1.0, zeroCompare.correlation, 1e-12)
        assertEquals(0.0, zeroCompare.maxAbsError, 1e-12)

        val constMismatch = FidelityEvaluator.evaluate(zeros, constActual)
        assertFalse(constMismatch.passed)
        assertEquals(0.0, constMismatch.correlation, 1e-12)
        assertTrue(FidelityFailures.MAX_ABS_EXCEEDED in constMismatch.failureCodes)
        assertTrue(FidelityFailures.OFFSET_EXCEEDED in constMismatch.failureCodes)
        assertTrue(FidelityFailures.CORRELATION_LOW in constMismatch.failureCodes)

        val empty = FidelityEvaluator.evaluate(FloatArray(0), FloatArray(0))
        assertFalse(empty.passed)
        assertEquals(FidelityFailures.EMPTY, empty.failure)

        val reference = sine()
        val shiftedTiny = FloatArray(reference.size) { reference[it] + 0.02f }
        val strict = FidelityEvaluator.evaluate(reference, shiftedTiny, modelId = "mdx-fp32", precision = Precision.FP32)
        assertFalse(strict.passed)
        assertEquals("mdx-fp32", strict.modelId)
        assertEquals(Precision.FP32, strict.precision)
        val loose = FidelityEvaluator.evaluate(
            reference,
            shiftedTiny,
            tolerance = FidelityTolerance(maxAbsError = 0.05, maxRmsError = 0.05, maxMeanOffset = 0.05, minCorrelation = 0.99),
            modelId = "mdx-fp16",
            precision = Precision.FP16,
        )
        assertTrue(loose.passed, "failures=${loose.failureCodes}")
        assertNull(loose.failure)
        assertEquals("mdx-fp16", loose.modelId)
        assertEquals(Precision.FP16, loose.precision)
    }
}
