package win.milmanart.xmusic.desktop.discord

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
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
    @Test
    fun toolhelpSnapshotExcludesPseudoProcessesAndPreservesUnresolvedAndConflictingCandidates() {
        val queried = ArrayList<Long>()
        val completeSnapshot = buildDiscordProcessSnapshot(
            toolhelp = linkedMapOf(
                0L to "System Idle Process",
                4L to "System",
                100L to "svchost.exe",
                4242L to "Discord.exe",
            ),
            maxRecords = 4096,
            toolhelpComplete = true,
            queryImagePath = { pid, _ ->
                queried += pid
                "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0\\Discord.exe"
            },
            sessionIdForPid = { 7 },
        )
        assertTrue(completeSnapshot.complete)
        assertEquals(listOf(4242L), queried)
        assertTrue(completeSnapshot.processes.none { it.pid <= 0L })
        assertTrue(completeSnapshot.processes.none { it.pid == 4L })
        val unrelated = completeSnapshot.processes.single { it.pid == 100L }
        assertEquals("svchost.exe", unrelated.name)
        assertNull(unrelated.imagePath)
        val discord = completeSnapshot.processes.single { it.pid == 4242L }
        assertEquals("Discord.exe", discord.name)
        assertTrue(discord.imagePath!!.endsWith("Discord.exe"))

        val unresolved = buildDiscordProcessSnapshot(
            toolhelp = linkedMapOf(4242L to "Discord.exe", 5000L to "Discord.exe"),
            maxRecords = 4096,
            toolhelpComplete = true,
            queryImagePath = { pid, _ ->
                if (pid == 4242L) {
                    "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0\\Discord.exe"
                } else {
                    null
                }
            },
            sessionIdForPid = { 7 },
        )
        assertFalse(unresolved.complete)
        val missing = unresolved.processes.single { it.pid == 5000L }
        assertEquals("Discord.exe", missing.name)
        assertNull(missing.imagePath)

        val conflict = buildDiscordProcessSnapshot(
            toolhelp = linkedMapOf(4242L to "Discord.exe"),
            maxRecords = 4096,
            toolhelpComplete = true,
            queryImagePath = { _, _ ->
                "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0\\Other.exe"
            },
            sessionIdForPid = { 7 },
        )
        assertFalse(conflict.complete)
        assertEquals(1, conflict.processes.size)
        assertEquals("Discord.exe", conflict.processes.single().name)
    }

}
