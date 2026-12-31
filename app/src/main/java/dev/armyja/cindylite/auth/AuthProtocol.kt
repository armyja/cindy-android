package dev.armyja.cindylite.auth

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
    "INVALID_QR" -> "请扫描电脑上 Cindy 国际版的登录二维码。"
    "WRONG_REGION" -> "该二维码属于国内版，请使用 Cindy 国际版。"
    "QR_LOGIN_DENIED" -> "电脑已拒绝这次登录。"
    "INVALID_QR_LOGIN", "QR_LOGIN_EXPIRED", "QR_LOGIN_STATE_CONFLICT" ->
        "二维码已失效，请在电脑刷新后重新扫码。"
    "INVALID_EMAIL" -> "请检查邮箱地址。"
    "INVALID_CODE" -> "请检查验证码，或重新发送。"
    "SIGNUP" -> "请先在 Cindy 国际版电脑端注册后再登录。"
    "ACCOUNT_SELECTION", "SSO_LOGIN_REQUIRED", "ADDITIONAL_VERIFICATION" ->
        "请先在电脑端选择账号并完成验证，再用手机扫码登录。"
    "CAPTCHA_CANCELLED" -> "已取消安全验证。"
    "CAPTCHA_REQUIRED", "CAPTCHA_INVALID", "CAPTCHA_UNAVAILABLE" ->
        "安全验证未完成，请重试或用电脑扫码登录。"
    "GOOGLE_TIMEOUT" -> "等待 Google 授权超时，请重新登录或扫码登录。"
    "GOOGLE_BROWSER" -> "无法打开浏览器，请检查浏览器设置或扫码登录。"
    "GOOGLE_CALLBACK" -> "无法接收 Google 登录结果，请重试或扫码登录。"
    "GOOGLE_DENIED" -> "未取得 Google 授权，请重试或扫码登录。"
    "NETWORK" -> "暂时无法连接国际版登录服务，请检查网络后重试。"
    "RATE_LIMITED" -> retrySeconds?.let { "请求过于频繁，请在 ${it} 秒后重试。" } ?: "请求过于频繁，请稍后重试。"
    "STORAGE" -> "无法读写登录记录，请解锁设备后重试或重新登录。"
    "CANCELLED" -> "已取消登录。"
    else -> "登录服务暂时不可用，请稍后重试。"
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
