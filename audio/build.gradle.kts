plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library)
}

kotlin {
    android {
        namespace = "win.milmanart.xmusic.audio"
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
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

// Dedicated JNI smoke gate: runs only XCoreJniSmokeTest against the desktop native library.
// `-PxcoreDir=<dir>` selects the native directory; the default matches the build_windows.cmd output.
val xcoreDirPath: String = run {
    val prop = providers.gradleProperty("xcoreDir").orNull
    val dir = if (prop != null) rootProject.file(prop) else rootProject.file("native/xcore/build/windows-x64")
    dir.absolutePath
}

val jniSmokeTask = tasks.register<Test>("jniSmoke") {
    group = "verification"
    description = "Runs the desktop xcore JNI smoke test against native/xcore/build/windows-x64"
    dependsOn("desktopTestClasses")
    systemProperty("xmusic.xcore.dir", xcoreDirPath)
    filter { includeTestsMatching("win.milmanart.xmusic.audio.XCoreJniSmokeTest") }
    outputs.upToDateWhen { false }
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}
afterEvaluate {
    val desktopTestTask = tasks.named<Test>("desktopTest").get()
    jniSmokeTask.configure {
        testClassesDirs = desktopTestTask.testClassesDirs
        classpath = desktopTestTask.classpath
    }
}
