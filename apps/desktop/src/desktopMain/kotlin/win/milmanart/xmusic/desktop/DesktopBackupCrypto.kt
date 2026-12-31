package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import win.milmanart.xmusic.personalization.AnalyticsSnapshot
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Thrown when a backup exceeds the uncompressed or compressed size limit (subclass of [IllegalArgumentException]). */
class BackupTooLargeException(message: String) : IllegalArgumentException(message)

/**
 * Portable password-based AEAD backup for analytics snapshots, byte-compatible with the Android host's
 * `AnalyticsBackupCrypto` (PBKDF2WithHmacSHA256 + AES-256-GCM over gzipped JSON, `XMBK1` header), so a backup exported
 * on the phone restores on the desktop and vice versa. No device-bound key: the backup restores on any machine.
 * Excludes auth sessions, Connect credentials, cookies, general prefs and raw PCM by construction.
 */
object DesktopBackupCrypto {
    private val MAGIC = byteArrayOf('X'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val TAG_BYTES = TAG_BITS / 8
    private const val ITERATIONS = 200_000
    private const val KEY_BITS = 256
    internal const val HEADER_BYTES = 5 + 4 + SALT_BYTES + IV_BYTES // magic + iterations + salt + iv = 37
    internal const val MAX_UNCOMPRESSED_BYTES = 33_554_432 // 32 MiB
    internal const val MAX_BLOB_BYTES = 33_555_456 // 32 MiB + 1024
    internal const val MAX_COMPRESSED_BYTES = MAX_BLOB_BYTES - HEADER_BYTES - TAG_BYTES // 33_555_403
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun encrypt(snapshot: AnalyticsSnapshot, password: CharArray): ByteArray {
        require(password.size >= 4) { "password too short" }
        return encryptStream(password) { out ->
            val plain = json.encodeToString(AnalyticsSnapshot.serializer(), snapshot).toByteArray(Charsets.UTF_8)
            out.write(plain)
        }
    }

    /**
     * Streams plain bytes into gzip with both limits enforced before sealing:
     * - at most [MAX_UNCOMPRESSED_BYTES] UTF-8 plain bytes (counted before compression);
     * - at most [MAX_BLOB_BYTES] - 37-byte header - 16-byte tag gzip bytes.
     * Throws [BackupTooLargeException] on overflow. Gzip is closed before the AEAD seal; XMBK1 parameters are unchanged.
     */
    fun encryptStream(password: CharArray, writePlain: (OutputStream) -> Unit): ByteArray {
        require(password.size >= 4) { "password too short" }
        val compressed = BoundedByteArrayOutputStream(MAX_COMPRESSED_BYTES)
        GZIPOutputStream(compressed).use { gzip ->
            val limited = PlainLimitOutputStream(gzip, MAX_UNCOMPRESSED_BYTES)
            writePlain(limited)
        }
        val gz = compressed.toByteArray()
        if (gz.size > MAX_COMPRESSED_BYTES) throw BackupTooLargeException("backup exceeds size limit")
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val key = deriveKey(password, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(headerBytes(salt, iv, ITERATIONS))
        val ct = cipher.doFinal(gz)
        val buf = ByteBuffer.allocate(HEADER_BYTES + ct.size)
        buf.put(MAGIC)
        buf.putInt(ITERATIONS)
        buf.put(salt)
        buf.put(iv)
        buf.put(ct)
        return buf.array()
    }

    fun decrypt(blob: ByteArray, password: CharArray): AnalyticsSnapshot {
        val minSize = MAGIC.size + 4 + SALT_BYTES + IV_BYTES + 16
        require(blob.size >= minSize) { "backup file too short" }
        require(blob.size <= MAX_UNCOMPRESSED_BYTES + 1024) { "backup file too large" }
        for (i in MAGIC.indices) {
            require(blob[i] == MAGIC[i]) { "invalid backup header" }
        }
        val buf = ByteBuffer.wrap(blob)
        buf.position(MAGIC.size)
        val iters = buf.int
        require(iters in 10_000..1_000_000) { "invalid kdf iterations" }
        val salt = ByteArray(SALT_BYTES).also { buf.get(it) }
        val iv = ByteArray(IV_BYTES).also { buf.get(it) }
        val ct = ByteArray(buf.remaining()).also { buf.get(it) }
        val key = deriveKey(password, salt, iters)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(headerBytes(salt, iv, iters))
        val gz = cipher.doFinal(ct)
        val plain = GZIPInputStream(ByteArrayInputStream(gz)).use { input ->
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8192)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                require(total <= MAX_UNCOMPRESSED_BYTES) { "decompressed backup exceeds limit" }
                out.write(chunk, 0, n)
            }
            out.toByteArray()
        }
        val snap = json.decodeFromString(AnalyticsSnapshot.serializer(), plain.decodeToString())
        require(snap.formatVersion == 1) { "unsupported backup formatVersion ${snap.formatVersion}" }
        return snap
    }

    private fun headerBytes(salt: ByteArray, iv: ByteArray, iters: Int): ByteArray =
        ByteBuffer.allocate(HEADER_BYTES)
            .put(MAGIC).putInt(iters).put(salt).put(iv).array()

    private fun deriveKey(password: CharArray, salt: ByteArray, iters: Int): SecretKeySpec =
        deriveKeyObserved(password, salt, iters) { }

    internal fun deriveKeyObserved(
        password: CharArray,
        salt: ByteArray,
        iters: Int,
        observeRaw: (ByteArray) -> Unit,
    ): SecretKeySpec {
        val spec = PBEKeySpec(password, salt, iters, KEY_BITS)
        return try {
            val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
            try {
                observeRaw(raw)
                // SecretKeySpec copies the key bytes; zero the raw derived array before returning.
                SecretKeySpec(raw, "AES")
            } finally {
                raw.fill(0)
            }
        } finally {
            spec.clearPassword()
        }
    }

    /** Counts UTF-8 bytes passed by the producer before they reach the gzip stream and aborts on overflow. */
    private class PlainLimitOutputStream(
        private val out: OutputStream,
        private val limit: Int,
    ) : OutputStream() {
        private var total = 0L

        override fun write(b: Int) {
            if (total + 1L > limit) throw BackupTooLargeException("snapshot exceeds size limit")
            out.write(b)
            total++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off + len > b.size || off + len < 0) throw IndexOutOfBoundsException()
            if (total + len.toLong() > limit) throw BackupTooLargeException("snapshot exceeds size limit")
            out.write(b, off, len)
            total += len
        }

        override fun flush() {
            out.flush()
        }
    }

    /** Fixed-capacity gzip sink; rejects the write that would exceed [limit] with [BackupTooLargeException]. */
    private class BoundedByteArrayOutputStream(private val limit: Int) : ByteArrayOutputStream() {
        override fun write(b: Int) {
            if (count.toLong() + 1L > limit) throw BackupTooLargeException("backup exceeds size limit")
            super.write(b)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (off < 0 || len < 0 || off + len > b.size || off + len < 0) throw IndexOutOfBoundsException()
            if (count.toLong() + len.toLong() > limit) throw BackupTooLargeException("backup exceeds size limit")
            super.write(b, off, len)
        }
    }
}
