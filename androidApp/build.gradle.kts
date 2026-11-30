plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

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
        versionCode = 1
        versionName = "0.1.0"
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

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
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
}

// Dev PCs behind a TLS-scanning antivirus (Norton on the owner's PC also intercepts the emulator's traffic):
// put its public root in androidApp/dev-ca/res/raw/dev_extra_ca.pem (git-ignored) and debug builds trust it.
// Release builds never see this directory.
if (file("dev-ca/res/raw/dev_extra_ca.pem").exists()) {
    android.sourceSets.getByName("debug") {
        res.srcDir("dev-ca/res")
        manifest.srcFile("dev-ca/AndroidManifest.xml")
    }
}
