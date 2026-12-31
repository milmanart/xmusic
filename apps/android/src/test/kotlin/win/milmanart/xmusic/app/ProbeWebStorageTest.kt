package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ProbeWebStorageTest {
    private fun quoted(json: String): String = "\"${json.replace("\\", "\\\\").replace("\"", "\\\"")}\""

    @Test
    fun decodeRequiresExplicitMissingValueOrErrorStatus() {
        assertIs<ProbeStorageRead.Missing>(
            decodeProbeStorageRead(quoted("""{"status":"missing"}""")),
        )
        assertEquals(
            ProbeStorageRead.Value("null"),
            decodeProbeStorageRead(quoted("""{"status":"value","value":"null"}""")),
        )
        // A JavaScript read exception returns status=error; legacy raw "null" must never be treated as absence.
        assertIs<ProbeStorageRead.Error>(
            decodeProbeStorageRead(quoted("""{"status":"error"}""")),
        )
        assertIs<ProbeStorageRead.Error>(decodeProbeStorageRead("null"))
        assertIs<ProbeStorageRead.Error>(decodeProbeStorageRead(null))
        assertIs<ProbeStorageRead.Error>(decodeProbeStorageRead(""))
        assertIs<ProbeStorageRead.Error>(decodeProbeStorageRead("garbage"))
        assertIs<ProbeStorageRead.Error>(
            decodeProbeStorageRead(quoted("""{"status":"value"}""")),
        )
        assertIs<ProbeStorageRead.Error>(
            decodeProbeStorageRead(quoted("""{"status":"value","value":null}""")),
        )
        assertIs<ProbeStorageRead.Error>(
            decodeProbeStorageRead(quoted("""{"status":"other","value":"1"}""")),
        )
    }

    @Test
    fun presenceTokenNeverConflatesErrorOrUnexpectedValueWithAbsence() {
        assertEquals("error", probeStoragePresence(ProbeStorageRead.Error, expectedPresent = false, expectedValue = "1"))
        assertEquals("false", probeStoragePresence(ProbeStorageRead.Missing, expectedPresent = false, expectedValue = "1"))
        assertEquals("true", probeStoragePresence(ProbeStorageRead.Value("1"), expectedPresent = false, expectedValue = "1"))
        assertEquals("true", probeStoragePresence(ProbeStorageRead.Value("anything"), expectedPresent = false, expectedValue = "1"))
        assertEquals("true", probeStoragePresence(ProbeStorageRead.Value("1"), expectedPresent = true, expectedValue = "1"))
        assertEquals("unexpected", probeStoragePresence(ProbeStorageRead.Value("2"), expectedPresent = true, expectedValue = "1"))
        assertEquals("false", probeStoragePresence(ProbeStorageRead.Missing, expectedPresent = true, expectedValue = "1"))
    }
}
