import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.Deflater
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipFile
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity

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
        versionCode = providers.gradleProperty("xmusic.versionCode").orNull?.toInt() ?: 74
        versionName = providers.gradleProperty("xmusic.versionName").orNull ?: "0.1.73"
        // Dev intent extras (connect_url, focus_host, solver_probe, ...) are only honoured by builds that opt in.
        buildConfigField("boolean", "DEV_EXTRAS", "false")
        // Optional registered Android OAuth presenter client id for hybrid Google ID tokens (azp != web aud).
        val googleAndroidClientId = (providers.gradleProperty("xmusic.googleAndroidClientId").orNull ?: "")
            .trim()
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
        buildConfigField("String", "GOOGLE_ANDROID_CLIENT_ID", "\"$googleAndroidClientId\"")
        val focusRuntime = listOf(
            "ort" to libs.versions.onnxruntime.get(),
            "qnn-ep" to libs.versions.qnn.ep.get(),
            "qnn" to libs.versions.qnn.runtime.get(),
            "litert" to libs.versions.litert.get(),
        ).joinToString("|") { (name, version) -> "$name=$version" }
        buildConfigField("String", "FOCUS_RUNTIME_VERSION", "\"$focusRuntime\"")
        // ABIs per build type (below): phones only in release, plus x86_64 for the emulator in debug/qa.
        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static", "-DXCORE_ANDROID_JNI=ON")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = rootProject.file("native/xcore/CMakeLists.txt")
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
            // Only a plain debug build takes the dev extras; qa is release-key-signed and stays off (like release).
            buildConfigField("boolean", "DEV_EXTRAS", "true")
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
        jniLibs {
            useLegacyPackaging = true
            // Hexagon DSP skeletons are ELF32 QDSP6 (e_machine=164, 4KB-aligned) loaded by FastRPC from
            // ADSP_LIBRARY_PATH, never by Android's dynamic linker. Keeping them in lib/arm64-v8a makes
            // Android 15/16 PackageInstaller reject the APK; they are part of the Focus pack instead.
            excludes += listOf(
                "**/libQnn*Skel.so",
                "**/libQnnDsp*.so",
                // W1: the 90 MB HTP prepare and the 13 MB GPU backend are Snapdragon-only and shipped as the
                // "Focus pack" (https://xmusic.milmanart.win/updates/focus/<sha256>.gz) instead of the APK.
                "**/libQnnHtpPrepare.so",
                "**/libQnnGpu.so",
            )
        }
    }
}

val qnnSkelSource by configurations.creating {
    isCanBeResolved = true
    isCanBeConsumed = false
}

// W1: the Snapdragon-NPU payload (HTP prepare, GPU backend, the seven Hexagon skels and the quantized model) is no
// longer packaged in the APK. It becomes a "Focus pack" published at <base><sha256>.gz, where the name is the lowercase
// hex SHA-256 of the raw file; the APK only carries assets/focus-pack.json describing the files.
val focusPackBase = "https://xmusic.milmanart.win/updates/focus/"

@CacheableTask
abstract class FocusPackTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val aarFiles: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val modelFile: RegularFileProperty

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val tfliteFile: RegularFileProperty

    @get:Input
    abstract val baseUrl: Property<String>

    @get:Input
    abstract val qnnVersion: Property<String>

    @get:OutputDirectory
    abstract val packDir: DirectoryProperty

    // The generated assets directory holds focus-pack.json only; it is wired into the variant below.
    @get:OutputDirectory
    abstract val assetsDir: DirectoryProperty

    private class Entry(
        val name: String,
        val kind: String,
        val arch: Int?,
        val size: Long,
        val sha256: String,
        val gzSize: Long,
    )

    @TaskAction
    fun pack() {
        val pack = packDir.get().asFile.apply { mkdirs() }
        val assets = assetsDir.get().asFile.apply { mkdirs() }
        pack.listFiles()?.filter { it.isFile && it.name.endsWith(".gz") }?.forEach { it.delete() }

        val entries = mutableListOf<Entry>()
        val seen = mutableSetOf<String>()
        for (aar in aarFiles.files) {
            if (!aar.isFile || !aar.name.endsWith(".aar") || !aar.name.contains("qnn", ignoreCase = true)) continue
            ZipFile(aar).use { zip ->
                for (entry in zip.entries()) {
                    if (!entry.name.startsWith("jni/arm64-v8a/")) continue
                    val name = entry.name.substringAfterLast('/')
                    val arch = SKEL.matchEntire(name)?.groupValues?.get(1)?.toInt()
                    val kind = when {
                        name == "libQnnHtpPrepare.so" -> "prepare"
                        name == "libQnnGpu.so" -> "gpu"
                        arch != null -> "skel"
                        else -> continue
                    }
                    if (!seen.add(name)) continue
                    val recorded = add(pack, name, kind, arch) { zip.getInputStream(entry) }
                    entries += recorded
                }
            }
        }
        modelFile.orNull?.asFile?.takeIf { it.isFile }?.let { model ->
            if (seen.add(MODEL_NAME)) {
                entries += add(pack, MODEL_NAME, "model", null) { model.inputStream() }
            }
        }

        tfliteFile.orNull?.asFile?.takeIf { it.isFile }?.let { lite ->
            if (seen.add(TFLITE_NAME)) {
                entries += add(pack, TFLITE_NAME, "tflite", null) { lite.inputStream() }
            }
        }

        val kinds = entries.map { it.kind }.toSet()
        check("prepare" in kinds) { "libQnnHtpPrepare.so is missing from the Qualcomm runtime AAR" }
        check("gpu" in kinds) { "libQnnGpu.so is missing from the Qualcomm runtime AAR" }
        check("skel" in kinds) { "No Hexagon HTP skeletons in the Qualcomm runtime AAR" }

        val json = manifest(entries.sortedBy { it.name }).toByteArray()
        pack.resolve(MANIFEST_NAME).writeBytes(json)
        assets.resolve(MANIFEST_NAME).writeBytes(json)
        logger.lifecycle(
            "focusPack: ${entries.size} files, ${entries.sumOf { it.size } / (1024 * 1024)} MB raw -> " +
                "${entries.sumOf { it.gzSize } / (1024 * 1024)} MB packed",
        )
    }

    /** Hashes the raw bytes, writes <sha>.gz and returns the manifest entry (gzSize read back from the file). */
    private fun add(pack: File, name: String, kind: String, arch: Int?, open: () -> InputStream): Entry {
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        open().use { inp ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val read = inp.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
                size += read
            }
        }
        val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
        val gz = pack.resolve("$sha256.gz")
        // GZIPOutputStream writes mtime 0, so the same input always gives the same bytes and the same size.
        val out = object : GZIPOutputStream(BufferedOutputStream(FileOutputStream(gz), 1 shl 16), 1 shl 16) {
            init {
                def.setLevel(Deflater.BEST_COMPRESSION)
            }
        }
        out.use { dst ->
            open().use { inp -> inp.copyTo(dst) }
        }
        return Entry(name, kind, arch, size, sha256, gz.length())
    }

    private fun manifest(entries: List<Entry>): String {
        val sb = StringBuilder()
        sb.append("{\"version\":1,\"base\":\"").append(escape(baseUrl.get()))
        sb.append("\",\"qnn\":\"").append(escape(qnnVersion.get())).append("\",\"files\":[")
        entries.forEachIndexed { i, e ->
            if (i > 0) sb.append(',')
            sb.append("{\"name\":\"").append(escape(e.name)).append("\",\"kind\":\"").append(escape(e.kind)).append('"')
            if (e.arch != null) sb.append(",\"arch\":").append(e.arch)
            sb.append(",\"size\":").append(e.size).append(",\"gzSize\":").append(e.gzSize)
            sb.append(",\"sha256\":\"").append(e.sha256).append("\"}")
        }
        return sb.append("]}\n").toString()
    }

    private fun escape(value: String): String = value.replace("\\", "\\\\").replace("\"", "\\\"")

    private companion object {
        const val MANIFEST_NAME = "focus-pack.json"
        const val MODEL_NAME = "inst_hq_4_u16u8.onnx"
        const val TFLITE_NAME = "inst_hq_4_fp16.tflite"
        val SKEL = Regex("""libQnnHtpV([0-9]+)Skel[.]so""")
    }
}

// The quantized model is a local, git-ignored build input: release wins over qa, and with neither property set the
// pack simply has no model entry (the engine then stays on the CPU candidate).
val focusModelFile = listOf("release", "qa")
    .firstNotNullOfOrNull { providers.gradleProperty("xmusic.$it.qnnAssetsDir").orNull }
    ?.let { File(it, "qnn-models/inst_hq_4_u16u8.onnx") }
if (focusModelFile != null && !focusModelFile.isFile) {
    logger.warn("focusPack: $focusModelFile does not exist, the pack gets no model entry")
}
// The QNN runtime version goes into the manifest; the catalog accessor is the single source of truth.
val focusQnnVersion = runCatching { libs.versions.qnn.runtime.get() }.getOrNull() ?: "2.52.0"

val focusPack by tasks.registering(FocusPackTask::class) {
    aarFiles.from(qnnSkelSource)
    focusModelFile?.takeIf { it.isFile }?.let { modelFile.set(it) }
    // The LiteRT model sits next to the quantized one: <dir>/litert-models/inst_hq_4_fp16.tflite.
    focusModelFile?.parentFile?.parentFile?.let { File(it, "litert-models/inst_hq_4_fp16.tflite") }
        ?.takeIf { it.isFile }?.let { tfliteFile.set(it) }
    baseUrl.set(focusPackBase)
    qnnVersion.set(focusQnnVersion)
    packDir.set(layout.buildDirectory.dir("focusPack"))
    assetsDir.set(layout.buildDirectory.dir("generated/focusPackAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(focusPack, FocusPackTask::assetsDir)
    }
}

dependencies {
    listOf(
        "base", "net", "connect", "audio", "personalization",
        "audiomood", "offload", "player", "ui", "ml",
    ).forEach { implementation(project(":$it")) }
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
    // The accelerator path for phones without the Qualcomm NPU path: GPU on any chip, NPU on listed MediaTek.
    implementation(libs.litert)
    implementation(libs.litert.gpu)
    implementation(libs.litert.npu.mediatek)
    qnnSkelSource(libs.qnn.runtime) { isTransitive = false }
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
}

// Debug builds only (release never sees these directories): cleartext ws:// to the local Connect broker
// (10.0.2.2 = the dev PC from the emulator, 127.0.0.1 with `adb reverse`). Dev PCs behind a TLS-scanning
// antivirus (Norton on the owner's PC also intercepts the emulator's traffic) put its public root in
// apps/android/dev-ca/res/raw/dev_extra_ca.pem (git-ignored); dev-ca's config then also carries the cleartext rule.
val debugNet = if (file("dev-ca/res/raw/dev_extra_ca.pem").exists()) "dev-ca" else "debug-net"
for (type in listOf("debug", "qa")) {
    android.sourceSets.getByName(type) {
        res.srcDir("$debugNet/res")
        manifest.srcFile("$debugNet/AndroidManifest.xml")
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
