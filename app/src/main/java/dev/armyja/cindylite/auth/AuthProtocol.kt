package dev.armyja.cindylite.auth

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

class AuthException internal constructor(
    val code: String,
    internal val status: Int = 0,
    internal val retrySeconds: Long? = null
) : IOException(when (code) {
    "SAVED_LOGIN_EXPIRED" -> tr(R.string.accounts_expired)
    "INVALID_QR" -> tr(R.string.lite_qr_invalid)
    "WRONG_REGION" -> tr(R.string.lite_qr_region)
    "QR_LOGIN_DENIED" -> tr(R.string.lite_qr_denied)
    "INVALID_QR_LOGIN", "QR_LOGIN_EXPIRED", "QR_LOGIN_STATE_CONFLICT" ->
        tr(R.string.lite_qr_expired)
    "INVALID_EMAIL" -> tr(R.string.lite_email_invalid)
    "INVALID_CODE" -> tr(R.string.lite_code_invalid)
    "SIGNUP" -> tr(R.string.lite_register_first)
    "ACCOUNT_SELECTION", "SSO_LOGIN_REQUIRED", "ADDITIONAL_VERIFICATION" ->
        tr(R.string.lite_select_account)
    "CAPTCHA_CANCELLED" -> tr(R.string.lite_captcha_canceled)
    "CAPTCHA_REQUIRED", "CAPTCHA_INVALID", "CAPTCHA_UNAVAILABLE" ->
        tr(R.string.lite_captcha_failed)
    "GOOGLE_TIMEOUT" -> tr(R.string.lite_google_timeout)
    "GOOGLE_BROWSER" -> tr(R.string.lite_browser_failed)
    "GOOGLE_CALLBACK" -> tr(R.string.lite_callback_failed)
    "GOOGLE_DENIED" -> tr(R.string.lite_google_denied)
    "NETWORK" -> tr(R.string.lite_signin_network)
    "RATE_LIMITED" -> retrySeconds?.let { tr(R.string.lite_retry_seconds, it) } ?: tr(R.string.lite_rate_limited)
    "STORAGE" -> tr(R.string.lite_auth_storage)
    "CANCELLED" -> tr(R.string.lite_signin_canceled)
    else -> tr(R.string.lite_signin_failed)
})

internal fun JSONObject.requiredText(name: String): String =
    (opt(name) as? String)?.takeIf(String::isNotBlank) ?: throw AuthException("INVALID_RESPONSE")

internal class Pkce {
    private val encoder = Base64.getUrlEncoder().withoutPadding()
    val secret: String = encoder.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
    val challenge: String = encoder.encodeToString(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))
}

internal class Handoff(val id: String, val token: String)

internal fun readLoginQr(raw: String): Handoff {
    fun invalid(): Nothing = throw AuthException("INVALID_QR")
    if (raw.length > 4096) invalid()
    val url = raw.trim().toHttpUrlOrNull() ?: invalid()
    if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) invalid()
    if (url.host in setOf("cindy.cn", "www.cindy.cn", "cindy.com.cn")) throw AuthException("WRONG_REGION")
    if (url.host !in setOf("cindy.app", "www.cindy.app") ||
        url.encodedPath.trimEnd('/') !in setOf("/download", "/app/login", "/qr-login")) invalid()
    val wire = url.queryParameterValues("cindy_login").singleOrNull() ?: invalid()
    if (!wire.matches(Regex("[a-zA-Z0-9_-]{1,2048}"))) invalid()
    val payload = try {
        JSONObject(Base64.getUrlDecoder().decode(wire).decodeToString())
    } catch (_: Exception) { invalid() }
    if (payload.opt("v") != 1 || payload.opt("k") != "h") invalid()
    if (payload.opt("r") != "global") throw AuthException("WRONG_REGION")
    val id = payload.opt("i") as? String ?: invalid()
    val token = payload.opt("t") as? String ?: invalid()
    if (!id.matches(Regex("[a-zA-Z0-9_-]{16,64}")) || !token.matches(Regex("[a-zA-Z0-9_-]{32,256}"))) invalid()
    return Handoff(id, token)
}

// JWT claims only hint when to refresh. The server authenticates each request.
internal fun expirationMs(accessToken: String): Long? = runCatching {
    val payload = accessToken.split('.', limit = 3)[1]
    val claims = JSONObject(Base64.getUrlDecoder().decode(payload).decodeToString())
    Math.multiplyExact(claims.getLong("exp"), 1_000L)
}.getOrNull()

internal class AuthProtocol(client: OkHttpClient) {
    private val http = client.newBuilder()
        .followRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()

    fun post(path: String, body: JSONObject, access: String? = null): JSONObject {
        val request = Request.Builder()
            .url("https://auth.cindy.app/api/auth/$path")
            .apply { if (access != null) header("Authorization", "Bearer $access") }
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()

        try {
            http.newCall(request).execute().use { response ->
                val data = try {
                    JSONObject(response.body?.string().orEmpty())
                } catch (_: JSONException) { null }
                if (!response.isSuccessful) {
                    val code = if (response.code == 429) "RATE_LIMITED" else
                        (data?.optJSONObject("error")?.opt("code") ?: data?.opt("code")) as? String
                    throw AuthException(
                        code ?: "AUTH_FAILED", response.code,
                        response.header("Retry-After")?.toLongOrNull()?.takeIf { it in 1..86400 }
                    )
                }
                return data ?: throw AuthException("INVALID_RESPONSE")
            }
        } catch (e: AuthException) {
            throw e
        } catch (_: IOException) {
            throw AuthException("NETWORK")
        }
    }
}
