plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    android {
        namespace = "win.milmanart.xmusic.player"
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
            api(project(":net"))
            api(project(":audio"))
            api(project(":connect"))
            api(project(":offload"))
            api(project(":personalization"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.ktor.client.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.ktor.client.mock)
        }
    }
}
