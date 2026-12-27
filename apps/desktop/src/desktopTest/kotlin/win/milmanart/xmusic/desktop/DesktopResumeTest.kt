package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.ResumePoint
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class DesktopResumeTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-resume-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @Test
    fun savedAutoQueueIsRestoredPausedAndKeysAreCleared() {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val queue = listOf(Song("a", "A"), Song("b", "B"), Song("c", "C"))
            DesktopResume.saveAuto(prefs, ResumePoint(queue, index = 1, positionMs = 42_000L, playing = true))
            val taken = assertNotNull(DesktopResume.take(prefs, nowMs = win.milmanart.xmusic.Platform.nowMs()))
            assertEquals(queue.map { it.videoId }, taken.first.queue.map { it.videoId })
            assertEquals(1, taken.first.index)
            assertEquals(42_000L, taken.first.positionMs)
            assertFalse(taken.first.playing, "auto saves are always restored paused")
            assertNull(prefs.get("resume.queue"), "take must clear resume keys")
            assertNull(DesktopResume.take(prefs), "second take returns null")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun staleOrCorruptSavesAreDropped() {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            DesktopResume.saveAuto(prefs, ResumePoint(listOf(Song("old", "Old")), 0, 10L, false))
            assertNull(
                DesktopResume.take(prefs, nowMs = win.milmanart.xmusic.Platform.nowMs() + DesktopResume.MAX_AGE_MS + 1),
                "saves older than 24h are dropped",
            )
            assertNull(prefs.get("resume.queue"))

            prefs.put("resume.queue", "not-json")
            prefs.put("resume.index", "0")
            prefs.put("resume.position", "10")
            prefs.put("resume.at", win.milmanart.xmusic.Platform.nowMs().toString())
            assertNull(DesktopResume.take(prefs), "corrupt JSON is dropped")
            assertNull(prefs.get("resume.queue"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun emptyQueueIsNeverSaved() {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            DesktopResume.saveAuto(prefs, ResumePoint(emptyList(), 0, 1000L, false))
            assertNull(prefs.get("resume.queue"))
        } finally {
            deleteRecursively(dir)
        }
    }
}
