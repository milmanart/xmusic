package win.milmanart.xmusic.capability

/** Coarse grouping of capabilities for settings sections and diagnostics. */
enum class FeatureCategory { AUDIO, FOCUS, PERSONALIZATION, CONNECTIVITY, CONTENT, SYSTEM }

/**
 * Stable identifiers for every user-visible or background capability of xMusic Unified.
 *
 * The key names what the user cares about (a feature), never how it is implemented. Platform
 * bootstrap code (desktop graph, Android app wrapper, iOS app) publishes a [FeatureState] per key
 * into [CapabilityRegistry]; UI reads the snapshot instead of guessing from `Platform.name` or
 * build flags.
 *
 * Keys are additive. Do not rename or remove existing entries: persisted diagnostics and UI
 * mappings refer to them by name.
 */
enum class FeatureKey(val category: FeatureCategory) {
    /** The audio output engine (xcore JNI on desktop/Android, future native on iOS). */
    AUDIO_ENGINE(FeatureCategory.AUDIO),

    /** Audio feature extraction used by mood/personalization pipelines. */
    AUDIO_FEATURES(FeatureCategory.AUDIO),

    /** Ten-band equalizer. Only [FeatureState.Ready] once a real, audible DSP path is wired. */
    EQUALIZER(FeatureCategory.AUDIO),

    /** On-device vocal separation (Focus without a remote host), regardless of accelerator. */
    FOCUS_LOCAL(FeatureCategory.FOCUS),

    /** NPU placement for Focus. Requires verified placement evidence, not just SoC detection. */
    FOCUS_NPU(FeatureCategory.FOCUS),

    /** GPU placement for Focus (DirectML, LiteRT GPU, Core ML GPU/Metal). */
    FOCUS_GPU(FeatureCategory.FOCUS),

    /** Focus host role over RTC (sharing this device's separator with account peers). */
    FOCUS_HOST(FeatureCategory.FOCUS),

    /** Streaming mood analysis (on-device or remote). */
    AUDIO_MOOD(FeatureCategory.PERSONALIZATION),

    /** Personalization profile sync across devices. */
    PERSONALIZATION_SYNC(FeatureCategory.PERSONALIZATION),

    /** Connect broker sync (queue/takeover between devices). */
    CONNECT_SYNC(FeatureCategory.CONNECTIVITY),

    /** Google / YouTube account sign-in. */
    YOUTUBE_SIGN_IN(FeatureCategory.CONNECTIVITY),

    /** Offline downloads and local file playback. */
    OFFLINE_DOWNLOADS(FeatureCategory.CONTENT),

    /** Track video clip playback. */
    TRACK_VIDEO(FeatureCategory.CONTENT),

    /** Subtitle translation (ML Kit on Android, platform/remote elsewhere). */
    SUBTITLE_TRANSLATION(FeatureCategory.CONTENT),

    /** Application update checks and installation. */
    UPDATES(FeatureCategory.SYSTEM),

    /** System tray icon and window-close-to-tray behaviour. */
    SYSTEM_TRAY(FeatureCategory.SYSTEM),

    /** Global media hotkeys outside the application window. */
    GLOBAL_HOTKEYS(FeatureCategory.SYSTEM),

    /** OS media session integration (SMTC, MPRIS, Now Playing, Android media session). */
    MEDIA_SESSION(FeatureCategory.SYSTEM),

    /** Preventing system sleep while audio is actively playing. */
    SLEEP_INHIBIT(FeatureCategory.SYSTEM),

    /** Home-screen / desktop widgets. */
    WIDGETS(FeatureCategory.SYSTEM),
}
