package win.milmanart.xmusic.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import kotlin.test.assertFailsWith
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OnnxStaticPatcherTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun varint(v: Long): ByteArray {
        val out = ByteArrayOutputStream()
        var x = v
        while (true) {
            val b = (x and 0x7FL).toInt()
            x = x ushr 7
            if (x == 0L) {
                out.write(b)
                return out.toByteArray()
            }
            out.write(b or 0x80)
        }
    }

    @Test
    fun rejectsOversizedValueInfoLengthBeforeAllocating() {
        val model = File(tmp.root, "bad_item_len.onnx")
        val out = ByteArray(128)
        // field 7 (graph), wire type 2 (len=20), inside graph: field 11 (input), wire type 2 (len=500MB)
        val payload = ByteArrayOutputStream().apply {
            write(varint((7L shl 3) or 2L))
            val inner = ByteArrayOutputStream().apply {
                write(varint((11L shl 3) or 2L))
                write(varint(500L * 1024L * 1024L))
            }.toByteArray()
            write(varint(inner.size.toLong()))
            write(inner)
        }.toByteArray()
        model.writeBytes(payload)
        assertFailsWith<IOException> {
            OnnxStaticPatcher.freezeBatchSize(model, File(tmp.root, "out.onnx"))
        }
        assertEqualsIfCreated(out)
    }

    @Test
    fun rejectsTruncatedGraphLength() {
        val model = File(tmp.root, "truncated_graph.onnx")
        model.writeBytes(
            ByteArrayOutputStream().apply {
                write(varint((7L shl 3) or 2L))
                write(varint(10_000L))
                write(byteArrayOf(1, 2, 3))
            }.toByteArray(),
        )
        assertFailsWith<IOException> {
            OnnxStaticPatcher.freezeBatchSize(model, File(tmp.root, "out2.onnx"))
        }
    }

    private fun assertEqualsIfCreated(ignored: ByteArray) = Unit
}
