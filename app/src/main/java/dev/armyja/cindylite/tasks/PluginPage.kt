package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

internal data class PluginFact(val title: String, val description: String) {
    override fun toString() = "PluginFact(redacted)"
}

internal data class PluginPage(
    val version: String?,
    val description: String?,
    val details: List<PluginFact>,
    val permissions: List<PluginFact>,
    val tools: List<PluginFact>,
    val readme: Boolean,
    val surfaces: List<String>,
    internal val instanceKey: String,
    internal val computerId: String,
    internal val revision: String
) {
    override fun toString() = "PluginPage(redacted)"
}

internal data class PluginAsset(val mime: String, val bytes: ByteArray) {
    override fun toString() = "PluginAsset(redacted)"
}

internal data class PluginBundle(val entry: String, val files: Map<String, PluginAsset>) {
    override fun toString() = "PluginBundle(redacted)"
}

private const val README = "readme:get"
private val mobileSurfaces = listOf("panel", "mainView", "settings")
private val facts = setOf("version", "author", "source", "trust", "identifier", "contents", "panel")
private val segment = Regex("[a-zA-Z0-9_][a-zA-Z0-9._-]{0,63}")
private val reserved = Regex("(?i)(con|prn|aux|nul|com[1-9]|lpt[1-9])(\\..*)?")
private fun safePath(value: String) = value.length in 1..256 &&
    value.split('/').all { segment.matches(it) && !reserved.matches(it) }

private fun client(vararg primitives: String) = JSONObject().put("protocolVersion", 1)
    .put("locale", uiLanguageTag()).put("primitives", JSONArray(primitives.toList()))

private fun InstalledPlugin.ref() = JSONObject().put("collectionId", "plugins")
    .put("kind", "plugin").put("id", instanceKey)

private fun InstalledPlugin.matchesRef(ref: JSONObject?) = ref?.string("collectionId") == "plugins" &&
    ref.string("kind") == "plugin" && ref.string("id") == instanceKey

private fun JSONObject.checked(): JSONObject {
    if (has("ok") && opt("ok") != true || !isNull("error")) invalidPlugins()
    return this
}

// Keep arbitrary host actions, event channels and permission grants out of the client surface.
private suspend fun TaskRpc.callPage(
    plugin: InstalledPlugin, action: String, input: JSONObject = JSONObject()
): JSONObject? {
    val request = JSONObject().put("client", if (action == README) client() else client("plugin-page"))
        .put("collectionId", "plugins").put("resourceRef", plugin.ref())
        .put("actionId", action).put("input", input)
    val reply = (invoke("maker:remote-resources:invoke", JSONArray().put(request)) as? JSONObject)
        ?.checked() ?: invalidPlugins()
    if (reply.has("collectionId") && reply.string("collectionId") != "plugins" ||
        reply.has("actionId") && reply.string("actionId") != action ||
        reply.has("resourceRef") && !plugin.matchesRef(reply.optJSONObject("resourceRef")) ||
        reply.has("effects") && reply.optJSONArray("effects")?.length() != 0) invalidPlugins()
    if (action == "close") return null
    if (action == README && reply.has("result") && reply.isNull("result")) return null
    return reply.optJSONObject("result") ?: invalidPlugins()
}

private fun JSONObject.rows(field: String, max: Int): List<JSONObject> {
    if (!has(field)) return emptyList()
    val array = optJSONArray(field) ?: invalidPlugins()
    if (array.length() > max) invalidPlugins()
    return List(array.length()) { array.optJSONObject(it) ?: invalidPlugins() }
}

/** Same projection as the phone client. Only safe display fields leave this scope. */
internal suspend fun TaskRpc.pluginPage(pc: Computer, plugin: InstalledPlugin): PluginPage =
    withContext(Dispatchers.Default) {
        checkPluginComputer(pc, plugin)
        val request = JSONObject().put("ref", plugin.ref())
            .put("client", client("status", "session-link", "session-controls", "plugin-capabilities"))
        val reply = (invoke("maker:remote-resources:get", JSONArray().put(request)) as? JSONObject)
            ?.checked() ?: invalidPlugins()
        currentCoroutineContext().ensureActive()
        if (!plugin.matchesRef(reply.optJSONObject("ref"))) invalidPlugins()
        val revision = reply.string("revision")?.takeIf { it.length <= 1024 } ?: invalidPlugins()
        val blocks = reply.rows("blocks", 64)
        if (blocks.map { it.string("id") ?: invalidPlugins() }.toSet().size != blocks.size) invalidPlugins()
        fun block(id: String) = blocks.firstOrNull { it.string("id") == id }
        val about = block("about")?.pluginDisplayText("fallbackMarkdown", 32768)
        val version = block("version")?.pluginDisplayText("fallbackMarkdown")
        val capabilities = block("capabilities") ?: invalidPlugins()
        if (capabilities.string("primitive") != "plugin-capabilities") invalidPlugins()
        val data = capabilities.optJSONObject("data") ?: invalidPlugins()
        val usage = data.optJSONObject("usage")
        val actions = reply.rows("actions", 64)
        val allowed = plugin.enabled && plugin.approved && !plugin.pageRestricted &&
            data.opt("mobile") == true && version == plugin.version &&
            usage?.opt("approvalRequired") == false && usage.opt("retired") == false &&
            usage.isNull("runtimeIssue") && usage.optJSONObject("setup")?.string("state") == "ready"
        val surfaces = mobileSurfaces.filter { surface ->
            val action = actions.singleOrNull { it.string("id") == "open:$surface" }
            allowed && action != null && (!action.has("disabled") || action.opt("disabled") == false) &&
                action.isNull("confirmation") && action.isNull("fields")
        }
        var budget = 1_000_000
        fun readRows(field: String, titleKey: String, textKey: String) = data.rows(field, 512).mapNotNull {
            if (field == "details") {
                if (it.string("key") !in facts) return@mapNotNull null
                if (it.string("key") == "identifier" && it.string("value") != plugin.id) invalidPlugins()
            }
            val title = it.pluginDisplayText(titleKey) ?: return@mapNotNull null
            val text = it.pluginDisplayText(textKey, 32768).orEmpty()
            if (text.isEmpty() && field == "details") return@mapNotNull null
            budget -= title.length + text.length
            if (budget < 0) invalidPlugins()
            PluginFact(title, text)
        }
        PluginPage(version, about, readRows("details", "title", "value"),
            readRows("permissions", "title", "description"), readRows("tools", "name", "description"),
            data.opt("readme") == true, surfaces, plugin.instanceKey, pc.id, revision)
    }

internal suspend fun TaskRpc.pluginReadme(pc: Computer, plugin: InstalledPlugin): String? =
    withContext(Dispatchers.Default) {
        checkPluginComputer(pc, plugin)
        val result = callPage(plugin, README) ?: return@withContext null
        currentCoroutineContext().ensureActive()
        val path = result.string("path") ?: invalidPlugins()
        val markdown = result.pluginDisplayText("markdown", 128 * 1024) ?: invalidPlugins()
        // Images and external links are never resolved by the data layer.
        if (!safePath(path) || !path.endsWith(".md", true) || markdown.toByteArray().size > 128 * 1024 ||
            result.optJSONObject("images") == null) invalidPlugins()
        markdown
    }

private const val CHUNK = 48 * 1024
private val pageIdPattern = Regex("[a-fA-F0-9]{8}-(?:[a-fA-F0-9]{4}-){3}[a-fA-F0-9]{12}")
private val channelPattern = Regex("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,127}")
private val mimeTypes = mapOf(
    "html" to "text/html", "css" to "text/css", "js" to "text/javascript", "mjs" to "text/javascript",
    "json" to "application/json", "txt" to "text/plain", "png" to "image/png", "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg", "gif" to "image/gif", "webp" to "image/webp", "svg" to "image/svg+xml",
    "ico" to "image/x-icon", "woff" to "font/woff", "woff2" to "font/woff2"
)

private data class PageFile(val path: String, val mime: String, val size: Int)

private fun JSONObject.files(entry: String): List<PageFile> {
    val seen = hashSetOf<String>()
    var total = 0
    val files = rows("files", 10_000).map { file ->
        val path = file.string("path") ?: invalidPlugins()
        if (!safePath(path) || !seen.add(path)) invalidPlugins()
        val expected = mimeTypes[path.substringAfterLast('.').lowercase()] ?: invalidPlugins()
        val mime = file.string("mime") ?: invalidPlugins()
        if (mime != expected && mime != "$expected; charset=utf-8") invalidPlugins()
        val size = file.opt("size") as? Int ?: invalidPlugins()
        if (size !in 0..64 * 1024 * 1024) invalidPlugins()
        total += size
        if (total > 64 * 1024 * 1024) invalidPlugins()
        PageFile(path, mime, size)
    }
    if (!entry.endsWith(".html", true) || files.none { it.path == entry && it.size in 1..2 * 1024 * 1024 })
        invalidPlugins()
    // Validate the complete remote manifest first. Only transfer what the static viewer can use.
    val static = files.filter {
        it.path == entry || it.mime.startsWith("text/css") || it.mime.startsWith("font/") ||
            (it.mime.startsWith("image/") && !it.mime.startsWith("image/x-icon"))
    }
    if (static.size > 512 || static.any { it.size > 8 * 1024 * 1024 } ||
        static.sumOf { it.size } > 16 * 1024 * 1024) invalidPlugins()
    return static
}

private suspend fun TaskRpc.readAsset(
    plugin: InstalledPlugin, pageId: String, file: PageFile, check: suspend () -> Unit
): PluginAsset {
    val bytes = ByteArray(file.size)
    for (offset in 0 until file.size step CHUNK) {
        check()
        val input = JSONObject().put("pageId", pageId).put("path", file.path).put("offset", offset)
        val chunk = callPage(plugin, "asset", input) ?: invalidPlugins()
        check()
        val count = minOf(CHUNK, file.size - offset)
        val encoded = chunk.string("base64") ?: invalidPlugins()
        if (chunk.string("mime") != file.mime || encoded.length != 4 * ((count + 2) / 3)) invalidPlugins()
        withContext(Dispatchers.Default) {
            val data = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { invalidPlugins() }
            if (data.size != count || Base64.getEncoder().encodeToString(data) != encoded) invalidPlugins()
            data.copyInto(bytes, offset)
        }
    }
    return PluginAsset(file.mime, bytes)
}

/** Explicit user action only. Opening also connects the desktop plugin. Never keep a live handle. */
internal suspend fun TaskRpc.pluginDocument(
    pc: Computer, plugin: InstalledPlugin, page: PluginPage, surface: String, current: () -> Boolean
): PluginBundle {
    suspend fun check() {
        currentCoroutineContext().ensureActive()
        if (!current()) invalidPlugins()
    }
    check()
    checkPluginComputer(pc, plugin)
    if (!plugin.enabled || !plugin.approved || plugin.pageRestricted || plugin.instanceKey != page.instanceKey ||
        page.computerId != pc.id || surface !in mobileSurfaces || surface !in page.surfaces) invalidPlugins()
    val fresh = pluginPage(pc, plugin)
    check()
    if (fresh.revision != page.revision || surface !in fresh.surfaces) invalidPlugins()
    // Once dispatched, collect the bounded RPC reply so even a late open after leaving
    // the screen can be closed. The caller's cancellation still stops all asset requests.
    val caller = currentCoroutineContext()
    val document = withContext(NonCancellable) {
        caller.ensureActive()
        if (!current()) invalidPlugins()
        callPage(plugin, "open:$surface") ?: invalidPlugins()
    }
    val pageId = document.string("pageId")?.takeIf(pageIdPattern::matches) ?: invalidPlugins()
    if (document.string("pluginId") != plugin.instanceKey) invalidPlugins()
    val bundle = try {
        check()
        if (document.string("surface") != surface) invalidPlugins()
        val channels = document.optJSONArray("channels") ?: invalidPlugins()
        if (channels.length() > 16 || (0 until channels.length()).any {
                !channelPattern.matches(channels.opt(it) as? String ?: "")
            }) invalidPlugins()
        val entry = document.string("entry") ?: invalidPlugins()
        val files = withContext(Dispatchers.Default) { document.files(entry) }
        val result = linkedMapOf<String, PluginAsset>()
        for (batch in files.chunked(4)) {
            val assets = coroutineScope {
                batch.map { file -> async { readAsset(plugin, pageId, file, ::check) } }.awaitAll()
            }
            batch.forEachIndexed { index, file -> result[file.path] = assets[index] }
        }
        PluginBundle(entry, result)
    } finally {
        withContext(NonCancellable) {
            try {
                withTimeoutOrNull(2_000L) { callPage(plugin, "close", JSONObject().put("pageId", pageId)) }
            } catch (_: Exception) { /* Host expires abandoned pages. Preserve the original read error. */ }
        }
    }
    check()
    return bundle
}
