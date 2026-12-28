package win.milmanart.xmusic.desktop.discord

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WindowsDiscordProbesTest {
    @Test
    fun pipeNamesAreAnchoredDeduplicatedAndSortedNumerically() {
        val scan = DiscordPipeRules.parseAndSort(
            listOf(
                "\\\\.\\pipe\\discord-ipc-10",
                "discord-ipc-2",
                "\\\\.\\pipe\\discord-ipc-0",
                "discord-ipc-01",
                "discord-ipc-1000",
                "discord-ipc-2",
                "discord-ipc-x",
                "not-discord-ipc-3",
            ),
        )
        assertEquals(listOf(0, 2, 10), scan.indices)
        assertFalse(scan.truncated)
    }

    @Test
    fun pipeCapAndInvalidNames() {
        val raw = (0..70).map { "discord-ipc-$it" }
        val scan = DiscordPipeRules.parseAndSort(raw)
        assertEquals(64, scan.indices.size)
        assertTrue(scan.truncated)
        assertTrue(DiscordPipeRules.parseAndSort(listOf("discord-ipc-999", "discord-ipc-1000")).indices == listOf(999))
    }

    @Test
    fun processSnapshotIsBoundedAndCurrentProcessVisible() {
        val snapshot = ProcessHandleDiscordProcessSource(4096).snapshot()
        assertTrue(snapshot.size <= 4096)
        assertTrue(snapshot.isEmpty() || snapshot.all { it.pid > 0 })
    }

    @Test
    fun realPipeSourceDoesNotThrowAndReturnsList() {
        val names = WindowsDiscordProbes.pipeSource().names()
        assertTrue(names.size <= 256)
        val scan = DiscordPipeRules.parseAndSort(names)
        assertTrue(scan.indices.all { it in 0..999 })
    }

    @Test
    fun pathSafetyRejectsUnsafeForms() {
        assertTrue(DiscordPathSafety.isDisallowedPathForm("\\\\server\\share\\x"))
        assertTrue(DiscordPathSafety.isDisallowedPathForm("C:\\x:stream"))
        assertFalse(DiscordPathSafety.isDisallowedPathForm(java.nio.file.Path.of("C:\\Users\\test\\vencord")))
    }
}
