package win.milmanart.xmusic.connect

import io.ktor.client.HttpClient

/**
 * The WebSocket-capable client of the Connect link. It is separate from [win.milmanart.xmusic.Platform.httpClient]
 * because only this one installs the WebSockets plugin (and its engine pings a long-lived socket).
 */
expect fun connectHttpClient(): HttpClient
