package win.milmanart.xmusic.desktop

import java.io.PrintStream
import java.nio.file.Paths

/**
 * Headless CLI entry points invoked by the shipped native installer/uninstaller (`xMusicSetup.exe` /
 * `Uninstall xMusic.exe`) and by the Windows release lifecycle gate. They are production callers for shell
 * registration/shortcut synchronization and legacy migration, and provide a separate confirmation check that
 * does not depend on smoke mode.
 */
internal object DesktopInstallerCli {
    fun run(args: Array<String>, out: PrintStream = System.out, err: PrintStream = System.err): Int? {
        if (args.isEmpty()) return null
        return when (args[0]) {
            "--xmusic-install-hooks" -> installHooks(args, out, err)
            "--xmusic-uninstall-hooks" -> uninstallHooks(args, out, err)
            "--xmusic-migrate-legacy" -> migrateLegacy(args, out, err)
            "--xmusic-confirm-and-exit" -> confirmAndExit(args, out, err)
            else -> null
        }
    }

    private fun parsePolicy(raw: String?): ShortcutPolicy? {
        if (raw == null) return ShortcutPolicy(desktop = false, startMenu = false)
        val tokens = raw.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return ShortcutPolicy(desktop = false, startMenu = false)
        if (tokens.any { it != "desktop" && it != "startmenu" && it != "start-menu" }) return null
        return ShortcutPolicy(
            desktop = tokens.contains("desktop"),
            startMenu = tokens.any { it == "startmenu" || it == "start-menu" },
        )
    }

    private fun installHooks(args: Array<String>, out: PrintStream, err: PrintStream): Int {
        if (args.size < 3) {
            err.println("install-hooks: usage: --xmusic-install-hooks <installRoot> <version> [--shortcuts desktop,startmenu]")
            return 2
        }
        val root = args[1]
        val version = args[2]
        var shortcutsRaw: String? = null
        var i = 3
        while (i < args.size) {
            if (args[i] == "--shortcuts" && i + 1 < args.size) {
                shortcutsRaw = args[i + 1]
                i += 2
            } else {
                err.println("install-hooks: unknown argument ${args[i]}")
                return 2
            }
        }
        val policy = parsePolicy(shortcutsRaw) ?: run {
            err.println("install-hooks: invalid --shortcuts value")
            return 2
        }
        val reg = WindowsShellIntegration.registerUninstall(
            UninstallRegistration(installRoot = root, version = version),
            smoke = false,
            os = DesktopOs.current(),
        )
        if (!reg.ok) {
            err.println("install-hooks: registry registration failed: ${reg.error}")
            return 1
        }
        if (policy.desktop || policy.startMenu) {
            val shortcuts = WindowsShellIntegration.createShortcuts(
                installRootRaw = root,
                policy = policy,
                smoke = false,
                os = DesktopOs.current(),
            )
            if (!shortcuts.ok) {
                err.println("install-hooks: shortcut synchronization failed: ${shortcuts.error}")
                return 1
            }
        }
        out.println("install-hooks: ok")
        return 0
    }

    private fun uninstallHooks(args: Array<String>, out: PrintStream, err: PrintStream): Int {
        if (args.size < 2) {
            err.println("uninstall-hooks: usage: --xmusic-uninstall-hooks <installRoot> [--shortcuts desktop,startmenu]")
            return 2
        }
        val root = args[1]
        var shortcutsRaw: String? = null
        var i = 2
        while (i < args.size) {
            if (args[i] == "--shortcuts" && i + 1 < args.size) {
                shortcutsRaw = args[i + 1]
                i += 2
            } else {
                err.println("uninstall-hooks: unknown argument ${args[i]}")
                return 2
            }
        }
        var ok = true
        if (shortcutsRaw != null) {
            val policy = parsePolicy(shortcutsRaw) ?: run {
                err.println("uninstall-hooks: invalid --shortcuts value")
                return 2
            }
            if (policy.desktop || policy.startMenu) {
                val removed = WindowsShellIntegration.removeShortcuts(
                    policy = policy,
                    installRoot = root,
                    smoke = false,
                    os = DesktopOs.current(),
                )
                if (!removed.ok) {
                    err.println("uninstall-hooks: shortcut removal failed: ${removed.error}")
                    ok = false
                }
            }
        }
        val unreg = WindowsShellIntegration.unregisterUninstall(
            installRoot = root,
            smoke = false,
            os = DesktopOs.current(),
        )
        if (!unreg.ok) {
            err.println("uninstall-hooks: registry removal failed: ${unreg.error}")
            ok = false
        }
        if (ok) out.println("uninstall-hooks: ok")
        return if (ok) 0 else 1
    }

    private fun migrateLegacy(args: Array<String>, out: PrintStream, err: PrintStream): Int {
        if (args.size < 3) {
            err.println("migrate-legacy: usage: --xmusic-migrate-legacy <legacySource> <profileDir> --consent [--backup-id <id>] [--wipe --confirm-wipe]")
            return 2
        }
        val source = runCatching { Paths.get(args[1]) }.getOrNull() ?: run {
            err.println("migrate-legacy: invalid source path")
            return 2
        }
        val profile = runCatching { Paths.get(args[2]) }.getOrNull() ?: run {
            err.println("migrate-legacy: invalid profile path")
            return 2
        }
        var consent = false
        var wipe = false
        var confirmWipe = false
        var backupId: String? = null
        var i = 3
        while (i < args.size) {
            when (args[i]) {
                "--consent" -> {
                    consent = true
                    i++
                }
                "--wipe" -> {
                    wipe = true
                    i++
                }
                "--confirm-wipe" -> {
                    confirmWipe = true
                    i++
                }
                "--backup-id" -> {
                    if (i + 1 >= args.size) {
                        err.println("migrate-legacy: --backup-id requires a value")
                        return 2
                    }
                    backupId = args[i + 1]
                    i += 2
                }
                else -> {
                    err.println("migrate-legacy: unknown argument ${args[i]}")
                    return 2
                }
            }
        }
        val backup = DesktopLegacyMigration.backupLegacyData(
            source = source,
            destinationProfile = profile,
            consent = consent,
            hooks = LegacyMigrationHooks(backupId = backupId),
        )
        if (!backup.ok || backup.backupDir == null) {
            err.println("migrate-legacy: backup failed: ${backup.error}")
            return 1
        }
        if (wipe) {
            val wiped = DesktopLegacyMigration.wipeLegacyData(
                source = source,
                backupDir = backup.backupDir,
                explicitConsent = consent,
                confirmWipe = confirmWipe,
            )
            if (!wiped.ok) {
                err.println("migrate-legacy: wipe failed: ${wiped.error}")
                return 1
            }
        }
        out.println("migrate-legacy: ok (backup=${backup.backupDir}, files=${backup.fileCount}, wiped=$wipe)")
        return 0
    }

    private fun confirmAndExit(args: Array<String>, out: PrintStream, err: PrintStream): Int {
        var expectedVersion: String? = null
        var i = 1
        while (i < args.size) {
            if (args[i] == "--expect-version" && i + 1 < args.size) {
                expectedVersion = args[i + 1]
                i += 2
            } else {
                err.println("confirm-and-exit: unknown argument ${args[i]}")
                return 2
            }
        }
        val installed = DesktopLauncherProtocol.detectInstalledLaunch()
        if (installed == null) {
            err.println("confirm-and-exit: no validated installed launch detected")
            return 1
        }
        if (expectedVersion != null &&
            DesktopLauncherProtocol.versionIdentity(expectedVersion) !=
            DesktopLauncherProtocol.versionIdentity(installed.runningVersion)
        ) {
            err.println("confirm-and-exit: running version ${installed.runningVersion} does not match $expectedVersion")
            return 1
        }
        val outcome = DesktopLauncherProtocol.confirmStarted(installed)
        out.println(
            "{" + "\"event\":\"xmusic.launcher.confirm\"," +
                "\"ok\":${outcome.ok}," +
                "\"version\":\"${installed.runningVersion}\"," +
                "\"stateChanged\":${outcome.stateChanged}," +
                "\"error\":${if (outcome.error == null) "null" else "\"${outcome.error.replace("\"", "'")}\""}" + "}",
        )
        return if (outcome.ok) 0 else 1
    }
}
