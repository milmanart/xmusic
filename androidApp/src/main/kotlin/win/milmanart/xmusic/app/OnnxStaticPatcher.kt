package win.milmanart.xmusic.app

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Low-memory protobuf wire rewriter that freezes a dynamic `batch_size` symbolic dimension on ONNX graph
 * inputs/outputs/value_info into static `1`. Required for Qualcomm QNN HTP/GPU & Android NNAPI, which reject
 * graphs with dynamic batch dimensions while keeping the 59 MB model weights untouched on disk.
 */
object OnnxStaticPatcher {
    private const val WIRE_VARINT = 0
    private const val WIRE_FIXED64 = 1
    private const val WIRE_LEN = 2
    private const val WIRE_FIXED32 = 5
    private const val MAX_VALUE_INFO_BYTES = 16L * 1024L * 1024L

    private data class SliceReplacement(val start: Long, val end: Long, val replacement: ByteArray)

    /**
     * Produces [dst] from [src] with `dim_param == dimName` replaced by `dim_value = batchSize`.
     * Returns true if at least one dynamic dimension was rewritten into [dst]; false if [src] had none
     * (in which case [dst] is NOT created and [src] is already static).
     */
    fun freezeBatchSize(src: File, dst: File, dimName: String = "batch_size", batchSize: Long = 1L): Boolean {
        val tmp = File(dst.parentFile, "${dst.name}.${System.nanoTime()}.tmp")
        tmp.delete()
        var graphLenOffset = -1L
        var graphValStart = -1L
        var oldGraphLen = 0L
        var graphDelta = 0L
        val replacements = ArrayList<SliceReplacement>(4)

        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            while (raf.filePointer < fileLen) {
                val tag = readVarintRaf(raf)
                val field = (tag ushr 3).toInt()
                val wt = (tag and 7L).toInt()
                if (field == 7 && wt == WIRE_LEN) {
                    graphLenOffset = raf.filePointer
                    oldGraphLen = readVarintRaf(raf)
                    graphValStart = raf.filePointer
                    if (oldGraphLen < 0L || oldGraphLen > fileLen - graphValStart) {
                        throw IOException("invalid protobuf graph length $oldGraphLen")
                    }
                    val graphEnd = graphValStart + oldGraphLen
                    while (raf.filePointer < graphEnd) {
                        val itemStart = raf.filePointer
                        val gTag = readVarintRaf(raf)
                        val gField = (gTag ushr 3).toInt()
                        val gWt = (gTag and 7L).toInt()
                        if ((gField == 11 || gField == 12 || gField == 13) && gWt == WIRE_LEN) {
                            val itemLenL = readVarintRaf(raf)
                            val rem = graphEnd - raf.filePointer
                            if (itemLenL < 0L || itemLenL > rem || itemLenL > MAX_VALUE_INFO_BYTES) {
                                throw IOException("invalid ValueInfoProto length $itemLenL")
                            }
                            val payload = ByteArray(itemLenL.toInt())
                            raf.readFully(payload)
                            val itemEnd = raf.filePointer
                            val patched = patchMsg(payload, 0, payload.size, level = 2, dimName, batchSize)
                            if (patched != null) {
                                val out = ByteArrayOutputStream(16 + patched.size)
                                writeVarint(out, gTag)
                                writeVarint(out, patched.size.toLong())
                                out.write(patched)
                                val repBytes = out.toByteArray()
                                replacements.add(SliceReplacement(itemStart, itemEnd, repBytes))
                                graphDelta += repBytes.size.toLong() - (itemEnd - itemStart)
                            }
                        } else {
                            skipFieldRaf(raf, gWt, graphEnd)
                        }
                    }
                    break
                } else {
                    skipFieldRaf(raf, wt, fileLen)
                }
            }
        }

        if (replacements.isEmpty() || graphLenOffset < 0L) {
            return false
        }

        val newGraphLenBytes = ByteArrayOutputStream(10).also { writeVarint(it, oldGraphLen + graphDelta) }.toByteArray()
        try {
            RandomAccessFile(src, "r").use { raf ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    copyRange(raf, out, 0L, graphLenOffset, buf)
                    out.write(newGraphLenBytes)
                    var cursor = graphValStart
                    for (r in replacements) {
                        copyRange(raf, out, cursor, r.start, buf)
                        out.write(r.replacement)
                        cursor = r.end
                    }
                    copyRange(raf, out, cursor, raf.length(), buf)
                }
            }
            dst.delete()
            if (!tmp.renameTo(dst)) {
                throw IOException("could not rename patched model into place")
            }
            return true
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    /**
     * Rewrites nested ONNX protobuf messages in-memory starting at level 2 (`ValueInfoProto`):
     * - level 2 (`ValueInfoProto`): field 2 (`type`)
     * - level 3 (`TypeProto`): field 1 (`tensor_type`)
     * - level 4 (`TypeProto.Tensor`): field 2 (`shape`)
     * - level 5 (`TensorShapeProto`): field 1 (`dim`)
     * - level 6 (`TensorShapeProto.Dimension`): field 2 (`dim_param`) -> field 1 (`dim_value = batchSize`)
     * Returns null if nothing changed in this subtree.
     */
    private fun patchMsg(
        buf: ByteArray,
        start: Int,
        end: Int,
        level: Int,
        dimName: String,
        batchSize: Long,
    ): ByteArray? {
        val out = ByteArrayOutputStream(end - start)
        var pos = start
        var changed = false
        val targetBytes = dimName.encodeToByteArray()

        while (pos < end) {
            val tagStart = pos
            val (tag, afterTag) = readVarintBuf(buf, pos, end)
            pos = afterTag
            val field = (tag ushr 3).toInt()
            val wt = (tag and 7L).toInt()
            when (wt) {
                WIRE_VARINT -> {
                    val (_, afterVal) = readVarintBuf(buf, pos, end)
                    out.write(buf, tagStart, afterVal - tagStart)
                    pos = afterVal
                }
                WIRE_FIXED64 -> {
                    if (end - pos < 8) throw IOException("truncated fixed64")
                    pos += 8
                    out.write(buf, tagStart, pos - tagStart)
                }
                WIRE_FIXED32 -> {
                    if (end - pos < 4) throw IOException("truncated fixed32")
                    pos += 4
                    out.write(buf, tagStart, pos - tagStart)
                }
                WIRE_LEN -> {
                    val (lenL, valStart) = readVarintBuf(buf, pos, end)
                    if (lenL < 0L || lenL > (end - valStart).toLong()) {
                        throw IOException("invalid nested protobuf length $lenL")
                    }
                    val valEnd = valStart + lenL.toInt()
                    val recurse = (level == 2 && field == 2) ||
                        (level == 3 && field == 1) ||
                        (level == 4 && field == 2) ||
                        (level == 5 && field == 1)
                    if (level == 6 && field == 2 && sliceEquals(buf, valStart, valEnd, targetBytes)) {
                        writeVarint(out, (1L shl 3) or WIRE_VARINT.toLong())
                        writeVarint(out, batchSize)
                        changed = true
                    } else if (recurse) {
                        val sub = patchMsg(buf, valStart, valEnd, level + 1, dimName, batchSize)
                        if (sub != null) {
                            writeVarint(out, tag)
                            writeVarint(out, sub.size.toLong())
                            out.write(sub)
                            changed = true
                        } else {
                            out.write(buf, tagStart, valEnd - tagStart)
                        }
                    } else {
                        out.write(buf, tagStart, valEnd - tagStart)
                    }
                    pos = valEnd
                }
                else -> error("unsupported protobuf wire type $wt at $tagStart")
            }
        }
        return if (changed) out.toByteArray() else null
    }

    private fun sliceEquals(buf: ByteArray, start: Int, end: Int, target: ByteArray): Boolean {
        if (end - start != target.size) return false
        for (i in target.indices) {
            if (buf[start + i] != target[i]) return false
        }
        return true
    }

    private fun copyRange(raf: RandomAccessFile, out: FileOutputStream, start: Long, end: Long, buf: ByteArray) {
        if (end <= start) return
        raf.seek(start)
        var rem = end - start
        while (rem > 0L) {
            val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
            if (n <= 0) error("unexpected EOF while patching ONNX model")
            out.write(buf, 0, n)
            rem -= n
        }
    }

    private fun skipFieldRaf(raf: RandomAccessFile, wt: Int, limit: Long) {
        when (wt) {
            WIRE_VARINT -> readVarintRaf(raf)
            WIRE_FIXED64 -> {
                if (limit - raf.filePointer < 8L) throw IOException("truncated fixed64")
                raf.seek(raf.filePointer + 8L)
            }
            WIRE_FIXED32 -> {
                if (limit - raf.filePointer < 4L) throw IOException("truncated fixed32")
                raf.seek(raf.filePointer + 4L)
            }
            WIRE_LEN -> {
                val len = readVarintRaf(raf)
                if (len < 0L || len > limit - raf.filePointer) throw IOException("invalid length $len")
                raf.seek(raf.filePointer + len)
            }
            else -> error("unsupported protobuf wire type $wt at ${raf.filePointer}")
        }
    }

    private fun readVarintRaf(raf: RandomAccessFile): Long {
        var res = 0L
        var shift = 0
        while (true) {
            if (shift >= 64) throw IOException("malformed varint")
            val b = raf.read()
            if (b < 0) error("unexpected EOF reading varint")
            res = res or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return res
            shift += 7
        }
    }

    private fun readVarintBuf(buf: ByteArray, start: Int, end: Int): Pair<Long, Int> {
        var pos = start
        var res = 0L
        var shift = 0
        while (true) {
            if (pos >= end || shift >= 64) throw IOException("truncated or malformed varint")
            val b = buf[pos++].toInt() and 0xFF
            res = res or ((b.toLong() and 0x7FL) shl shift)
            if ((b and 0x80) == 0) return res to pos
            shift += 7
        }
    }

    private fun writeVarint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (true) {
            val b = (v and 0x7FL).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(b)
                return
            }
            out.write(b or 0x80)
        }
    }
}
