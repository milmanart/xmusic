package win.milmanart.xmusic.app

import android.content.Context
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import io.ktor.utils.io.jvm.javaio.toInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.xlog

/** One payload of the Focus pack: name = SHA-256 of the raw file (also its URL stem on the server). */
@Serializable
data class FocusPackFile(
    val name: String,
    val kind: String,
    val size: Long,
    val gzSize: Long,
    val sha256: String,
    val arch: Int? = null,
)

/** `assets/focus-pack.json`: what the APK carries instead of the 85 MB of Snapdragon-NPU payload. */
@Serializable
data class FocusPackManifest(
    val version: Int,
    val base: String,
    val qnn: String,
    val files: List<FocusPackFile>,
)

/**
 * The on-demand Focus payload (spec W3, AC4/AC5): downloads gzipped NPU libraries and the quantized model
 * from `https://xmusic.milmanart.win/updates/focus/<sha256>.gz`, verifies the raw size and SHA-256 and only
 * then puts the file in place. Nothing is downloaded before the user says Yes (AC7 is the caller's part).
 */
class FocusPack(private val context: Context, private val http: HttpClient) {
    /** Parsed once from `assets/focus-pack.json`; null when absent or when any entry breaks the rules. */
    val manifest: FocusPackManifest? by lazy {
        runCatching { context.assets.open(MANIFEST_ASSET).bufferedReader().use { it.readText() } }
            .getOrNull()
            ?.let(::parseFocusPackManifest)
    }

    /** prepare, gpu and the skels land here (they are loaded by name / `System.load`). */
    val libDir: File get() = File(context.filesDir, LIB_DIR)

    /** The quantized model has a fixed file name the engine expects, whatever it is called in the pack. */
    fun fileFor(f: FocusPackFile): File {
        val dir = if (f.kind == KIND_MODEL || f.kind == KIND_TFLITE) File(context.filesDir, MODELS_DIR) else libDir
        dir.mkdirs()
        return File(dir, when (f.kind) {
            KIND_MODEL -> MODEL_FILE
            KIND_TFLITE -> TFLITE_FILE
            else -> f.name
        })
    }

    val model: FocusPackFile? get() = manifest?.files?.firstOrNull { it.kind == KIND_MODEL }

    /** The FP16 TFLite model for LiteRT (GPU everywhere, NPU on listed MediaTek). */
    val liteModel: FocusPackFile? get() = manifest?.files?.firstOrNull { it.kind == KIND_TFLITE }

    /**
     * What the NPU path needs: prepare + model + the skel for [arch] (null or an unknown arch means every skel).
     * The GPU backend is not part of it: the NPU path falls back to the CPU, never to QNN GPU.
     */
    fun required(arch: Int?): List<FocusPackFile> {
        val files = manifest?.files.orEmpty()
        val skels = files.filter { it.kind == KIND_SKEL }
        val chosen = if (arch == null) skels else skels.filter { it.arch == arch }.ifEmpty { skels }
        return files.filter { it.kind == KIND_PREPARE || it.kind == KIND_MODEL } + chosen
    }

    fun isInstalled(f: FocusPackFile): Boolean = packFileInstalled(f, fileFor(f))

    fun missing(files: List<FocusPackFile>): List<FocusPackFile> = files.filterNot(::isInstalled)

    /** Installs one .gz stream into [target] (gunzip, size, SHA-256, `<target>.part`, `<target>.sha`). */
    internal fun install(input: InputStream, f: FocusPackFile, target: File, progress: (Long) -> Unit) =
        installPackFile(input, f, target, progress)

    /** Streams every entry's .gz and installs it; progress is raw bytes over the sum of raw sizes. */
    suspend fun download(files: List<FocusPackFile>, progress: (done: Long, total: Long) -> Unit) {
        val pack = manifest ?: error("focus pack manifest is unavailable")
        val total = files.sumOf { it.size }
        var done = 0L
        progress(0L, total)
        withContext(Dispatchers.IO) {
            for (f in files) {
                val target = fileFor(f)
                val before = done
                http.prepareGet(pack.base + f.sha256 + ".gz") {
                    header(HttpHeaders.UserAgent, "xMusic-Android")
                }.execute { resp ->
                    if (!resp.status.isSuccess()) error("focus pack HTTP ${resp.status.value}")
                    resp.bodyAsChannel().toInputStream().use { input ->
                        install(input, f, target) { n -> progress(before + n, total) }
                    }
                }
                done += f.size
                progress(done, total)
            }
        }
    }

    @Volatile private var prepareLoaded = false
    @Volatile private var gpuLoaded = false

    /** Loads prepare, then gpu, from [libDir]; idempotent. True only when prepare (the HTP library) is in. */
    fun preload(): Boolean {
        val pack = manifest ?: return false
        val prepare = pack.files.firstOrNull { it.kind == KIND_PREPARE }
        if (prepare != null && !prepareLoaded) {
            if (isInstalled(prepare)) prepareLoaded = loadLibrary(prepare)
        }
        val gpu = pack.files.firstOrNull { it.kind == KIND_GPU }
        if (gpu != null && !gpuLoaded) {
            if (isInstalled(gpu)) gpuLoaded = loadLibrary(gpu)
        }
        return prepareLoaded
    }

    private fun loadLibrary(f: FocusPackFile): Boolean = try {
        val file = fileFor(f)
        // The marker is only a cache: code is hashed again right before it runs, and Android wants it read-only.
        if (file.length() != f.size || sha256Hex(file) != f.sha256) {
            packMarkerFile(file).delete()
            error("hash mismatch, removed")
        }
        file.setReadOnly()
        System.load(file.absolutePath)
        xlog("focusPack: preload ${f.name} ok")
        true
    } catch (e: UnsatisfiedLinkError) {
        xlog("focusPack: preload ${f.name} failed (${e.message})")
        false
    } catch (e: SecurityException) {
        xlog("focusPack: preload ${f.name} failed (${e.message})")
        false
    } catch (e: Exception) {
        xlog("focusPack: preload ${f.name} failed (${e.message})")
        false
    }

    private companion object {
        const val MANIFEST_ASSET = "focus-pack.json"
        const val LIB_DIR = "qnn"
        const val MODELS_DIR = "models"
        const val MODEL_FILE = "inst_hq_4_qnn_u16u8.qa.onnx"
        const val TFLITE_FILE = "inst_hq_4_fp16.tflite"
    }
}

internal const val KIND_PREPARE = "prepare"
internal const val KIND_GPU = "gpu"
internal const val KIND_SKEL = "skel"
internal const val KIND_MODEL = "model"
internal const val KIND_TFLITE = "tflite"

private const val BUFFER_BYTES = 64 * 1024
private val PackJson = Json { ignoreUnknownKeys = true }
private val Sha256Hex = Regex("^[0-9a-f]{64}$")

/** Null for bad JSON, an unknown version, a non-HTTPS base or an entry whose name/hash is unsafe. */
internal fun parseFocusPackManifest(text: String): FocusPackManifest? {
    val manifest = runCatching { PackJson.decodeFromString(FocusPackManifest.serializer(), text) }.getOrNull()
        ?: return null
    if (manifest.version != 1) return null
    if (!manifest.base.startsWith("https://")) return null
    if (manifest.files.map { it.name }.toSet().size != manifest.files.size) return null
    val ok = manifest.files.all { f ->
        f.size > 0L && f.gzSize > 0L && f.name.isNotEmpty() && !f.name.contains('/') && !f.name.contains("..") &&
            Sha256Hex.matches(f.sha256)
    }
    return if (ok) manifest else null
}

internal class BoundedInputStream(
    private val delegate: InputStream,
    private var remaining: Long,
) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0L) throw java.io.IOException("focus pack stream exceeded limit")
        val b = delegate.read()
        if (b >= 0) remaining--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (remaining <= 0L) throw java.io.IOException("focus pack stream exceeded limit")
        val cap = minOf(len.toLong(), remaining).toInt()
        val n = delegate.read(b, off, cap)
        if (n > 0) remaining -= n
        return n
    }

    override fun close() = delegate.close()
}

/** The marker recording which sha256 the target holds (AC5). */
internal fun packMarkerFile(target: File): File = File(target.parentFile, target.name + ".sha")

/**
 * AC4: gunzip [input] into `<target>.part`, refuse more bytes than [f.size], check the exact size and the
 * SHA-256 of the raw bytes, then rename into place and write the marker. Any failure deletes the part file
 * and rethrows; [progress] sees the running raw byte count of this file.
 */
internal fun installPackFile(input: InputStream, f: FocusPackFile, target: File, progress: (Long) -> Unit) {
    val dir = target.parentFile ?: error("focus pack target has no directory")
    if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) error("focus pack directory is not writable")
    val part = File(dir, "${target.name}.${System.nanoTime()}.part")
    part.delete()
    val digest = MessageDigest.getInstance("SHA-256")
    var done = 0L
    try {
        GZIPInputStream(BoundedInputStream(input, f.gzSize)).use { gz ->
            FileOutputStream(part).use { out ->
                val buf = ByteArray(BUFFER_BYTES)
                while (true) {
                    val n = gz.read(buf)
                    if (n < 0) break
                    if (n == 0) continue
                    done += n
                    if (done > f.size) error("focus pack ${f.name} is larger than ${f.size} bytes")
                    out.write(buf, 0, n)
                    digest.update(buf, 0, n)
                    progress(done)
                }
            }
        }
        if (done != f.size) error("focus pack ${f.name} size $done != ${f.size}")
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (hex != f.sha256) error("focus pack ${f.name} SHA-256 mismatch")
        // A stale marker must never vouch for the new bytes, even if the process dies right after the rename.
        packMarkerFile(target).delete()
        if (!part.setReadOnly()) xlog("focusPack: could not set read-only on ${part.name}")
        if (!part.renameTo(target)) {
            target.delete()
            if (!part.renameTo(target)) throw java.io.IOException("cannot move ${part.name} to ${target.name}")
        }
        packMarkerFile(target).writeText(f.sha256)
    } catch (t: Throwable) {
        part.delete()
        throw t
    }
}

/**
 * AC5: target exists with the declared length and the marker holds the declared sha256. A target of the
 * right size without a marker (a skel an older version extracted) is hashed once and gets its marker.
 */
internal fun packFileInstalled(f: FocusPackFile, target: File): Boolean {
    if (!target.isFile || target.length() != f.size) return false
    val marker = packMarkerFile(target)
    val marked = runCatching { if (marker.isFile) marker.readText().trim() else null }.getOrNull()
    if (marked != null) return marked == f.sha256
    val hex = runCatching { sha256Hex(target) }.getOrNull() ?: return false
    if (hex != f.sha256) return false
    runCatching {
        marker.parentFile?.mkdirs()
        marker.writeText(f.sha256)
    }
    return true
}

/** SHA-256 of a file's bytes, lowercase hex (the pack's naming scheme). */
internal fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(BUFFER_BYTES)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) digest.update(buf, 0, n)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
