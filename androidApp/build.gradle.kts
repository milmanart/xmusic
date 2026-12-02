import java.util.Properties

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
        versionCode = providers.gradleProperty("xmusic.versionCode").orNull?.toInt() ?: 6
        versionName = providers.gradleProperty("xmusic.versionName").orNull ?: "0.1.5"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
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
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release")
        }
        // Local test build only, never published: release key (so it updates like the real app) but debuggable,
        // so the dev PC's TLS-scanning antivirus root from dev-ca/ is trusted on the emulator.
        create("qa") {
            initWith(getByName("release"))
            isDebuggable = true
            matchingFallbacks += "release"
        }
    }

    buildFeatures { compose = true }

    packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }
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
