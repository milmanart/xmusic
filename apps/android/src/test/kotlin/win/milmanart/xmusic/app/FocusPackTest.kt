package win.milmanart.xmusic.app

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Spec W3, AC4/AC5: the install pipeline and the "installed" rule, on plain files (no Context needed). */
class FocusPackTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun payload(size: Int = 200_000): ByteArray {
        // Poorly compressible on purpose: a truncated .gz must fail mid-stream, not in the header.
        var state = 0x2545F491
        return ByteArray(size) {
            state = state * 1103515245 + 12345
            (state ushr 16).toByte()
        }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun file(name: String, bytes: ByteArray, kind: String = "skel", arch: Int? = 73): FocusPackFile =
        FocusPackFile(
            name = name,
            kind = kind,
            size = bytes.size.toLong(),
            gzSize = gzip(bytes).size.toLong(),
            sha256 = sha256(bytes),
            arch = arch,
        )

    @Test
    fun installWritesTargetAndMarkerAndReportsRawProgress() {
        val bytes = payload()
        val f = file("libQnnHtpV73Skel.so", bytes)
        val target = File(tmp.root, "qnn/${f.name}")
        val seen = ArrayList<Long>()

        installPackFile(ByteArrayInputStream(gzip(bytes)), f, target) { seen.add(it) }

        assertTrue(target.isFile)
        assertEquals(f.size, target.length())
        assertTrue(bytes.contentEquals(target.readBytes()))
        val marker = File(tmp.root, "qnn/${f.name}.sha")
        assertTrue(marker.isFile)
        assertEquals(f.sha256, marker.readText())
        // Raw bytes, cumulatively, up to exactly the declared size.
        assertEquals(f.size, seen.last())
        assertEquals(seen.sorted(), seen)
    }

    @Test
    fun wrongShaThrowsAndLeavesNeitherTargetNorPart() {
        val bytes = payload()
        val f = file("libQnnGpu.so", bytes).copy(sha256 = "0".repeat(64))
        val target = File(tmp.root, "qnn/${f.name}")

        assertFailsWith<IllegalStateException> {
            installPackFile(ByteArrayInputStream(gzip(bytes)), f, target) {}
        }
        assertFalse(target.exists())
        assertFalse(File(tmp.root, "qnn/${f.name}.part").exists())
        assertFalse(File(tmp.root, "qnn/${f.name}.sha").exists())
    }

    @Test
    fun truncatedStreamThrows() {
        val bytes = payload()
        val gz = gzip(bytes)
        val cut = gz.copyOf(gz.size / 2)
        val f = file("libQnnHtpV75Skel.so", bytes)
        val target = File(tmp.root, "qnn/${f.name}")

        assertFailsWith<IOException> {
            installPackFile(ByteArrayInputStream(cut), f, target) {}
        }
        assertFalse(target.exists())
        assertFalse(File(tmp.root, "qnn/${f.name}.part").exists())
    }

    @Test
    fun oversizeStreamThrows() {
        val bytes = payload()
        val f = file("libQnnHtpV73Skel.so", bytes).copy(size = bytes.size - 1L)
        val target = File(tmp.root, "qnn/${f.name}")

        assertFailsWith<IllegalStateException> {
            installPackFile(ByteArrayInputStream(gzip(bytes)), f, target) {}
        }
        assertFalse(target.exists())
        assertFalse(File(tmp.root, "qnn/${f.name}.part").exists())
    }

    @Test
    fun undersizeStreamThrows() {
        val bytes = payload()
        val f = file("libQnnHtpPrepare.so", bytes, kind = "prepare", arch = null)
            .copy(size = bytes.size + 1L)
        val target = File(tmp.root, "qnn/${f.name}")

        assertFailsWith<IllegalStateException> {
            installPackFile(ByteArrayInputStream(gzip(bytes)), f, target) {}
        }
        assertFalse(target.exists())
        assertFalse(File(tmp.root, "qnn/${f.name}.part").exists())
    }

    @Test
    fun installedNeedsTheRightSizeAndHash() {
        val bytes = payload()
        val f = file("inst_hq_4_u16u8.onnx", bytes, kind = "model", arch = null)
        val target = File(tmp.root, "models/inst_hq_4_qnn_u16u8.qa.onnx")

        assertFalse(packFileInstalled(f, target))
        target.parentFile.mkdirs()
        target.writeBytes(bytes)
        // Right size, right bytes, no marker: hashed once and the marker is written (new install).
        assertTrue(packFileInstalled(f, target))
        assertEquals(f.sha256, File(target.parentFile, "${target.name}.sha").readText())

        val marker = File(target.parentFile, "${target.name}.sha")
        marker.writeText("0".repeat(64))
        // A marker that disagrees with the pack entry means the file on disk is not this version.
        assertFalse(packFileInstalled(f, target))
        marker.writeText(f.sha256)

        val short = File(tmp.root, "models/short.onnx").apply { writeBytes(bytes.copyOf(bytes.size - 1)) }
        assertFalse(packFileInstalled(f, short))
    }

    @Test
    fun markerMigrationOfAnOlderExtractedSkel() {
        val bytes = payload()
        val f = file("libQnnHtpV69Skel.so", bytes)
        val target = File(tmp.root, "qnn/${f.name}")
        target.parentFile.mkdirs()
        target.writeBytes(bytes)
        val marker = File(target.parentFile, "${target.name}.sha")
        assertFalse(marker.exists())

        // AC5: an old extraction (right size, no marker) is accepted after one hash and gets its marker.
        assertTrue(packFileInstalled(f, target))
        assertEquals(f.sha256, marker.readText())
        assertTrue(packFileInstalled(f, target))

        // Same size but different bytes: the migration hash refuses it and writes no marker.
        val other = File(tmp.root, "qnn/other.so").apply { writeBytes(ByteArray(bytes.size) { 7 }) }
        assertFalse(packFileInstalled(f, other))
        assertFalse(File(other.parentFile, "${other.name}.sha").exists())
    }

    @Test
    fun manifestNeedsVersionOneHttpsAndSafeEntries() {
        val good = """
            {"version":1,"base":"https://xmusic.milmanart.win/updates/focus/","qnn":"2.52.0",
             "extra":true,
             "files":[{"name":"libQnnGpu.so","kind":"gpu","size":10,"gzSize":9,
                       "sha256":"${"a".repeat(64)}","arch":null}]}
        """.trimIndent()
        val manifest = assertNotNull(parseFocusPackManifest(good))
        assertEquals("libQnnGpu.so", manifest.files.single().name)
        assertEquals("2.52.0", manifest.qnn)

        assertNull(parseFocusPackManifest("not json"))
        assertNull(parseFocusPackManifest(good.replace("\"version\":1", "\"version\":2")))
        assertNull(parseFocusPackManifest(good.replace("https://", "http://")))
        assertNull(parseFocusPackManifest(good.replace("a".repeat(64), "A".repeat(64))))
        assertNull(parseFocusPackManifest(good.replace("libQnnGpu.so", "../libQnnGpu.so")))
        assertNull(parseFocusPackManifest(good.replace("libQnnGpu.so", "qnn/libQnnGpu.so")))
        assertNull(parseFocusPackManifest(good.replace("a".repeat(64), "a".repeat(63))))
        assertNull(parseFocusPackManifest(good.replace("\"gzSize\":9", "\"gzSize\":0")))
        val dup = good.replace(
            "\"arch\":null}]}",
            "\"arch\":null},{\"name\":\"libQnnGpu.so\",\"kind\":\"skel\",\"size\":10,\"gzSize\":9,\"sha256\":\"${"b".repeat(64)}\",\"arch\":73}]}",
        )
        assertNull(parseFocusPackManifest(dup))
    }

    @Test
    fun compressedStreamExceedingGzSizeThrows() {
        val bytes = payload()
        val gz = gzip(bytes)
        val f = file("libQnnHtpV75Skel.so", bytes).copy(gzSize = gz.size - 5L)
        val target = File(tmp.root, "qnn/${f.name}")

        assertFailsWith<IOException> {
            installPackFile(ByteArrayInputStream(gz), f, target) {}
        }
        assertFalse(target.exists())
        assertFalse(tmp.root.resolve("qnn").listFiles().orEmpty().any { it.name.endsWith(".part") })
    }
}
