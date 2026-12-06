import java.util.Properties
import java.util.zip.ZipFile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

// Release signing: a permanent key outside the repo (updates install only over the same signature).
// Default ~/xMusic/signing/android-release.properties (storeFile, storePassword, keyAlias, keyPassword);
// override with -Pxmusic.signing=<path>. Never commit or log its contents.
val signingFile = file(
    providers.gradleProperty("xmusic.signing").orNull
        ?: "${System.getProperty("user.home")}/xMusic/signing/android-release.properties",
)
val signingProps = Properties().apply { if (signingFile.isFile) signingFile.inputStream().use { load(it) } }

android {
    namespace = "win.milmanart.xmusic"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }
    ndkVersion = "27.0.12077973"

    defaultConfig {
        applicationId = "win.milmanart.xmusic"
        minSdk = 26
        targetSdk = 36
        // Bumped per release; -Pxmusic.versionCode=4 -Pxmusic.versionName=0.1.3 overrides for test builds.
        versionCode = providers.gradleProperty("xmusic.versionCode").orNull?.toInt() ?: 34
        versionName = providers.gradleProperty("xmusic.versionName").orNull ?: "0.1.33"
        // ABIs per build type (below): phones only in release, plus x86_64 for the emulator in debug/qa.
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static", "-DXCORE_ANDROID_JNI=ON")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("../xcore/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        if (signingProps.containsKey("storeFile")) {
            create("release") {
                storeFile = file(signingProps.getProperty("storeFile"))
                storePassword = signingProps.getProperty("storePassword")
                keyAlias = signingProps.getProperty("keyAlias")
                keyPassword = signingProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        debug {
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
            // Phones only: x86_64 is for the emulator and added ~28 MB to every published APK (audit, 06.12.2026).
            ndk { abiFilters += listOf("arm64-v8a") }
        }
        // Local test build only, never published: release key (so it updates like the real app) but debuggable,
        // so the dev PC's TLS-scanning antivirus root from dev-ca/ is trusted on the emulator.
        create("qa") {
            initWith(getByName("release"))
            isDebuggable = true
            ndk {
                abiFilters.clear()
                abiFilters += listOf("arm64-v8a", "x86_64")
            }
            matchingFallbacks += "release"
        }
    }

    buildFeatures { compose = true }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        jniLibs {
            useLegacyPackaging = true
            // Hexagon DSP skeletons are ELF32 QDSP6 (e_machine=164, 4KB-aligned) loaded by FastRPC from
            // ADSP_LIBRARY_PATH, never by Android's dynamic linker. Keeping them in lib/arm64-v8a makes
            // Android 15/16 PackageInstaller reject the APK; extract them into assets/qnn/ instead.
            excludes += listOf(
                "**/libQnn*Skel.so",
                "**/libQnnDsp*.so",
            )
        }
    }
}

val qnnSkelSource by configurations.creating {
    isCanBeResolved = true
    isCanBeConsumed = false
}

abstract class ExtractQnnSkelsTask : DefaultTask() {
    @get:InputFiles
    abstract val aarFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun extract() {
        val out = outputDir.get().asFile.resolve("qnn").apply { mkdirs() }
        val skel = Regex("""jni/arm64-v8a/libQnnHtpV[0-9]+Skel[.]so""")
        out.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
        var extracted = 0
        for (f in aarFiles.files) {
            if (!f.name.endsWith(".aar") || !f.name.contains("qnn", ignoreCase = true)) continue
            ZipFile(f).use { z ->
                for (entry in z.entries().asSequence().filter { skel.matches(it.name) }) {
                    val target = out.resolve(entry.name.substringAfterLast('/'))
                    extracted++
                    z.getInputStream(entry).use { inp ->
                        target.outputStream().use { dst -> inp.copyTo(dst) }
                    }
                }
            }
        }
        check(extracted > 0) { "No Hexagon HTP skeletons in the Qualcomm runtime AAR" }
    }
}

val extractQnnSkels by tasks.registering(ExtractQnnSkelsTask::class) {
    aarFiles.from(qnnSkelSource)
    outputDir.set(layout.buildDirectory.dir("generated/qnnAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(extractQnnSkels, ExtractQnnSkelsTask::outputDir)
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.media)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.ktor.client.core)
    // U1: the feed manifest is parsed with kotlinx.serialization (the plugin is above).
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.androidx.credentials)
    implementation(libs.androidx.credentials.play)
    implementation(libs.googleid)
    implementation(libs.androidx.fragment)
    implementation(libs.play.services.code.scanner)
    implementation(libs.onnxruntime.android)
    implementation(libs.qnn.plugin)
    implementation(libs.qnn.runtime)
    qnnSkelSource(libs.qnn.runtime) { isTransitive = false }
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
}

// Debug builds only (release never sees these directories): cleartext ws:// to the local Connect broker
// (10.0.2.2 = the dev PC from the emulator, 127.0.0.1 with `adb reverse`). Dev PCs behind a TLS-scanning
// antivirus (Norton on the owner's PC also intercepts the emulator's traffic) put its public root in
// androidApp/dev-ca/res/raw/dev_extra_ca.pem (git-ignored); dev-ca's config then also carries the cleartext rule.
val debugNet = if (file("dev-ca/res/raw/dev_extra_ca.pem").exists()) "dev-ca" else "debug-net"
for (type in listOf("debug", "qa")) {
    android.sourceSets.getByName(type) {
        res.srcDir("$debugNet/res")
        manifest.srcFile("$debugNet/AndroidManifest.xml")
    }
}

for (type in listOf("qa", "release")) {
    providers.gradleProperty("xmusic.$type.qnnAssetsDir").orNull?.let { dir ->
        android.sourceSets.getByName(type) {
            assets.srcDir(file(dir))
        }
    }
}

// Release and qa builds need the permanent key; fail early with a clear message instead of an unsigned APK.
val signingPath = signingFile.path
val signingReady = signingProps.containsKey("storeFile")
val checkReleaseSigning by tasks.registering {
    // Plain values only: the configuration cache cannot keep references to the build script.
    val ready = signingReady
    val message = "Release signing is not set up: $signingPath is missing. Create it (storeFile, storePassword, " +
        "keyAlias, keyPassword) or pass -Pxmusic.signing=<path>."
    doLast { if (!ready) throw GradleException(message) }
}
tasks.matching { it.name == "preReleaseBuild" || it.name == "preQaBuild" }.configureEach { dependsOn(checkReleaseSigning) }
