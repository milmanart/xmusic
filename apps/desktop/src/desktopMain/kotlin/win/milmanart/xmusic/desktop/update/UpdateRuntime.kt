package win.milmanart.xmusic.desktop.update

import win.milmanart.xmusic.desktop.DesktopLauncherProtocol
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/** Detected installed xMusic layout (`<root>/versions/<version>/app` with root `xMusic.exe` and `current.json`). */
internal data class UpdateInstalledTarget(val root: Path, val runningVersion: String)

internal object UpdateRuntime {
    fun detectInstalledTarget(
        cwd: Path? = System.getProperty("user.dir")?.let { runCatching { Paths.get(it) }.getOrNull() },
        javaHome: Path? = System.getProperty("java.home")?.let { runCatching { Paths.get(it) }.getOrNull() },
        overrideRoot: String? = System.getProperty(DesktopLauncherProtocol.INSTALL_ROOT_PROPERTY),
        osName: String = System.getProperty("os.name").orEmpty(),
    ): UpdateInstalledTarget? {
        val ignoreCase = osName.contains("win", ignoreCase = true)
        val candidates = LinkedHashSet<String>()
        var found: UpdateInstalledTarget? = null

        fun add(rootRaw: Path?, knownVersion: String?) {
            if (found != null) return
            val root = rootRaw?.toAbsolutePath()?.normalize() ?: return
            val key = (if (ignoreCase) root.toString().lowercase() else root.toString())
            if (!candidates.add(key)) return
            val version = knownVersion?.takeIf { DesktopLauncherProtocol.isSafeVersionName(it) }
                ?: readCurrentVersion(root)
            if (version != null && isInstalledLayout(root, version)) {
                found = UpdateInstalledTarget(root, version)
            }
        }

        cwd?.let { rawCwd ->
            val cwdAbs = runCatching { rawCwd.toAbsolutePath().normalize() }.getOrNull()
            if (cwdAbs != null && cwdAbs.fileName?.toString() == "app") {
                val versionDir = cwdAbs.parent
                val versionsDir = versionDir?.parent
                val root = versionsDir?.parent
                val version = versionDir?.fileName?.toString()
                if (root != null && versionsDir?.fileName?.toString() == "versions" && version != null) {
                    add(root, version)
                }
            }
        }
        if (found == null) {
            overrideRoot?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
                runCatching { Paths.get(raw) }.getOrNull()?.let { add(it, null) }
            }
        }
        if (found == null) {
            javaHome?.let { rawJavaHome ->
                val home = runCatching { rawJavaHome.toAbsolutePath().normalize() }.getOrNull()
                if (home != null && home.fileName?.toString() == "runtime") {
                    add(home.parent, null)
                }
            }
        }
        return found
    }

    fun isInstalledLayout(root: Path, version: String): Boolean {
        if (!DesktopLauncherProtocol.isSafeVersionName(version)) return false
        val normalized = root.toAbsolutePath().normalize()
        if (!runCatching { Files.isDirectory(normalized) }.getOrDefault(false)) return false
        if (!UpdatePaths.isPlainRegularFile(normalized.resolve("xMusic.exe"))) return false
        if (!UpdatePaths.isPlainRegularFile(normalized.resolve(DesktopLauncherProtocol.CURRENT_FILE_NAME))) return false
        val versions = normalized.resolve("versions")
        if (!UpdatePaths.isPlainDirectory(versions)) return false
        val versionDir = versions.resolve(version)
        if (!UpdatePaths.isPlainDirectory(versionDir)) return false
        return UpdatePaths.isPlainDirectory(versionDir.resolve("app"))
    }

    fun readCurrentVersion(root: Path): String? {
        val current = root.toAbsolutePath().normalize().resolve(DesktopLauncherProtocol.CURRENT_FILE_NAME)
        val bytes = UpdatePaths.readBoundedRegularFile(current, DesktopLauncherProtocol.MAX_CURRENT_JSON_BYTES) ?: return null
        val (state, error) = DesktopLauncherProtocol.parseCurrentJson(String(bytes, Charsets.UTF_8))
        if (state == null || error != null) return null
        return state.version.takeIf { DesktopLauncherProtocol.isSafeVersionName(it) }
    }
}
