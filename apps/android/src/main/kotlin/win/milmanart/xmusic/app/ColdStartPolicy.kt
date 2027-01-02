package win.milmanart.xmusic.app

/**
 * Release-only cold-start Google entry gate. Process-scoped deduplication is owned by
 * [XMusicApp.claimColdEntrySignIn], so a task restoration after process death still counts as a cold launch in the
 * new process. Debug/dev builds (and probe intents) stay quiet unless QA passes an explicit `force_cold_signin` extra.
 */
internal fun isAndroidColdStartEntryAllowed(
    devExtras: Boolean,
    debugBuild: Boolean,
    forceRequested: Boolean,
    hasProbeExtras: Boolean,
): Boolean = !hasProbeExtras && ((!devExtras && !debugBuild) || forceRequested)
