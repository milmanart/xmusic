plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    android {
        namespace = "win.milmanart.xmusic.offload"
        compileSdk {
            version = release(37) { minorApiLevel = 2 }
        }
        minSdk = 26
        withHostTestBuilder {}.configure { isReturnDefaultValues = true }
    }
    jvm("desktop")
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            api(project(":base"))
            api(project(":audio"))
            api(project(":connect"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        androidMain.dependencies {
            // M3: libwebrtc for the offload DataChannels (docs/ARCHITECTURE.md §7). Desktop has no WebRTC yet.
            implementation(libs.webrtc.kmp)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}
