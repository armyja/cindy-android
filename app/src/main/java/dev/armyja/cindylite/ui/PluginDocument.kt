package dev.armyja.cindylite.ui

import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.PluginAsset
import dev.armyja.cindylite.tasks.PluginBundle
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.UUID

/** One local origin per page. No native bridge, external navigation or persistent storage. */
internal class PluginResources(private val bundle: PluginBundle) {
    private val host = "lite-" + UUID.randomUUID().toString() + ".invalid"
    val base: String = HttpUrl.Builder().scheme("https").host(host)
        .addPathSegments(bundle.entry).build().toString()

    fun lookup(address: String): PluginAsset? {
        if (address.length > 4096) return null
        val url = address.toHttpUrlOrNull() ?: return null
        if (url.host != host || url.port != 443 || !url.isHttps ||
            url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        val path = url.pathSegments
        if (path.any { it.isBlank() || '/' in it || '\\' in it || it.any(Char::isISOControl) }) return null
        val file = bundle.files[path.joinToString("/")] ?: return null
        val mime = file.mime.substringBefore(';').trim().lowercase()
        return file.takeIf { allowed[fileType(path.last())] == mime }
    }

    fun document(dark: Boolean): String? {
        val file = bundle.files[bundle.entry] ?: return null
        if (file.mime.substringBefore(';').trim().lowercase() != "text/html" ||
            file.bytes.size !in 1..2 * 1024 * 1024) return null
        val html = try { file.bytes.decodeToString(throwOnInvalidSequence = true) }
            catch (_: IOException) { return null }
        if (!hasStaticBody(html)) return null
        val theme = if (dark) "dark" else "light"
        return """<!doctype html><html data-mobile="true" data-theme="$theme" class="$theme"><head>
            <meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; font-src 'self' data:; base-uri 'none'; form-action 'none'; frame-src 'none'">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <style>:root{color-scheme:$theme}body{overflow-wrap:anywhere}img,svg{max-width:100%}
            input,textarea,select,button,a,[contenteditable]{pointer-events:none!important}
            *{animation:none!important;transition:none!important}</style></head>""" + html
    }

    private fun fileType(path: String) = path.substringAfterLast('.', "").lowercase()
    companion object {
        private val allowed = mapOf("css" to "text/css", "png" to "image/png", "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg", "webp" to "image/webp", "gif" to "image/gif", "svg" to "image/svg+xml",
            "woff" to "font/woff", "woff2" to "font/woff2")
    }
}

// This is only an empty-state heuristic. The WebView policy is enforced independently.
internal fun hasStaticBody(html: String): Boolean {
    var i = 0
    while (i < html.length) {
        if (html[i].isWhitespace() || html[i] == '\uFEFF') { i++; continue }
        if (html[i] != '<') return true
        if (html.startsWith("<!--", i)) {
            val end = html.indexOf("-->", i + 4)
            if (end < 0) return false
            i = end + 3
            continue
        }
        val end = html.indexOf('>', i + 1)
        if (end < 0) return false
        val tag = html.substring(i + 1, minOf(end, i + 24)).takeWhile { it.isLetter() }.lowercase()
        i = end + 1
        when (tag) {
            "img", "svg", "picture" -> return true
            "title", "script", "style", "template", "head" -> {
                val close = html.indexOf("</$tag", i, ignoreCase = true)
                if (close < 0) return false
                i = close
            }
        }
    }
    return false
}

private class StaticPageClient(
    private val resources: PluginResources, private val html: String, val onGone: () -> Unit
) : WebViewClient() {
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
        // Some Android WebView versions intercept even loadDataWithBaseURL as a
        // data: request. Serve only the verified in-memory document for the main frame.
        val asset = when {
            request.method != "GET" -> null
            request.isForMainFrame -> PluginAsset("text/html", html.toByteArray())
            else -> resources.lookup(request.url.toString())
        }
        if (asset == null) return WebResourceResponse("text/plain", "UTF-8", 403, "Unavailable",
            emptyMap(), ByteArrayInputStream(byteArrayOf()))
        val mime = asset.mime.substringBefore(';').trim().lowercase()
        return WebResourceResponse(mime, if (mime.startsWith("text/")) "UTF-8" else null, 200, "OK",
            mapOf("X-Content-Type-Options" to "nosniff", "Cache-Control" to "no-store"),
            ByteArrayInputStream(asset.bytes))
    }

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
        onGone()
        return true
    }
}

@Composable
internal fun PluginDocument(bundle: PluginBundle, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val resources = remember(bundle) { PluginResources(bundle) }
    var html by remember(resources, dark) { mutableStateOf<String?>(null) }
    var unavailable by remember(resources, dark) { mutableStateOf(false) }
    LaunchedEffect(resources, dark) {
        html = withContext(Dispatchers.Default) { resources.document(dark) }
        unavailable = html == null
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        if (unavailable) {
            Text(tr(R.string.plugin_document_dynamic), Modifier.padding(20.dp),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else html?.let { body ->
            key(resources, dark) {
                val browser = remember(context) {
                    try { WebView(context) } catch (_: RuntimeException) { null }
                }
                if (browser == null) {
                    Text(tr(R.string.plugin_document_missing), Modifier.padding(20.dp))
                } else AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = {
                        browser.apply {
                            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                            isSaveEnabled = false
                            isFocusable = false
                            isFocusableInTouchMode = false
                            setOnLongClickListener { true }
                            setDownloadListener { _, _, _, _, _ -> }
                            settings.apply {
                                javaScriptEnabled = false
                                allowFileAccess = false
                                allowContentAccess = false
                                blockNetworkLoads = true
                                domStorageEnabled = false
                                setGeolocationEnabled(false)
                                setSupportMultipleWindows(false)
                                javaScriptCanOpenWindowsAutomatically = false
                                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                                cacheMode = WebSettings.LOAD_NO_CACHE
                            }
                            webViewClient = StaticPageClient(resources, body) { unavailable = true }
                            loadDataWithBaseURL(resources.base, body, "text/html", "UTF-8", null)
                        }
                    },
                    onRelease = { it.destroy() }
                )
            }
        }
    }
}
