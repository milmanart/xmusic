package win.milmanart.xmusic.desktop.workers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WorkerProtocolTest {
    private fun expectError(expected: WorkerProtocolError, block: () -> Unit) {
        val error = assertFailsWith<WorkerProtocolException> { block() }
        assertEquals(expected, error.error, "unexpected protocol error: ${error.message}")
    }

    private fun helloJson(hello: WorkerHello): JsonObject =
        Json.parseToJsonElement(String(WorkerHandshakeCodec.encodeHello(hello), Charsets.UTF_8)) as JsonObject

    private fun jsonWith(obj: JsonObject, key: String, value: String): JsonObject {
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(obj)
        map[key] = Json.parseToJsonElement(value)
        return JsonObject(map)
    }

    @Test
    fun negotiatesLowerCompatibleMinorFeaturesAndLimits() {
        val offer = WorkerTestFixtures.effectiveOffer(WorkerTestFixtures.expectations())
        val hello = WorkerTestFixtures.hello(
            offer,
            minor = 2,
            limits = offer.limits.copy(maxSlots = 1, maxTensorBytes = 1024 * 1024),
        )
        val result = WorkerNegotiator.negotiate(offer, hello)
        val accepted = assertIs<WorkerNegotiationResult.Accepted>(result)
        assertEquals(2, accepted.chosenMinor)
        assertEquals(2, accepted.accepted.chosenMinor)
        assertEquals(setOf("separate", "cancel", "progress"), accepted.features)
        assertEquals(setOf("separate", "cancel", "progress"), accepted.accepted.features)
        assertEquals(1, accepted.limits.maxSlots)
        assertEquals(1024 * 1024, accepted.limits.maxTensorBytes)
        assertEquals(offer.limits.maxControlFrameBytes, accepted.limits.maxControlFrameBytes)

        // Worker advertises a newer minor than the host: choose the lower compatible host minor.
        val newerHello = WorkerTestFixtures.hello(offer, minor = 5)
        val lower = assertIs<WorkerNegotiationResult.Accepted>(WorkerNegotiator.negotiate(offer, newerHello))
        assertEquals(3, lower.chosenMinor)

        val olderHello = WorkerTestFixtures.hello(offer, minor = 1)
        assertEquals(1, assertIs<WorkerNegotiationResult.Accepted>(WorkerNegotiator.negotiate(offer, olderHello)).chosenMinor)

        val tooOld = WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, minor = 0))
        assertEquals(WorkerProtocolError.UNSUPPORTED_MINOR, assertIs<WorkerNegotiationResult.Rejected>(tooOld).error)

        val minTwoOffer = offer.copy(minMinor = 2, maxMinor = 3)
        val belowMin = WorkerNegotiator.negotiate(minTwoOffer, WorkerTestFixtures.hello(minTwoOffer, minor = 1))
        assertEquals(WorkerProtocolError.UNSUPPORTED_MINOR, assertIs<WorkerNegotiationResult.Rejected>(belowMin).error)

        // Bindings rejected before allocation.
        assertEquals(
            WorkerProtocolError.UNSUPPORTED_MAJOR,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, protocolMajor = 2))).error,
        )
        assertEquals(
            WorkerProtocolError.ROLE_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(
                WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, role = WorkerRole.RTC_TRANSPORT))
            ).error,
        )
        assertEquals(
            WorkerProtocolError.PLATFORM_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, platform = "linux"))).error,
        )
        assertEquals(
            WorkerProtocolError.ARCH_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, arch = "arm64"))).error,
        )
        assertEquals(
            WorkerProtocolError.ABI_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, runtimeAbi = "other-abi"))).error,
        )
        assertEquals(
            WorkerProtocolError.MODEL_SCHEMA_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, modelSchema = "mdx-v2"))).error,
        )
        assertEquals(
            WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(
                WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, sampleLayout = SampleLayout(44_100, 2, 1024, "f32le")))
            ).error,
        )
        assertEquals(
            WorkerProtocolError.ARTIFACT_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(
                WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, artifact = WorkerArtifact("focus-model", "2.0.0", WorkerTestFixtures.artifactSha)))
            ).error,
        )
        assertEquals(
            WorkerProtocolError.NONCE_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, WorkerTestFixtures.hello(offer, nonce = "other-nonce"))).error,
        )
        val missingFeature = WorkerTestFixtures.hello(offer, supportedFeatures = setOf("cancel", "progress"))
        assertEquals(
            WorkerProtocolError.FEATURE_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, missingFeature)).error,
        )
        val workerNeedsUnknown = WorkerTestFixtures.hello(offer, requiredFeatures = setOf("worker-only"))
        assertEquals(
            WorkerProtocolError.FEATURE_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, workerNeedsUnknown)).error,
        )

        // Accepted roundtrip and worker-side validation.
        val acceptedBytes = WorkerHandshakeCodec.encodeAccepted(accepted.accepted)
        val decodedAccepted = WorkerHandshakeCodec.decodeAccepted(acceptedBytes)
        assertEquals(accepted.accepted, decodedAccepted)
        assertNull(WorkerNegotiator.validateAccepted(hello, decodedAccepted))
        assertTrue(WorkerNegotiator.validateAccepted(hello, decodedAccepted.copy(chosenMinor = 4)) != null)
        assertTrue(WorkerNegotiator.validateAccepted(hello, decodedAccepted.copy(features = setOf("not-supported"))) != null)
        assertTrue(WorkerNegotiator.validateAccepted(hello, decodedAccepted.copy(limits = hello.limits.copy(maxSlots = 99))) != null)

        val unknownAcceptedField = jsonWith(
            Json.parseToJsonElement(String(acceptedBytes, Charsets.UTF_8)) as JsonObject,
            "criticalExtension",
            "\"x\"",
        )
        expectError(WorkerProtocolError.UNKNOWN_FIELD) {
            WorkerHandshakeCodec.decodeAccepted(unknownAcceptedField.toString().toByteArray())
        }

        // Hello roundtrip and malformed/unknown/overflow/unknown-limit rejection.
        val decodedHello = WorkerHandshakeCodec.decodeHello(WorkerHandshakeCodec.encodeHello(hello))
        assertEquals(hello, decodedHello)
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) {
            WorkerHandshakeCodec.decodeHello(ByteArray(WORKER_HANDSHAKE_MAX_BYTES + 1) { ' '.code.toByte() })
        }
        expectError(WorkerProtocolError.MALFORMED) {
            WorkerHandshakeCodec.decodeHello("{not json".toByteArray())
        }
        val helloObj = helloJson(hello)
        expectError(WorkerProtocolError.UNKNOWN_FIELD) {
            WorkerHandshakeCodec.decodeHello(jsonWith(helloObj, "pointer", "\"0xdeadbeef\"").toString().toByteArray())
        }
        expectError(WorkerProtocolError.OVERFLOW) {
            WorkerHandshakeCodec.decodeHello(jsonWith(helloObj, "minor", "999999999999999999999999").toString().toByteArray())
        }
        val badLimits = Json.parseToJsonElement(String(WorkerHandshakeCodec.encodeHello(hello), Charsets.UTF_8)) as JsonObject
        val limitsObj = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(badLimits["limits"] as JsonObject)
        limitsObj["maxSlots"] = JsonPrimitive(999)
        val helloWithBadLimits = jsonWith(badLimits, "limits", JsonObject(limitsObj).toString())
        expectError(WorkerProtocolError.INVALID_LIMIT) {
            WorkerHandshakeCodec.decodeHello(helloWithBadLimits.toString().toByteArray())
        }
        expectError(WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH) {
            WorkerHandshakeCodec.encodeHello(WorkerTestFixtures.hello(offer, sampleLayout = SampleLayout(48_000, 2, 1024, "raw")))
        }
        expectError(WorkerProtocolError.ARTIFACT_MISMATCH) {
            WorkerHandshakeCodec.encodeHello(WorkerTestFixtures.hello(offer, artifact = WorkerArtifact("x", "1.0.0", "bad")))
        }
        assertEquals(WorkerProtocolError.SAMPLE_LAYOUT_MISMATCH, SampleLayout(0, 2, 1024, "f32le").validate())
        assertEquals(WorkerProtocolError.ARTIFACT_MISMATCH, WorkerArtifact("Bad ID", "1.0.0", WorkerTestFixtures.artifactSha).validate())
    }

    @Test
    fun boundedFramesRoundTripAndRejectOversizeTruncationAndUnknownKinds() {
        val limits = WorkerLimits(
            maxControlFrameBytes = 2048,
            maxBinaryFrameBytes = 4096,
            maxSlots = 2,
            maxTensorBytes = 64,
            maxQueueDepth = 2,
            maxLogBytes = 1024,
            maxStringLength = 128,
        )
        val codec = WorkerCodec(limits)
        val controls = listOf(
            WorkerControl.Heartbeat(1),
            WorkerControl.HeartbeatAck(1),
            WorkerControl.SubmitJob(
                requestId = 1,
                sessionId = "session-1",
                trackEpoch = 2,
                generation = 3,
                deadlineMonoMs = 1000,
                sampleStart = 0,
                sampleCount = 128,
                expectedDims = listOf(1, 1, 4),
                artifactSha256 = WorkerTestFixtures.artifactSha,
            ),
            WorkerControl.JobAccepted(1, 0, 3),
            WorkerControl.JobProgress(1, 0, 2, 3, 500, 2000),
            WorkerControl.JobResult(1, 0, 2, 3, 9, listOf(1, 1, 4), 16),
            WorkerControl.CancelJob(1, "session-1", "stop"),
            WorkerControl.LoadModel(WorkerTestFixtures.artifactSha, 3),
            WorkerControl.UnloadModel(0),
            WorkerControl.Error(null, "E_TEST", "boom"),
        )
        for (control in controls) {
            val frame = WorkerFrame.Control(control)
            val encoded = codec.encodeFrame(frame)
            assertEquals(frame, codec.decodeFrame(encoded))
            val out = ByteArrayOutputStream()
            codec.writeFrame(out, frame)
            val input = ByteArrayInputStream(out.toByteArray())
            assertEquals(frame, codec.readFrame(input))
            assertNull(codec.readFrame(input))
        }

        val tensor = WorkerTensorFrame(
            requestId = 1,
            slot = 0,
            epoch = 2,
            generation = 3,
            sequence = 9,
            dims = listOf(1, 1, 4),
            data = WorkerTestFixtures.tensorData(listOf(1, 1, 4)),
        )
        val tensorFrame = WorkerFrame.Tensor(tensor)
        val encodedTensor = codec.encodeFrame(tensorFrame)
        assertEquals(tensorFrame, codec.decodeFrame(encodedTensor))
        val tensorInput = ByteArrayInputStream(encodedTensor)
        assertEquals(tensorFrame, codec.readFrame(tensorInput))
        assertNull(codec.readFrame(tensorInput))

        // Length is validated before allocation/body read.
        val hugeHeader = ByteBuffer.allocate(4).putInt(5_000).array()
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) { codec.decodeFrame(hugeHeader) }
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) { codec.readFrame(ByteArrayInputStream(hugeHeader)) }
        val controlTooBigHeader = ByteBuffer.allocate(5).putInt(3_000).put(1).array()
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) { codec.readFrame(ByteArrayInputStream(controlTooBigHeader)) }
        expectError(WorkerProtocolError.MALFORMED) {
            WorkerCodec(limits).decodeFrame(ByteBuffer.allocate(6).putInt(2).put(9).put(0).array())
        }
        expectError(WorkerProtocolError.MALFORMED) { codec.decodeFrame(ByteBuffer.allocate(4).putInt(0).array()) }
        expectError(WorkerProtocolError.TRUNCATED) { codec.decodeFrame(encodedTensor.copyOf(encodedTensor.size - 1)) }
        expectError(WorkerProtocolError.TRUNCATED) { codec.decodeFrame(byteArrayOf(1, 2)) }
        expectError(WorkerProtocolError.MALFORMED) { codec.decodeFrame(encodedTensor + byteArrayOf(0)) }
        expectError(WorkerProtocolError.TRUNCATED) { codec.readFrame(ByteArrayInputStream(encodedTensor.copyOf(encodedTensor.size - 2))) }

        // Encoder enforces frame/kind/tensor/slot limits before writing.
        val smallControl = WorkerCodec(limits.copy(maxControlFrameBytes = 64))
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) {
            smallControl.encodeFrame(WorkerFrame.Control(controls[2]))
        }
        val smallBinary = WorkerCodec(limits.copy(maxBinaryFrameBytes = 16, maxTensorBytes = 16))
        val bigTensor = tensor.copy(dims = listOf(1, 1, 8), data = ByteArray(32))
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) { smallBinary.encodeFrame(WorkerFrame.Tensor(bigTensor)) }
        expectError(WorkerProtocolError.SLOT_OUT_OF_RANGE) {
            codec.encodeFrame(WorkerFrame.Tensor(tensor.copy(slot = 5)))
        }
        expectError(WorkerProtocolError.DIMENSION_MISMATCH) {
            codec.encodeFrame(WorkerFrame.Tensor(tensor.copy(data = ByteArray(4))))
        }
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) {
            codec.encodeFrame(WorkerFrame.Tensor(tensor.copy(dims = listOf(1, 1, 64), data = ByteArray(256))))
        }
    }

    @Test
    fun controlAndTensorParsingRejectsUnknownFieldsOverflowDimsSlotsAndPointers() {
        val limits = WorkerLimits(
            maxControlFrameBytes = 4096,
            maxBinaryFrameBytes = 4096,
            maxSlots = 2,
            maxTensorBytes = 64,
            maxQueueDepth = 2,
            maxLogBytes = 1024,
            maxStringLength = 128,
        )
        fun decodeControlJson(json: String): WorkerControl = WorkerControlCodec.decode(json, limits)

        val heartbeat = WorkerControlCodec.encode(WorkerControl.Heartbeat(4))
        val hbObj = Json.parseToJsonElement(heartbeat) as JsonObject
        expectError(WorkerProtocolError.UNKNOWN_FIELD) {
            decodeControlJson(jsonWith(hbObj, "criticalRequired", "1").toString())
        }
        expectError(WorkerProtocolError.UNKNOWN_FIELD) {
            decodeControlJson("""{"type":"bogus"}""")
        }
        expectError(WorkerProtocolError.OVERFLOW) {
            decodeControlJson(jsonWith(hbObj, "seq", "999999999999999999999999").toString())
        }
        expectError(WorkerProtocolError.INVALID_FIELD) {
            decodeControlJson(jsonWith(hbObj, "seq", "\"not-a-number\"").toString())
        }

        // Out-of-range slot in control JSON is rejected by the bounded decoder.
        val jobAccepted = WorkerControlCodec.encode(WorkerControl.JobAccepted(1, 1, 3))
        val jaObj = Json.parseToJsonElement(jobAccepted) as JsonObject
        expectError(WorkerProtocolError.SLOT_OUT_OF_RANGE) {
            decodeControlJson(jsonWith(jaObj, "slot", "9").toString())
        }
        val jobResult = WorkerControlCodec.encode(WorkerControl.JobResult(1, 0, 2, 3, 5, listOf(1, 1, 4), 16))
        val jrObj = Json.parseToJsonElement(jobResult) as JsonObject
        expectError(WorkerProtocolError.DIMENSION_MISMATCH) {
            decodeControlJson(jsonWith(jrObj, "byteLength", "99").toString())
        }
        expectError(WorkerProtocolError.OVERFLOW) {
            decodeControlJson(jsonWith(jrObj, "byteLength", "999999999999999999999999").toString())
        }
        expectError(WorkerProtocolError.DIMENSION_MISMATCH) {
            decodeControlJson(jsonWith(jrObj, "dims", "[1,1,2]").toString())
        }
        val submit = WorkerControlCodec.encode(
            WorkerControl.SubmitJob(1, "session-1", 2, 3, 1000, 0, 128, listOf(1, 1, 4), WorkerTestFixtures.artifactSha)
        )
        val subObj = Json.parseToJsonElement(submit) as JsonObject
        expectError(WorkerProtocolError.OVERFLOW) {
            decodeControlJson(jsonWith(subObj, "expectedDims", "[1000000,1000000,1000000,1000000]").toString())
        }
        expectError(WorkerProtocolError.FRAME_TOO_LARGE) {
            decodeControlJson(jsonWith(subObj, "expectedDims", "[1000,1000]").toString())
        }
        expectError(WorkerProtocolError.INVALID_FIELD) {
            decodeControlJson(jsonWith(subObj, "sessionId", "\"bad session!\"").toString())
        }

        // Tensor header reserved/pointer fields must stay zero and dims/slots are validated.
        val codec = WorkerCodec(limits)
        val tensor = WorkerTensorFrame(1, 0, 2, 3, 5, listOf(1, 1, 4), WorkerTestFixtures.tensorData(listOf(1, 1, 4)))
        val encoded = codec.encodeFrame(WorkerFrame.Tensor(tensor))
        val pointerBytes = encoded.copyOf()
        pointerBytes[6] = 1 // reserved byte in tensor header
        expectError(WorkerProtocolError.POINTER_FORBIDDEN) { codec.decodeFrame(pointerBytes) }
        val trailingData = encoded.copyOf(encoded.size + 4)
        expectError(WorkerProtocolError.MALFORMED) { codec.decodeFrame(trailingData) }
        assertTrue(tensorElementCount(listOf(1_000_000, 1_000_000, 1_000_000, 1_000_000)) == null)
        assertTrue(tensorByteCount(listOf(1, 2, 4)) == 32L)
        assertTrue(tensorByteCount(emptyList()) == null)
        assertFalse(WorkerLimits.tightened(limits, limits.copy(maxSlots = 1)).maxSlots > 1)
    }

    @Test
    fun mdxTensorDimensionsSharedSlotsCancelAckAndBuildCompatibilityAreFrozen() {
        assertEquals(listOf(4, 2560, 256), WORKER_MDX_TENSOR_DIMS)
        assertEquals(4 * 2560 * 256, WORKER_MDX_TENSOR_FLOATS)
        assertEquals(10 * 1024 * 1024, WORKER_MDX_TENSOR_BYTES)
        val focusLimits = WorkerRolePolicy.limitsFor(WorkerRole.FOCUS_SEPARATION)
        assertEquals(WORKER_MDX_TENSOR_BYTES, focusLimits.maxTensorBytes)
        assertTrue(focusLimits.maxBinaryFrameBytes > WORKER_MDX_TENSOR_BYTES)
        assertEquals(WORKER_MDX_TENSOR_BYTES.toLong(), tensorByteCount(WORKER_MDX_TENSOR_DIMS))

        val limits = WorkerLimits()
        val codec = WorkerCodec(limits)
        val data = ByteArray(WORKER_MDX_TENSOR_BYTES)
        val tensor = WorkerTensorFrame(1L, 0, 7L, 3L, 9L, WORKER_MDX_TENSOR_DIMS, data)
        val encoded = codec.encodeFrame(WorkerFrame.Tensor(tensor))
        assertTrue(encoded.size > WORKER_MDX_TENSOR_BYTES)
        val decoded = assertIs<WorkerFrame.Tensor>(codec.decodeFrame(encoded))
        assertEquals(WORKER_MDX_TENSOR_DIMS, decoded.tensor.dims)
        assertEquals(WORKER_MDX_TENSOR_BYTES, decoded.tensor.data.size)

        val pool = WorkerSlotPool(limits)
        val input = assertNotNull(pool.allocateInputHostOwned(1L, 7L, 3L, listOf(1, 2, 4), 32))
        assertEquals(WorkerSlotOwnership.HOST, pool.owner(input.slot))
        assertTrue(pool.transferInputToWorker(input))
        assertEquals(WorkerSlotOwnership.WORKER, pool.owner(input.slot))
        assertFalse(pool.transferInputToWorker(input), "ownership cannot be transferred twice")

        val inputControl = WorkerControl.InputTensor(input)
        val inputFrame = codec.encodeFrame(WorkerFrame.Control(inputControl))
        assertEquals(WorkerFrame.Control(inputControl), codec.decodeFrame(inputFrame))
        val slotAck = WorkerControl.SlotAck(1L, input.slot, 3L, WorkerSlotKind.INPUT, input.ownershipToken, accepted = true)
        val ackFrame = codec.encodeFrame(WorkerFrame.Control(slotAck))
        assertEquals(WorkerFrame.Control(slotAck), codec.decodeFrame(ackFrame))
        assertTrue(pool.acknowledge(input, WorkerSlotOwnership.WORKER))
        assertEquals(WorkerSlotOwnership.FREE, pool.owner(input.slot))
        assertNull(pool.descriptor(input.slot))
        assertFalse(pool.acknowledge(input, WorkerSlotOwnership.WORKER), "double acknowledgement must be rejected")

        val output = assertNotNull(pool.allocateOutputWorkerOwned(2L, 7L, 3L, listOf(1, 2, 4), 32))
        assertTrue(pool.offerOutputToHost(output))
        assertTrue(pool.acknowledge(output, WorkerSlotOwnership.HOST))

        val controls = listOf(
            WorkerControl.CancelAck(1L, 3L),
            WorkerControl.ModelLoadedAck(WorkerTestFixtures.artifactSha, 3L),
            WorkerControl.ModelUnloadedAck(0L),
            WorkerControl.SlotAck(2L, 1, 3L, WorkerSlotKind.OUTPUT, 77L, accepted = false, error = "rejected"),
        )
        for (control in controls) {
            val frame = WorkerFrame.Control(control)
            assertEquals(frame, codec.decodeFrame(codec.encodeFrame(frame)))
        }

        val offer = WorkerTestFixtures.effectiveOffer(WorkerTestFixtures.expectations())
        val mismatch = WorkerTestFixtures.hello(offer, appBuild = "other-build")
        assertEquals(
            WorkerProtocolError.BUILD_MISMATCH,
            assertIs<WorkerNegotiationResult.Rejected>(WorkerNegotiator.negotiate(offer, mismatch)).error,
        )

        val accepted = WorkerTestFixtures.accepted(chosenMinor = 2, features = setOf("separate"), limits = offer.limits)
        val hello = WorkerTestFixtures.hello(offer, minor = 2, limits = offer.limits)
        assertTrue(WorkerNegotiator.validateAccepted(hello, accepted.copy(chosenMinor = 0)) != null)
        assertTrue(WorkerNegotiator.validateAccepted(hello, accepted.copy(chosenMinor = 4)) != null)
        expectError(WorkerProtocolError.UNSUPPORTED_MINOR) {
            WorkerHandshakeCodec.encodeAccepted(accepted.copy(chosenMinor = 0))
        }
        val validAccepted = WorkerHandshakeCodec.encodeAccepted(accepted)
        val acceptedObj = Json.parseToJsonElement(String(validAccepted, Charsets.UTF_8)) as JsonObject
        val map = LinkedHashMap<String, kotlinx.serialization.json.JsonElement>(acceptedObj)
        map["chosenMinor"] = JsonPrimitive(0)
        val zeroAcceptedJson = JsonObject(map).toString().toByteArray(Charsets.UTF_8)
        expectError(WorkerProtocolError.UNSUPPORTED_MINOR) {
            WorkerHandshakeCodec.decodeAccepted(zeroAcceptedJson)
        }

        assertTrue(WorkerRtcProtocol.MAX_PAYLOAD_BYTES <= WorkerRtcProtocol.MAX_FRAME_BYTES)
        assertEquals(1, WorkerRtcProtocol.FRAME_VERSION)
    }

}
