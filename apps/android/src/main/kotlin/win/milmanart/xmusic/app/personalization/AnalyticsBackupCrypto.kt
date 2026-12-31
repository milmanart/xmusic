package win.milmanart.xmusic.app.personalization

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.personalization.AnalyticsSnapshot

/**
 * Portable password-based AEAD backup for analytics snapshots (PBKDF2WithHmacSHA256 + AES-256-GCM over gzipped JSON).
 * Never uses a device-bound Keystore key so backups can be restored on another phone after reinstall.
 * Excludes auth sessions, Connect credentials, cookies, general prefs, raw sensors, and PCM by construction.
 */
object AnalyticsBackupCrypto {
    private val MAGIC = byteArrayOf('X'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte(), '1'.code.toByte())
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BITS = 128
    private const val ITERATIONS = 200_000
    private const val KEY_BITS = 256
    private const val MAX_UNCOMPRESSED_BYTES = 32 * 1024 * 1024
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    fun encrypt(snapshot: AnalyticsSnapshot, password: CharArray): ByteArray {
        require(password.size >= 4) { "password too short" }
        val plain = json.encodeToString(AnalyticsSnapshot.serializer(), snapshot).encodeToByteArray()
        require(plain.size <= MAX_UNCOMPRESSED_BYTES) { "snapshot exceeds size limit" }
        val gz = ByteArrayOutputStream().use { out ->
            GZIPOutputStream(out).use { it.write(plain) }
            out.toByteArray()
        }
        val rng = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also { rng.nextBytes(it) }
        val iv = ByteArray(IV_BYTES).also { rng.nextBytes(it) }
        val key = deriveKey(password, salt, ITERATIONS)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BITS, iv))
        cipher.updateAAD(headerBytes(salt, iv, ITERATIONS))
        val ct = cipher.doFinal(gz)
        val buf = ByteBuffer.allocate(MAGIC.size + 4 + SALT_BYTES + IV_BYTES + ct.size)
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
        ByteBuffer.allocate(MAGIC.size + 4 + salt.size + iv.size)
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
}
