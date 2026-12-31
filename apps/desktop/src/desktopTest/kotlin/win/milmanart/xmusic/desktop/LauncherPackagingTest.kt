package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Static contract checks for the Wave 5a packaging assets (no Gradle build or Windows host required). */
class LauncherPackagingTest {
    private fun repoRoot(): Path {
        var current: Path? = Paths.get("").toAbsolutePath().normalize()
        while (current != null) {
            if (Files.isRegularFile(current.resolve("settings.gradle.kts"))) return current
            current = current.parent
        }
        error("repository root (settings.gradle.kts) not found from ${Paths.get("").toAbsolutePath()}")
    }

    private fun read(root: Path, relative: String): String {
        val path = root.resolve(relative)
        assertTrue(Files.isRegularFile(path), "expected packaging file: $relative")
        return Files.readString(path, Charsets.UTF_8)
    }

    @Test
    fun packagingSchemasAreValidAndConsistentWithVersionRules() {
        val root = repoRoot()
        val currentSchema = Json.parseToJsonElement(
            read(root, "packaging/windows/current.schema.json"),
        ) as JsonObject
        assertEquals(JsonPrimitive("object"), currentSchema["type"])
        val defs = currentSchema["\$defs"] as JsonObject
        val versionName = defs["versionName"] as JsonObject
        val pattern = (versionName["pattern"] as JsonPrimitive).content
        val regex = Regex(pattern)
        assertTrue(regex.matches("0.4.0"))
        assertTrue(regex.matches("0.5.0-unified"))
        assertFalse(regex.matches("../evil"))
        assertFalse(regex.matches("1.0.0.tmp"))
        assertFalse(regex.matches(""))
        assertTrue(DesktopLauncherProtocol.isSafeVersionName("0.4.0"))
        assertTrue(DesktopLauncherProtocol.isSafeVersionName("0.5.0-unified"))
        assertFalse(DesktopLauncherProtocol.isSafeVersionName("../evil"))
        assertFalse(DesktopLauncherProtocol.isSafeVersionName("1.0.0.tmp"))
        val required = (currentSchema["required"] as JsonArray).map { (it as JsonPrimitive).content }
        assertTrue(required.contains("version"))

        val manifestSchema = Json.parseToJsonElement(
            read(root, "packaging/windows/release-manifest.schema.json"),
        ) as JsonObject
        val manifestRequired = (manifestSchema["required"] as JsonArray).map { (it as JsonPrimitive).content }
        for (field in listOf("schemaVersion", "kind", "version", "runtime", "app", "launcher", "files")) {
            assertTrue(manifestRequired.contains(field), "release manifest schema must require $field")
        }
        val examples = manifestSchema["examples"] as JsonArray
        val example = examples[0] as JsonObject
        val exampleVersion = (example["version"] as JsonPrimitive).content
        assertTrue(DesktopLauncherProtocol.isSafeVersionName(exampleVersion))
        val exampleRuntime = example["runtime"] as JsonObject
        assertEquals("runtime", (exampleRuntime["path"] as JsonPrimitive).content)
        assertEquals("runtime/bin/javaw.exe", (exampleRuntime["entrypoint"] as JsonPrimitive).content)
    }

    @Test
    fun releaseTasksAndScriptsDeclareRequiredLayoutAndHashes() {
        val root = repoRoot()
        val gradle = read(root, "apps/desktop/build.gradle.kts")
        // Existing dev staging behavior must stay present alongside the new release-layout tasks.
        assertTrue(gradle.contains("val stageDesktopRuntime by tasks.registering(Sync::class)"))
        assertTrue(gradle.contains("val verifyDesktopArgfile by tasks.registering"))
        assertTrue(gradle.contains("val stageReleaseAppImage by tasks.registering(Sync::class)"))
        assertTrue(gradle.contains("val verifyReleaseAppImage by tasks.registering"))
        assertTrue(gradle.contains("val stageReleaseRuntime by tasks.registering"))
        assertTrue(gradle.contains("requireReleaseNative"))
        val nativeBlock = gradle.substringAfter("nativeDistributions {").substringBefore("\n}", missingDelimiterValue = "")
        assertTrue(nativeBlock.contains("jdk.httpserver"), "nativeDistributions must include jdk.httpserver")
        val runtimeModulesBlock = gradle.substringAfter("val releaseRuntimeModules").substringBefore("val stageReleaseRuntime")
        assertTrue(runtimeModulesBlock.contains("\"jdk.httpserver\""), "releaseRuntimeModules must include jdk.httpserver")
        assertTrue(gradle.contains("requireRuntimeModule(releaseRuntimeDir.get().asFile, \"jdk.httpserver\", \"verifyReleaseAppImage\")"))
        assertTrue(gradle.contains("requireRuntimeModule(outDir, \"jdk.httpserver\", \"stageReleaseRuntime\")"))
        assertTrue(gradle.contains("-Dxmusic.xcore.dir=.") || gradle.contains("xmusic.xcore.dir=."))
        assertTrue(gradle.contains("into(releaseAppDir)"))
        assertTrue(gradle.contains("into(\"lib\")"))
        assertTrue(gradle.contains("lib/\$name"))
        assertTrue(gradle.contains("jvmArgs.txt"))
        assertTrue(gradle.contains("--strip-native-commands") || gradle.contains("javaw.exe"))
        assertFalse(gradle.contains("--strip-native-commands\n"))

        val buildRelease = read(root, "packaging/windows/build-release.ps1")
        for (token in listOf(
            "stageReleaseAppImage",
            "verifyReleaseAppImage",
            "stageReleaseRuntime",
            "xMusicSetup.exe",
            "Uninstall xMusic.exe",
            "xmusic-install.json",
            "verify-image.ps1",
            "xMusic.exe",
            "javaw.exe",
            "current.json",
            "manifest.json",
            "release.json",
            "sha256",
            "installer_tests",
            "ctest",
            "xmusic-stage-",
        )) {
            assertTrue(buildRelease.contains(token), "build-release.ps1 must reference $token")
        }
        assertFalse(buildRelease.contains("pfx", ignoreCase = true), "no signing key/cert material belongs in the script")
        assertFalse(buildRelease.contains("password", ignoreCase = true))

        val verify = read(root, ".github/scripts/verify-image.ps1")
        for (token in listOf(
            "xMusic.exe",
            "runtime/bin/javaw.exe",
            "jvmArgs.txt",
            "current.json",
            "manifest.json",
            "ReparsePoint",
            "sha256",
            "size",
            "staging",
            "Test-SafeVersionName",
            "Test-SafeRelativePath",
        )) {
            assertTrue(verify.contains(token), "verify-image.ps1 must reference $token")
        }
    }

    @Test
    fun nativeLauncherInstallerCoreAndDocsExist() {
        val root = repoRoot()
        for (file in listOf(
            "native/win_launcher/launcher_core.h",
            "native/win_launcher/launcher_core.cpp",
            "native/win_launcher/launcher.cpp",
            "native/win_launcher/launcher_tests.cpp",
            "native/win_launcher/installer_core.h",
            "native/win_launcher/installer_core.cpp",
            "native/win_launcher/installer_tests.cpp",
            "native/win_launcher/installer_main.cpp",
            "native/win_launcher/sha256.cpp",
            "native/win_launcher/release_manifest.cpp",
            "native/win_launcher/CMakeLists.txt",
            "apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopInstallerCli.kt",
            ".github/scripts/windows-release-lifecycle.ps1",
            "packaging/windows/README.md",
            "packaging/windows/current.schema.json",
            "packaging/windows/release-manifest.schema.json",
            ".github/scripts/verify-image.ps1",
        )) {
            assertTrue(Files.isRegularFile(root.resolve(file)), "missing Wave 5a file: $file")
        }
        val cmake = read(root, "native/win_launcher/CMakeLists.txt")
        assertTrue(cmake.contains("xmusic_installer_core"))
        assertTrue(cmake.contains("xMusicSetup"))
        assertTrue(cmake.contains("xMusicUninstaller"))
        assertTrue(cmake.contains("add_test(NAME launcher_tests"))
        assertTrue(cmake.contains("add_test(NAME installer_tests"))
        val launcherTests = read(root, "native/win_launcher/launcher_tests.cpp")
        assertTrue(launcherTests.contains("confirmStarted"))
        assertTrue(launcherTests.contains("validateInstallLayout"))
        val installerTests = read(root, "native/win_launcher/installer_tests.cpp")
        for (token in listOf(
            "testFailedActivationRollsBack",
            "testLockedFileDetection",
            "testRepeatedUpgradesAndPruning",
            "testInterruptedInstallCleansStaleStaging",
            "testUninstallPreservesByDefaultAndWipeRequiresConsent",
            "testInvalidVersionsAndSourcesRejected",
        )) {
            assertTrue(installerTests.contains(token), "installer tests must cover $token")
        }

        val readme = read(root, "packaging/windows/README.md")
        for (token in listOf(
            "Code signing",
            "Publisher",
            "Installer technology",
            "Legacy migration",
            "Update feed",
            "Shortcut policy",
            "Runtime sharing",
        )) {
            assertTrue(readme.contains(token), "README must document pending decision: $token")
        }
        assertTrue(readme.contains("xMusic.Player"))
        assertTrue(readme.contains("HKCU"))
        assertTrue(readme.contains("Unsigned"))
        assertTrue(readme.contains("latest.json"))
        assertTrue(readme.contains("Wave 5b handoff"))
        assertTrue(readme.contains("xmusic-install.json"))
        assertTrue(readme.contains("transaction journal"))

        val lifecycle = read(root, ".github/scripts/windows-release-lifecycle.ps1")
        for (token in listOf(
            "verify-image.ps1",
            "xMusicSetup.exe",
            "Uninstall xMusic.exe",
            "--xmusic-confirm-and-exit",
            "--uninstall",
            "--quiet",
            "javaw.exe",
        )) {
            assertTrue(lifecycle.contains(token), "lifecycle gate must reference $token")
        }
        val workflow = read(root, ".github/workflows/windows-test.yml")
        assertTrue(workflow.contains("build-release.ps1"))
        assertTrue(workflow.contains("windows-release-lifecycle.ps1"))
        assertTrue(workflow.contains("ctest"))
    }
}
