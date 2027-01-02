import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.testing.Test
import org.gradle.jvm.tasks.Jar
import java.io.File

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

/** Reads the `MODULES="..."` line from a jlink runtime's `release` file and requires [module] to be present. */
fun requireRuntimeModule(runtimeDir: File, module: String, context: String) {
    val releaseFile = File(runtimeDir, "release")
    check(releaseFile.isFile) { "$context: runtime release file is missing: ${releaseFile.absolutePath}" }
    val modulesLine = releaseFile.readLines(Charsets.UTF_8).firstOrNull { it.startsWith("MODULES=") }
        ?: error("$context: runtime release file has no MODULES entry")
    val modules = modulesLine.removePrefix("MODULES=").trim().trim('"').split(' ').filter { it.isNotEmpty() }.toSet()
    check(module in modules) {
        "$context: release runtime is missing required module $module (found ${modules.size} modules)"
    }
}

kotlin {
    jvm("desktop")

    sourceSets {
        getByName("desktopMain").dependencies {
            implementation(project(":base"))
            implementation(project(":net"))
            implementation(project(":connect"))
            implementation(project(":audio"))
            implementation(project(":personalization"))
            implementation(project(":audiomood"))
            implementation(project(":offload"))
            implementation(project(":player"))
            implementation(project(":ui"))
            implementation(project(":ml"))
            implementation(compose.desktop.currentOs)
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.coroutines.swing)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.okhttp)
            // JNA: Windows DPAPI secret store and Win32 OS integration adapters (tray, hotkeys, sleep inhibit, power events).
            implementation(libs.jna.platform)
            // Durable local personalization store (same schema as the Android host's SQLite analytics store).
            implementation(libs.sqlite.jdbc)
            // sqlite-jdbc logs through SLF4J; the desktop has no logger backend, so silence the no-provider warning.
            implementation(libs.slf4j.nop)
            implementation(libs.lifecycle.runtime.compose)
            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor)
        }
        getByName("desktopTest").dependencies {
            implementation(kotlin("test"))
            implementation(compose.desktop.uiTestJUnit4)
        }
    }
}

// -PxcoreDir=<path relative to the repository root or absolute>, or native/xcore/build/windows-x64 when present.
val xcoreDir: String? = run {
    val prop = providers.gradleProperty("xcoreDir").orNull
    when {
        prop != null -> rootProject.file(prop).absolutePath
        rootProject.file("native/xcore/build/windows-x64").isDirectory -> rootProject.file("native/xcore/build/windows-x64").absolutePath
        else -> null
    }
}

// -PsmtcDir=<path relative to the repository root or absolute>, or native/win_smtc/build/windows-x64 when present.
val smtcDir: String? = run {
    val prop = providers.gradleProperty("smtcDir").orNull
    when {
        prop != null -> rootProject.file(prop).absolutePath
        rootProject.file("native/win_smtc/build/windows-x64").isDirectory -> rootProject.file("native/win_smtc/build/windows-x64").absolutePath
        else -> null
    }
}

// -PfocusDir=<path relative to the repository root or absolute>, or native/win_focus_worker/build/windows-x64 when present.
val focusDir: String? = run {
    val prop = providers.gradleProperty("focusDir").orNull
    when {
        prop != null -> rootProject.file(prop).absolutePath
        rootProject.file("native/win_focus_worker/build/windows-x64").isDirectory ->
            rootProject.file("native/win_focus_worker/build/windows-x64").absolutePath
        else -> null
    }
}

// -PrtcDir=<path relative to the repository root or absolute>, or native/win_rtc/build/windows-x64 when present.
val rtcDir: String? = run {
    val prop = providers.gradleProperty("rtcDir").orNull
    when {
        prop != null -> rootProject.file(prop).absolutePath
        rootProject.file("native/win_rtc/build/windows-x64").isDirectory ->
            rootProject.file("native/win_rtc/build/windows-x64").absolutePath
        else -> null
    }
}

// -PvideoDir=<path relative to the repository root or absolute>, or native/win_video/build/windows-x64 when present.
val videoDir: String? = run {
    val prop = providers.gradleProperty("videoDir").orNull
    when {
        prop != null -> rootProject.file(prop).absolutePath
        rootProject.file("native/win_video/build/windows-x64").isDirectory -> rootProject.file("native/win_video/build/windows-x64").absolutePath
        else -> null
    }
}

val isWindowsHost: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

// Native SMTC is required for tests when -PsmtcDir was explicitly supplied or the default DLL exists.
// Otherwise a genuinely absent optional DLL only skips the real-native tests.
val smtcDirSupplied: Boolean = providers.gradleProperty("smtcDir").orNull != null
val defaultSmtcDll: File = rootProject.file("native/win_smtc/build/windows-x64/win_smtc.dll")
val smtcRequired: Boolean = smtcDirSupplied || defaultSmtcDll.isFile

val updatePayloadZipForTests: String = providers.gradleProperty("updatePayloadZip").orNull?.trim().orEmpty()
tasks.withType<Test>().configureEach {
    systemProperty("xmusic.smtc.required", smtcRequired.toString())
    // JVM-only test hook switch read by native test hooks (fault injection/release).
    systemProperty("xmusic.smtc.tests", "true")
    // Optional real CI artifact hook: validates the generated OTA app/** payload with SafeZipExtractor.
    systemProperty("xmusic.updatePayloadZip", updatePayloadZipForTests)
    inputs.property("xmusic.updatePayloadZip", updatePayloadZipForTests)
    val smtcDll = smtcDir?.let { File(it, "win_smtc.dll") }
    if (smtcDll != null && smtcDll.isFile) {
        inputs.file(smtcDll)
            .withPropertyName("winSmtcDll")
            .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.NONE)
    }
}

compose.desktop {
    application {
        mainClass = "win.milmanart.xmusic.desktop.MainKt"
        // Native library locations are discovered at runtime (system property, packaged resources next to the
        // application jars, or repository build dirs for direct run) so packaged images stay relocatable and never
        // embed absolute build-machine paths. Tests/staging still receive explicit xmusic.xcore.dir/xmusic.smtc.dir.
        // Windows: use the OS root certificate store (Norton/enterprise TLS interception on this PC);
        // tls is also set first thing in Main.kt before any HTTP client exists.
        if (isWindowsHost) {
            jvmArgs.add("-Djavax.net.ssl.trustStoreType=Windows-ROOT")
        }
        nativeDistributions {
            // jpackage trims the runtime; DesktopGoogleAuth uses com.sun.net.httpserver (jdk.httpserver) and
            // SunMSCAPI (Windows-ROOT trust store configured above) is not detected automatically on Windows.
            val runtimeModules = mutableListOf("jdk.httpserver")
            if (isWindowsHost) runtimeModules += "jdk.crypto.mscapi"
            modules(*runtimeModules.toTypedArray())
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// Direct-launch staging for cold-start metrics / smoke runs without the Gradle daemon in the measured path:
//   .\gradlew.bat :apps:desktop:stageDesktopRuntime
//   build\stage\xmusic.bat --smoke-exit-ms=2500
// or:
//   java @build\stage\jvmArgs.txt --smoke-exit-ms=2500
// ---------------------------------------------------------------------------------------------------------
// Resolved runtime classpath of desktop/main: conflict-resolved single versions of every dependency.
val desktopRuntimeClasspath = configurations.getByName("desktopRuntimeClasspath")

val stageDesktopRuntime by tasks.registering(Sync::class) {
    group = "application"
    description = "Stages runtime jars, jvmArgs.txt and xmusic.bat into build/stage for a direct java.exe launch."
    dependsOn("desktopJar")
    val stageDir = layout.buildDirectory.dir("stage")
    into(stageDir.map { it.dir("lib") })
    from(tasks.named<Jar>("desktopJar").flatMap { it.archiveFile })
    from(desktopRuntimeClasspath)
    // The generated launcher files carry absolute paths and must be regenerated when the project or xcore path
    // changes (e.g. after moving the repository); declare them as outputs and path/flag inputs explicitly.
    inputs.property("xcoreDir", xcoreDir ?: "")
    inputs.property("smtcDir", smtcDir ?: "")
    inputs.property("focusDir", focusDir ?: "")
    inputs.property("rtcDir", rtcDir ?: "")
    inputs.property("videoDir", videoDir ?: "")
    inputs.property("stageRoot", stageDir.get().asFile.absolutePath)
    inputs.property("isWindowsHost", isWindowsHost)
    inputs.property("launcherJavaHome", System.getProperty("java.home") ?: "")
    outputs.file(stageDir.map { it.file("jvmArgs.txt") })
    outputs.file(stageDir.map { it.file("xmusic.bat") })
    doLast {
        val root = stageDir.get().asFile
        val libDir = File(root, "lib")
        // Keep Gradle's resolved runtime order (app jar first, then its runtime classpath), matching :apps:desktop:run.
        val ordered = LinkedHashSet<File>()
        ordered += tasks.named<Jar>("desktopJar").get().archiveFile.get().asFile
        desktopRuntimeClasspath.files.forEach { file -> if (file.isFile && file.name.endsWith(".jar")) ordered += file }
        val jars = ordered.toList()
        val classpath = jars.joinToString(File.pathSeparator) { File(libDir, it.name).absolutePath.replace('\\', '/') }

        fun quotedRuntimeOption(name: String, rawPath: String): String {
            val normalized = rawPath.replace('\\', '/')
            require(normalized.none { it == '\r' || it == '\n' || it == '"' }) {
                "stageDesktopRuntime: invalid character in -D$name path"
            }
            return "\"-D$name=$normalized\""
        }

        val args = mutableListOf<String>()
        if (xcoreDir != null) args += quotedRuntimeOption("xmusic.xcore.dir", xcoreDir)
        if (smtcDir != null) args += quotedRuntimeOption("xmusic.smtc.dir", smtcDir)
        if (focusDir != null) args += quotedRuntimeOption("xmusic.focus.worker.dir", focusDir)
        if (rtcDir != null) args += quotedRuntimeOption("xmusic.rtc.worker.dir", rtcDir)
        if (videoDir != null) args += quotedRuntimeOption("xmusic.video.dir", videoDir)
        if (isWindowsHost) args += "-Djavax.net.ssl.trustStoreType=Windows-ROOT"
        args += "-Dfile.encoding=UTF-8"
        args += "-cp"
        args += "\"$classpath\""
        args += "win.milmanart.xmusic.desktop.MainKt"
        File(root, "jvmArgs.txt").writeText(args.joinToString("\n") + "\n", Charsets.UTF_8)

        val gradleJava = File(System.getProperty("java.home"), "bin/java.exe").absolutePath
        val launcher = """
            |@echo off
            |setlocal
            |set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
            |if not defined JAVA_HOME set "JAVA_EXE=$gradleJava"
            |if not exist "%JAVA_EXE%" set "JAVA_EXE=$gradleJava"
            |"%JAVA_EXE%" @"%~dp0jvmArgs.txt" %*
            |""".trimMargin().replace("\n", "\r\n") + "\r\n"
        File(root, "xmusic.bat").writeText(launcher, Charsets.UTF_8)
        logger.lifecycle(
            "stageDesktopRuntime: ${jars.size} jars in $libDir, launcher ${File(root, "xmusic.bat")}, args ${File(root, "jvmArgs.txt")}",
        )
    }
}

val verifyDesktopArgfile by tasks.registering {
    group = "verification"
    description = "Checks that staged jvmArgs.txt carries each configured native directory option once as one fully quoted line."
    dependsOn(stageDesktopRuntime)
    doLast {
        val argfile = layout.buildDirectory.dir("stage").get().asFile.resolve("jvmArgs.txt")
        check(argfile.isFile) { "verifyDesktopArgfile: staged jvmArgs.txt is missing" }
        val lines = argfile.readLines(Charsets.UTF_8)
        fun verifyOption(name: String, rawPath: String) {
            val normalized = rawPath.replace('\\', '/')
            check(normalized.none { it == '\r' || it == '\n' || it == '"' }) {
                "verifyDesktopArgfile: invalid character in -D$name path"
            }
            val expected = "\"-D$name=$normalized\""
            val matches = lines.filter { line -> line.contains("-D$name=") }
            check(matches.size == 1) {
                "verifyDesktopArgfile: expected exactly one line containing -D$name, found ${matches.size}"
            }
            check(matches[0] == expected) {
                "verifyDesktopArgfile: -D$name must appear as one fully quoted argument line"
            }
        }
        if (xcoreDir != null) verifyOption("xmusic.xcore.dir", xcoreDir)
        if (smtcDir != null) verifyOption("xmusic.smtc.dir", smtcDir)
        if (focusDir != null) verifyOption("xmusic.focus.worker.dir", focusDir)
        if (rtcDir != null) verifyOption("xmusic.rtc.worker.dir", rtcDir)
        if (videoDir != null) verifyOption("xmusic.video.dir", videoDir)
    }
}

// ---------------------------------------------------------------------------------------------------------
// Wave 5a relocatable Windows release app image (no new plugins/dependencies):
//   .\gradlew.bat :apps:desktop:stageReleaseAppImage :apps:desktop:verifyReleaseAppImage ^
//       -PreleaseVersion=0.6.3
// Output: build/release/versions/<releaseVersion>/app/{lib/*.jar, xcore.dll?, win_smtc.dll?, jvmArgs.txt}
// jvmArgs.txt contains only relative classpath/native paths so the image works from any install root with cwd
// versions/<ver>/app (launcher contract in packaging/windows/README.md). build-release.ps1 wraps this task.
// ---------------------------------------------------------------------------------------------------------
val releaseVersion: String = run {
    val raw = providers.gradleProperty("releaseVersion").orNull?.trim()?.takeIf { it.isNotEmpty() } ?: "0.6.3"
    val pattern = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,95}$")
    check(pattern.matches(raw) && !raw.endsWith(".") && !raw.endsWith(".tmp", ignoreCase = true)) {
        "releaseVersion must be a safe single path component (got '$raw')"
    }
    val reserved = setOf("CON", "PRN", "AUX", "NUL") + (1..9).flatMap { listOf("COM$it", "LPT$it") }
    check(raw.substringBefore('.').uppercase() !in reserved) {
        "releaseVersion is a reserved Windows device name: $raw"
    }
    raw
}

val releaseXcoreDll: File? = xcoreDir?.let { File(it, "xcore.dll") }?.takeIf { it.isFile }
val releaseSmtcDll: File? = smtcDir?.let { File(it, "win_smtc.dll") }?.takeIf { it.isFile }
val releaseFocusWorker: File? = focusDir?.let { File(it, "xmusic-focus-worker.exe") }?.takeIf { it.isFile }
val releaseRtcWorker: File? = rtcDir?.let { File(it, "xmusic-rtc-worker.exe") }?.takeIf { it.isFile }
val releaseVideoExe: File? = videoDir?.let { File(it, "xmusic-video-worker.exe") }?.takeIf { it.isFile }
val releaseAppDir = layout.buildDirectory.dir("release/versions/$releaseVersion/app")
val releaseRepoRootPath = rootProject.projectDir.absolutePath
val releaseBuildDirPath = layout.buildDirectory.get().asFile.absolutePath
val requireReleaseNative: Boolean = providers.gradleProperty("requireReleaseNative").orNull == "true"

val stageReleaseAppImage by tasks.registering(Sync::class) {
    group = "application"
    description = "Assembles relocatable release app image versions/$releaseVersion/app with relative jvmArgs.txt."
    dependsOn("desktopJar")
    // App root receives native artifacts and jvmArgs.txt; only JARs are placed inside lib/.
    into(releaseAppDir)
    from(tasks.named<Jar>("desktopJar").flatMap { it.archiveFile }) { into("lib") }
    from(desktopRuntimeClasspath) { into("lib") }
    if (releaseXcoreDll != null) from(releaseXcoreDll)
    if (releaseSmtcDll != null) from(releaseSmtcDll)
    if (releaseFocusWorker != null) from(releaseFocusWorker)
    if (releaseRtcWorker != null) from(releaseRtcWorker)
    if (releaseVideoExe != null) from(releaseVideoExe)
    inputs.property("releaseVersion", releaseVersion)
    inputs.property("hasXcoreDll", releaseXcoreDll != null)
    inputs.property("hasSmtcDll", releaseSmtcDll != null)
    inputs.property("hasFocusWorker", releaseFocusWorker != null)
    inputs.property("hasRtcWorker", releaseRtcWorker != null)
    inputs.property("hasVideoExe", releaseVideoExe != null)
    inputs.property("isWindowsHost", isWindowsHost)
    outputs.file(releaseAppDir.map { it.file("jvmArgs.txt") })
    doLast {
        val appDir = releaseAppDir.get().asFile
        val libDir = File(appDir, "lib")
        val ordered = LinkedHashMap<String, File>()
        val appJar = tasks.named<Jar>("desktopJar").get().archiveFile.get().asFile
        ordered[appJar.name] = appJar
        desktopRuntimeClasspath.files
            .filter { it.isFile && it.name.endsWith(".jar") }
            .forEach { jar -> if (jar.name !in ordered) ordered[jar.name] = jar }
        val entries = ordered.keys.map { name ->
            val staged = File(libDir, name)
            check(staged.isFile) { "stageReleaseAppImage: staged jar is missing: ${staged.name}" }
            "lib/$name"
        }
        check(entries.isNotEmpty()) { "stageReleaseAppImage: no classpath jars were staged" }
        val args = mutableListOf<String>()
        if (releaseXcoreDll != null) args += "\"-Dxmusic.xcore.dir=.\""
        if (releaseSmtcDll != null) args += "\"-Dxmusic.smtc.dir=.\""
        if (releaseFocusWorker != null) args += "\"-Dxmusic.focus.worker.dir=.\""
        if (releaseRtcWorker != null) args += "\"-Dxmusic.rtc.worker.dir=.\""
        if (releaseVideoExe != null) args += "\"-Dxmusic.video.dir=.\""
        // Release-only default: Connect uses the production broker. Dev staging, tests and smoke images never carry
        // this flag, so they stay isolated and opt-in.
        args += "-Dxmusic.release=1"
        if (isWindowsHost) args += "-Djavax.net.ssl.trustStoreType=Windows-ROOT"
        args += "-Dfile.encoding=UTF-8"
        args += "-cp"
        args += "\"${entries.joinToString(";")}\""
        args += "win.milmanart.xmusic.desktop.MainKt"
        File(appDir, "jvmArgs.txt").writeText(args.joinToString("\n") + "\n", Charsets.UTF_8)
        logger.lifecycle(
            "stageReleaseAppImage: versions/$releaseVersion/app (${entries.size} jars, " +
                "xcore=${releaseXcoreDll != null}, smtc=${releaseSmtcDll != null}, " +
                "focus=${releaseFocusWorker != null}, rtc=${releaseRtcWorker != null}, " +
                "video=${releaseVideoExe != null})",
        )
    }
}

val verifyReleaseAppImage by tasks.registering {
    group = "verification"
    description = "Validates the relocatable release app image (relative paths, no build/repo leakage, jars present)."
    dependsOn(stageReleaseAppImage, "stageReleaseRuntime")
    inputs.property("releaseVersion", releaseVersion)
    inputs.property("requireReleaseNative", requireReleaseNative)
    inputs.property("repoRoot", releaseRepoRootPath)
    doLast {
        val appDir = releaseAppDir.get().asFile
        check(appDir.isDirectory) { "verifyReleaseAppImage: app directory is missing: $appDir" }
        requireRuntimeModule(releaseRuntimeDir.get().asFile, "jdk.httpserver", "verifyReleaseAppImage")
        val argfile = File(appDir, "jvmArgs.txt")
        check(argfile.isFile) { "verifyReleaseAppImage: jvmArgs.txt is missing" }
        val bytes = argfile.readBytes()
        check(bytes.isNotEmpty() && bytes.size <= 256 * 1024) {
            "verifyReleaseAppImage: jvmArgs.txt must be 1..${256 * 1024} bytes (got ${bytes.size})"
        }
        val text = String(bytes, Charsets.UTF_8)
        check(text.isNotBlank()) { "verifyReleaseAppImage: jvmArgs.txt is whitespace-only" }
        val normalizedText = text.replace('\\', '/')
        val repoPath = releaseRepoRootPath.replace('\\', '/')
        val buildPath = releaseBuildDirPath.replace('\\', '/')
        check(!normalizedText.contains(repoPath, ignoreCase = true)) {
            "verifyReleaseAppImage: jvmArgs.txt leaks the repository path"
        }
        check(!normalizedText.contains(buildPath, ignoreCase = true)) {
            "verifyReleaseAppImage: jvmArgs.txt leaks the build directory path"
        }
        check(!Regex("(?i)(^|[\\s\"=;])[A-Za-z]:[\\\\/]").containsMatchIn(text)) {
            "verifyReleaseAppImage: jvmArgs.txt contains an absolute Windows path"
        }
        check(
            !normalizedText.contains("native/xcore") &&
                !normalizedText.contains("native/win_smtc") &&
                !normalizedText.contains("native/win_focus_worker") &&
                !normalizedText.contains("native/win_rtc") &&
                !normalizedText.contains("native/win_video"),
        ) {
            "verifyReleaseAppImage: jvmArgs.txt leaks repository native paths"
        }

        fun isSafeRelative(value: String): Boolean {
            if (value.isEmpty() || value.length > 512) return false
            if (value.startsWith("/") || value.startsWith("\\")) return false
            if (Regex("^[A-Za-z]:").containsMatchIn(value)) return false
            if (value.any { it == ':' || it == '"' || it.code < 0x20 }) return false
            val segments = value.split('/', '\\')
            return segments.none { it.isEmpty() || it == ".." }
        }

        val lines = text.lines()
        var classpath: List<String>? = null
        var index = 0
        while (index < lines.size) {
            val trimmed = lines[index].trim()
            if (trimmed.isEmpty()) {
                index++
                continue
            }
            val unquoted = trimmed.removeSurrounding("\"")
            if (unquoted == "-cp" || unquoted == "-classpath") {
                check(index + 1 < lines.size) { "verifyReleaseAppImage: -cp has no value" }
                val value = lines[index + 1].trim().removeSurrounding("\"")
                classpath = value.split(';')
                index += 2
                continue
            }
            val pathProperty = listOf(
                "-Dxmusic.xcore.dir=",
                "-Dxmusic.smtc.dir=",
                "-Dxmusic.focus.worker.dir=",
                "-Dxmusic.rtc.worker.dir=",
                "-Dxmusic.video.dir=",
                "-Djava.library.path=",
                "-Dcompose.application.resources.dir=",
            ).firstOrNull { unquoted.startsWith(it) }
            if (pathProperty != null) {
                val value = unquoted.substringAfter('=')
                check(isSafeRelative(value)) {
                    "verifyReleaseAppImage: $pathProperty must be a safe relative path (got '$value')"
                }
                check(value == ".") {
                    "verifyReleaseAppImage: native property $pathProperty must reference the app directory '.'"
                }
            }
            index++
        }
        val entries = classpath ?: error("verifyReleaseAppImage: jvmArgs.txt has no -cp/-classpath")
        check(entries.isNotEmpty()) { "verifyReleaseAppImage: classpath is empty" }
        for (entry in entries) {
            check(isSafeRelative(entry)) { "verifyReleaseAppImage: unsafe classpath entry '$entry'" }
            check(entry.startsWith("lib/")) { "verifyReleaseAppImage: classpath entry must be under lib/: '$entry'" }
            check(File(appDir, entry).isFile) { "verifyReleaseAppImage: classpath jar is missing: '$entry'" }
        }
        val nativeArtifacts = listOf(
            "xcore.dll",
            "win_smtc.dll",
            "xmusic-focus-worker.exe",
            "xmusic-rtc-worker.exe",
            "xmusic-video-worker.exe",
        )
        if (requireReleaseNative) {
            for (artifact in nativeArtifacts) {
                check(File(appDir, artifact).isFile) {
                    "verifyReleaseAppImage: required native artifact is missing: $artifact"
                }
            }
        }
        for (artifact in nativeArtifacts) {
            val file = File(appDir, artifact)
            if (file.exists()) check(file.isFile) { "verifyReleaseAppImage: $artifact is not a regular file" }
        }
        val options = lines.map { it.trim().removeSurrounding("\"") }
        if (options.any { it.startsWith("-Dxmusic.focus.worker.dir=") } &&
            !File(appDir, "xmusic-focus-worker.exe").isFile
        ) {
            error("verifyReleaseAppImage: jvmArgs.txt references focus worker dir but xmusic-focus-worker.exe is missing")
        }
        if (options.any { it.startsWith("-Dxmusic.rtc.worker.dir=") } &&
            !File(appDir, "xmusic-rtc-worker.exe").isFile
        ) {
            error("verifyReleaseAppImage: jvmArgs.txt references rtc worker dir but xmusic-rtc-worker.exe is missing")
        }
        if (options.any { it.startsWith("-Dxmusic.video.dir=") } &&
            !File(appDir, "xmusic-video-worker.exe").isFile
        ) {
            error("verifyReleaseAppImage: jvmArgs.txt references video dir but xmusic-video-worker.exe is missing")
        }
        val trimmedLines = lines.map { it.trim().removeSurrounding("\"") }
        val hasXcore = trimmedLines.any { it.startsWith("-Dxmusic.xcore.dir=") }
        val hasSmtc = trimmedLines.any { it.startsWith("-Dxmusic.smtc.dir=") }
        check(File(appDir, "xcore.dll").isFile == hasXcore) {
            "verifyReleaseAppImage: xcore.dll root artifact and jvmArgs -Dxmusic.xcore.dir must agree"
        }
        check(File(appDir, "win_smtc.dll").isFile == hasSmtc) {
            "verifyReleaseAppImage: win_smtc.dll root artifact and jvmArgs -Dxmusic.smtc.dir must agree"
        }
        val hasFocus = trimmedLines.any { it.startsWith("-Dxmusic.focus.worker.dir=") }
        val hasRtc = trimmedLines.any { it.startsWith("-Dxmusic.rtc.worker.dir=") }
        val hasVideo = trimmedLines.any { it.startsWith("-Dxmusic.video.dir=") }
        check(trimmedLines.count { it == "-Dxmusic.release=1" } == 1) {
            "verifyReleaseAppImage: jvmArgs.txt must contain exactly one -Dxmusic.release=1 release-defaults flag"
        }
        check(File(appDir, "xmusic-focus-worker.exe").isFile == hasFocus) {
            "verifyReleaseAppImage: xmusic-focus-worker.exe root artifact and jvmArgs -Dxmusic.focus.worker.dir must agree"
        }
        check(File(appDir, "xmusic-rtc-worker.exe").isFile == hasRtc) {
            "verifyReleaseAppImage: xmusic-rtc-worker.exe root artifact and jvmArgs -Dxmusic.rtc.worker.dir must agree"
        }
        check(File(appDir, "xmusic-video-worker.exe").isFile == hasVideo) {
            "verifyReleaseAppImage: xmusic-video-worker.exe root artifact and jvmArgs -Dxmusic.video.dir must agree"
        }
        val allowedRootEntries = setOf(
            "lib",
            "jvmArgs.txt",
            "xcore.dll",
            "win_smtc.dll",
            "xmusic-focus-worker.exe",
            "xmusic-rtc-worker.exe",
            "xmusic-video-worker.exe",
        )
        val unexpected = appDir.listFiles().orEmpty()
            .map { it.name }
            .filter { it !in allowedRootEntries }
        check(unexpected.isEmpty()) {
            "verifyReleaseAppImage: unexpected/stale files in app root: $unexpected"
        }
    }
}

// ---------------------------------------------------------------------------------------------------------
// Dedicated release runtime image (H2): jlink WITHOUT --strip-native-commands so runtime/bin/javaw.exe is
// retained for the native launcher. Deterministic output directory consumed by build-release.ps1.
// No new plugins/dependencies: uses the running JDK's jlink binary and jmods.
// ---------------------------------------------------------------------------------------------------------
val releaseRuntimeDir = layout.buildDirectory.dir("release/runtime")
val releaseRuntimeModules: List<String> = buildList {
    addAll(
        listOf(
            "java.base",
            "java.compiler",
            "java.datatransfer",
            "java.desktop",
            "java.instrument",
            "java.logging",
            "java.management",
            "java.naming",
            "java.net.http",
            "java.prefs",
            "java.rmi",
            "java.scripting",
            "java.security.jgss",
            "java.security.sasl",
            "java.sql",
            "java.transaction.xa",
            "java.xml",
            "jdk.charsets",
            "jdk.crypto.ec",
            "jdk.httpserver",
            "jdk.localedata",
            "jdk.unsupported",
            "jdk.zipfs",
        ),
    )
    if (isWindowsHost) add("jdk.crypto.mscapi")
}
val stageReleaseRuntime by tasks.registering {
    group = "application"
    description = "Builds the relocatable release JRE with jlink while retaining javaw.exe and required modules."
    inputs.property("releaseRuntimeModules", releaseRuntimeModules.joinToString(","))
    inputs.property("javaHome", System.getProperty("java.home") ?: "")
    inputs.property("isWindowsHost", isWindowsHost)
    outputs.dir(releaseRuntimeDir)
    doLast {
        val outDir = releaseRuntimeDir.get().asFile
        if (outDir.exists()) {
            check(outDir.deleteRecursively()) { "stageReleaseRuntime: cannot clean ${outDir.absolutePath}" }
        }
        val javaHome = File(System.getProperty("java.home"))
        val exeName = if (isWindowsHost) "jlink.exe" else "jlink"
        val jlink = File(File(javaHome, "bin"), exeName)
        check(jlink.isFile) { "stageReleaseRuntime: jlink not found at ${jlink.absolutePath}" }
        val jmods = File(javaHome, "jmods")
        check(jmods.isDirectory) { "stageReleaseRuntime: jmods directory missing at ${jmods.absolutePath}" }
        val command = listOf(
            jlink.absolutePath,
            "--module-path", jmods.absolutePath,
            "--add-modules", releaseRuntimeModules.joinToString(","),
            "--output", outDir.absolutePath,
            "--no-header-files",
            "--no-man-pages",
            "--strip-debug",
            "--compress=2",
        )
        val result = providers.exec {
            commandLine(command)
        }.result.get()
        if (result.exitValue != 0) {
            error("stageReleaseRuntime: jlink failed with exit code ${result.exitValue}")
        }
        requireRuntimeModule(outDir, "jdk.httpserver", "stageReleaseRuntime")
        val runtimeBin = File(outDir, "bin")
        val javaExeName = if (isWindowsHost) "java.exe" else "java"
        val javaExe = File(runtimeBin, javaExeName)
        check(javaExe.isFile) { "stageReleaseRuntime: runtime/bin/$javaExeName is missing" }
        if (isWindowsHost) {
            val javaw = File(runtimeBin, "javaw.exe")
            check(javaw.isFile && javaw.length() > 0) {
                "stageReleaseRuntime: runtime/bin/javaw.exe must be retained (do not pass --strip-native-commands)"
            }
        }
        logger.lifecycle("stageReleaseRuntime: ${outDir.absolutePath} modules=${releaseRuntimeModules.joinToString(",")}")
    }
}
