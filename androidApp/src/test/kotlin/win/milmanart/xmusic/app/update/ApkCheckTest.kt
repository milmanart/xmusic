package win.milmanart.xmusic.app.update

import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The downloaded APK: exact size and SHA-256, nothing else. */
class ApkCheckTest {
    @Test
    fun goodFileMatches() {
        val f = File.createTempFile("xmusic-update", ".part")
        try {
            f.writeBytes(ByteArray(1234) { 'x'.code.toByte() })
            assertTrue(checkFile(f, 1234, SHA_X))
        } finally {
            f.delete()
        }
    }

    @Test
    fun wrongSizeOrShaFails() {
        val f = File.createTempFile("xmusic-update", ".part")
        try {
            f.writeBytes(ByteArray(1234) { 'x'.code.toByte() })
            assertFalse(checkFile(f, 1233, SHA_X), "shorter than the manifest")
            assertFalse(checkFile(f, 1235, SHA_X), "longer than the manifest")
            assertFalse(checkFile(f, 1234, "62f37ef28f4a3b9a3475c801275efcd5b0cbcee76369aa7de2fb322589ba797a"), "wrong sha")
            assertFalse(checkFile(f, 1234, "not a hash"))
        } finally {
            f.delete()
        }
    }

    @Test
    fun missingFileFails() {
        assertFalse(checkFile(File("no-such-update-dir/xMusic-0.1.1.apk.part"), 1234, SHA_X))
    }
}
