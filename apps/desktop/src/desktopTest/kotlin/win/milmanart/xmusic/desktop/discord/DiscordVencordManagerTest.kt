package win.milmanart.xmusic.desktop.discord

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiscordVencordManagerTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-discord-vencord-")
    private fun cleanup(root: Path) {
        runCatching { Files.walk(root).use { it.sorted(Comparator.reverseOrder()).forEach { p -> Files.deleteIfExists(p) } } }
    }

    private fun bundle(): VencordPluginBundle {
        val files = linkedMapOf(
            "index.ts" to "export default {};",
            "policy.js" to "export const policy = 1;",
            "policy.d.ts" to "export declare const policy: number;",
            "plugin-manifest.json" to """{"id":"xmusicOnlyPresence"}""",
            "README.md" to "# test",
            "LICENSE" to "MIT",
        )
        val hashes = files.mapValues { DiscordVencordManager.sha256Hex(it.value.toByteArray(Charsets.UTF_8)) }
        return VencordPluginBundle(files = files, sha256 = hashes)
    }

    private fun checkout(root: Path): Path {
        val co = root.resolve("vencord-checkout")
        Files.createDirectories(co.resolve("src/plugins"))
        Files.createDirectories(co.resolve("scripts/build"))
        Files.writeString(co.resolve("package.json"), """{"name":"vencord","version":"1.0.0"}""")
        Files.writeString(co.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n")
        return co
    }

    @Test
    fun stagesVerifiesStatusAndRemovesOwnedPlugin() {
        val root = tempDir()
        try {
            val local = root.resolve("Local")
            val roaming = root.resolve("Roaming")
            val profile = root.resolve("Profile")
            val co = checkout(root)
            val settings = roaming.resolve("Vencord/settings/settings.json")
            Files.createDirectories(settings.parent)
            Files.writeString(settings, """{"plugins":{"XMusicOnlyPresence":{"enabled":true,"allowedAppId":"1576693200893120772","keepCustomStatus":false},"IgnoreActivities":{"enabled":true}}}""")
            val mgr = DiscordVencordManager(
                DiscordRoots(local, roaming, profile),
                RealDiscordFileSystem(),
                InMemoryDiscordMutex(),
            )
            val b = bundle()
            val staged = mgr.stage(co, b)
            assertTrue(staged.ok)
            assertEquals(DiscordPluginState.SOURCE_STAGED, staged.state)
            val target = co.resolve("src/userplugins/xmusicOnlyPresence")
            assertTrue(Files.isRegularFile(target.resolve("index.ts")))
            assertTrue(Files.isRegularFile(profile.resolve("discord/vencord-receipt.json")))

            val beforeBuild = mgr.status(co, b)
            assertEquals(DiscordPluginState.SOURCE_STAGED, beforeBuild.state)
            assertFalse(beforeBuild.built)
            assertEquals(DiscordFact.YES, beforeBuild.enabled)
            assertTrue(beforeBuild.ignoreActivitiesEnabled)
            assertEquals("1576693200893120772", beforeBuild.allowedAppId)
            assertEquals(false, beforeBuild.keepCustomStatus)

            Files.createDirectories(co.resolve("dist"))
            Files.writeString(co.resolve("dist/renderer.js"), "console.log('XMusicOnlyPresence');")
            val built = mgr.status(co, b)
            assertEquals(DiscordPluginState.INSTALLED, built.state)
            assertTrue(built.built)

            // Tampering is detected and refuses destructive removal by default.
            Files.writeString(target.resolve("index.ts"), "tampered")
            val drift = mgr.status(co, b)
            assertEquals(DiscordPluginState.FOREIGN, drift.state)
            val refused = mgr.remove(co)
            assertFalse(refused.ok)
            assertEquals(DiscordPluginState.DRIFT, refused.state)
            val forced = mgr.remove(co, forceDrift = true)
            assertTrue(forced.ok)
            assertFalse(Files.exists(target))
            assertFalse(Files.exists(profile.resolve("discord/vencord-receipt.json")))
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun foreignPluginDirectoryIsNeverOverwritten() {
        val root = tempDir()
        try {
            val co = checkout(root)
            val target = co.resolve("src/userplugins/xmusicOnlyPresence")
            Files.createDirectories(target)
            Files.writeString(target.resolve("index.ts"), "someone else's plugin")
            val mgr = DiscordVencordManager(
                DiscordRoots(root.resolve("Local"), root.resolve("Roaming"), root.resolve("Profile")),
                RealDiscordFileSystem(),
                InMemoryDiscordMutex(),
            )
            val r = mgr.stage(co, bundle())
            assertFalse(r.ok)
            assertEquals(DiscordPluginState.FOREIGN, r.state)
            assertEquals("someone else's plugin", Files.readString(target.resolve("index.ts")))
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun rejectsInvalidCheckoutAndUnsafePaths() {
        val root = tempDir()
        try {
            val mgr = DiscordVencordManager(
                DiscordRoots(root.resolve("Local"), root.resolve("Roaming"), root.resolve("Profile")),
                RealDiscordFileSystem(),
                InMemoryDiscordMutex(),
            )
            val bad = root.resolve("bad")
            Files.createDirectories(bad)
            Files.writeString(bad.resolve("package.json"), """{"name":"not-vencord"}""")
            assertFalse(mgr.validateCheckout(bad).ok)
            assertTrue(DiscordPathSafety.isDisallowedPathForm("\\\\server\\share\\x"))
            assertTrue(DiscordPathSafety.isDisallowedPathForm("C:\\foo:ads"))
            assertTrue(DiscordPathSafety.isDisallowedPathForm("\\\\?\\C:\\x"))
            // Checkout overlapping the profile is refused.
            val profile = root.resolve("Profile")
            Files.createDirectories(profile.resolve("src/plugins"))
            Files.createDirectories(profile.resolve("scripts/build"))
            Files.writeString(profile.resolve("package.json"), """{"name":"vencord"}""")
            Files.writeString(profile.resolve("pnpm-lock.yaml"), "x")
            val overlap = mgr.validateCheckout(profile)
            assertFalse(overlap.ok)
            assertEquals("OVERLAPS_PROFILE_OR_CACHE", overlap.reason)
        } finally {
            cleanup(root)
        }
    }

    @Test
    fun busyMutexReturnsBusy() {
        val root = tempDir()
        try {
            val co = checkout(root)
            val busy = object : DiscordMutex {
                override fun <T> withLock(name: String, timeoutMs: Long, block: () -> T): T? = null
            }
            val mgr = DiscordVencordManager(
                DiscordRoots(root.resolve("Local"), root.resolve("Roaming"), root.resolve("Profile")),
                RealDiscordFileSystem(),
                busy,
            )
            val r = mgr.stage(co, bundle())
            assertFalse(r.ok)
            assertEquals("BUSY", r.reason)
        } finally {
            cleanup(root)
        }
    }
}
