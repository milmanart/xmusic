plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.compose.multiplatform) apply false
}

// Native xcore directory passed to every desktopTest JVM as `xmusic.xcore.dir`:
// -PxcoreDir=<path relative to unified/ or absolute>, or `native/xcore/build/windows-x64` when it exists.
val xcoreDir: String? = run {
    val prop = providers.gradleProperty("xcoreDir").orNull
    when {
        prop != null -> rootProject.file(prop).absolutePath
        rootProject.file("native/xcore/build/windows-x64").isDirectory -> rootProject.file("native/xcore/build/windows-x64").absolutePath
        else -> null
    }
}

// Native SMTC bridge directory passed to every desktopTest JVM as `xmusic.smtc.dir`:
// -PsmtcDir=<path relative to the repository root or absolute>, or `native/win_smtc/build/windows-x64` when it exists.
val smtcDir: String? = run {
    val prop = providers.gradleProperty("smtcDir").orNull
    when {
        prop != null -> rootProject.file(prop).absolutePath
        rootProject.file("native/win_smtc/build/windows-x64").isDirectory -> rootProject.file("native/win_smtc/build/windows-x64").absolutePath
        else -> null
    }
}

// Full-rig/LC requirement flags forwarded to every Test JVM as `xmusic.require.fullRig` /
// `xmusic.require.lc`: -Pxmusic.require.<flag>=... or -Dxmusic.require.<flag>=... (project property wins if both are set).
val requireFullRig: String? = providers.gradleProperty("xmusic.require.fullRig").orNull
    ?: providers.systemProperty("xmusic.require.fullRig").orNull
val requireLc: String? = providers.gradleProperty("xmusic.require.lc").orNull
    ?: providers.systemProperty("xmusic.require.lc").orNull

subprojects {
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        if (xcoreDir != null) systemProperty("xmusic.xcore.dir", xcoreDir)
        if (smtcDir != null) systemProperty("xmusic.smtc.dir", smtcDir)
        if (requireFullRig != null) systemProperty("xmusic.require.fullRig", requireFullRig)
        if (requireLc != null) systemProperty("xmusic.require.lc", requireLc)
        // Product/owner test environment is a Russian Windows locale; tests that switch language explicitly
        // still use Lang.set("en"/"ru"). Keep system-locale defaults deterministic on English hosted runners.
        systemProperty("user.language", "ru")
        systemProperty("user.country", "RU")
    }
}
