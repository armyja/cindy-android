package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/** Keep the host-scoped instance key. Never retain settings, approval tokens or market results. */
internal data class InstalledPlugin(
    val id: String,
    val name: String,
    val namespace: String?,
    val enabled: Boolean,
    val version: String,
    val author: String?,
    val description: String?,
    val builtin: Boolean,
    val approved: Boolean,
    val instanceKey: String,
    val computerId: String,
    val iconDataUrl: String? = null,
    val pageRestricted: Boolean = false
) {
    override fun toString() = "InstalledPlugin(redacted)"
}

private const val SNAPSHOT = "management:snapshot"
private val pluginInstanceKey = Regex("[A-Za-z0-9_-][A-Za-z0-9_.-]{0,255}")
private class PluginReadIssue(val label: Int) : IOException(tr(label))
internal fun invalidPlugins(): Nothing = throw PluginReadIssue(R.string.plugin_list_invalid)
private fun unavailable(): Nothing = throw PluginReadIssue(R.string.plugin_list_unsupported)
private fun denied(): Nothing = throw PluginReadIssue(R.string.plugin_list_denied)

internal fun pluginReadMessage(error: Exception): String = when (error) {
    is PluginReadIssue -> tr(error.label)
    is LoginRequired -> tr(R.string.lite_login_required)
    is LinkError -> {
        // Host errors may contain configuration details. Only use the typed error code.
        val code = if (error.code == "IPC_ERROR")
            Regex("""\[([A-Z0-9_]+)]""").find(error.message.orEmpty())?.groupValues?.get(1) else error.code
        tr(when (code) {
            "CHANNEL_NOT_ALLOWED", "DEVICE_LINK_CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY",
            "VERSION_MISMATCH", "COLLECTION_NOT_FOUND", "ACTION_NOT_FOUND" -> R.string.plugin_list_unsupported
            "ACCESS_REVOKED", "DEVICE_REVOKED", "PERMISSION_DENIED", "REMOTE_DISABLED",
            "DEVICE_LINK_CONTROL_DISABLED", "PLUGIN_MANAGEMENT_OWNER_ONLY" -> R.string.plugin_list_denied
            "DEVICE_OFFLINE" -> R.string.lite_offline
            "TIMEOUT" -> R.string.lite_link_timeout
            "PAYLOAD_TOO_LARGE" -> R.string.lite_too_large
            else -> R.string.plugin_list_error
        })
    }
    else -> tr(R.string.plugin_list_error)
}

private fun pluginClient() = JSONObject().put("protocolVersion", 1)
    .put("primitives", JSONArray(listOf("status", "markdown", "action", "form", "list")))

internal fun checkPluginComputer(pc: Computer, plugin: InstalledPlugin? = null) {
    if (!pc.online) throw PluginReadIssue(R.string.lite_offline)
    if (!pc.enabled || pc.id.length !in 1..128 || pc.id.startsWith("[") || pc.id.startsWith("share:") ||
        pc.id.any { it.isWhitespace() || it.isISOControl() } ||
        pc.platform.lowercase() in setOf("android", "ios", "harmony", "harmonyos")) denied()
    if (plugin != null && (plugin.computerId != pc.id || !pluginInstanceKey.matches(plugin.instanceKey))) denied()
}

internal suspend fun TaskRpc.installedPlugins(pc: Computer): List<InstalledPlugin> = withContext(Dispatchers.Default) {
    checkPluginComputer(pc)
    val request = JSONObject().put("client", pluginClient())
    val manifest = invoke("maker:remote-resources:manifest", JSONArray().put(request)) as? JSONObject
        ?: invalidPlugins()
    checkSnapshotCapability(manifest)
    currentCoroutineContext().ensureActive()
    val query = JSONObject().put("client", pluginClient()).put("collectionId", "plugins")
        .put("actionId", SNAPSHOT).put("input", JSONObject().put("read", "installed"))
    val reply = invoke("maker:remote-resources:invoke", JSONArray().put(query)) as? JSONObject
        ?: invalidPlugins()
    currentCoroutineContext().ensureActive()
    if (reply.opt("ok") == false || !reply.isNull("error") ||
        reply.has("collectionId") && reply.string("collectionId") != "plugins" ||
        reply.has("actionId") && reply.string("actionId") != SNAPSHOT) invalidPlugins()
    val data = reply.optJSONObject("result") ?: invalidPlugins()
    val rows = data.optJSONArray("ghosts") ?: invalidPlugins()
    if (data.opt("version") != 1 || rows.length() > 5000) invalidPlugins()
    val seen = hashSetOf<String>()
    val items = ArrayList<InstalledPlugin>(rows.length())
    var remaining = 8_000_000
    var iconBudget = 4 * 1024 * 1024
    for (i in 0 until rows.length()) {
        currentCoroutineContext().ensureActive()
        val item = rows.optJSONObject(i) ?: invalidPlugins()
        val key = item.string("instanceKey")?.takeIf { it.length <= 1024 && '\u0000' !in it } ?: invalidPlugins()
        if (!seen.add(key)) invalidPlugins()
        val plugin = item.displayPlugin(key, pc.id, iconBudget)
        iconBudget -= plugin.iconDataUrl.orEmpty().length
        remaining -= key.length + plugin.name.length + plugin.id.length + plugin.version.length +
            plugin.namespace.orEmpty().length + plugin.author.orEmpty().length + plugin.description.orEmpty().length
        if (remaining < 0) invalidPlugins()
        items.add(plugin)
    }
    items.sortedWith(compareByDescending<InstalledPlugin> { it.enabled }.thenBy { it.name.lowercase() })
}

private fun checkSnapshotCapability(manifest: JSONObject) {
    if (manifest.opt("protocolVersion") != 1 || manifest.opt("ok") == false || !manifest.isNull("error")) unavailable()
    val collections = manifest.optJSONArray("collections") ?: invalidPlugins()
    val plugins = collections.objects().singleOrNull { it.string("id") == "plugins" } ?: unavailable()
    val action = plugins.optJSONArray("actions")?.objects()?.singleOrNull { it.string("id") == SNAPSHOT }
        ?: unavailable()
    if (plugins.has("disabled") && plugins.opt("disabled") != false ||
        action.has("disabled") && action.opt("disabled") != false) denied()
}

private val secretPattern = Regex(
    """(?i)(?:bearer\s+\S+|(?:api[_ -]?key|access[_ -]?token|password|authorization|secret|token)\s*["']?\s*[:=]|(?:sk-|ghp_|github_pat_)[a-z0-9_-]{10,}|-----BEGIN [A-Z ]*PRIVATE KEY-----)"""
)
private val directional = Regex("""[\u202a-\u202e\u2066-\u2069]""")

internal fun JSONObject.pluginDisplayText(field: String, max: Int = 1024): String? {
    if (isNull(field)) return null
    val raw = opt(field) as? String ?: invalidPlugins()
    if (raw.length > max || '\u0000' in raw) invalidPlugins()
    if (secretPattern.containsMatchIn(raw)) return null
    return raw.replace(directional, "").trim().takeIf { it.isNotEmpty() }
}

// No URL fetches or vector decoders. Pixel bounds are checked again before drawing.
private fun JSONObject.inlineIcon(budget: Int): String? {
    val uri = string("iconDataUrl")?.takeIf { it.length <= minOf(budget, 128 * 1024) } ?: return null
    val prefix = uri.substringBefore(',')
    if (prefix !in listOf("data:image/png;base64", "data:image/jpeg;base64", "data:image/webp;base64")) return null
    val bytes = try {
        Base64.getDecoder().decode(uri.substringAfter(',', ""))
    } catch (_: IllegalArgumentException) {
        return null
    }
    if (bytes.size < 12) return null
    val valid = when (prefix) {
        "data:image/png;base64" -> bytes.copyOf(8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
        "data:image/jpeg;base64" -> bytes[0] == (-1).toByte() && bytes[1] == (-40).toByte() && bytes[2] == (-1).toByte()
        else -> bytes.decodeToString(0, 4) == "RIFF" && bytes.decodeToString(8, 12) == "WEBP"
    }
    return uri.takeIf { valid }
}

private fun JSONObject.displayPlugin(key: String, computer: String, iconBudget: Int): InstalledPlugin {
    val manifest = optJSONObject("manifest") ?: invalidPlugins()
    val schema = manifest.opt("schemaVersion")
    if (schema != 2 && schema != 3) invalidPlugins()
    val approved = when (optJSONObject("approval")?.string("state")) {
        "approved" -> true
        "invalid", "legacy-unapproved" -> false
        else -> invalidPlugins()
    }
    return InstalledPlugin(
        id = manifest.pluginDisplayText("id") ?: invalidPlugins(),
        name = manifest.pluginDisplayText("name") ?: invalidPlugins(),
        namespace = pluginDisplayText("namespace"),
        enabled = opt("enabled") as? Boolean ?: invalidPlugins(),
        version = manifest.pluginDisplayText("version") ?: invalidPlugins(),
        author = manifest.pluginDisplayText("author"),
        description = manifest.pluginDisplayText("description", 32768),
        builtin = opt("builtin") == true,
        approved = approved,
        instanceKey = key,
        computerId = computer,
        iconDataUrl = inlineIcon(iconBudget),
        pageRestricted = !isNull("retirement") ||
            (manifest.optJSONObject("mcpApps")?.isNull("ui") == false && opt("uiCapabilityApproved") != true)
    )
}
