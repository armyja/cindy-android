package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.PluginAsset
import dev.armyja.cindylite.tasks.PluginBundle
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.UUID

internal const val PLUGIN_BOOTSTRAP_PATH = "__lite/plugin-page.js"
internal const val PLUGIN_ENTRY_MAX_BYTES = 2 * 1024 * 1024
internal const val PLUGIN_ASSET_MAX_BYTES = 8 * 1024 * 1024
internal const val PLUGIN_BOOTSTRAP_MAX_BYTES = 1024 * 1024
internal const val PLUGIN_PAGE_CSP =
    "default-src 'none'; script-src 'self' 'unsafe-inline'; " +
        "style-src 'self' 'unsafe-inline' blob:; img-src 'self' data: blob:; " +
        "font-src 'self' data: blob:; media-src 'self' data: blob:; " +
        "connect-src 'self'; form-action 'none'; base-uri 'none'; " +
        "frame-src 'none'; child-src 'none'; object-src 'none'; worker-src 'none'; manifest-src 'none'"

internal val PLUGIN_WEB_RESPONSE_HEADERS: Map<String, String> = mapOf(
    "X-Content-Type-Options" to "nosniff",
    "Cache-Control" to "no-store",
    "X-Frame-Options" to "DENY",
    "Referrer-Policy" to "no-referrer"
)

internal fun pluginWebMainDocumentHeaders(): Map<String, String> =
    PLUGIN_WEB_RESPONSE_HEADERS + ("Content-Security-Policy" to PLUGIN_PAGE_CSP)

private val pluginHostPattern = Regex("lite-[a-z0-9](?:[a-z0-9-]{0,78}[a-z0-9])?\\.invalid")
private val pluginSegmentPattern = Regex("[A-Za-z0-9_][A-Za-z0-9._-]{0,63}")
private val pluginReservedName = Regex("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")

private val pluginAssetMimes = mapOf(
    "css" to setOf("text/css"),
    "js" to setOf("text/javascript"),
    "mjs" to setOf("text/javascript"),
    "json" to setOf("application/json"),
    "txt" to setOf("text/plain"),
    "png" to setOf("image/png"),
    "jpg" to setOf("image/jpeg"),
    "jpeg" to setOf("image/jpeg"),
    "gif" to setOf("image/gif"),
    "webp" to setOf("image/webp"),
    "svg" to setOf("image/svg+xml"),
    "ico" to setOf("image/x-icon"),
    "woff" to setOf("font/woff"),
    "woff2" to setOf("font/woff2")
)

internal fun isSafePluginPath(path: String): Boolean {
    if (path.length !in 1..256 || path.startsWith('/') || path.endsWith('/')) return false
    return path.split('/').all { segment ->
        segment.isNotEmpty() && pluginSegmentPattern.matches(segment) && !pluginReservedName.matches(segment)
    }
}

internal fun isPluginWebGetMethod(method: String?): Boolean = method.equals("GET", ignoreCase = true)

internal fun isPluginWebSubframeRequest(headers: Map<String, String>?): Boolean {
    var destination = ""
    var accept = ""
    for ((key, value) in headers.orEmpty()) {
        when {
            key.equals("Sec-Fetch-Dest", ignoreCase = true) -> destination = value.lowercase(Locale.ROOT)
            key.equals("Accept", ignoreCase = true) -> accept = value.lowercase(Locale.ROOT)
        }
    }
    if (destination in setOf("iframe", "frame", "fencedframe", "embed", "object", "document")) return true
    return accept.contains("text/html")
}

internal fun pluginMimeBase(raw: String): String? {
    val parts = raw.split(';')
    val base = parts.first().trim().lowercase(Locale.ROOT)
    if (base.isEmpty()) return null
    for (part in parts.drop(1)) {
        if (!part.trim().equals("charset=utf-8", ignoreCase = true)) return null
    }
    return base
}

internal fun allowedPluginAssetMime(path: String, asset: PluginAsset): String? {
    if (!isSafePluginPath(path) || path == PLUGIN_BOOTSTRAP_PATH || path.startsWith("__lite/")) return null
    if (asset.bytes.size !in 0..PLUGIN_ASSET_MAX_BYTES) return null
    val extension = path.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val allowed = pluginAssetMimes[extension] ?: return null
    val base = pluginMimeBase(asset.mime) ?: return null
    return base.takeIf { it in allowed }
}

internal data class PluginWebConfig(
    val pageId: String,
    val pluginId: String,
    val surface: String,
    val entry: String,
    val channels: List<String>,
    val unreadAt: Long?,
    val assets: List<String>,
    val theme: String,
    val colors: Map<String, String>
)

internal fun escapeJsonForScript(json: String): String = json
    .replace("<", "\\u003c")
    .replace(">", "\\u003e")
    .replace("&", "\\u0026")
    .replace("\u2028", "\\u2028")
    .replace("\u2029", "\\u2029")

internal fun escapeHtmlAttribute(value: String): String = buildString(value.length + 16) {
    for (char in value) {
        when (char) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(char)
        }
    }
}

internal fun pluginWebConfigJson(config: PluginWebConfig): String {
    val root = JSONObject()
    root.put("pageId", config.pageId)
    root.put("pluginId", config.pluginId)
    root.put("surface", config.surface)
    root.put("entry", config.entry)
    root.put("channels", JSONArray(config.channels))
    root.put("unreadAt", config.unreadAt ?: JSONObject.NULL)
    root.put("assets", JSONArray(config.assets))
    root.put("theme", if (config.theme == "dark") "dark" else "light")
    val colors = JSONObject()
    for ((key, value) in config.colors.toSortedMap()) colors.put(key, value)
    root.put("colors", colors)
    return escapeJsonForScript(root.toString())
}

internal fun injectPluginDocument(
    html: String,
    configJson: String,
    bootstrapUrl: String,
    csp: String = PLUGIN_PAGE_CSP
): String {
    val snippet = buildString {
        append("<meta http-equiv=\"Content-Security-Policy\" content=\"")
        append(escapeHtmlAttribute(csp))
        append("\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">")
        append("<script>window.__litePage = ")
        append(escapeJsonForScript(configJson))
        append(";</script><script src=\"")
        append(escapeHtmlAttribute(bootstrapUrl))
        append("\"></script>")
    }
    val bom = if (html.startsWith('\uFEFF')) 1 else 0
    var index = bom
    while (index < html.length && html[index].isWhitespace()) index++
    if (index + 9 <= html.length && html.regionMatches(index, "<!doctype", 0, 9, ignoreCase = true)) {
        val end = html.indexOf('>', index + 9)
        if (end >= 0) return html.substring(0, end + 1) + snippet + html.substring(end + 1)
    }
    return html.substring(0, bom) + snippet + html.substring(bom)
}

private fun newPluginHost(): String {
    val token = UUID.randomUUID().toString().replace("-", "").lowercase(Locale.ROOT)
    return "lite-$token.invalid"
}


private fun decodePathSegment(raw: String): String? {
    if (raw.isEmpty()) return null
    val output = StringBuilder(raw.length)
    for (char in raw) {
        if (char == '%' || char == '/' || char == '\\' || char.isISOControl()) return null
        output.append(char)
    }
    return output.toString()
}

/** Inspect the raw path before URL parsers can collapse dot segments or encoded separators. */
private fun rawDecodedPathSegments(address: String): List<String>? {
    if (address.length > 4096) return null
    if (address.any { it.isISOControl() || it == '\\' }) return null
    val schemeEnd = address.indexOf("://")
    if (schemeEnd <= 0 || !address.substring(0, schemeEnd).equals("https", ignoreCase = true)) return null
    val rest = address.substring(schemeEnd + 3)
    val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    if (authorityEnd < 0) return null
    val pathAndMore = rest.substring(authorityEnd)
    if (pathAndMore.startsWith('#') || pathAndMore.contains('#')) return null
    val rawPath = pathAndMore.substringBefore('?')
    if (!rawPath.startsWith('/') || rawPath.length <= 1) return null
    val pieces = rawPath.substring(1).split('/')
    val decoded = ArrayList<String>(pieces.size)
    for (piece in pieces) {
        if (piece.isEmpty()) return null
        val value = decodePathSegment(piece) ?: return null
        if (value == "." || value == ".." || value.isEmpty()) return null
        if (!isSafePluginPath(value)) return null
        decoded += value
    }
    return decoded
}

/** All resources are virtual-origin local bundle entries; no external URL can resolve. */
internal class PluginResources(
    private val bundle: PluginBundle,
    host: String = newPluginHost()
) {
    private val normalizedHost = host.lowercase(Locale.ROOT)
    init {
        require(pluginHostPattern.matches(normalizedHost)) { "Invalid plugin resource host" }
    }

    val origin: String = "https://$normalizedHost"
    val entry: String get() = bundle.entry
    val bootstrapUrl: String get() = "$origin/$PLUGIN_BOOTSTRAP_PATH"
    private val entryValid: Boolean = isSafePluginPath(bundle.entry) &&
        bundle.entry.endsWith(".html", ignoreCase = true) &&
        !bundle.entry.startsWith("__lite/")

    val base: String = if (entryValid) {
        HttpUrl.Builder().scheme("https").host(normalizedHost)
            .addPathSegments(bundle.entry).build().toString()
    } else {
        "$origin/"
    }

    private fun entryAsset(): PluginAsset? {
        if (!entryValid) return null
        val file = bundle.files[bundle.entry] ?: return null
        if (pluginMimeBase(file.mime) != "text/html") return null
        if (file.bytes.size !in 1..PLUGIN_ENTRY_MAX_BYTES) return null
        return file
    }

    fun entryHtml(): String? {
        val file = entryAsset() ?: return null
        return try {
            file.bytes.decodeToString(throwOnInvalidSequence = true)
        } catch (_: IOException) {
            null
        }
    }

    val assets: List<String> = if (entryAsset() == null) {
        emptyList()
    } else {
        bundle.files.entries.mapNotNull { (path, asset) ->
            when {
                path == bundle.entry -> path
                isSafePluginPath(path) && path != PLUGIN_BOOTSTRAP_PATH &&
                    !path.startsWith("__lite/") && allowedPluginAssetMime(path, asset) != null -> path
                else -> null
            }
        }.sorted()
    }

    private fun sameOrigin(url: HttpUrl): Boolean =
        url.isHttps && url.host == normalizedHost && url.port == 443 &&
            url.username.isEmpty() && url.password.isEmpty()

    fun isEntryUrl(address: String?): Boolean = address != null && entryAsset() != null && address == base

    fun isBootstrapUrl(address: String?): Boolean {
        if (address == null) return false
        val segments = rawDecodedPathSegments(address) ?: return false
        val url = address.toHttpUrlOrNull() ?: return false
        if (!sameOrigin(url) || url.query != null || url.fragment != null) return false
        return segments == listOf("__lite", "plugin-page.js")
    }

    fun lookup(address: String): PluginAsset? {
        if (entryAsset() == null) return null
        val segments = rawDecodedPathSegments(address) ?: return null
        val url = address.toHttpUrlOrNull() ?: return null
        if (!sameOrigin(url) || url.fragment != null) return null
        val relative = segments.joinToString("/")
        if (!isSafePluginPath(relative)) return null
        if (relative == bundle.entry || relative == PLUGIN_BOOTSTRAP_PATH || relative.startsWith("__lite/")) return null
        val direct = bundle.files[relative]
        if (direct != null) return direct.takeIf { allowedPluginAssetMime(relative, it) != null }
        // Relative HTML/CSS URLs under a nested entry directory resolve to bundle-root paths
        // (for example panel/theme.css -> theme.css); only indexed, safe files are aliased.
        val entryDir = bundle.entry.substringBeforeLast('/', "")
        if (entryDir.isNotEmpty() && relative.startsWith("$entryDir/")) {
            val candidate = relative.removePrefix("$entryDir/")
            if (candidate.isNotEmpty() && candidate != bundle.entry &&
                candidate != PLUGIN_BOOTSTRAP_PATH && !candidate.startsWith("__lite/") &&
                isSafePluginPath(candidate)
            ) {
                val aliased = bundle.files[candidate]
                if (aliased != null && allowedPluginAssetMime(candidate, aliased) != null) return aliased
            }
        }
        return null
    }

    fun document(config: PluginWebConfig): String? {
        val html = entryHtml() ?: return null
        return injectPluginDocument(html, pluginWebConfigJson(config), bootstrapUrl)
    }
}
