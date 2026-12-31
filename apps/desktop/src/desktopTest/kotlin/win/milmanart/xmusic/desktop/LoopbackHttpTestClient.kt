package win.milmanart.xmusic.desktop

import java.net.InetAddress
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Minimal raw HTTP/1.1 loopback client for tests that must send headers Java's HttpURLConnection treats as
 * restricted (Origin, Sec-Fetch-Site). Keeps the exact bytes under test.
 */
internal object LoopbackHttpTestClient {
    data class Response(
        val status: Int,
        val body: String,
        val contentType: String?,
        val csp: String?,
        val raw: String,
    )

    fun request(
        port: Int,
        method: String,
        path: String,
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): Response {
        val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val request = buildString {
            append("$method $path HTTP/1.1\r\n")
            append("Host: 127.0.0.1:$port\r\n")
            append("Connection: close\r\n")
            if (body != null) {
                append("Content-Type: application/x-www-form-urlencoded\r\n")
                append("Content-Length: ${bodyBytes.size}\r\n")
            }
            for ((name, value) in headers) append("$name: $value\r\n")
            append("\r\n")
        }
        Socket(InetAddress.getByName("127.0.0.1"), port).use { socket ->
            socket.soTimeout = 5_000
            val out = socket.getOutputStream()
            out.write(request.toByteArray(Charsets.US_ASCII))
            if (body != null) out.write(bodyBytes)
            out.flush()
            val bytes = StringBuilder()
            val buffer = ByteArray(4096)
            val input = socket.getInputStream()
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    bytes.append(String(buffer, 0, n, Charsets.UTF_8))
                }
            } catch (_: SocketTimeoutException) {
                // Keep the response already received if the server keeps the connection open briefly.
            }
            val raw = bytes.toString()
            val separator = raw.indexOf("\r\n\r\n")
            val head = if (separator >= 0) raw.substring(0, separator) else raw
            val responseBody = if (separator >= 0) raw.substring(separator + 4) else ""
            val status = head.lineSequence().firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
            fun header(name: String): String? = head.lineSequence()
                .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
                ?.substringAfter(':')
                ?.trim()
            return Response(status, responseBody, header("Content-Type"), header("Content-Security-Policy"), raw)
        }
    }

    fun authPageCsrf(port: Int): String {
        val page = request(port, "GET", "/")
        check(page.status == 200) { "auth page GET failed: status=${page.status} body=${page.body.take(300)}" }
        return Regex("var csrf = \"([A-Za-z0-9_-]+)\"").find(page.body)?.groupValues?.getOrNull(1)
            ?: error("CSRF token missing from loopback auth page")
    }

    fun postDone(
        port: Int,
        body: String,
        csrf: String,
        origin: String? = "http://127.0.0.1:$port",
        secFetchSite: String? = null,
    ): Response {
        val headers = LinkedHashMap<String, String>()
        if (origin != null) headers["Origin"] = origin
        if (secFetchSite != null) headers["Sec-Fetch-Site"] = secFetchSite
        headers["X-XMusic-Csrf"] = csrf
        return request(port, "POST", "/done", body, headers)
    }
}
