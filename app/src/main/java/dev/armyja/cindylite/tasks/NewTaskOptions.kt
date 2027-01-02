package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

internal data class NewTaskOption(
    val model: ModelOption,
    val permissions: List<String>,
    val preferredPermission: String,
    val preferred: Boolean
)

private val modes = setOf("ask", "default", "acceptEdits", "plan", "auto", "bypassPermissions")
private val standardModes = listOf("ask", "auto", "bypassPermissions")

private fun JSONObject.permissionIds(agent: String): List<String> {
    val values = optJSONArray("permissionModes")
    if (values == null && !isNull("permissionModes")) return emptyList()
    if (agent == "acp" && (values == null || values.length() == 0)) return listOf("ask", "bypassPermissions")
    if (values == null || values.length() == 0) return if (agent == "claude-code")
        listOf("ask", "acceptEdits", "auto", "bypassPermissions") else standardModes
    return values.objects().take(16).mapNotNull { it.string("id") }.filter { it in modes }.distinct().toList()
}

// Ask and default denote the same policy. Keep the actual wire ID advertised by this engine.
private fun List<String>.resolvePermission(suggested: String, fallback: String?): String? {
    fun resolve(id: String?): String? = when {
        id != null && id in this -> id
        id == "ask" && "default" in this -> "default"
        id == "default" && "ask" in this -> "ask"
        else -> null
    }
    return resolve(suggested.ifBlank { "auto" }) ?: resolve(fallback)?.takeUnless { it == "bypassPermissions" }
        ?: resolve("ask") ?: firstOrNull { it != "bypassPermissions" }
}

private fun JSONArray?.textIds(): List<String> {
    if (this == null) return emptyList()
    return (0 until length()).mapNotNull { opt(it) as? String }
        .filter { it.isNotBlank() && it == it.trim() && it.none(Char::isISOControl) }.distinct()
}

/** An unsupported optional catalog must not hide other engines or expose desktop errors. */
private suspend fun TaskRpc.catalog(channel: String, vararg parts: Any): Any? = try {
    invoke(channel, JSONArray().apply { parts.forEach { put(it) } })
} catch (e: CancellationException) {
    throw e
} catch (e: LoginRequired) {
    throw e
} catch (e: LinkError) {
    if (e.code in setOf("ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED")) throw e
    null
} catch (_: Exception) {
    null
}

private data class Candidate(val option: NewTaskOption, val regionalDefault: Boolean = false)

private suspend fun TaskRpc.pluginCandidates(permission: String): List<Candidate> {
    val raw = catalog("maker:list-plugin-engines") as? JSONArray ?: return emptyList()
    val byId = raw.objects().take(32).groupBy { it.string("providerId") }
    return pluginOptions(raw, task = null, mode = null, allowSwitch = true).mapNotNull { model ->
        if (model.unavailable != null || model.model.isBlank()) return@mapNotNull null
        val plugin = byId[model.providerId]?.singleOrNull() ?: return@mapNotNull null
        val allowed = plugin.permissionIds("acp")
        val preferred = allowed.resolvePermission(permission, plugin.string("defaultPermissionMode"))
            ?: return@mapNotNull null
        val effort = model.defaultEffort.ifBlank { model.efforts.firstOrNull().orEmpty() }
        Candidate(NewTaskOption(model.copy(defaultEffort = effort), allowed, preferred, false))
    }
}

private suspend fun TaskRpc.builtinCandidates(permission: String, only: String?): List<Candidate> = coroutineScope {
    val agents = (catalog("maker:list-available-agents") as? JSONArray).textIds()
        .filter { it in builtinAgents && (only == null || only == it) }
    if (agents.isEmpty()) return@coroutineScope emptyList()
    val providerRequest = async { catalog("maker:provider:list", pickerCapabilities()) as? JSONObject }
    val capabilities = agents.map { engine ->
        async { engine to (catalog("maker:get-capabilities", engine) as? JSONObject) }
    }.awaitAll()
    val data = providerRequest.await() ?: return@coroutineScope emptyList()
    if (data.optJSONObject("providerContinuity")?.opt("stale") == true) return@coroutineScope emptyList()
    val order = data.optJSONArray("providerOrder").textIds().withIndex().associate { it.value to it.index }
    val visible = data.optJSONObject("modelVisibilityOverrides")
    val providers = data.optJSONArray("providers")?.objects().orEmpty().groupBy { it.string("id") }
        .values.mapNotNull { it.singleOrNull() }.sortedBy { order[it.string("id")] ?: Int.MAX_VALUE }
    val result = mutableListOf<Candidate>()
    for ((engine, caps) in capabilities) {
        if (caps == null || caps.optJSONObject("providerContinuity")?.opt("stale") == true ||
            caps.string("agentKind")?.let { it != engine } == true) continue
        val allowed = caps.permissionIds(engine)
        val preferred = allowed.resolvePermission(permission, "ask") ?: continue
        for (provider in providers) {
            val id = provider.string("id") ?: continue
            if (provider.opt("connected") != true || provider.optBoolean("hidden") ||
                provider.optBoolean("subscriptionPoolAlias") || provider.optBoolean("removed") ||
                provider.optBoolean("suspended") || id.startsWith("acp-plugin:")) continue
            val route = provider.optJSONObject("routing")?.optJSONObject(engine) ?: continue
            if (route.optBoolean("disabled") || !provider.isNull("agents") &&
                engine !in provider.optJSONArray("agents").textIds()) continue
            val name = provider.string("name") ?: provider.string("displayName") ?: id
            val icon = providerIconInfo(id, name, provider.string("logoKind"), provider.string("customIcon"))
            val favoriteSource = catalogFavoriteSource(id, provider)
            val models = provider.optJSONObject("models")?.optJSONArray(engine) ?: continue
            for (item in models.objects().distinctBy { it.string("id") }) {
                val modelId = item.string("id") ?: continue
                val enabled = visible?.opt("$engine:$id:$modelId") as? Boolean ?: item.optBoolean("defaultEnabled", true)
                if (!enabled || !item.selectableChatModel(provider)) continue
                val efforts = item.optJSONArray("efforts").textIds()
                val default = item.string("defaultEffort")?.takeIf { it in efforts } ?: efforts.firstOrNull().orEmpty()
                val model = ModelOption(modelId, item.string("name") ?: item.string("displayName") ?: modelId,
                    efforts, default, providerId = id, providerName = name, current = false,
                    agent = engine, providerIcon = icon, favoriteSource = favoriteSource)
                result += Candidate(NewTaskOption(model, allowed, preferred, false),
                    engine in item.optJSONArray("newSessionDefault").textIds())
            }
        }
    }
    result
}

internal suspend fun readNewTaskOptions(
    rpc: TaskRpc, agent: String, suggestedPermission: String
): List<NewTaskOption> = withContext(Dispatchers.Default) {
    val recent = if (agent == "cc") "claude-code" else agent
    val plugins = async { rpc.pluginCandidates(suggestedPermission) }
    val defaults = async {
        if (recent in builtinAgents) rpc.catalog("maker:get-new-maker-defaults", recent) as? JSONObject else null
    }
    val rows = rpc.builtinCandidates(suggestedPermission, null) + plugins.await()
    if (rows.isEmpty()) throw ModelIssue(tr(R.string.creation_api_unavailable))
    val host = defaults.await()?.takeIf { it.string("agentKind")?.let { kind -> kind == recent } != false }
    val group = rows.filter { it.option.model.agent == recent }.ifEmpty { rows }
    val recommended = group.filterNot { it.option.model.providerId == "xai" }.ifEmpty { group }
    val last = group.firstOrNull { row ->
        val item = row.option.model
        host != null && item.agent == recent && item.model == host.string("model") &&
            (host.string("providerId") == null || host.string("providerId") == item.providerId)
    }
    val selected = last ?: recommended.firstOrNull { it.regionalDefault } ?: recommended.first()
    val badged = rows.map { it.option.model }.withProviderBadges()
    rows.mapIndexed { index, row ->
        val model = badged[index]
        val effort = if (row === last) host?.string("effort")?.takeIf { it in model.efforts } else null
        row.option.copy(model = if (effort == null) model else model.copy(defaultEffort = effort),
            preferred = row === selected)
    }
}

/** Re-read the selected engine only. Never silently switch providers, modes or reasoning effort. */
internal suspend fun validateNewTaskOption(
    rpc: TaskRpc, option: NewTaskOption, effort: String, permission: String
): Unit = withContext(Dispatchers.Default) {
    val selected = option.model
    fun changed(): Nothing = throw ModelIssue(tr(R.string.creation_api_changed))
    fun allowed(row: NewTaskOption) = permission in row.permissions && row.model.unavailable == null &&
        (if (row.model.efforts.isEmpty()) effort.isEmpty() else effort in row.model.efforts)
    if (!allowed(option)) changed()
    val rows = when (selected.agent) {
        "acp" -> rpc.pluginCandidates(permission)
        in builtinAgents -> rpc.builtinCandidates(permission, selected.agent)
        else -> changed()
    }
    val current = rows.singleOrNull { row ->
        val model = row.option.model
        model.agent == selected.agent && model.providerId == selected.providerId && model.model == selected.model
    }?.option ?: changed()
    if (!allowed(current)) changed()
}
