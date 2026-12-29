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

val isWindowsHost: Boolean = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)

// Native SMTC is required for tests when -PsmtcDir was explicitly supplied or the default DLL exists.
// Otherwise a genuinely absent optional DLL only skips the real-native tests.
val smtcDirSupplied: Boolean = providers.gradleProperty("smtcDir").orNull != null
val defaultSmtcDll: File = rootProject.file("native/win_smtc/build/windows-x64/win_smtc.dll")
val smtcRequired: Boolean = smtcDirSupplied || defaultSmtcDll.isFile

tasks.withType<Test>().configureEach {
    systemProperty("xmusic.smtc.required", smtcRequired.toString())
    // JVM-only test hook switch read by native test hooks (fault injection/release).
    systemProperty("xmusic.smtc.tests", "true")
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
            // jpackage trims the runtime; SunMSCAPI (Windows-ROOT trust store configured above) is not detected
            // automatically and must be part of the image on Windows.
            if (isWindowsHost) modules("jdk.crypto.mscapi")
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
    }
}
