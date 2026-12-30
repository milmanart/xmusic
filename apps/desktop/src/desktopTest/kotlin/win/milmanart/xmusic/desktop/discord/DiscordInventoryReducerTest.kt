package win.milmanart.xmusic.desktop.discord

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscordInventoryReducerTest {
    private class FixedClock(override val utcMs: Long, override val monoMs: Long) : DiscordClock

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-discord-inv-")

    private fun cleanup(root: Path) {
        runCatching {
            Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach { p -> Files.deleteIfExists(p) } }
        }
    }

    @Test
    fun detectsBothDiscordGenerationsModloadersAndPipes() {
        val root = tempDir()
        try {
            val local = root.resolve("Local")
            val roaming = root.resolve("Roaming")
            val profile = root.resolve("Profile")
            val electronDir = local.resolve("Discord").resolve("app-1.2.3")
            Files.createDirectories(electronDir.resolve("resources"))
            val electronExe = Files.writeString(electronDir.resolve("Discord.exe"), "stub")
            Files.writeString(electronDir.resolve("resources").resolve("app.asar"), "stub")
            val phoenixDir = local.resolve("phoenix-2.0.0")
            Files.createDirectories(phoenixDir)
            val phoenixExe = Files.writeString(phoenixDir.resolve("Discord.exe"), "stub")
            // Dormant PTB and a fake empty dir must not become hosts.
            Files.createDirectories(local.resolve("DiscordPTB").resolve("app-3.0.0"))
            Files.createDirectories(local.resolve("DiscordCanary").resolve("not-a-version"))

            val vencordSettings = roaming.resolve("Vencord").resolve("settings").resolve("settings.json")
            Files.createDirectories(vencordSettings.parent)
            Files.writeString(vencordSettings, """{"plugins":{"XMusicOnlyPresence":{"enabled":true,"allowedAppId":"1576693200893120772","keepCustomStatus":true},"IgnoreActivities":{"enabled":true}}}""")

            val phoeData = roaming.resolve("phoecord")
            val pluginDir = phoeData.resolve("plugins").resolve("xmusic_only_presence")
            Files.createDirectories(pluginDir.resolve("i18n"))
            Files.writeString(pluginDir.resolve("plugin.toml"), "id = \"xmusic_only_presence\"")
            Files.writeString(pluginDir.resolve("plugin.wasm"), "legacy-wasm")
            Files.createDirectories(local.resolve("PhoeCord"))
            Files.writeString(local.resolve("PhoeCord").resolve("phoecord.exe"), "stub")
            Files.writeString(phoeData.resolve("config.toml"), "[plugins.xmusic_only_presence]\nenabled = true\nallowed_app_ids = [\"1576693200893120772\"]\nkeep_custom_status = true\n")

            val processList = listOf(
                DiscordProcess(100, "Discord.exe", electronExe.toString()),
                DiscordProcess(101, "Discord.exe", phoenixExe.toString()),
            )
            val processes = object : DiscordProcessSource {
                override fun snapshot(): List<DiscordProcess> = processList
                override fun snapshotComplete(): DiscordProcessSnapshot =
                    DiscordProcessSnapshot(processList, complete = true)
            }
            val pipeNames = listOf(
                "\\\\.\\pipe\\discord-ipc-10", "\\\\.\\pipe\\discord-ipc-0", "discord-ipc-2",
                "discord-ipc-01", "\\\\.\\pipe\\other",
            )
            val pipes = object : DiscordPipeSource {
                override fun names(): List<String> = pipeNames
                override fun observe(): DiscordPipeObservation = DiscordPipeObservation(pipeNames, complete = true)
            }
            val scanner = DiscordInventoryScanner(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                processes,
                pipes,
                FixedClock(1000, 10),
            )
            val inv = scanner.scan(7)
            assertEquals(7, inv.revision)
            assertEquals(DiscordCompleteness.COMPLETE, inv.completeness)
            assertEquals(listOf("electron:stable:1.2.3", "phoenix:2.0.0"), inv.hosts.map { it.id })
            assertEquals(DiscordFact.YES, inv.hosts.first { it.id == "electron:stable:1.2.3" }.running)
            assertEquals(DiscordFact.YES, inv.hosts.first { it.id == "phoenix:2.0.0" }.running)
            assertEquals(listOf(0, 2, 10), inv.pipes.map { it.index })
            assertFalse(inv.toString().contains(root.toString()))
            assertTrue(inv.hosts.first { it.id == "electron:stable:1.2.3" }.verified)
            val vencordBinding = inv.bindings.first { it.loaderId.startsWith("vencord") && it.hostId == "electron:stable:1.2.3" }
            assertEquals(DiscordPluginState.INSTALLED, vencordBinding.plugin)
            assertEquals(DiscordFilterCoverage.UNSUPPORTED, vencordBinding.coverage)
            assertEquals("VENCORD_SOURCE_BUILD_REQUIRED", vencordBinding.reason)
            val phoeBinding = inv.bindings.first { it.loaderId == "phoecord:data" && it.hostId == "phoenix:2.0.0" }
            assertEquals(DiscordPluginState.LEGACY, phoeBinding.plugin)
            assertEquals(DiscordFilterCoverage.UNSUPPORTED, phoeBinding.coverage)
            assertEquals("NO_LOCAL_HOOK", phoeBinding.reason)
            assertEquals(DiscordFact.YES, phoeBinding.enabled)
            assertTrue(inv.issues.any { it.code == "OVERLAPPING_FILTERS" })
            assertEquals(0, inv.durationMs)
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun pipeCapTruncatesAndMarksPartial() {
        val root = tempDir()
        try {
            val pipeNames = (0..80).map { "discord-ipc-$it" }
            val pipes = object : DiscordPipeSource {
                override fun names(): List<String> = pipeNames
                override fun observe(): DiscordPipeObservation = DiscordPipeObservation(pipeNames, complete = true)
            }
            val inv = DiscordInventoryScanner(
                DiscordRoots(root.resolve("L"), root.resolve("R"), root.resolve("P")),
                RealDiscordFileSystem(),
                object : DiscordProcessSource {
                    override fun snapshot() = emptyList<DiscordProcess>()
                    override fun snapshotComplete() = DiscordProcessSnapshot(emptyList(), complete = true)
                },
                pipes,
                FixedClock(1, 1),
            ).scan(1)
            assertEquals(DiscordCompleteness.PARTIAL, inv.completeness)
            assertTrue(inv.issues.any { it.code == "PIPE_CAP_EXCEEDED" })
            assertEquals(DiscordPipeRules.MAX_PIPES, inv.pipes.size)
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun validVencordCheckoutStagedStatusIsUnverifiedHook() {
        val root = tempDir()
        try {
            val local = root.resolve("Local")
            val roaming = root.resolve("Roaming")
            val profile = root.resolve("Profile")
            val electronDir = local.resolve("Discord").resolve("app-1.0.0")
            Files.createDirectories(electronDir.resolve("resources"))
            Files.writeString(electronDir.resolve("Discord.exe"), "stub")
            Files.writeString(electronDir.resolve("resources").resolve("app.asar"), "stub")
            val checkout = root.resolve("vencord-checkout")
            Files.createDirectories(checkout.resolve("src/plugins"))
            Files.createDirectories(checkout.resolve("scripts/build"))
            Files.writeString(checkout.resolve("package.json"), """{"name":"vencord"}""")
            Files.writeString(checkout.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n")
            val pluginDir = checkout.resolve("src/userplugins/xmusicOnlyPresence")
            Files.createDirectories(pluginDir)
            Files.writeString(pluginDir.resolve("index.ts"), "export default 1;")
            Files.writeString(pluginDir.resolve("policy.js"), "export const x = 1;")
            Files.createDirectories(checkout.resolve("dist"))
            Files.writeString(checkout.resolve("dist/renderer.js"), "/* XMusicOnlyPresence */")
            val settings = roaming.resolve("Vencord/settings/settings.json")
            Files.createDirectories(settings.parent)
            Files.writeString(settings, """{"plugins":{"XMusicOnlyPresence":{"enabled":true}}}""")
            val inv = DiscordInventoryScanner(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                object : DiscordProcessSource {
                    override fun snapshot() = emptyList<DiscordProcess>()
                    override fun snapshotComplete() = DiscordProcessSnapshot(emptyList(), complete = true)
                },
                object : DiscordPipeSource {
                    override fun names() = emptyList<String>()
                    override fun observe() = DiscordPipeObservation(emptyList(), complete = true)
                },
                FixedClock(1, 1),
                vencordCheckout = checkout,
            ).scan(1)
            val b = inv.bindings.first { it.loaderId.startsWith("vencord") }
            assertNull(b.hostId, "unproven host association must remain unassigned")
            assertEquals(DiscordPluginState.INSTALLED, b.plugin)
            assertEquals(DiscordFilterCoverage.UNVERIFIED, b.coverage)
            assertEquals("HOOK_UNVERIFIED", b.reason)
            assertNotNull(inv.loaders.firstOrNull { it.kind == "VENCORD" })
            assertEquals(DiscordCompleteness.COMPLETE, inv.completeness)
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun incompleteObservationsPreserveUnknownAndLeaveBindingsUnassigned() {
        val root = tempDir()
        try {
            val local = root.resolve("Local")
            val roaming = root.resolve("Roaming")
            val profile = root.resolve("Profile")
            val electronDir = local.resolve("Discord").resolve("app-1.0.0")
            Files.createDirectories(electronDir.resolve("resources"))
            Files.writeString(electronDir.resolve("Discord.exe"), "stub")
            Files.writeString(electronDir.resolve("resources").resolve("app.asar"), "stub")
            val settings = roaming.resolve("Vencord/settings/settings.json")
            Files.createDirectories(settings.parent)
            Files.writeString(settings, """{"plugins":{"XMusicOnlyPresence":{"enabled":true}}}""")
            val inv = DiscordInventoryScanner(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                object : DiscordProcessSource {
                    override fun snapshot() = emptyList<DiscordProcess>()
                    override fun snapshotComplete() = DiscordProcessSnapshot(emptyList(), complete = false)
                },
                object : DiscordPipeSource {
                    override fun names() = emptyList<String>()
                    override fun observe() = DiscordPipeObservation(emptyList(), complete = false)
                },
                FixedClock(1, 1),
            ).scan(1)
            assertEquals(DiscordCompleteness.PARTIAL, inv.completeness)
            assertTrue(inv.issues.any { it.code == "PROCESS_SNAPSHOT_INCOMPLETE" })
            assertTrue(inv.issues.any { it.code == "PIPE_OBSERVATION_INCOMPLETE" })
            val host = inv.hosts.single()
            assertEquals(DiscordFact.UNKNOWN, host.running)
            assertFalse(host.verified)
            val binding = inv.bindings.first { it.loaderId.startsWith("vencord") }
            assertNull(binding.hostId)
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun multipleVerifiedHostsAreNotCartesianBound() {
        val root = tempDir()
        try {
            val local = root.resolve("Local")
            val roaming = root.resolve("Roaming")
            val profile = root.resolve("Profile")
            val dirs = listOf("Discord" to "Discord.exe", "DiscordPTB" to "DiscordPTB.exe")
            val procs = ArrayList<DiscordProcess>()
            dirs.forEachIndexed { i, (name, exe) ->
                val version = local.resolve(name).resolve("app-1.0.$i")
                Files.createDirectories(version.resolve("resources"))
                val exePath = Files.writeString(version.resolve(exe), "stub")
                Files.writeString(version.resolve("resources").resolve("app.asar"), "stub")
                procs += DiscordProcess(100L + i, exe, exePath.toString())
            }
            val settings = roaming.resolve("Vencord/settings/settings.json")
            Files.createDirectories(settings.parent)
            Files.writeString(settings, """{"plugins":{"XMusicOnlyPresence":{"enabled":true}}}""")
            val inv = DiscordInventoryScanner(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                object : DiscordProcessSource {
                    override fun snapshot() = procs
                    override fun snapshotComplete() = DiscordProcessSnapshot(procs, complete = true)
                },
                object : DiscordPipeSource {
                    override fun names() = emptyList<String>()
                    override fun observe() = DiscordPipeObservation(emptyList(), complete = true)
                },
                FixedClock(1, 1),
            ).scan(1)
            assertEquals(2, inv.hosts.size)
            assertTrue(inv.hosts.all { it.verified })
            val vencordBindings = inv.bindings.filter { it.loaderId.startsWith("vencord") }
            assertEquals(1, vencordBindings.size)
            assertNull(vencordBindings.single().hostId)
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun phoecordEnabledFalseMissingAndPluginsOffAreHonest() {
        val root = tempDir()
        try {
            val local = root.resolve("Local")
            val roaming = root.resolve("Roaming")
            val profile = root.resolve("Profile")
            Files.createDirectories(local.resolve("PhoeCord"))
            Files.writeString(local.resolve("PhoeCord/phoecord.exe"), "stub")
            val data = roaming.resolve("phoecord")
            val pluginDir = data.resolve("plugins/xmusic_only_presence")
            Files.createDirectories(pluginDir)
            Files.writeString(pluginDir.resolve("plugin.toml"), "id = \"xmusic_only_presence\"\n")
            Files.writeString(pluginDir.resolve("plugin.wasm"), "legacy-wasm")
            val config = data.resolve("config.toml")
            fun scan() = DiscordInventoryScanner(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                object : DiscordProcessSource {
                    override fun snapshot() = emptyList<DiscordProcess>()
                    override fun snapshotComplete() = DiscordProcessSnapshot(emptyList(), complete = true)
                },
                object : DiscordPipeSource {
                    override fun names() = emptyList<String>()
                    override fun observe() = DiscordPipeObservation(emptyList(), complete = true)
                },
                FixedClock(1, 1),
            ).scan(1)
            Files.writeString(config, "[plugins.xmusic_only_presence]\nenabled = false\n")
            assertEquals(DiscordFact.NO, scan().bindings.first { it.loaderId == "phoecord:data" }.enabled)
            Files.writeString(config, "[plugins.xmusic_only_presence]\nallowed_app_ids = [\"42\"]\n")
            assertEquals(DiscordFact.UNKNOWN, scan().bindings.first { it.loaderId == "phoecord:data" }.enabled)
            Files.writeString(config, "plugins_off = [\"xmusic_only_presence\"]\n[plugins.xmusic_only_presence]\nenabled = true\n")
            assertEquals(DiscordFact.NO, scan().bindings.first { it.loaderId == "phoecord:data" }.enabled)
            Files.writeString(config, "[plugins.xmusic_only_presence]\nenabled = true\n")
            assertEquals(DiscordFact.YES, scan().bindings.first { it.loaderId == "phoecord:data" }.enabled)
        } finally {
            cleanup(root)
        }
    }
}
