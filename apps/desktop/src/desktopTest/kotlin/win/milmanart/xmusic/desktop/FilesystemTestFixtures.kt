package win.milmanart.xmusic.desktop

import org.junit.Assume
import java.nio.file.Files
import java.nio.file.Path

/**
 * Shared filesystem fixture accounting/reporting for desktop secret/prefs safety tests.
 *
 * - Windows junction fixtures must be created successfully by callers (fail, never silently return).
 * - Symbolic-link fixtures that the host cannot create are reported as explicit JUnit skips.
 * - Counters are printed into test stdout so Windows CI test XML reports show executed fixture counts.
 */
internal object FilesystemTestFixtures {
    private val lock = Any()
    private var junctionCreated = 0
    private var symlinkCreated = 0
    private var symlinkSkipped = 0

    fun createJunctionOrFail(link: Path, target: Path): Boolean {
        val result = runCatching {
            val process = ProcessBuilder("cmd", "/c", "mklink", "/J", link.toString(), target.toString())
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            val code = process.waitFor()
            code to output
        }
        val created = result.getOrNull()
        if (created == null) {
            println("FILESYSTEM_FIXTURE junction creation exception: ${result.exceptionOrNull()?.let { it::class.simpleName }}")
            println(summaryLine())
            return false
        }
        val ok = created.first == 0 && DesktopPathSafety.isLinkOrReparsePoint(link)
        if (ok) {
            synchronized(lock) { junctionCreated += 1 }
            println("FILESYSTEM_FIXTURE junction created=1 cumulative=$junctionCreated")
        } else {
            println("FILESYSTEM_FIXTURE junction creation failed code=${created.first} output=${created.second.take(200)}")
        }
        println(summaryLine())
        return ok
    }

    fun createSymlinkOrSkip(link: Path, target: Path, label: String) {
        val created = runCatching { Files.createSymbolicLink(link, target) }
        if (created.isSuccess) {
            synchronized(lock) { symlinkCreated += 1 }
            println("FILESYSTEM_FIXTURE symlink created=1 label=$label cumulative=$symlinkCreated")
            println(summaryLine())
        } else {
            val reason = created.exceptionOrNull()?.let { it::class.simpleName } ?: "error"
            synchronized(lock) { symlinkSkipped += 1 }
            println("FILESYSTEM_FIXTURE symlink skipped label=$label reason=$reason cumulative_skips=$symlinkSkipped")
            println(summaryLine())
            Assume.assumeTrue("symbolic-link fixture unsupported ($label: $reason)", false)
        }
    }

    fun skipUnlessWindows(label: String, kind: String = "windows-specific") {
        if (DesktopOs.current() == DesktopOs.WINDOWS) return
        println("FILESYSTEM_FIXTURE $kind skipped label=$label os=${DesktopOs.current()}")
        println(summaryLine())
        Assume.assumeTrue("$kind fixture ($label)", false)
    }

    fun summaryLine(): String = synchronized(lock) {
        "FILESYSTEM_FIXTURE_COUNTS junctions=$junctionCreated symlinks=$symlinkCreated symlink_skips=$symlinkSkipped"
    }
}
