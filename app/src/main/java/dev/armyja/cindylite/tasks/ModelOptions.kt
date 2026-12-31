package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class ModelOption(
    val model: String,
    val label: String,
    val efforts: List<String>,
    val defaultEffort: String,
    val pending: Boolean = false,
    val pendingEffort: String? = null,
    val providerId: String,
    val providerName: String,
    val current: Boolean,
    val agent: String = "",
    val unavailable: String? = null,
    val providerIcon: ProviderIconInfo = providerIconInfo(providerId, providerName)
)

data class ProviderIconInfo(val kind: String?, val pngBase64: String?, val hue: Int, val badge: Int = 0)

private val inlineLogo = Regex("data:image/png;base64,(iVBORw0KGgoAAAANSUhEUgAAADAAAAAw[A-Za-z0-9+/]+={0,2})")
private val providerBrands = setOf(
    "openai", "openai-spectrum", "antigravity", "anthropic", "pi", "google", "deepseek",
    "moonshot", "zhipu", "zai", "alibaba", "xai", "mistral", "xiaomimimo", "meta", "minimax",
    "githubcopilot", "github", "openrouter", "azure", "ollama", "opencode", "huggingface",
    "cloudflare", "groq", "bedrock", "vercel", "siliconflow", "lmstudio", "cindy", "xd",
    "personal", "work", "nvidia", "together", "cerebras", "vllm", "litellm", "llamacpp",
    "stepfun", "fireworks", "volcengine", "tencentcloud"
)

private fun brand(value: String): String? {
    val key = value.lowercase().removePrefix("mark-")
    return when (key) {
        "gemini", "google-gemini", "gemini-cli", "google-vertex", "google-gemini-api" -> "google"
        "agy", "agy-acp", "google-antigravity" -> "antigravity"
        "chatgpt", "codex", "openai-api" -> "openai"
        "claude", "claude-code", "anthropic-api" -> "anthropic"
        "copilot", "github-copilot" -> "githubcopilot"
        "glm", "zhipu-glm-cn", "zhipu-coding-plan-cn" -> "zhipu"
        "zhipu-glm-global", "zai-coding-plan-global" -> "zai"
        "kimi", "moonshot-kimi-cn", "moonshot-kimi-global", "moonshot-kimi-code" -> "moonshot"
        "qwen", "qwen-token-plan", "aliyun-bailian-coding" -> "alibaba"
        "grok", "xai-api" -> "xai"
        "amazon-bedrock" -> "bedrock"
        "azure-openai-responses" -> "azure"
        "ollama-cloud", "cindy-local-ollama" -> "ollama"
        "cindy-local-lmstudio" -> "lmstudio"
        "minimax-cn", "minimax-global" -> "minimax"
        else -> key.takeIf { it in providerBrands }
    }
}

internal fun providerIconInfo(providerId: String, providerName: String, logoKind: String? = null,
                              customIcon: String? = null): ProviderIconInfo {
    val kind = logoKind?.takeIf { it.length <= 48 }?.let(::brand)
        ?: brand(providerId.substringBefore('~'))
        ?: brand(providerName.take(64).trim().replace(' ', '-'))
    // Only the host's bounded inline 48x48 PNG format is accepted. Never retain a URL or SVG.
    val png = customIcon?.takeIf { it.length <= 16_384 && (it.length - 22) % 4 == 0 }
        ?.let { inlineLogo.matchEntire(it)?.groupValues?.get(1) }
    val hash = providerId.hashCode()
    return ProviderIconInfo(kind, png, ((hash xor (hash ushr 16)) and Int.MAX_VALUE) % 360)
}

private fun List<ModelOption>.withProviderBadges(): List<ModelOption> {
    val icons = mutableMapOf<String, ProviderIconInfo>()
    val occupied = mutableSetOf<Int>()
    val brands = mutableMapOf<String, Int>()
    return map { option ->
        val icon = icons.getOrPut(option.providerId) {
            val base = option.providerIcon
            val group = base.kind ?: option.providerName.trim().firstOrNull()?.uppercase().orEmpty()
            val number = brands.getOrDefault(group, 0) + 1
            brands[group] = number
            val hue = (0 until 30).map { (base.hue + 137 * it) % 360 }
                .firstOrNull { occupied.add(it / 12) } ?: base.hue
            base.copy(hue = hue, badge = if (number > 1) number else 0)
        }
        if (icon == option.providerIcon) option else option.copy(providerIcon = icon)
    }
}

data class ModelSelection(val task: Task, val deferred: Boolean)

internal class ModelIssue(message: String) : IOException(message)

/** Only routes advertised by this computer are selectable. Opening the picker never changes the task. */
class ModelOptions(private val rpc: TaskRpc) {
    private class Entry(val option: ModelOption, val details: JSONObject)
    private class Catalog(val entries: List<Entry>, val capabilities: JSONObject, val currentProvider: String,
                          val defaults: Map<Pair<String, String>, String>) {
        fun find(agent: String, provider: String, model: String) = entries.singleOrNull {
            it.option.agent == agent && it.option.providerId == provider && it.option.model == model
        }
    }
    private data class Pending(val agent: String, val model: String, val provider: String, val implicit: Boolean,
                               val effort: String?, val speed: Any?)
    private class Sheet(val task: Task, val options: List<ModelOption>, val provider: String,
                        val pending: Pending?, val mode: String?, val speed: Any)
    private val lock = Mutex()
    private var sheet: Sheet? = null

    private suspend fun read(label: String, channel: String, args: JSONArray): Any? = try {
        rpc.invoke(channel, args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val reason = when ((e as? LinkError)?.code) {
            "TIMEOUT", "INVOKE_TIMEOUT" -> "电脑响应超时，请检查网络后重试"
            "DEVICE_OFFLINE", "LINK_NOT_OPEN", "NOT_CONNECTED" -> "电脑已断开，请重新连接"
            "CHANNEL_NOT_ALLOWED", "VERSION_MISMATCH", "UNSUPPORTED_CAPABILITY" -> "电脑端不支持此操作，请更新 Cindy"
            "PAYLOAD_TOO_LARGE" -> "电脑返回的列表过大"
            "PERMISSION_DENIED", "REMOTE_DISABLED", "ACCESS_REVOKED" -> "请检查电脑端的远程控制权限"
            "INVALID_PARAMS" -> "请求与电脑端版本不兼容"
            "NOT_FOUND" -> "电脑上未找到所需数据"
            "RATE_LIMITED" -> "请求过于频繁，请稍后重试"
            else -> when (e) {
                is LinkError -> "电脑未能完成请求，请稍后重试"
                is java.net.SocketTimeoutException -> "网络请求超时"
                is IOException -> "网络连接异常，请检查网络后重试"
                else -> "电脑返回的数据格式不兼容"
            }
        }
        throw ModelIssue("读取${label}失败，$reason")
    }

    private suspend fun session(id: String): JSONObject {
        val row = read("任务", "local-db:sessions:get", JSONArray().put(id)) as? JSONObject
            ?: throw ModelIssue("电脑返回的任务格式不兼容")
        if (row.string("id") != id) throw ModelIssue("找不到当前任务")
        return row
    }

    private fun verify(row: JSONObject, expected: Task) {
        val task = row.task()
        if (task.id != expected.id || task.agent != expected.agent || task.providerId != expected.providerId ||
            task.model != expected.model || task.effort != expected.effort) {
            throw ModelIssue("电脑上的模型设置已变化，请刷新后重试")
        }
        val supportedAgent = if (task.agent == "acp") isLocalPlugin(task.providerId)
            else task.agent in builtinAgents && task.providerId?.startsWith("acp-plugin:") != true
        if (!supportedAgent || row.optString("status", "active") != "active" ||
            row.string("source") == "bot" || row.string("source") == "review" ||
            row.string("agentDeviceId") != null || row.string("remoteHostId") != null ||
            !row.isNull("modelGroupBinding") || !row.isNull("sharedTaskId") || row.optBoolean("isSharedTask")) {
            throw ModelIssue("此任务的模型由其他设备、引擎或模型组管理，请在电脑上调整")
        }
    }

    private fun speed(row: JSONObject): Any =
        if (row.string("fastMode") == "ultrafast" ||
            row.optBoolean("fastMode") && row.string("fastModeTier") == "ultrafast") "ultrafast"
        else row.optBoolean("fastMode")

    private suspend fun pending(row: JSONObject, catalog: Catalog): Pending? {
        val task = row.task()
        fun read(raw: Any?, pluginProjection: Boolean = false): Pending? {
            if (raw == null || raw === JSONObject.NULL) return null
            val intent = raw as? JSONObject ?: throw ModelIssue("无法确认电脑上的待生效设置")
            val agent = intent.string("targetAgentKind") ?: if (pluginProjection) "acp"
                else throw ModelIssue("无法确认电脑上的待生效引擎")
            val model = intent.string("model") ?: throw ModelIssue("无法确认电脑上的待生效模型")
            val implicit = intent.isNull("providerId")
            val provider = if (implicit) catalog.defaults[agent to model] else intent.string("providerId")
            if (provider == null || catalog.find(agent, provider, model) == null || pluginProjection && agent != "acp" ||
                intent.string("sessionId")?.let { it != task.id } == true ||
                !intent.isNull("agentDeviceId") || !intent.isNull("targetAgentDeviceId") ||
                !intent.isNull("preparation")) {
                throw ModelIssue("电脑上已有其他模型或设备切换，请先在电脑上确认")
            }
            return Pending(agent, model, provider, implicit, intent.string("effort"), when {
                agent == "acp" && intent.isNull("fastMode") -> false
                intent.isNull("fastMode") -> null
                else -> speed(intent)
            })
        }
        val general = read(row.opt("agentSwitchIntent"))
        val plugin = read(row.opt("pluginEngineSwitchIntent"), pluginProjection = true)
        if (plugin != null && general != null && plugin != general) throw ModelIssue("电脑上的待生效设置已变化，请刷新")
        val projected = general ?: plugin
        if (catalog.capabilities.opt("supportsSessionAgentSwitch") != true) return projected
        // A running session may still expose the old model in sessions:get.
        val fresh = read(this.read("待生效设置", "maker:get-session-agent-switch-intent", JSONArray().put(task.id)))
        if (projected != null && projected != fresh) throw ModelIssue("电脑上的待生效设置已变化，请刷新")
        return fresh
    }

    suspend fun list(task: Task): List<ModelOption> = lock.withLock {
        sheet = null
        val row = session(task.id)
        verify(row, task)
        val catalog = catalog(task, row.string("permissionMode"))
        val staged = pending(row, catalog)
        val options = withContext(Dispatchers.Default) {
            catalog.entries.map {
                if (staged != null && it.option.agent == staged.agent &&
                    it.option.model == staged.model && it.option.providerId == staged.provider)
                    it.option.copy(pending = true, pendingEffort = staged.effort)
                else it.option
            }.withProviderBadges()
        }
        sheet = Sheet(task, options, catalog.currentProvider, staged, row.string("permissionMode"), speed(row))
        options
    }

    private suspend fun providers(retained: Task? = null): JSONObject {
        val options = JSONObject().put("capabilities", JSONArray().put("provider-logo-kinds-v2")
            .put("provider-picker-v1").put("mobile-bound-byok-picker-v1"))
        if (retained != null) {
            options.put("retainedModel", JSONObject().put("agent", retained.agent)
                .put("providerId", retained.providerId ?: JSONObject.NULL).put("modelId", retained.model))
        }
        val data = read("服务商列表", "maker:provider:list", JSONArray().put(options)) as? JSONObject
        if (data?.optJSONArray("providers") == null) throw ModelIssue("电脑返回的服务商列表格式不兼容")
        if (data.optJSONObject("providerContinuity")?.optBoolean("stale") == true)
            throw ModelIssue("电脑上的服务商列表已过期，请稍后重试")
        return data
    }

    private suspend fun capabilities(agent: String): JSONObject {
        val caps = read("引擎能力", "maker:get-capabilities", JSONArray().put(agent)) as? JSONObject
            ?: throw ModelIssue("电脑返回的引擎能力格式不兼容")
        if (caps.optJSONObject("providerContinuity")?.optBoolean("stale") == true)
            throw ModelIssue("电脑上的模型列表已过期，请稍后重试")
        return caps
    }

    private suspend fun hostCapabilities(task: Task): JSONObject {
        if (task.agent != "acp") return capabilities(task.agent)
        // The desktop capability endpoint accepts built-in agents only, including for ACP tasks.
        var failure: ModelIssue? = null
        for (agent in builtinAgents) {
            try {
                return capabilities(agent)
            } catch (e: ModelIssue) {
                failure = e
            }
        }
        throw failure ?: ModelIssue("无法确认电脑端引擎能力")
    }

    private suspend fun catalog(task: Task, mode: String?): Catalog = withContext(Dispatchers.Default) {
        val request = async { hostCapabilities(task) }
        val plugins = async {
            val canSwitch = request.await().opt("supportsSessionAgentSwitch") == true
            if (!canSwitch && task.agent != "acp") return@async emptyList<Entry>()
            val raw = try {
                read("插件引擎", "maker:list-plugin-engines", JSONArray()) as? JSONArray
            } catch (_: ModelIssue) {
                // Older hosts can still serve the built-in provider catalog.
                null
            }
            if (raw == null) return@async emptyList<Entry>()
            pluginOptions(raw, task, mode, canSwitch).map { Entry(it, JSONObject()) }
        }
        // The retained-model query is a supplement, not the normal picker catalog.
        val data = try {
            providers()
        } catch (error: ModelIssue) {
            if (task.agent != "acp") throw error
            JSONObject().put("providers", JSONArray())
        }
        fun ids(value: JSONArray?) = if (value == null) emptyList() else
            (0 until value.length()).mapNotNull { value.opt(it) as? String }
        val deferred = ids(data.optJSONArray("deferredProviderIds"))
        val extra = if (task.agent != "acp" && task.model.isNotEmpty() && deferred.isNotEmpty() &&
            (task.providerId == null || task.providerId in deferred)) providers(task) else null
        val caps = request.await()
        val agents = when {
            caps.opt("supportsSessionAgentSwitch") == true -> builtinAgents
            task.agent == "acp" -> emptyList()
            else -> listOf(task.agent)
        }
        val order = ids(data.optJSONArray("providerOrder")).withIndex().associate { it.value to it.index }
        val all = (data.getJSONArray("providers").objects() +
            extra?.optJSONArray("providers")?.objects().orEmpty().filter { it.string("id")?.let(deferred::contains) == true })
            .associateBy { it.string("id") }.values.sortedBy { order[it.string("id")] ?: Int.MAX_VALUE }
        val providers = agents.associateWith { agent ->
            all.filter { p ->
                p.opt("connected") == true && !p.optBoolean("suspended") && !p.optBoolean("removed") &&
                    p.optJSONObject("routing")?.optJSONObject(agent)?.optBoolean("disabled") == false &&
                    // Legacy catalogs can omit agents. Only the current engine is then known to work.
                    (agent in ids(p.optJSONArray("agents")) || agent == task.agent && p.isNull("agents")) &&
                    p.string("id")?.startsWith("acp-plugin:") == false
            }.associateWith { p ->
                p.optJSONObject("models")?.optJSONArray(agent)?.objects().orEmpty()
                    .distinctBy { it.string("id") }.filter { it.selectableChatModel(p) }.toList()
            }
        }

        // An implicit session uses the engine's native preference among sources of that model.
        // Resolve it independently from the list of explicit choices, which may share model IDs.
        val defaults = mutableMapOf<Pair<String, String>, String>()
        fun priority(agent: String, id: String) = when {
            agent == "codex" && id == "openai" -> 0
            id == "xd" -> 1
            else -> 2
        }
        for ((agent, routes) in providers) {
            for ((provider, models) in routes.entries.sortedBy { priority(agent, it.key.getString("id")) }) {
                for (model in models) {
                    defaults.putIfAbsent(agent to model.getString("id"), provider.getString("id"))
                }
            }
        }
        val currentProvider = task.providerId ?: defaults[task.agent to task.model]
            ?: throw ModelIssue("无法确定当前模型的服务商")
        val current = providers[task.agent]?.keys?.singleOrNull { it.string("id") == currentProvider }
        if (task.agent != "acp" && current == null) {
            val raw = all.firstOrNull { it.string("id") == currentProvider }
            throw ModelIssue(when {
                raw == null -> "电脑返回的列表中没有当前服务商，请检查电脑端模型配置"
                !raw.optBoolean("connected") -> "当前服务商未连接，请在电脑端重新登录"
                raw.optBoolean("suspended") || raw.optBoolean("removed") -> "当前服务商已停用，请在电脑端检查"
                raw.optJSONObject("routing")?.optJSONObject(task.agent) == null -> "当前服务商缺少此引擎的路由信息"
                else -> "当前服务商已停用此引擎，请在电脑端检查"
            })
        }
        if (current != null && current.optJSONObject("models")?.optJSONArray(task.agent) == null)
            throw ModelIssue("电脑未返回当前引擎的模型列表")
        val visibility = data.optJSONObject("modelVisibilityOverrides")
        fun entries(agent: String, provider: JSONObject, models: List<JSONObject>): List<Entry> {
            val providerId = provider.getString("id")
            val name = provider.string("name") ?: provider.string("displayName") ?: providerId
            val icon = providerIconInfo(providerId, name, provider.string("logoKind"), provider.string("customIcon"))
            return models.mapNotNull { detail ->
                val id = detail.getString("id")
                val key = "$agent:$providerId:$id"
                val visible = extra?.optJSONObject("modelVisibilityOverrides")?.opt(key) as? Boolean
                    ?: visibility?.opt(key) as? Boolean
                    ?: detail.optBoolean("defaultEnabled", true)
                val active = agent == task.agent && id == task.model && providerId == currentProvider
                if (provider.optBoolean("subscriptionPoolAlias") && (!active || task.providerId == null))
                    return@mapNotNull null
                if (!active && (!visible || provider.optBoolean("hidden"))) return@mapNotNull null
                val efforts = ids(detail.optJSONArray("efforts")).filter(String::isNotBlank).distinct()
                val preferred = detail.string("defaultEffort")?.takeIf { it in efforts }
                    ?: efforts.firstOrNull().orEmpty()
                val label = detail.string("name") ?: detail.string("displayName") ?: id
                Entry(ModelOption(id, label, efforts, preferred, providerId = providerId,
                    providerName = name, current = active, agent = agent, providerIcon = icon), detail)
            }
        }
        val entries = providers.flatMap { (agent, routes) ->
            routes.flatMap { (provider, models) -> entries(agent, provider, models) }
        } + plugins.await()
        if (entries.isEmpty()) throw ModelIssue("电脑端没有可用的聊天模型")
        Catalog(entries, caps, currentProvider, defaults)
    }

    suspend fun select(task: Task, choice: ModelOption, effort: String): ModelSelection = lock.withLock {
        val opened = sheet
        if (opened == null || opened.options.none { it === choice } || task.id != opened.task.id)
            throw ModelIssue("任务或连接已变化，请重新选择模型")
        choice.unavailable?.let { throw ModelIssue(it) }
        val catalog = catalog(task, opened.mode)
        if (catalog.currentProvider != opened.provider) throw ModelIssue("电脑上的默认服务商已变化，请重新选择")
        val selected = catalog.find(choice.agent, choice.providerId, choice.model)
            ?: throw ModelIssue("此模型已不可用，请重新选择")
        selected.option.unavailable?.let { throw ModelIssue(it) }
        val levels = selected.option.efforts
        if (effort !in levels && !(effort.isEmpty() && (levels.isEmpty() || choice.agent == "acp")))
            throw ModelIssue("此模型不支持所选推理强度")
        val crossEngine = task.agent != choice.agent
        val targetCaps = if (crossEngine && choice.agent != "acp") capabilities(choice.agent) else catalog.capabilities
        if (task.agent == "acp" && crossEngine && targetCaps.has("permissionModes") && !targetCaps.allowsMode(opened.mode))
            throw ModelIssue("目标引擎不支持当前任务的权限模式")
        // Re-read after potentially slow catalog requests and before committing a selection.
        val row = session(task.id)
        verify(row, task)
        verify(row, opened.task)
        val staged = pending(row, catalog)
        if (staged != opened.pending || row.string("permissionMode") != opened.mode || speed(row) != opened.speed)
            throw ModelIssue("电脑上的任务设置已变化，请重新选择")
        currentCoroutineContext().ensureActive()
        sheet = null
        val args = JSONArray().put(task.id)
        val switchingRoute = crossEngine || choice.providerId != opened.provider
        val keepImplicit = task.providerId == null && !switchingRoute &&
            catalog.defaults[choice.agent to choice.model] == choice.providerId
        val wireProvider = if (keepImplicit) JSONObject.NULL else choice.providerId
        if (staged == null && selected.option.current && (effort.isEmpty() || effort == task.effort))
            return@withLock ModelSelection(row.task(), false)
        val result = if (choice.agent == "acp") {
            writePlugin(task, choice, effort, opened, catalog, switchingRoute)
        } else if (staged == null && selected.option.current) {
            rpc.invoke("maker:set-effort", args.put(effort).put(JSONObject().put("taskChoice", true)))
        } else {
            val caps = catalog.capabilities
            if (!crossEngine && caps.opt("supportsModelWindowSwitchGuard") != true)
                throw ModelIssue("请更新电脑端 Cindy 以支持安全切换模型")
            // Never enable accelerated billing on another engine based on the source engine's setting.
            val existingSpeed = staged?.takeIf { it.agent == choice.agent }?.speed
                ?: if (crossEngine) false else opened.speed
            val speed: Any = when {
                targetCaps.opt("hasFastMode") != true || selected.details.opt("supportsFastMode") != true -> false
                existingSpeed == "ultrafast" ->
                    if (choice.agent == "codex" && selected.details.optBoolean("supportsUltrafastMode")) "ultrafast" else false
                else -> existingSpeed
            }
            val level = effort.takeIf(String::isNotEmpty) ?: JSONObject.NULL
            val needsSwitch = crossEngine || (staged != null && staged.agent != task.agent)
            val supportsSwitch = caps.opt("supportsSessionAgentSwitch") == true
            if (needsSwitch && !supportsSwitch) throw ModelIssue("电脑端不支持切换任务引擎")
            if (needsSwitch || supportsSwitch && (caps.opt("supportsRemoteModelWindowRebuild") == true ||
                    row.string("orcaRole") != null)) {
                rpc.invoke("maker:switch-session-agent", args.put(choice.agent).put(choice.model)
                    .put(wireProvider).put(level).put(speed))
            } else {
                val selection = JSONObject().put("effort", level).put("fastMode", speed)
                rpc.invoke("maker:set-model", args.put(choice.model).put(wireProvider)
                    .put(JSONObject.NULL).put(selection))
            }
        }
        verifyReceipt(result, task.id, choice, keepImplicit)
        val saved = session(task.id)
        val updated = saved.task()
        verify(saved, updated)
        val queued = pending(saved, catalog)
        val deferred = queued != null || (result as? JSONObject)?.optBoolean("deferred") == true
        val unchanged = task.agent == updated.agent && task.model == updated.model && task.effort == updated.effort &&
            (task.providerId == updated.providerId || task.providerId == null && updated.providerId == opened.provider)
        val applied = updated.agent == choice.agent && updated.model == choice.model &&
            (effort.isEmpty() || updated.effort == effort) &&
            (updated.providerId == choice.providerId || keepImplicit && updated.providerId == null)
        // A deferred acknowledgement may contain only a model ID, shared across providers and agents.
        val routeConfirmed = !switchingRoute || queued != null && !queued.implicit ||
            (result is JSONObject && result.string("providerId") == choice.providerId &&
                (!crossEngine || (result.string("agentKind") ?: result.string("targetAgentKind")) == choice.agent) &&
                result.string("model") == choice.model)
        if ((!applied && !(deferred && unchanged && routeConfirmed)) ||
            (queued != null && (queued.agent != choice.agent || queued.model != choice.model ||
                queued.provider != choice.providerId || switchingRoute && queued.implicit ||
                effort.isNotEmpty() && queued.effort != effort)) ||
            saved.string("permissionMode") != row.string("permissionMode")) {
            throw ModelIssue("未能确认模型设置，请刷新任务查看电脑端结果")
        }
        ModelSelection(updated, deferred)
    }

    private suspend fun writePlugin(task: Task, choice: ModelOption, effort: String, opened: Sheet,
                                    catalog: Catalog, switching: Boolean): Any? {
        val fast = if (!switching && choice.model == task.model) opened.speed else false
        if (switching || opened.pending != null) {
            if (catalog.capabilities.opt("supportsSessionAgentSwitch") != true)
                throw ModelIssue("电脑端不支持切换任务引擎")
            val result = rpc.invoke("maker:switch-session-agent", JSONArray().put(task.id).put("acp")
                .put(choice.model).put(choice.providerId).put(effort).put(fast))
            if (switching) return result
            // Selecting the original plugin first withdraws the previous switch intent.
            // Only proceed to its model setter after proving that withdrawal succeeded.
            verifyReceipt(result, task.id, choice, false)
            if ((result as? JSONObject)?.optBoolean("deferred") == true) return result
            val saved = session(task.id)
            if (saved.string("permissionMode") != opened.mode || pending(saved, catalog) != null)
                throw ModelIssue("待生效的模型设置已变化，请刷新")
            val updated = saved.task()
            if (updated.agent == "acp" && updated.providerId == choice.providerId && updated.model == choice.model &&
                (effort.isEmpty() || updated.effort == effort)) return result
            verify(saved, task)
            if (speed(saved) != opened.speed) throw ModelIssue("电脑上的任务设置已变化，请刷新")
            currentCoroutineContext().ensureActive()
        }
        val selection = JSONObject().put("effort", effort.takeIf { it.isNotEmpty() } ?: JSONObject.NULL)
            .put("fastMode", fast)
        return rpc.invoke("maker:set-model", JSONArray().put(task.id).put(choice.model)
            .put(JSONObject.NULL).put(JSONObject.NULL).put(selection))
    }

    private fun verifyReceipt(result: Any?, id: String, choice: ModelOption, keepImplicit: Boolean) {
        if (result == false) throw ModelIssue("设置未生效，请刷新后重试")
        if (result !is JSONObject) return
        if (result.has("contextWindowConfirmationRequired") || result.has("contextTokensForConfirmation"))
            throw ModelIssue("需要在电脑端确认上下文窗口调整")
        if (result.optBoolean("superseded") || result.optBoolean("sameEngineSuperseded") ||
            result.optBoolean("ignored") || !result.optBoolean("ok", true) ||
            result.string("sessionId")?.let { it != id } == true ||
            result.string("agentKind")?.let { it != choice.agent } == true ||
            result.string("targetAgentKind")?.let { it != choice.agent } == true ||
            result.string("model")?.let { it != choice.model } == true ||
            result.has("providerId") && !(keepImplicit && result.isNull("providerId")) &&
                result.string("providerId") != choice.providerId)
            throw ModelIssue("设置未生效，请刷新后重试")
    }
}

private val builtinAgents = listOf("claude-code", "codex", "pi")
private val nonChatGroups = setOf("image", "video", "audio", "tts", "stt", "realtime", "embedding",
    "decision", "rerank", "compression", "other")

private fun JSONObject.selectableChatModel(provider: JSONObject): Boolean {
    val id = string("id") ?: return false
    if (optBoolean("disabled") || string("status") == "retired" ||
        string("availability") == "requires_payment") return false
    when (string("mode")) {
        "chat", "responses" -> return true
        "image_generation" -> return opt("supportsChatOutput") == true
        null -> Unit
        else -> return false
    }
    val group = string("group")
    if (group in nonChatGroups) return false
    // Older catalogs can lack a mode. Treat known non-chat endpoints conservatively,
    // while leaving custom provider groups free to define their own chat aliases.
    val key = id.lowercase()
    val name = key.substringAfterLast('/')
    if (name.startsWith("claude-")) return true
    if (name.startsWith("embed-") || name == "bge-m3" || "embedding" in key || key.startsWith("voyage/")) return false
    if (provider.string("source") == "user" && group != null && group !in chatGroups) return true
    return key != "ai-gateway-doc" && !nonChatNames.containsMatchIn(key) &&
        !nonChatPrefixes.containsMatchIn(name) && !legacyCompletion.matches(name)
}

private val chatGroups = setOf("anthropic", "gpt", "gpt-budget", "grok", "google", "china", "ungrouped")
private val nonChatNames = Regex("image|rerank|moderation|speech|tts|transcribe|whisper|asr|gemini-omni|" +
    "seedance|happyhorse|-[tir]2v|^elevenlabs/(scribe|eleven)")
private val nonChatPrefixes = Regex("^(dall-e|sora|veo-|gpt-(4o-)?realtime|gemini-[a-z0-9.-]*-(live|native-audio)(-|$))")
private val legacyCompletion = Regex("((babbage|davinci)-002|gpt-3[.]5-turbo-instruct|text-davinci-[0-9]{3}|" +
    "text-(curie|babbage|ada)-001|code-davinci-002)")
