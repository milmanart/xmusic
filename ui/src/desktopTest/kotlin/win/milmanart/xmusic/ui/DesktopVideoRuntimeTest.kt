package win.milmanart.xmusic.ui

import java.io.ByteArrayInputStream
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopVideoRuntimeTest {

    private fun header(type: VideoMsg, reqId: Int, length: Int): ByteArray {
        val out = ByteArray(VIDEO_HEADER_SIZE)
        out[0] = 'X'.code.toByte()
        out[1] = 'M'.code.toByte()
        out[2] = 'V'.code.toByte()
        out[3] = '1'.code.toByte()
        out[4] = type.code.toByte()
        for (i in 0 until 4) {
            out[5 + i] = ((reqId ushr (8 * i)) and 0xff).toByte()
            out[9 + i] = ((length ushr (8 * i)) and 0xff).toByte()
        }
        return out
    }

    @Test
    fun protocolRoundTripsAndReadsMultipleFrames() {
        val hello = VideoProtocol.encodeMessage(VideoMsg.HELLO, 7, VideoProtocol.encodeHello(1, 3))
        val open = VideoProtocol.encodeMessage(
            VideoMsg.OPEN, 8, VideoProtocol.encodeOpen("https://example.test/clip?x=1", "xMusic/1.0"),
        )
        val stream = ByteArrayInputStream(hello + open)
        val first = VideoProtocol.readMessage(stream)
        val second = VideoProtocol.readMessage(stream)
        assertNotNull(first)
        assertNotNull(second)
        assertEquals(VideoMsg.HELLO, first.type)
        assertEquals(7, first.reqId)
        assertContentEquals(VideoProtocol.encodeHello(1, 3), first.payload)
        assertEquals(VideoMsg.OPEN, second.type)
        assertEquals(8, second.reqId)
        assertNull(VideoProtocol.readMessage(stream))

        val ack = ProtoWriter().apply { u32(1); u32(1); u16(1); u16(0) }.toByteArray()
        val decodedAck = VideoProtocol.decodeHelloAck(ack)
        assertEquals(VideoProtocol.HelloAck(1, 1, 1), decodedAck)
        assertNull(VideoProtocol.decodeHelloAck(ack + 1))

        val opened = ProtoWriter().apply { u32(640); u32(360); u64(12345); u16(1); u16(0) }.toByteArray()
        val decodedOpened = VideoProtocol.decodeOpened(opened)
        assertEquals(VideoProtocol.Opened(640, 360, 12345, 1), decodedOpened)

        val error = ProtoWriter().apply { u32(3); u16(4); bytes("fail".toByteArray()) }.toByteArray()
        assertEquals(3 to "fail", VideoProtocol.decodeError(error))
    }

    @Test
    fun frameCodecValidatesDimensionsStrideAndPayloadSize() {
        val pixels = ByteArray(2 * 2 * 4) { (it + 1).toByte() }
        val payload = ProtoWriter().apply {
            u32(4)       // epoch
            u64(250)     // pts
            u32(2)       // width
            u32(2)       // height
            u32(1)       // BGRA
            u32(8)       // stride
            bytes(pixels)
        }.toByteArray()
        val frame = VideoProtocol.decodeFrame(payload)
        assertNotNull(frame)
        assertEquals(4, frame.epoch)
        assertEquals(250L, frame.ptsMs)
        assertEquals(2, frame.width)
        assertEquals(2, frame.height)
        assertEquals(8, frame.stride)
        assertContentEquals(pixels, frame.pixels)

        // Wrong stride.
        val badStride = ProtoWriter().apply {
            u32(0); u64(0); u32(2); u32(2); u32(1); u32(7); bytes(pixels)
        }.toByteArray()
        assertNull(VideoProtocol.decodeFrame(badStride))
        // Wrong pixel count.
        assertNull(VideoProtocol.decodeFrame(payload.copyOf(payload.size - 1)))
        // Wrong format.
        val badFormat = ProtoWriter().apply {
            u32(0); u64(0); u32(2); u32(2); u32(2); u32(8); bytes(pixels)
        }.toByteArray()
        assertNull(VideoProtocol.decodeFrame(badFormat))
        // Zero dimensions.
        val zero = ProtoWriter().apply {
            u32(0); u64(0); u32(0); u32(2); u32(1); u32(0); bytes(ByteArray(0))
        }.toByteArray()
        assertNull(VideoProtocol.decodeFrame(zero))
        assertNull(VideoProtocol.decodeFrame(ByteArray(10)))
    }

    @Test
    fun readMessageRejectsOversizedMalformedAndTruncatedPayloadsBeforeAllocation() {
        val huge = header(VideoMsg.FRAME, 1, VIDEO_MAX_FRAME_PAYLOAD + 1)
        assertFailsWith<VideoProtocolException> {
            VideoProtocol.readMessage(ByteArrayInputStream(huge))
        }
        val controlHuge = header(VideoMsg.OPEN, 1, VIDEO_MAX_CONTROL_PAYLOAD + 1)
        assertFailsWith<VideoProtocolException> {
            VideoProtocol.readMessage(ByteArrayInputStream(controlHuge))
        }
        val badMagic = header(VideoMsg.HELLO, 1, 0).also { it[0] = 'N'.code.toByte() }
        assertFailsWith<VideoProtocolException> {
            VideoProtocol.readMessage(ByteArrayInputStream(badMagic))
        }
        val unknown = header(VideoMsg.HELLO, 1, 0).also { it[4] = 0x55 }
        assertFailsWith<VideoProtocolException> {
            VideoProtocol.readMessage(ByteArrayInputStream(unknown))
        }
        val truncatedHeader = header(VideoMsg.HELLO, 1, 0).copyOf(7)
        assertFailsWith<VideoProtocolException> {
            VideoProtocol.readMessage(ByteArrayInputStream(truncatedHeader))
        }
        val truncatedPayload = header(VideoMsg.HELLO, 1, 8) + ByteArray(3)
        assertFailsWith<VideoProtocolException> {
            VideoProtocol.readMessage(ByteArrayInputStream(truncatedPayload))
        }
        assertEquals(VIDEO_MAX_FRAME_PAYLOAD, VideoProtocol.maxPayloadFor(VideoMsg.FRAME))
        assertEquals(VIDEO_MAX_CONTROL_PAYLOAD, VideoProtocol.maxPayloadFor(VideoMsg.OPEN))
        assertNull(VideoProtocol.readMessage(ByteArrayInputStream(ByteArray(0))))
    }

    @Test
    fun clientValidatesClipUrlAndUserAgentBeforeLaunchingWorker() {
        assertTrue(isValidClipRequestForClient("https://example.test/clip?token=1", "xMusic/1.0"))
        assertFalse(isValidClipRequestForClient("http://example.test/clip", "xMusic/1.0"))
        assertFalse(isValidClipRequestForClient("file:///C:/clip.mp4", "xMusic/1.0"))
        assertFalse(isValidClipRequestForClient("", "xMusic/1.0"))
        assertFalse(isValidClipRequestForClient("https://example.test/" + "a".repeat(9000), "xMusic/1.0"))
        assertFalse(isValidClipRequestForClient("https://user@example.test/clip", "xMusic/1.0"))
        assertFalse(isValidClipRequestForClient("https://example.test/clip\nX: 1", "xMusic/1.0"))
        assertFalse(isValidClipRequestForClient("https://example.test/clip", "bad\r\nUA"))
        assertFalse(isValidClipRequestForClient("https://example.test/clip", ""))
        assertFalse(isValidClipRequestForClient("https://example.test/clip", "a".repeat(VIDEO_MAX_USER_AGENT_LENGTH + 1)))
    }

    @Test
    fun resolvesOnlyVerifiedAbsoluteWorkerExecutable() {
        val dir = Files.createTempDirectory("xmusic-video-worker-test")
        try {
            val exe = dir.resolve("xmusic-video-worker.exe").toAbsolutePath().normalize()
            assertNull(resolveVideoWorkerExecutable(WorkerPathInputs(userDir = dir.toString()), isWindows = true))

            Files.write(exe, byteArrayOf(1, 2, 3))
            assertEquals(exe, resolveVideoWorkerExecutable(WorkerPathInputs(userDir = dir.toString()), isWindows = true))
            // Explicit worker override must be absolute (it is skipped, not resolved against userDir).
            val emptyDir = Files.createTempDirectory("xmusic-video-worker-empty")
            try {
                assertNull(
                    resolveVideoWorkerExecutable(
                        WorkerPathInputs(explicitWorker = "xmusic-video-worker.exe", userDir = emptyDir.toString()),
                        isWindows = true,
                    ),
                )
            } finally {
                Files.deleteIfExists(emptyDir)
            }
            assertEquals(
                exe,
                resolveVideoWorkerExecutable(WorkerPathInputs(explicitWorker = exe.toString()), isWindows = true),
            )
            // Wrong filename is rejected even when the file exists.
            val other = dir.resolve("other.exe")
            Files.write(other, byteArrayOf(1))
            assertNull(
                resolveVideoWorkerExecutable(
                    WorkerPathInputs(explicitDir = other.toString(), userDir = dir.toString()),
                    isWindows = true,
                ),
            )
            assertNull(
                resolveVideoWorkerExecutable(
                    WorkerPathInputs(explicitWorker = other.toString(), userDir = dir.toString()),
                    isWindows = true,
                ),
            )
            // Sibling native dirs and relative directories resolved against userDir.
            assertEquals(
                exe,
                resolveVideoWorkerExecutable(WorkerPathInputs(xcoreDir = dir.toString()), isWindows = true),
            )
            assertEquals(
                exe,
                resolveVideoWorkerExecutable(WorkerPathInputs(smtcDir = dir.toString()), isWindows = true),
            )
            assertEquals(
                exe,
                resolveVideoWorkerExecutable(
                    WorkerPathInputs(explicitDir = ".", userDir = dir.toString()),
                    isWindows = true,
                ),
            )
            // Missing file is honest null.
            Files.delete(exe)
            assertNull(resolveVideoWorkerExecutable(WorkerPathInputs(userDir = dir.toString()), isWindows = true))

            // App image directory (jpackage.app-path) layout: <root>/app/xmusic-video-worker.exe.
            val appDir = dir.resolve("app").also { Files.createDirectories(it) }
            val appExe = appDir.resolve("xmusic-video-worker.exe").toAbsolutePath().normalize()
            Files.write(appExe, byteArrayOf(1))
            assertEquals(
                appExe,
                resolveVideoWorkerExecutable(
                    WorkerPathInputs(appPath = dir.resolve("xMusic.exe").toString(), userDir = dir.toString()),
                    isWindows = true,
                ),
            )
            Files.delete(appExe)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
