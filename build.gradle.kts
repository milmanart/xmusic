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
// `xmusic.require.lc`. All supported sources are normalized ("1"/"true") and ORed so a false/0 value in one
// source (project property -P, system property -D, or environment XMUSIC_REQUIRE_*) never suppresses another.
val requirementFlagTruthy: (String?) -> Boolean = { value ->
    val v = value?.trim()
    v == "1" || (v != null && v.equals("true", ignoreCase = true))
}
val requireFullRig: Boolean =
    requirementFlagTruthy(providers.gradleProperty("xmusic.require.fullRig").orNull) ||
        requirementFlagTruthy(providers.systemProperty("xmusic.require.fullRig").orNull) ||
        requirementFlagTruthy(providers.environmentVariable("XMUSIC_REQUIRE_FULL_RIG").orNull)
val requireLc: Boolean =
    requirementFlagTruthy(providers.gradleProperty("xmusic.require.lc").orNull) ||
        requirementFlagTruthy(providers.systemProperty("xmusic.require.lc").orNull) ||
        requirementFlagTruthy(providers.environmentVariable("XMUSIC_REQUIRE_LC").orNull)

subprojects {
    tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
        if (xcoreDir != null) systemProperty("xmusic.xcore.dir", xcoreDir)
        if (smtcDir != null) systemProperty("xmusic.smtc.dir", smtcDir)
        if (requireFullRig) systemProperty("xmusic.require.fullRig", "true")
        if (requireLc) systemProperty("xmusic.require.lc", "true")
        // Product/owner test environment is a Russian Windows locale; tests that switch language explicitly
        // still use Lang.set("en"/"ru"). Keep system-locale defaults deterministic on English hosted runners.
        systemProperty("user.language", "ru")
        systemProperty("user.country", "RU")
    }
}
