package win.milmanart.xmusic.app.update

import java.io.File
import java.security.MessageDigest

/**
 * The downloaded APK against the signed manifest: exact length and SHA-256. Pure JVM (no Android classes), so the
 * unit tests can run it on a temp file.
 */
fun checkFile(file: File, size: Long, sha256Hex: String): Boolean {
    if (size <= 0 || !file.isFile || file.length() != size) return false
    val md = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (n > 0) md.update(buf, 0, n)
        }
    }
    return md.digest().toHex().equals(sha256Hex, ignoreCase = true)
}

internal fun ByteArray.toHex(): String {
    val digits = "0123456789abcdef"
    val out = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xff
        out.append(digits[v ushr 4]).append(digits[v and 0x0f])
    }
    return out.toString()
}
