package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject

private const val pluginPrefix = "acp-plugin:"
private val pluginEfforts = listOf("minimal", "low", "medium", "high", "xhigh", "max")
private val fallbackModes = setOf("ask", "auto", "bypassPermissions")

// Only local, standalone ACP providers. A suffixed @host route needs a separate binding.
internal fun isLocalPlugin(providerId: String?): Boolean {
    if (providerId == null || !providerId.startsWith(pluginPrefix) || providerId.length > 512 ||
        providerId.any { it.isWhitespace() || it.isISOControl() || it == '@' }) return false
    val split = providerId.lastIndexOf(':')
    return split > pluginPrefix.length && split < providerId.lastIndex
}

private fun JSONObject.pluginBrand(providerId: String, name: String): String? {
    val ghost = string("ghostId") ?: providerId.removePrefix(pluginPrefix).substringBefore(':')
    val marker = ghost.substringAfterLast("__").lowercase()
    val engine = providerId.removePrefix(pluginPrefix).substringAfter(':').substringBefore('~').substringBefore(':').lowercase()
    val declared = string("harnessBrand")?.lowercase()
    return when {
        declared == "antigravity" || "antigravity" in marker || marker in setOf("agy", "agy-acp", "agy-plugin") ||
            engine == "agy" || engine == "antigravity" || name.startsWith("Antigravity", true) -> "antigravity"
        declared == "gemini" || "gemini" in marker || "gemini" in engine || "gemini" in name.lowercase() -> "google"
        else -> declared ?: string("logoKind")
    }
}

internal fun JSONObject.allowsMode(mode: String?): Boolean {
    val modes = optJSONArray("permissionModes")
    if (modes == null && !isNull("permissionModes")) return false
    if (modes == null || modes.length() == 0) return mode in fallbackModes
    return mode != null && modes.objects().take(16).any { it.string("id") == mode }
}

private fun JSONObject.pluginUnavailable(mode: String?, standalone: Boolean): String? {
    val status = optJSONObject("availability")
    return when {
        optBoolean("suspended") || status?.string("reason") == "suspended" -> "插件已停用，请在电脑端启用"
        status?.string("state") == "unavailable" -> "插件当前不可用，请在电脑端检查安装和登录状态"
        status?.string("state") !in setOf("available", "unknown") -> "未能确认插件状态，请刷新后重试"
        !standalone -> "此插件需要在电脑端绑定模型供应商"
        !allowsMode(mode) -> "插件不支持当前任务的权限模式"
        else -> null
    }
}

/** Local plugin enumeration does not require the separate remote-workspace capability. */
internal fun pluginOptions(
    raw: JSONArray, task: Task, mode: String?, allowSwitch: Boolean
): List<ModelOption> = buildList {
    val seen = mutableSetOf<String>()
    for (engine in raw.objects().take(32)) {
        val provider = engine.string("providerId") ?: continue
        if (!isLocalPlugin(provider) || !engine.isNull("deviceId") || !engine.isNull("agentDeviceId")) continue
        if (engine.string("key")?.let { it != provider.removePrefix(pluginPrefix) } == true) continue
        val active = task.agent == "acp" && task.providerId == provider
        if (!active && (!allowSwitch || engine.optBoolean("hidden"))) continue
        val name = engine.string("name")?.trim()?.take(64) ?: continue
        if (!seen.add(provider)) continue
        val brand = engine.pluginBrand(provider, name)
        val title = if (brand == "antigravity" && name.equals("Google Gemini", true)) "Antigravity" else name
        val customIcon = if (brand == "antigravity" || brand == "google") null else engine.string("iconDataUrl")
        val icon = providerIconInfo(provider, title, brand, customIcon)
        val disabled = engine.optJSONArray("disabledModels")?.objects().orEmpty()
            .mapNotNull { it.string("id") }.toSet()
        val offered = engine.optJSONArray("models")
        val models = offered?.objects().orEmpty().take(200).filter { item ->
            val id = item.string("id")
            id != null && id.length <= 256 && id == id.trim() && id !in disabled && !item.optBoolean("disabled")
        }.distinctBy { it.string("id") }.toList()
        val routed = engine.optBoolean("hostModelRoutingDeclared") ||
            (engine.optJSONObject("hostModelRouting")?.optJSONArray("protocols")?.length() ?: 0) > 0
        val standalone = engine.isNull("boundByokModels") && (!routed || models.isNotEmpty() ||
            !engine.isNull("accounts") || engine.optBoolean("standaloneProvider"))
        val issue = engine.pluginUnavailable(mode, standalone)
        val canDefault = (engine.isNull("defaultModelAllowed") || engine.opt("defaultModelAllowed") == true) &&
            disabled.isEmpty() && (engine.isNull("models") || offered != null) &&
            (offered == null || offered.length() == 0 || active && task.model == "default")
        fun option(id: String, label: String, efforts: List<String> = emptyList(), preferred: String? = null,
                   unavailable: String? = issue) = ModelOption(
            id, label, efforts, preferred?.takeIf { it in efforts }.orEmpty(),
            providerId = provider, providerName = title, current = active && task.model == id,
            agent = "acp", unavailable = unavailable, providerIcon = icon
        )
        val start = size
        if (canDefault && standalone && models.none { it.string("id") == "default" }) {
            add(option("default", "插件默认模型"))
        }
        for (detail in models) {
            val id = detail.getString("id")
            if (id == "default" && engine.opt("defaultModelAllowed") == false) continue
            val offeredEfforts = detail.optJSONArray("efforts")
            val efforts = if (offeredEfforts == null) emptyList() else pluginEfforts.filter { level ->
                (0 until offeredEfforts.length()).any { offeredEfforts.opt(it) == level }
            }
            add(option(id, detail.string("displayName")?.trim()?.take(200) ?: id,
                efforts, detail.string("defaultEffort")))
        }
        if (active && task.model.isNotEmpty() && (start until size).none { get(it).current }) {
            add(option(task.model, task.model, unavailable = issue ?: "插件不再提供当前模型"))
        }
        if (start == size) add(option("", "暂无可用模型", unavailable = issue ?: "插件未开放可用模型"))
    }
}
