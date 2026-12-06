package win.milmanart.xmusic.app

import java.io.ByteArrayOutputStream
import java.io.File
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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

    private fun fieldBytes(field: Int, bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(varint((field.toLong() shl 3) or 2L))
        out.write(varint(bytes.size.toLong()))
        out.write(bytes)
        return out.toByteArray()
    }

    private fun fieldVarint(field: Int, value: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(varint((field.toLong() shl 3) or 0L))
        out.write(varint(value))
        return out.toByteArray()
    }

    private fun buildSyntheticModel(dynamicBatch: Boolean): ByteArray {
        val dim0 = if (dynamicBatch) {
            fieldBytes(2, "batch_size".encodeToByteArray())
        } else {
            fieldVarint(1, 1L)
        }
        val dim1 = fieldVarint(1, 4L)
        val shape = byteArrayOf(*fieldBytes(1, dim0), *fieldBytes(1, dim1))
        val tensorType = byteArrayOf(*fieldVarint(1, 1L), *fieldBytes(2, shape))
        val typeProto = fieldBytes(1, tensorType)
        val viIn = byteArrayOf(*fieldBytes(1, "input".encodeToByteArray()), *fieldBytes(2, typeProto))
        val viOut = byteArrayOf(*fieldBytes(1, "output".encodeToByteArray()), *fieldBytes(2, typeProto))
        val dummyWeights = fieldBytes(5, ByteArray(200) { (it and 0xFF).toByte() })
        val graph = byteArrayOf(
            *dummyWeights,
            *fieldBytes(11, viIn),
            *fieldBytes(12, viOut),
        )
        return byteArrayOf(*fieldVarint(1, 6L), *fieldBytes(7, graph))
    }

    @Test
    fun rewritesDynamicBatchToStaticAndLeavesWeightsExact() {
        val dyn = tmp.newFile("dyn.onnx").apply { writeBytes(buildSyntheticModel(dynamicBatch = true)) }
        val out = File(tmp.root, "static.onnx")
        assertTrue(OnnxStaticPatcher.freezeBatchSize(dyn, out))
        val expected = buildSyntheticModel(dynamicBatch = false)
        assertEquals(expected.size.toLong(), out.length())
        assertTrue(expected.contentEquals(out.readBytes()))
        // Second pass finds no dynamic dim_param and leaves it alone.
        assertFalse(OnnxStaticPatcher.freezeBatchSize(out, File(tmp.root, "noop.onnx")))
    }

    @Test
    fun freezesRealModelWhenPresentInRepo() {
        val candidates = listOf(
            File("models/UVR-MDX-NET-Inst_HQ_4.onnx"),
            File("../models/UVR-MDX-NET-Inst_HQ_4.onnx"),
            File("../../models/UVR-MDX-NET-Inst_HQ_4.onnx"),
        )
        val raw = candidates.firstOrNull { it.isFile && it.length() > 50_000_000L } ?: return
        val staticOut = File(tmp.root, "real_static.onnx")
        assertTrue(OnnxStaticPatcher.freezeBatchSize(raw, staticOut))
        assertEquals(raw.length() - 20L, staticOut.length())
        val txt = staticOut.readBytes().toString(Charsets.ISO_8859_1)
        assertFalse(txt.contains("batch_size"))
    }
}
