plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kotlin.serialization)
}

// `:ml` contract surface: depends only on `:base` (CapabilityRegistry) + coroutines + serialization.
// No dependency on :audio, :offload, :player or :ui; native runtime adapters belong to platform
// source sets or future adapter modules.
kotlin {
    android {
        namespace = "win.milmanart.xmusic.ml"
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
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        getByName("desktopTest").dependencies {
            implementation(kotlin("test"))
        }
    }
}
