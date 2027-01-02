package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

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
internal val mobileSurfaces = listOf("panel", "mainView", "settings")
private val facts = setOf("version", "author", "source", "trust", "identifier", "contents", "panel")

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
internal suspend fun TaskRpc.callPluginAction(
    plugin: InstalledPlugin,
    action: String,
    input: JSONObject = JSONObject(),
    beforeSend: suspend () -> Unit = {}
): JSONObject {
    beforeSend()
    val request = JSONObject().put("client", if (action == README) client() else client("plugin-page"))
        .put("collectionId", "plugins").put("resourceRef", plugin.ref())
        .put("actionId", action).put("input", input)
    val reply = (invoke("maker:remote-resources:invoke", JSONArray().put(request)) as? JSONObject)
        ?.checked() ?: invalidPlugins()
    if (reply.has("collectionId") && reply.string("collectionId") != "plugins" ||
        reply.has("actionId") && reply.string("actionId") != action ||
        reply.has("resourceRef") && !plugin.matchesRef(reply.optJSONObject("resourceRef")) ||
        reply.has("effects") && reply.optJSONArray("effects")?.length() != 0) invalidPlugins()
    return reply
}

internal suspend fun TaskRpc.callPluginResult(
    plugin: InstalledPlugin,
    action: String,
    input: JSONObject = JSONObject(),
    beforeSend: suspend () -> Unit = {}
): JSONObject {
    val reply = callPluginAction(plugin, action, input, beforeSend)
    return reply.optJSONObject("result") ?: invalidPlugins()
}

/** Successful writes and lifecycle actions may omit the result or send an empty receipt. */
internal fun JSONObject.checkedPluginReceipt() {
    if (!has("result") || isNull("result")) return
    val value = opt("result")
    val empty = when (value) {
        is JSONObject -> value.length() == 0
        is JSONArray -> value.length() == 0
        is String -> value.isEmpty()
        else -> false
    }
    if (!empty) invalidPlugins()
}

internal suspend fun TaskRpc.callPluginReceipt(
    plugin: InstalledPlugin,
    action: String,
    input: JSONObject = JSONObject(),
    beforeSend: suspend () -> Unit = {}
) {
    callPluginAction(plugin, action, input, beforeSend).checkedPluginReceipt()
}

internal suspend fun TaskRpc.callPluginOptionalResult(
    plugin: InstalledPlugin,
    action: String,
    input: JSONObject = JSONObject()
): JSONObject? {
    val reply = callPluginAction(plugin, action, input)
    if (reply.has("result") && reply.isNull("result")) return null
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
        val result = callPluginOptionalResult(plugin, README) ?: return@withContext null
        currentCoroutineContext().ensureActive()
        val path = result.string("path") ?: invalidPlugins()
        val markdown = result.pluginDisplayText("markdown", 128 * 1024) ?: invalidPlugins()
        // Images and external links are never resolved by the data layer.
        if (!safePluginPath(path) || !path.endsWith(".md", true) || markdown.toByteArray().size > 128 * 1024 ||
            result.optJSONObject("images") == null) invalidPlugins()
        markdown
    }
