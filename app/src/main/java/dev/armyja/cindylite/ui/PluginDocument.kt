package dev.armyja.cindylite.ui

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import android.net.http.SslError
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.View
import android.webkit.ClientCertRequest
import android.webkit.ConsoleMessage
import android.webkit.GeolocationPermissions
import android.webkit.HttpAuthHandler
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebMessage
import android.webkit.WebMessagePort
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.compose.ui.viewinterop.AndroidView
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.PluginPageSession
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private data class PreparedPluginDocument(
    val resources: PluginResources,
    val html: String,
    val bootstrap: ByteArray
)

private fun pluginWebHex(color: Color): String {
    val argb = color.toArgb()
    val alpha = (argb ushr 24) and 0xFF
    return if (alpha == 0xFF) {
        String.format(Locale.ROOT, "#%06X", argb and 0xFFFFFF)
    } else {
        String.format(Locale.ROOT, "#%08X", argb)
    }
}

private fun pluginWebThemeColors(colors: ColorScheme): Map<String, String> = linkedMapOf(
    "background" to pluginWebHex(colors.background),
    "surface" to pluginWebHex(colors.surface),
    "surface-elevated" to pluginWebHex(colors.surfaceContainerHigh),
    "surface-chip" to pluginWebHex(colors.surfaceContainer),
    "text-primary" to pluginWebHex(colors.onSurface),
    "text-secondary" to pluginWebHex(colors.onSurfaceVariant),
    "text-tertiary" to pluginWebHex(colors.outline),
    "text-placeholder" to pluginWebHex(colors.outlineVariant),
    "border" to pluginWebHex(colors.outlineVariant),
    "border-strong" to pluginWebHex(colors.outline),
    "status-error" to pluginWebHex(colors.error),
    "status-done" to pluginWebHex(colors.primary),
    "focus-ring" to pluginWebHex(colors.primary),
    "focus-ring-soft" to pluginWebHex(colors.primaryContainer)
)

private fun readPluginBootstrap(context: Context): ByteArray? {
    return try {
        context.assets.open("plugin-page.js").use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8 * 1024)
            var total = 0
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                total += count
                if (total > PLUGIN_BOOTSTRAP_MAX_BYTES) return null
                output.write(buffer, 0, count)
            }
            output.toByteArray().takeIf { it.isNotEmpty() }
        }
    } catch (_: IOException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

private fun preparePluginDocument(
    context: Context,
    session: PluginPageSession,
    resources: PluginResources,
    dark: Boolean,
    colors: Map<String, String>
): PreparedPluginDocument? {
    val config = PluginWebConfig(
        pageId = session.pageId,
        pluginId = session.pluginId,
        surface = session.surface,
        entry = resources.entry,
        channels = session.channels.toList(),
        unreadAt = session.unreadAt,
        assets = resources.assets,
        theme = if (dark) "dark" else "light",
        colors = colors
    )
    val html = resources.document(config) ?: return null
    val bootstrap = readPluginBootstrap(context) ?: return null
    return PreparedPluginDocument(resources, html, bootstrap)
}

private class PluginPageRuntime(
    context: Context,
    private val client: PluginPageClient,
    private val prepared: PreparedPluginDocument,
    initialActive: Boolean,
    private val onFailed: () -> Unit
) {
    private val resources = prepared.resources
    private val mainHandler = Handler(Looper.getMainLooper())
    private val alive = AtomicBoolean(true)
    private var active: Boolean = initialActive
    private var started = false
    private var destroyed = false
    private var portDelivered = false
    @Volatile private var documentLoading = true
    @Volatile private var documentRequestServed = false
    private var localPort: WebMessagePort? = null
    private var remotePort: WebMessagePort? = null
    private var pagePort: PluginPagePort? = null
    private var createdWebView: WebView? = null

    val webView: WebView? get() = createdWebView

    init {
        var web: WebView? = null
        try {
            web = WebView(context)
            configureWebView(web)
            installClients(web)
            web.visibility = if (initialActive) View.VISIBLE else View.INVISIBLE
            createdWebView = web
        } catch (_: Throwable) {
            runCatching { web?.destroy() }
            createdWebView = null
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(web: WebView) {
        // JS is enabled only for this isolated virtual-origin local plugin view. There is no
        // javascript interface, evaluateJavascript, network access or persistent storage.
        web.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        web.isSaveEnabled = false
        web.isFocusable = true
        web.isFocusableInTouchMode = true
        web.setDownloadListener { _, _, _, _, _ -> }
        web.settings.apply {
            javaScriptEnabled = true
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
    }

    private fun installClients(web: WebView) {
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                try {
                    intercept(request)
                } catch (_: Throwable) {
                    fail()
                    forbiddenResponse()
                }

            override fun onPageFinished(view: WebView, url: String?) {
                try {
                    onDocumentFinished(view, url)
                } catch (_: Throwable) {
                    fail()
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (request.isForMainFrame) fail()
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse
            ) {
                if (request.isForMainFrame && errorResponse.statusCode >= 400) fail()
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                fail()
                return true
            }

            override fun onFormResubmission(view: WebView, dontResend: Message, resend: Message) {
                dontResend.sendToTarget()
            }

            override fun onReceivedHttpAuthRequest(
                view: WebView,
                handler: HttpAuthHandler,
                host: String?,
                realm: String?
            ) {
                handler.cancel()
            }

            override fun onReceivedClientCertRequest(view: WebView, request: ClientCertRequest) {
                request.cancel()
            }

            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                handler.cancel()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                result?.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                result?.cancel()
                return true
            }

            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean = true

            override fun onJsBeforeUnload(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                result?.confirm()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                request?.deny()
            }

            override fun onGeolocationPermissionsShowPrompt(
                origin: String?,
                callback: GeolocationPermissions.Callback?
            ) {
                callback?.invoke(origin, false, false)
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean = false

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: WebChromeClient.FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                return false
            }
        }
    }

    fun start() {
        if (!alive.get() || started) return
        started = true
        val web = createdWebView ?: run {
            fail()
            return
        }
        try {
            // Serve the entry through the same isolated origin as its CSS and scripts.
            // This gives CSP and the message channel a single exact document address.
            web.loadUrl(resources.base)
            applyActive(web, active)
        } catch (_: Throwable) {
            fail()
        }
    }

    fun setActive(enabled: Boolean) {
        if (!alive.get() || enabled == active) return
        active = enabled
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyActive(createdWebView, enabled)
        } else {
            mainHandler.post { if (alive.get()) applyActive(createdWebView, enabled) }
        }
    }

    private fun applyActive(web: WebView?, enabled: Boolean) {
        if (web == null || !alive.get()) return
        web.visibility = if (enabled) View.VISIBLE else View.INVISIBLE
        runCatching { if (enabled) web.onResume() else web.onPause() }
    }

    private fun intercept(request: WebResourceRequest): WebResourceResponse {
        if (!alive.get()) return forbiddenResponse()
        val url = request.url?.toString().orEmpty()
        if (request.isForMainFrame) {
            if (!documentLoading || documentRequestServed || !isPluginWebGetMethod(request.method)) {
                return forbiddenResponse()
            }
            if (url != resources.base) {
                return forbiddenResponse()
            }
            documentRequestServed = true
            return response("text/html", prepared.html.toByteArray(Charsets.UTF_8), mainDocument = true)
        }
        if (!isPluginWebGetMethod(request.method)) return forbiddenResponse()
        if (isPluginWebSubframeRequest(request.requestHeaders)) return forbiddenResponse()
        if (resources.isBootstrapUrl(url)) {
            return response("text/javascript", prepared.bootstrap, mainDocument = false)
        }
        val asset = try {
            resources.lookup(url)
        } catch (_: Throwable) {
            null
        } ?: return forbiddenResponse()
        val mime = pluginMimeBase(asset.mime) ?: return forbiddenResponse()
        return response(mime, asset.bytes, mainDocument = false)
    }

    private fun onDocumentFinished(view: WebView, url: String?) {
        if (!alive.get() || portDelivered) return
        val finished = url.orEmpty()
        val current = view.url.orEmpty()
        val finishedEntry = resources.isEntryUrl(finished)
        val currentEntry = resources.isEntryUrl(current)
        if (!finishedEntry || !currentEntry) return
        documentLoading = false
        portDelivered = true
        deliverPort(view)
    }

    private fun deliverPort(view: WebView) {
        if (!alive.get()) return
        val channel = try {
            view.createWebMessageChannel()
        } catch (_: Throwable) {
            fail()
            return
        }
        val local = channel.getOrNull(0)
        val remote = channel.getOrNull(1)
        if (local == null || remote == null) {
            runCatching { local?.close() }
            runCatching { remote?.close() }
            fail()
            return
        }
        localPort = local
        remotePort = remote
        try {
            local.setWebMessageCallback(object : WebMessagePort.WebMessageCallback() {
                override fun onMessage(port: WebMessagePort, message: WebMessage) {
                    if (!alive.get() || localPort !== port) return
                    val raw = message.data ?: return
                    val connected = pagePort ?: return
                    try {
                        connected.receive(raw)
                    } catch (_: Throwable) {
                        fail()
                    }
                }
            }, mainHandler)
        } catch (_: Throwable) {
            fail()
            return
        }
        try {
            val connected = client.connect { raw -> sendToPage(raw) }
            if (!alive.get()) {
                runCatching { connected.close() }
                return
            }
            pagePort = connected
            view.postWebMessage(WebMessage("lite:port", arrayOf(remote)), resources.origin.toUri())
            remotePort = null // Ownership was transferred to the document.
        } catch (_: Throwable) {
            fail()
        }
    }

    private fun sendToPage(raw: String) {
        if (!alive.get()) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            sendOnMain(raw)
        } else {
            mainHandler.post { if (alive.get()) sendOnMain(raw) }
        }
    }

    private fun sendOnMain(raw: String) {
        if (!alive.get()) return
        val local = localPort ?: return
        try {
            local.postMessage(WebMessage(raw))
        } catch (_: Throwable) {
            fail()
        }
    }

    fun fail() {
        if (!alive.compareAndSet(true, false)) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            completeFailure()
        } else {
            mainHandler.post { completeFailure() }
        }
    }

    private fun completeFailure() {
        closePorts()
        onFailed()
    }

    fun dispose() {
        alive.set(false)
        if (Looper.myLooper() == Looper.getMainLooper()) {
            disposeOnMain()
        } else {
            mainHandler.post { disposeOnMain() }
        }
    }

    private fun disposeOnMain() {
        closePorts()
        if (destroyed) return
        destroyed = true
        val web = createdWebView ?: return
        runCatching { web.stopLoading() }
        runCatching { web.destroy() }
    }

    private fun closePorts() {
        val local = localPort
        val remote = remotePort
        val connected = pagePort
        localPort = null
        remotePort = null
        pagePort = null
        runCatching { local?.close() }
        runCatching { remote?.close() }
        runCatching { connected?.close() }
    }

    private fun response(mime: String, bytes: ByteArray, mainDocument: Boolean): WebResourceResponse {
        val headers = if (mainDocument) pluginWebMainDocumentHeaders() else PLUGIN_WEB_RESPONSE_HEADERS
        val encoding = if (mime.startsWith("text/") || mime == "application/json" || mime == "image/svg+xml") {
            "UTF-8"
        } else {
            null
        }
        return WebResourceResponse(mime, encoding, 200, "OK", headers, ByteArrayInputStream(bytes))
    }

    private fun forbiddenResponse(): WebResourceResponse = WebResourceResponse(
        "text/plain", "UTF-8", 403, "Forbidden",
        PLUGIN_WEB_RESPONSE_HEADERS, ByteArrayInputStream(ByteArray(0))
    )
}

@Composable
internal fun PluginDocument(
    session: PluginPageSession,
    client: PluginPageClient,
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val colorScheme = MaterialTheme.colorScheme
    val dark = colorScheme.background.luminance() < .5f
    val colors = remember(colorScheme) { pluginWebThemeColors(colorScheme) }
    val resources = remember(session) { PluginResources(session.bundle) }
    var prepared by remember(session, client, dark) { mutableStateOf<PreparedPluginDocument?>(null) }
    var failed by remember(session, client, dark) { mutableStateOf(false) }
    val reported = remember(session, client, dark) { AtomicBoolean(false) }
    val reportFailure: () -> Unit = {
        failed = true
        if (reported.compareAndSet(false, true)) {
            runCatching { client.loadFailed() }
        }
    }

    LaunchedEffect(session, client, dark, resources) {
        val result = try {
            withContext(Dispatchers.IO) {
                preparePluginDocument(context, session, resources, dark, colors)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }
        if (result == null) reportFailure() else prepared = result
    }

    Box(modifier, contentAlignment = Alignment.Center) {
        val data = prepared
        if (failed) {
            Text(
                tr(R.string.plugin_document_missing),
                Modifier.padding(20.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else if (data != null) {
            key(data) {
                val runtime = remember(session, client, data) {
                    PluginPageRuntime(context, client, data, active) { reportFailure() }
                }
                val web = runtime.webView
                if (web == null) {
                    LaunchedEffect(runtime) { runtime.fail() }
                } else {
                    AndroidView(
                        modifier = Modifier.fillMaxSize(),
                        factory = {
                            runtime.start()
                            web
                        },
                        update = { runtime.setActive(active) },
                        onRelease = { runtime.dispose() }
                    )
                }
            }
        }
    }
}
