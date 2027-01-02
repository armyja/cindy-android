package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

data class TeamDevice(
    val id: String, val name: String, val platform: String?, val supported: Boolean,
    internal val supportsAgentDevice: Boolean = false
)

data class TeamModel(
    val agent: String, val providerId: String, val providerName: String,
    val model: String, val label: String, internal val deviceId: String = "",
    internal val defaultEffort: String = "",
    internal val efforts: List<String> = emptyList(),
    internal val effort: String? = null,
    internal val providerIcon: ProviderIconInfo = providerIconInfo(providerId, providerName),
    val favoriteSource: FavoriteSource? = null,
    val favoriteFast: FavoriteFast? = null
)

internal val teamDeviceId = Regex("[A-Za-z0-9_.:-]{1,128}")

internal fun JSONObject.teamDevices(host: String): List<TeamDevice> {
    val rows = optJSONArray("devices") ?: throw TeamIssue(tr(R.string.team_devices_unavailable))
    val ids = HashSet<String>()
    return rows.objects().mapNotNull { row ->
        val id = row.string("deviceId")?.takeIf(teamDeviceId::matches) ?: return@mapNotNull null
        if (id == host || id == "local") return@mapNotNull null
        if (!ids.add(id)) throw TeamIssue(tr(R.string.team_devices_unavailable))
        TeamDevice(id, row.string("name") ?: return@mapNotNull null, row.string("platform"),
            row.opt("supported") == true, row.opt("supportsAgentDevice") == true)
    }.toList()
}

/** The caller opens a verified same-account connection to the requested execution device. */
internal suspend fun readTeamModelsForDevice(rpc: TaskRpc, deviceId: String): List<TeamModel> =
    withContext(Dispatchers.Default) {
        fun unavailable(): Nothing = throw TeamIssue(tr(R.string.team_models_unavailable))
        suspend fun read(channel: String, args: JSONArray): Any? = try {
            rpc.invoke(channel, args)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            unavailable()
        }
        val available = read("maker:list-available-agents", JSONArray()) as? JSONArray ?: unavailable()
        val agents = (0 until available.length()).mapNotNull { available.opt(it) as? String }
            .filter { it in setOf("codex", "claude-code", "pi") }.distinct()
        val choices = mutableListOf<TeamModel>()
        // Plugin engines are validated separately per device; failures or older hosts never hide built-ins.
        choices += rpc.pluginTeamModels(deviceId, agents)
        if (agents.isEmpty()) return@withContext choices.distinctBy { Triple(it.agent, it.providerId, it.model) }
        val flags = JSONArray().put("provider-logo-kinds-v2").put("provider-picker-v1")
            .put("mobile-bound-byok-picker-v1")
        val catalog = read("maker:provider:list", JSONArray().put(JSONObject().put("capabilities", flags)))
            as? JSONObject ?: unavailable()
        if (catalog.optJSONObject("providerContinuity")?.opt("stale") == true) unavailable()
        val rows = catalog.optJSONArray("providers") ?: unavailable()
        val overrides = catalog.optJSONObject("modelVisibilityOverrides")
        val providerIds = mutableSetOf<String>()
        for (provider in rows.objects()) {
            val id = provider.string("id") ?: continue
            if (!providerIds.add(id)) unavailable()
            if (provider.opt("connected") != true || provider.optBoolean("suspended") ||
                provider.optBoolean("removed") || provider.optBoolean("hidden") ||
                provider.optBoolean("subscriptionPoolAlias") || id.startsWith("acp-plugin:")) continue
            val name = provider.string("name") ?: provider.string("displayName") ?: id
            val icon = providerIconInfo(id, name, provider.string("logoKind"), provider.string("customIcon"))
            val favoriteSource = catalogFavoriteSource(id, provider)
            val routes = provider.optJSONObject("routing") ?: continue
            val declared = provider.optJSONArray("agents")
            for (agent in agents) {
                val route = routes.optJSONObject(agent) ?: continue
                if (route.optBoolean("disabled") ||
                    declared != null && (0 until declared.length()).none { declared.opt(it) == agent }) continue
                val models = provider.optJSONObject("models")?.optJSONArray(agent) ?: continue
                for (entry in models.objects()) {
                    val model = entry.string("id") ?: continue
                    val visible = overrides?.opt("$agent:$id:$model") as? Boolean
                        ?: entry.optBoolean("defaultEnabled", true)
                    if (!visible || !entry.selectableChatModel(provider)) continue
                    val levels = entry.optJSONArray("efforts")?.let { array ->
                        (0 until array.length()).mapNotNull { array.opt(it) as? String }
                    }?.filter { it.isNotBlank() && it.length <= 64 && it.none(Char::isISOControl) }?.distinct().orEmpty()
                    choices.add(TeamModel(agent, id, name, model,
                        entry.string("name") ?: entry.string("displayName") ?: model, deviceId,
                        defaultEffort = entry.string("defaultEffort")?.takeIf { it in levels }.orEmpty(),
                        efforts = levels, providerIcon = icon, favoriteSource = favoriteSource))
                }
            }
        }
        choices.distinctBy { Triple(it.agent, it.providerId, it.model) }
    }

private suspend fun TaskRpc.pluginTeamModels(deviceId: String, agents: List<String>): List<TeamModel> {
    val raw = try {
        invoke("maker:list-plugin-engines", JSONArray()) as? JSONArray
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } ?: return emptyList()
    val engines = raw.objects().take(32).groupBy { it.string("providerId") }
    val offered = pluginOptions(raw, task = null, mode = null, allowSwitch = true)
        .filter { it.agent == "acp" && it.unavailable == null && it.model.isNotBlank() }
    val candidates = offered.mapNotNull { option ->
        val engine = engines[option.providerId]?.singleOrNull() ?: return@mapNotNull null
        // Worker creation always requests automatic permissions; never expose an engine without auto mode.
        if (!engine.allowsMode("auto")) return@mapNotNull null
        if (!isLocalPlugin(option.providerId)) return@mapNotNull null
        TeamModel(
            agent = "acp", providerId = option.providerId, providerName = option.providerName,
            model = option.model, label = option.label, deviceId = deviceId,
            defaultEffort = option.defaultEffort, efforts = option.efforts, providerIcon = option.providerIcon,
            favoriteSource = option.favoriteSource, favoriteFast = option.favoriteFast
        )
    }
    if (candidates.isEmpty()) return emptyList()
    // A plugin engine Worker needs the device's Worker permission-mode capability.
    val probe = agents.firstOrNull() ?: "claude-code"
    val caps = try {
        invoke("maker:get-capabilities", JSONArray().put(probe)) as? JSONObject
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    if (caps?.opt("supportsOrcaWorkerPermissionMode") != true) return emptyList()
    return candidates.distinctBy { Triple(it.agent, it.providerId, it.model) }
}

internal val builtInRoles = listOf("reviewer", "developer", "tester")

internal fun validTeamRole(role: String) = role.length in 1..32 &&
    role.none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

internal fun JSONObject.teamRoles(): Map<String, String>? {
    val rows = optJSONArray("roles")?.takeIf { it.length() <= 32 } ?: return null
    val result = linkedMapOf<String, String>()
    for (index in 0 until rows.length()) {
        val entry = rows.optJSONObject(index) ?: return null
        val name = entry.string("role")?.trim()?.takeIf(::validTeamRole) ?: return null
        val text = if (entry.isNull("task")) "" else entry.opt("task") as? String ?: return null
        if (text.length > 2000 || result.put(name, text) != null) return null
    }
    return result
}
