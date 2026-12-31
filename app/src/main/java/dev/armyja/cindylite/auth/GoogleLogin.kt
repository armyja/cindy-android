package dev.armyja.cindylite.auth

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.buffer
import okio.source
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * Google sends its result to Cindy's HTTPS service. Only the subsequent Cindy
 * authorization code returns to this install, on an ephemeral IPv4 loopback port.
 * The listener is created before opening the browser, and closed before exchange.
 */
internal suspend fun googleAuthorizationCode(
    deviceId: String,
    challenge: String,
    openBrowser: (String) -> Unit
): String {
    val caller = currentCoroutineContext().minusKey(Job)
    return withContext(Dispatchers.IO) {
        try {
            ServerSocket().use { server ->
                server.reuseAddress = false
                server.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
                server.soTimeout = 400
                val state = UUID.randomUUID().toString()
                val url = "https://auth.cindy.app/api/auth/social/google/authorize".toHttpUrl().newBuilder()
                    .addQueryParameter("client_type", "mobile")
                    .addQueryParameter("device_id", deviceId)
                    .addQueryParameter("redirect_uri", "http://127.0.0.1:${server.localPort}/auth/callback")
                    .addQueryParameter("code_challenge", challenge)
                    .addQueryParameter("code_challenge_method", "S256")
                    .addQueryParameter("client_state", state)
                    .addQueryParameter("ui_locale", uiLanguageTag())
                    .addQueryParameter("capabilities", "signup_confirmation_v1")
                    .build()
                withContext(caller) {
                    try {
                        openBrowser(url.toString())
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: RuntimeException) {
                        throw AuthException("GOOGLE_BROWSER")
                    }
                }
                withTimeoutOrNull(180_000) { server.awaitCode(state) }
                    ?: throw AuthException("GOOGLE_TIMEOUT")
            }
        } catch (e: AuthException) {
            throw e
        } catch (_: IOException) {
            throw AuthException("GOOGLE_CALLBACK")
        }
    }
}

private suspend fun ServerSocket.awaitCode(state: String): String {
    while (true) {
        currentCoroutineContext().ensureActive()
        val connection = try {
            accept()
        } catch (_: SocketTimeoutException) {
            continue // Allow cancellation while the browser is open.
        }
        val result = connection.use { socket ->
            val callback = try {
                socket.readCallback(state)
            } catch (_: IOException) {
                null // Discard truncated requests and unused browser preconnections.
            }
            try {
                socket.reply(callback)
            } catch (_: IOException) {
                // A closed tab does not invalidate a matching response.
            }
            callback
        } ?: continue
        return result.code ?: throw AuthException("GOOGLE_DENIED")
    }
}

private class Callback(val code: String?)

private fun Socket.readCallback(state: String): Callback? {
    if (!inetAddress.isLoopbackAddress) return null
    val input = source().buffer()
    input.timeout().deadline(2, TimeUnit.SECONDS)
    val line = input.readUtf8LineStrict(8192)
    val parts = line.split(' ', limit = 3)
    if (parts.size != 3 || parts[0] != "GET" || !parts[1].startsWith("/auth/callback?") ||
        parts[2] !in setOf("HTTP/1.0", "HTTP/1.1")) return null
    val authority = "127.0.0.1:$localPort"
    var matchedHost = false
    var budget = 16_384L
    while (budget > 0) {
        val header = input.readUtf8LineStrict(budget)
        if (header.isEmpty()) break
        budget -= header.length + 2L
        if (header.substringBefore(':').equals("Host", ignoreCase = true)) {
            if (matchedHost || header.substringAfter(':').trim() != authority) return null
            matchedHost = true
        }
    }
    if (budget <= 0 || !matchedHost) return null
    val uri = "http://$authority${parts[1]}".toHttpUrlOrNull() ?: return null
    if (uri.fragment != null || uri.queryParameterValues("state").singleOrNull() != state) return null
    if ("error" in uri.queryParameterNames) return Callback(null)
    val code = uri.queryParameterValues("code").singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
    return Callback(code)
}

// Never reflect request values. Keep the one-time code out of history and referrers.
private fun Socket.reply(result: Callback?) {
    val status = if (result == null) "404 Not Found" else "200 OK"
    val heading = if (result?.code != null) tr(R.string.lite_google_success) else tr(R.string.lite_google_incomplete)
    val nonce = UUID.randomUUID().toString()
    val html = if (result == null) "" else """
        <!doctype html><html lang="${uiLanguageTag()}"><meta charset="utf-8">
        <meta name="viewport" content="width=device-width,initial-scale=1">
        <title>Cindy Lite</title><script nonce="$nonce">history.replaceState(null,"","/done")</script>
        <style>body{font:16px system-ui;text-align:center;margin:24vh 1rem;color-scheme:light dark}</style>
        <body><h1>$heading</h1><p>${tr(R.string.lite_return_app)}</p></body></html>
    """.trimIndent()
    val body = html.toByteArray()
    val headers = listOf(
        "HTTP/1.1 $status", "Connection: close", "Cache-Control: no-store",
        "Content-Type: text/html; charset=utf-8", "Content-Length: ${body.size}",
        "Referrer-Policy: no-referrer", "X-Content-Type-Options: nosniff",
        "Content-Security-Policy: default-src 'none'; frame-ancestors 'none'; script-src 'nonce-$nonce'; style-src 'unsafe-inline'"
    ).joinToString("\r\n", postfix = "\r\n\r\n")
    getOutputStream().apply {
        write(headers.toByteArray())
        write(body)
        flush()
    }
}
