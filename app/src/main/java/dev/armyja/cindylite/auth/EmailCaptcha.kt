package dev.armyja.cindylite.auth

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.ViewGroup
import android.view.WindowManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream

internal const val CHALLENGE = "https://auth.cindy.app/captcha/turnstile?action=email_request_code&lang=zh"

internal fun allowedChallengeRequest(raw: String, main: Boolean): Boolean {
    if (!main && raw in setOf("about:blank", "about:srcdoc")) return true
    val url = raw.toHttpUrlOrNull() ?: return false
    if (!url.isHttps || url.port != 443 || url.username.isNotEmpty() || url.password.isNotEmpty()) return false
    if (!main && url.host == "challenges.cloudflare.com") return true
    return url.newBuilder().fragment(null).build().toString() == CHALLENGE
}

internal fun challengeResult(raw: String): String? {
    if (!allowedChallengeRequest(raw, true)) return null
    val hash = raw.toHttpUrlOrNull()?.fragment ?: return null
    if (!hash.startsWith("cindy-captcha=")) return null
    val result = hash.substringAfter('=')
    if (!result.startsWith("ok.")) throw AuthException("CAPTCHA_INVALID")
    return result.drop(3).takeIf { it.isNotBlank() && it.length <= 2048 }
        ?: throw AuthException("CAPTCHA_INVALID")
}

/**
 * Cindy's HTTPS verification document returns the result in the top-level fragment.
 * No native JavaScript interface, app tokens or login form are exposed to this view.
 * Launch in the activity or screen scope so destruction cancels the dialog.
 */
@SuppressLint("SetJavaScriptEnabled")
suspend fun awaitEmailCaptcha(activity: Activity): String = withContext(Dispatchers.Main.immediate) {
    if (activity.isFinishing || activity.isDestroyed) throw AuthException("CAPTCHA_CANCELLED")
    val result = CompletableDeferred<String>()
    val web = try {
        WebView(activity)
    } catch (_: RuntimeException) {
        throw AuthException("CAPTCHA_UNAVAILABLE")
    }
    web.settings.apply {
        allowFileAccess = false
        allowContentAccess = false
        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        javaScriptEnabled = true
        domStorageEnabled = true
        cacheMode = WebSettings.LOAD_NO_CACHE
    }
    CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
    web.webViewClient = object : WebViewClient() {
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
            !allowedChallengeRequest(request.url.toString(), request.isForMainFrame)

        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            if (allowedChallengeRequest(request.url.toString(), request.isForMainFrame)) null
            else WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (request.isForMainFrame) result.completeExceptionally(AuthException("CAPTCHA_UNAVAILABLE"))
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
            try {
                challengeResult(url)?.let { result.complete(it) }
            } catch (e: AuthException) {
                result.completeExceptionally(e)
            }
        }
    }

    val dialog = AlertDialog.Builder(activity)
        .setTitle(tr(R.string.lite_captcha))
        .setView(web)
        .setNegativeButton(tr(R.string.lite_cancel), null)
        .setOnDismissListener { result.completeExceptionally(AuthException("CAPTCHA_CANCELLED")) }
        .create()
    try {
        dialog.show()
        val metrics = activity.resources.displayMetrics
        dialog.window?.apply {
            addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setLayout(minOf(metrics.widthPixels, (420 * metrics.density).toInt()),
                minOf(metrics.heightPixels, (370 * metrics.density).toInt()))
        }
        web.loadUrl(CHALLENGE)
        withTimeoutOrNull(120_000) { result.await() } ?: throw AuthException("CAPTCHA_UNAVAILABLE")
    } finally {
        dialog.dismiss()
        web.stopLoading()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
    }
}
