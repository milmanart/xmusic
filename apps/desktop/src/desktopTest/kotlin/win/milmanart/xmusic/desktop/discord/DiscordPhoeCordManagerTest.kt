package win.milmanart.xmusic.desktop.discord

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscordPhoeCordManagerTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-discord-phoecord-")
    private fun cleanup(root: Path) {
        runCatching { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach { p -> Files.deleteIfExists(p) } } }
    }

    @Test
    fun detectsLegacyPluginAndCleansUpWithoutTouchingUnrelatedFiles() {
        val root = tempDir()
        try {
            val local = root.resolve("Local")
            val roaming = root.resolve("Roaming")
            val profile = root.resolve("Profile")
            Files.createDirectories(local.resolve("PhoeCord"))
            Files.writeString(local.resolve("PhoeCord/phoecord.exe"), "stub")
            val data = roaming.resolve("phoecord")
            val pluginDir = data.resolve("plugins/xmusic_only_presence")
            Files.createDirectories(pluginDir.resolve("i18n"))
            Files.writeString(pluginDir.resolve("plugin.toml"), "id = \"xmusic_only_presence\"\n")
            Files.writeString(pluginDir.resolve("plugin.wasm"), "legacy-wasm-placeholder")
            Files.writeString(pluginDir.resolve("i18n/ru.ftl"), "x")
            Files.writeString(data.resolve("ca.pem"), "keep-ca")
            Files.createDirectories(data.resolve("plugins/no_track"))
            Files.writeString(data.resolve("plugins/no_track/plugin.toml"), "id = \"no_track\"\n")
            Files.writeString(
                data.resolve("config.toml"),
                "plugins_off = [\"no_track\", \"xmusic_only_presence\"]\n\n[plugins.no_track]\nfoo = 1\n\n[plugins.xmusic_only_presence]\nallowed_app_ids = [\"1576693200893120772\"]\nkeep_custom_status = true\n",
            )
            val mgr = DiscordPhoeCordManager(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                InMemoryDiscordMutex(),
            )
            val st = mgr.inspect()
            assertTrue(st.cliPresent)
            assertEquals(DiscordPluginState.LEGACY, st.pluginState)
            assertTrue(st.inPluginsOff)
            assertEquals(DiscordFact.NO, st.enabled)
            assertEquals(listOf("1576693200893120772"), st.allowedAppIds)
            assertEquals(DiscordFilterCoverage.UNSUPPORTED, st.coverage)

            // Hash differs from the upstream known wasm -> refuse without explicit drift allowance.
            val refused = mgr.removePlugin(allowDrift = false)
            assertFalse(refused.ok)
            assertEquals(DiscordPluginState.DRIFT, refused.state)
            assertTrue(Files.exists(pluginDir.resolve("plugin.wasm")))

            val removed = mgr.removePlugin(allowDrift = true)
            assertTrue(removed.ok, removed.reason)
            assertEquals(DiscordPluginState.ABSENT, removed.state)
            assertFalse(Files.exists(pluginDir))
            val cfg = Files.readString(data.resolve("config.toml"))
            assertFalse(cfg.contains("xmusic_only_presence"))
            assertTrue(cfg.contains("[plugins.no_track]"))
            assertTrue(cfg.contains("plugins_off"))
            assertTrue(cfg.contains("no_track"))
            assertEquals("keep-ca", Files.readString(data.resolve("ca.pem")))
            assertTrue(Files.exists(data.resolve("plugins/no_track/plugin.toml")))
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun unsupportedTomlBlocksRemovalWithoutTouchingPlugin() {
        val root = tempDir()
        try {
            val data = root.resolve("Roaming/phoecord")
            val pluginDir = data.resolve("plugins/xmusic_only_presence")
            Files.createDirectories(pluginDir)
            Files.writeString(pluginDir.resolve("plugin.toml"), "x")
            Files.writeString(pluginDir.resolve("plugin.wasm"), "x")
            Files.writeString(data.resolve("config.toml"), "plugins = { xmusic_only_presence = { enabled = true } }\n")
            val mgr = DiscordPhoeCordManager(
                DiscordRoots(root.resolve("Local"), root.resolve("Roaming"), root.resolve("Profile")),
                RealDiscordFileSystem(),
                InMemoryDiscordMutex(),
            )
            assertFalse(mgr.inspect().configSupported)
            val r = mgr.removePlugin(allowDrift = true)
            assertFalse(r.ok)
            assertEquals("CONFIG_UNSUPPORTED_TOML", r.reason)
            assertTrue(Files.exists(pluginDir.resolve("plugin.wasm")))
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun enabledFlagAndPluginsOffAreHonored() {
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
            val mgr = DiscordPhoeCordManager(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                InMemoryDiscordMutex(),
            )
            Files.writeString(config, "[plugins.xmusic_only_presence]\nenabled = false\n")
            assertEquals(DiscordFact.NO, mgr.inspect().enabled)
            Files.writeString(config, "[plugins.xmusic_only_presence]\nallowed_app_ids = [\"42\"]\n")
            assertEquals(DiscordFact.UNKNOWN, mgr.inspect().enabled)
            Files.writeString(config, "plugins_off = [\"xmusic_only_presence\"]\n[plugins.xmusic_only_presence]\nenabled = true\n")
            val off = mgr.inspect()
            assertEquals(DiscordFact.NO, off.enabled)
            assertTrue(off.inPluginsOff)
            Files.writeString(config, "[plugins.xmusic_only_presence]\nenabled = true\n")
            assertEquals(DiscordFact.YES, mgr.inspect().enabled)
        } finally {
            cleanup(root)
        }
    }
}
