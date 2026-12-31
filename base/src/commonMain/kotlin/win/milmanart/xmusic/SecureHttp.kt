package win.milmanart.xmusic

import io.ktor.client.HttpClient

/**
 * Process-wide non-redirecting HTTP client used for authenticated InnerTube calls that attach a `Cookie` header.
 * Redirects are disabled at both the Ktor and platform engine layers so cookies cannot leak across hosts.
 */
expect fun noRedirectHttpClient(): HttpClient
