package dev.armyja.cindylite.tasks

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class ModelOption(
    val model: String,
    val label: String,
    val efforts: List<String>,
    val defaultEffort: String
)

/** Only the current computer, engine and model provider are in scope. */
class ModelOptions(private val rpc: TaskRpc) {
    private class Entry(val option: ModelOption, val details: JSONObject, val provider: String)
    private class Catalog(val entries: List<Entry>, val capabilities: JSONObject)

    private suspend fun session(id: String): JSONObject {
        val row = rpc.invoke("local-db:sessions:get", JSONArray().put(id)) as? JSONObject
        if (row == null || row.string("id") != id) throw IOException("找不到当前任务")
        return row
    }

    private fun verify(row: JSONObject, expected: Task) {
        val task = row.task()
        if (task.agent != expected.agent || task.providerId != expected.providerId ||
            task.model != expected.model || task.effort != expected.effort) {
            throw IOException("电脑上的模型设置已变化，请刷新后重试")
        }
        if (task.running) throw IOException("请等当前任务执行结束后再切换")
        if (task.agent !in setOf("codex", "claude-code", "pi") ||
            row.optString("status", "active") != "active" || row.string("source") == "bot" ||
            row.string("agentDeviceId") != null || row.string("remoteHostId") != null ||
            !row.isNull("modelGroupBinding") || !row.isNull("agentSwitchIntent") ||
            !row.isNull("pluginEngineSwitchIntent")) {
            throw IOException("此任务的模型由其他设备、引擎或模型组管理，请在电脑上调整")
        }
    }

    suspend fun list(task: Task): List<ModelOption> {
        verify(session(task.id), task)
        return catalog(task).entries.map { it.option }
    }

    private suspend fun catalog(task: Task): Catalog = withContext(Dispatchers.Default) {
        val capabilities = async {
            rpc.invoke("maker:get-capabilities", JSONArray().put(task.agent)) as? JSONObject
                ?: throw IOException("无法读取引擎支持的模型设置")
        }
        val retained = JSONObject().put("agent", task.agent)
            .put("providerId", task.providerId ?: JSONObject.NULL).put("modelId", task.model)
        val request = JSONObject().put("retainedModel", retained)
            .put("capabilities", JSONArray().put("provider-logo-kinds-v2").put("provider-picker-v1"))
        val data = rpc.invoke("maker:provider:list", JSONArray().put(request)) as? JSONObject
            ?: throw IOException("电脑未返回模型服务商列表")
        val caps = capabilities.await()
        if (listOf(data, caps).any { it.optJSONObject("providerContinuity")?.optBoolean("stale") == true })
            throw IOException("电脑上的模型列表已过期，请稍后重试")
        val providers = data.optJSONArray("providers")?.objects()?.filter { p ->
            p.optBoolean("connected") && !p.optBoolean("suspended") && !p.optBoolean("removed") &&
                p.optJSONObject("routing")?.optJSONObject(task.agent)?.optBoolean("disabled") == false &&
                p.string("id") != null
        }?.toList().orEmpty()
        fun models(p: JSONObject) = p.optJSONObject("models")?.optJSONArray(task.agent)?.objects()
            ?: emptySequence()

        // With no stored provider, preserve the native host's default route for
        // both the old and new model. A model name alone is not a provider ID.
        fun source(model: String): String? {
            task.providerId?.let { return it }
            val ids = providers.filter { models(it).any { m -> m.string("id") == model } }.map { it.getString("id") }
            return when {
                task.agent == "codex" && "openai" in ids -> "openai"
                "xd" in ids -> "xd"
                else -> ids.firstOrNull()
            }
        }
        val providerId = source(task.model) ?: throw IOException("无法确定当前模型的服务商")
        val provider = providers.singleOrNull { it.string("id") == providerId }
            ?: throw IOException("当前模型服务商不可用，请检查电脑端连接")
        val visibility = data.optJSONObject("modelVisibilityOverrides")
        val entries = models(provider).mapNotNull { detail ->
            val id = detail.string("id") ?: return@mapNotNull null
            val visible = visibility?.opt("${task.agent}:$providerId:$id") as? Boolean
                ?: detail.optBoolean("defaultEnabled", true)
            if (source(id) != providerId || detail.optBoolean("disabled") ||
                detail.string("status") == "retired" || detail.string("availability") == "requires_payment" ||
                detail.string("mode")?.let { it != "chat" && it != "responses" } == true ||
                id != task.model && (!visible || provider.optBoolean("hidden"))) return@mapNotNull null
            val levels = detail.optJSONArray("efforts")
            val efforts = if (levels == null) emptyList() else (0 until levels.length())
                .mapNotNull { levels.opt(it) as? String }.filter(String::isNotBlank).distinct()
            val preferred = detail.string("defaultEffort")?.takeIf { it in efforts }
                ?: efforts.firstOrNull().orEmpty()
            val label = detail.string("name") ?: detail.string("displayName") ?: id
            Entry(ModelOption(id, label, efforts, preferred), detail, providerId)
        }.distinctBy { it.option.model }.toList()
        if (entries.isEmpty()) throw IOException("电脑端没有可用的同服务商模型")
        Catalog(entries, caps)
    }

    suspend fun select(task: Task, choice: ModelOption, effort: String): Task {
        val catalog = catalog(task)
        val selected = catalog.entries.singleOrNull { it.option.model == choice.model }
            ?: throw IOException("此模型已不可用，请重新选择")
        val levels = selected.option.efforts
        if (effort !in levels && !(effort.isEmpty() && levels.isEmpty()))
            throw IOException("此模型不支持所选推理强度")
        // Re-read after potentially slow catalog requests and before the sole write.
        val row = session(task.id)
        verify(row, task)
        val args = JSONArray().put(task.id)
        val result = if (task.model == choice.model) {
            if (effort.isEmpty() || effort == task.effort) return row.task()
            rpc.invoke("maker:set-effort", args.put(effort).put(JSONObject().put("taskChoice", true)))
        } else {
            val caps = catalog.capabilities
            if (!caps.optBoolean("supportsModelWindowSwitchGuard"))
                throw IOException("请更新电脑端 Cindy 以支持安全切换模型")
            val speed: Any = when {
                !caps.optBoolean("hasFastMode") || !selected.details.optBoolean("supportsFastMode") -> false
                row.string("fastMode") == "ultrafast" ||
                    row.optBoolean("fastMode") && row.string("fastModeTier") == "ultrafast" ->
                    if (selected.details.optBoolean("supportsUltrafastMode")) "ultrafast" else false
                else -> row.optBoolean("fastMode")
            }
            val level = effort.takeIf(String::isNotEmpty) ?: JSONObject.NULL
            if (caps.optBoolean("supportsRemoteModelWindowRebuild") && caps.optBoolean("supportsSessionAgentSwitch")) {
                // The current host uses the same guarded route for same-engine window changes.
                rpc.invoke("maker:switch-session-agent", args.put(task.agent).put(choice.model)
                    .put(task.providerId ?: JSONObject.NULL).put(level).put(speed))
            } else {
                val selection = JSONObject().put("effort", level).put("fastMode", speed)
                rpc.invoke("maker:set-model", args.put(choice.model).put(task.providerId ?: JSONObject.NULL)
                    .put(JSONObject.NULL).put(selection))
            }
        }
        if (result is JSONObject) {
            if (result.has("contextWindowConfirmationRequired") || result.has("contextTokensForConfirmation"))
                throw IOException("需要在电脑端确认上下文窗口调整")
            if (result.optBoolean("deferred")) throw IOException("电脑已安排稍后切换，请在本轮结束后刷新")
            if (result.optBoolean("superseded") || result.optBoolean("sameEngineSuperseded") ||
                !result.optBoolean("ok", true)) throw IOException("设置未生效，请刷新后重试")
        }
        val saved = session(task.id)
        val updated = saved.task()
        if (updated.agent != task.agent || updated.model != choice.model ||
            (updated.providerId != task.providerId && !(task.providerId == null && updated.providerId == selected.provider)) ||
            (effort.isNotEmpty() && updated.effort != effort) ||
            saved.string("permissionMode") != row.string("permissionMode")) {
            throw IOException("未能确认模型设置，请刷新任务查看电脑端结果")
        }
        return updated
    }
}
