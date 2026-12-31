package win.milmanart.xmusic.desktop

import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopBackupKeyZeroingTest {
    @Test
    fun derivedKeyRawBytesAreZeroedWhileReturnedKeyRemainsUsable() {
        var rawRef: ByteArray? = null
        var rawCopy: ByteArray? = null
        val key = DesktopBackupCrypto.deriveKeyObserved(
            password = "desktop-backup-pass".toCharArray(),
            salt = ByteArray(16) { it.toByte() },
            iters = 10_000,
        ) { raw ->
            rawRef = raw
            rawCopy = raw.copyOf()
        }
        assertTrue(assertNotNull(rawCopy).isNotEmpty())
        assertTrue(assertNotNull(rawRef).all { it == 0.toByte() }, "raw PBKDF2 key bytes must be zeroed")
        assertTrue(assertNotNull(rawCopy).contentEquals(key.encoded), "returned AES key must remain usable")
    }
}
