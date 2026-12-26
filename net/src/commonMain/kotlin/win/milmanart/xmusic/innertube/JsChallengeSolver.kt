package win.milmanart.xmusic.innertube

/**
 * Solves YouTube player `n` and `sig` challenges using the `yt_dlp_ejs` JS runtime (V8 / WebView on Android).
 * Implementations cache preprocessed player bundles by [playerKey] so subsequent tracks solve in a few ms.
 */
interface JsChallengeSolver {
    suspend fun solve(
        playerKey: String,
        getPlayerJs: suspend () -> String,
        nChallenges: List<String>,
        sigChallenges: List<String>,
    ): Pair<Map<String, String>, Map<String, String>>
}
