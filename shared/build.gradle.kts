plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.compose.multiplatform)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    android {
        namespace = "win.milmanart.xmusic.shared"
        compileSdk {
            version = release(37) { minorApiLevel = 2 }
        }
        minSdk = 26
        androidResources { enable = true }
        // Unit tests of the offload protocol (XaFrame, window math) run on the host JVM: :shared:testAndroidHostTest.
        // Player tests run its real clock (Platform.monoMs -> SystemClock): framework stubs answer 0 instead of throwing.
        withHostTestBuilder {}.configure { isReturnDefaultValues = true }
    }
    // iOS (phase M5) is built on macOS only; on Windows these targets are skipped.
    iosArm64()
    iosSimulatorArm64()

    sourceSets {
        commonMain.dependencies {
            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.ui)
            implementation(compose.components.resources)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.websockets)
            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor)
            implementation(libs.lifecycle.runtime.compose)
            implementation(libs.haze)
        }
        androidMain.dependencies {
            implementation(libs.kotlinx.coroutines.android)
            implementation(libs.ktor.client.okhttp)
            implementation(libs.androidx.activity.compose)
            implementation(libs.kotlinx.coroutines.play.services)
            implementation(libs.mlkit.translate)
            implementation(libs.mlkit.language.id)
            // M3: libwebrtc for the offload DataChannels (docs/ARCHITECTURE.md §7).
            implementation(libs.webrtc.kmp)
        }
        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

compose.resources {
    packageOfResClass = "win.milmanart.xmusic.res"
    publicResClass = false
}
