package win.milmanart.xmusic.app.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The signed feed manifest: agreement only after the signature, then the field rules (rule 3) and the offer (rule 2). */
class UpdateManifestTest {
    private fun parse(json: String, sig: String): UpdateManifest? = parseVerified(json.encodeToByteArray(), sig, TEST_PUB)

    @Test
    fun validManifestParses() {
        val m = assertNotNull(parse(VALID_JSON, VALID_SIG))
        assertEquals("0.1.1", m.version)
        assertEquals(2L, m.versionCode)
        assertEquals("xMusic-0.1.1.apk", m.file)
        assertEquals(1234L, m.size)
        assertEquals(SHA_X, m.sha256)
        assertEquals(26, m.minSdk)
        assertTrue(m.notes.startsWith("Тестовая сборка"), "notes keep their text and lose surrounding whitespace")
    }

    @Test
    fun whitespaceAroundTheSignatureIsAllowed() {
        assertNotNull(parse(VALID_JSON, "\n  $VALID_SIG\t\n"))
    }

    @Test
    fun unknownKeysAreIgnored() {
        assertNotNull(parse(EXTRA_JSON, EXTRA_SIG))
    }

    @Test
    fun oneFlippedByteBreaksTheManifest() {
        // versionCode 2 -> 3: still valid JSON with sane fields, but not the signed bytes.
        val raw = VALID_JSON.encodeToByteArray()
        val at = VALID_JSON.indexOf("\"versionCode\":2") + "\"versionCode\":".length
        assertEquals('2'.code.toByte(), raw[at])
        raw[at] = '3'.code.toByte()
        assertNull(parseVerified(raw, VALID_SIG, TEST_PUB))
        val tail = VALID_JSON.encodeToByteArray()
        tail[tail.lastIndex] = ' '.code.toByte()
        assertNull(parseVerified(tail, VALID_SIG, TEST_PUB))
    }

    @Test
    fun badSignaturesAreRejected() {
        assertNull(parse(VALID_JSON, OTHER_KEY_SIG))       // signed by another key
        assertNull(parse(VALID_JSON, SIG_TRUNC))           // truncated (60 bytes)
        assertNull(parse(VALID_JSON, VALID_SIG.dropLast(1)))  // truncated to an odd number of hex digits
        assertNull(parse(VALID_JSON, SIG_NONHEX))          // not hex
        assertNull(parse(VALID_JSON, ""))                  // empty
        assertNull(parse(VALID_JSON, SIG_S_GE_L))          // S >= L
        assertNull(parseVerified(VALID_JSON.encodeToByteArray(), VALID_SIG, PK_SHORT))
    }

    @Test
    fun manifestThatBreaksTheFieldRulesIsRejected() {
        assertNull(parse(BAD_FILE_DOTDOT_JSON, BAD_FILE_DOTDOT_SIG), ".. in the file name")
        assertNull(parse(BAD_FILE_SLASH_JSON, BAD_FILE_SLASH_SIG), "/ in the file name")
        assertNull(parse(BAD_FILE_BACKSLASH_JSON, BAD_FILE_BACKSLASH_SIG), "\\ in the file name")
        assertNull(parse(BAD_FILE_EXT_JSON, BAD_FILE_EXT_SIG), "not an .apk")
        assertNull(parse(BAD_SIZE_ZERO_JSON, BAD_SIZE_ZERO_SIG), "size 0")
        assertNull(parse(BAD_SIZE_BIG_JSON, BAD_SIZE_BIG_SIG), "over 300 MiB")
        assertNull(parse(BAD_SHA_JSON, BAD_SHA_SIG), "sha256 is not 64 hex digits")
        assertNull(parse(BAD_VERSION_EMPTY_JSON, BAD_VERSION_EMPTY_SIG), "empty version")
        assertNull(parse(BAD_NOTES_LONG_JSON, BAD_NOTES_LONG_SIG), "notes over 4000 characters")
    }

    @Test
    fun offerNeedsANewerVersionThatRunsHere() {
        val m = assertNotNull(parse(VALID_JSON, VALID_SIG))
        assertTrue(offer(m, installedCode = 1, sdk = 26))
        assertFalse(offer(m, installedCode = 2, sdk = 34), "same versionCode")
        assertFalse(offer(m, installedCode = 3, sdk = 34), "installed is newer")
        assertFalse(offer(m, installedCode = 0, sdk = 25), "minSdk above this device")

        val beta = assertNotNull(parse(BETA_JSON, BETA_SIG))
        assertEquals(34, beta.minSdk)
        assertFalse(offer(beta, installedCode = 1, sdk = 33))
        assertTrue(offer(beta, installedCode = 6, sdk = 34))
    }

    @Test
    fun pythonSignedPrettyManifestVerifies() {
        // Signed by Python `cryptography` (the desktop's library) with a throwaway key: exact bytes, UTF-8 notes.
        val raw = java.util.Base64.getDecoder().decode(PY_MANIFEST_B64)
        val m = assertNotNull(parseVerified(raw, "  $PY_SIG\n", PY_PUB))
        assertEquals(2L, m.versionCode)
        assertEquals("Тест: обновление", m.notes)
        assertNull(parseVerified(raw, PY_SIG_OTHER_KEY, PY_PUB))
        val flipped = raw.copyOf().also { it[it.size - 2] = (it[it.size - 2] + 1).toByte() }
        assertNull(parseVerified(flipped, PY_SIG, PY_PUB))
    }

    @Test
    fun live0113ManifestVerifiesWithProductionKey() {
        val raw = java.util.Base64.getDecoder().decode(LIVE_0113_B64)
        val m = assertNotNull(parseVerified(raw, LIVE_0113_SIG, LIVE_PUB))
        assertEquals("0.1.13", m.version)
        assertEquals(14L, m.versionCode)
        assertEquals("xMusic-0.1.13.apk", m.file)
        assertTrue(offer(m, installedCode = 13L, sdk = 35))
        assertFalse(offer(m, installedCode = 14L, sdk = 35))
    }

    private companion object {
        const val LIVE_PUB = "937a2a4a0086e3065dd197e9a7e91f88c8e116217147328d9abaf5c6306263dd"
        const val LIVE_0113_B64 = "ewogICJ2ZXJzaW9uIjogIjAuMS4xMyIsCiAgInZlcnNpb25Db2RlIjogMTQsCiAgImZpbGUiOiAieE11c2ljLTAuMS4xMy5hcGsiLAogICJzaXplIjogODY0MjQzNzIsCiAgInNoYTI1NiI6ICIzYTNiZDI2YzNmZTBiNTM4NDgzNGZiZDdiYzAyMTJmM2JhN2I5MzE2ZGQ4M2Q4NTRiZDAyNjlkNWY0MmI2ODU1IiwKICAibm90ZXMiOiAi0J3Qn9CjOiDRgdGC0LDRgtC40YfQtdGB0LrQuNC5IGlucHV0ICsg0LrRjdGIIFFOTi3Qs9GA0LDRhNCwICjQsdGL0YHRgtGA0YvQuSDRgdGC0LDRgNGCINC/0L7RgdC70LUg0L/QtdGA0LLQvtC5INC60L7QvNC/0LjQu9GP0YbQuNC4KTsgWW91VHViZSBNdXNpYyBQcmVtaXVtIDI1NiDQutCx0LjRgi/RgSAoT3B1cyA3NzQpOyBQMlAg0YfQtdGA0LXQtyBTVFVOINC4INCw0LLRgtC+LdCy0L7Qt9Cy0YDQsNGCINC90LAg0J/QmiDQv9C+IFdpLUZpLiIsCiAgIm1pblNkayI6IDI2Cn0="
        const val LIVE_0113_SIG = "71391269738af8be01282335df451818678817b0c7abd6505101679747d7b837907fe8fbb9461a27732ba60fd2df753f0c4d09cbe9a316f03ab2bc94e94c4202"
        const val PY_PUB = "03a107bff3ce10be1d70dd18e74bc09967e4d6309ba50d5f1ddc8664125531b8"
        const val PY_MANIFEST_B64 = "ewogICJ2ZXJzaW9uIjogIjAuMS4xIiwKICAidmVyc2lvbkNvZGUiOiAyLAogICJmaWxlIjogInhNdXNpYy0wLjEuMS5hcGsiLAogICJzaXplIjogMTIzNCwKICAic2hhMjU2IjogIjBiZTI3OWIwNDEwYzY2NWYyOTg3MTcyMzNiNDZlOWQwMTNjMGQyYTJmNWEyNjFhMmVjMWVmZmU2MmI3ZTI2MjciLAogICJub3RlcyI6ICLQotC10YHRgjog0L7QsdC90L7QstC70LXQvdC40LUiLAogICJtaW5TZGsiOiAyNgp9"
        const val PY_SIG = "59e55727eeea5398cdaba4bc5fd763ca46da3c9d4739ed47bfd51dc80f7b6b33fa7bd01e6dfd7ea17e7e0bc97b755f6e40ce1746cb255a3fe0c06bf4a7249609"
        const val PY_SIG_OTHER_KEY = "544a3ce75b6ca8f9d3967e6477b8a53a8215dadde5d5f9254188f35bdc821b60ecdd44aaffda498bc0fde76103cbf958152225b098ad6f57a88bb4a5882a5e0b"
    }
}
