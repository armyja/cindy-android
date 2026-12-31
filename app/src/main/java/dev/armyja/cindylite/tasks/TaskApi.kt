package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** One transport per selected computer. Implementations unwrap remote errors before returning. */
fun interface TaskRpc {
    suspend fun invoke(channel: String, args: JSONArray): Any?
}

private fun args(vararg values: Any) = JSONArray().apply { values.forEach { put(it) } }
private fun uuid() = UUID.randomUUID().toString()

class TaskApi(private val rpc: TaskRpc) {
    companion object {
        // Do not request session-list-messages-v1. Only the open task needs message bodies.
        val capabilities = listOf(
            "maker-event-batch-v1", "session-text-snapshot-v1", "compact-message-history-v1",
            "tool-result-event-text-optional-v1", "tool-use-event-input-optional-v1"
        )
        private const val PAGE_SIZE = 48
    }

    suspend fun subscribe(sessionId: String? = null) {
        val request = topics(sessionId)
            .put("controllerName", "Cindy Lite")
            .put("capabilities", JSONArray(capabilities))
        val result = rpc.invoke("device-link:subscribe", args(request))
        if (result is JSONObject && !result.optBoolean("ok", true)) {
            throw IOException("电脑拒绝了实时更新请求")
        }
    }

    suspend fun unsubscribe(sessionId: String? = null) {
        rpc.invoke("device-link:unsubscribe", args(topics(sessionId)))
    }

    private fun topics(id: String?) =
        JSONObject().put("topics", args(if (id == null) "sessions" else "session:" + id))

    suspend fun list(): List<Task> = withContext(Dispatchers.Default) {
        val options = JSONObject().put("taskPage", true).put("fresh", true).put("includePinned", true)
        val result = rpc.invoke("local-db:sessions:list", args(80, "active", options))
        val rows = result as? JSONArray ?: (result as? JSONObject)?.optJSONArray("sessions")
            ?: throw IOException("无法读取电脑返回的任务列表")
        rows.objects()
            .filter { (it.string("status") ?: "active") == "active" && it.isTaskSource() }
            .filter { it.string("orcaRole") != "worker" && it.string("id") != null }
            .map { it.task() }
            .distinctBy { it.id }
            .toList()
    }

    // Home conversations are accessed through the roster. Only these bot roles denote tasks.
    private fun JSONObject.isTaskSource(): Boolean {
        if (string("source") != "bot") return true
        val companion = optJSONObject("companion") ?: return false
        if (companion.string("id") == null) return false
        return when (companion.string("role")) {
            "routine", "channel", "group" -> true
            else -> false
        }
    }

    suspend fun projects(): List<String> {
        val rows = rpc.invoke("local-db:recent-workdirs:list", JSONArray()) as? JSONArray
            ?: throw IOException("无法读取电脑上的最近项目")
        return rows.objects().filter { it.optBoolean("exists", true) }
            .mapNotNull { it.string("path") }.distinct().toList()
    }

    private suspend fun session(id: String): JSONObject {
        val row = rpc.invoke("local-db:sessions:get", args(id)) as? JSONObject
        if (row == null || row.string("id") != id) throw IOException("电脑上找不到该任务")
        return row
    }

    suspend fun get(sessionId: String) = session(sessionId).task()

    data class HistoryPage(val messages: List<Message>, val hasOlder: Boolean)

    /** The database cursor is the row ID, not the client-provided message ID. */
    suspend fun history(sessionId: String, before: String? = null): HistoryPage =
        withContext(Dispatchers.Default) {
            var cursor = before
            var limit = PAGE_SIZE
            var pages = 0
            while (pages < 4) {
                val opts = JSONObject().put("limit", limit).put("before", cursor)
                val rows = try {
                    rpc.invoke("local-db:messages:list", args(sessionId, opts)) as? JSONArray
                        ?: throw IOException("无法读取电脑返回的对话")
                } catch (e: LinkError) {
                    if (limit <= 1 || e.code != "PAYLOAD_TOO_LARGE") throw e
                    limit /= 2
                    continue
                }
                // Host sends newest first, including internal rows. Preserve insertion order
                // for equally-timed messages by reversing rather than sorting by timestamp.
                val page = rows.objects().filter {
                    it.string("sessionId") == sessionId && it.string("id") != null
                }.toList()
                if (page.any { it.string("id") == cursor }) return@withContext HistoryPage(emptyList(), false)
                val visible = page.asReversed().mapNotNull { it.message() }.distinctBy { it.id }
                val trimmed = page.firstOrNull()?.optJSONObject("agentMeta")
                    ?.optBoolean("remoteRowsTrimmed") == true
                val more = trimmed || rows.length() >= limit
                if (visible.isNotEmpty() || !more) return@withContext HistoryPage(visible, more)
                cursor = page.lastOrNull()?.string("id") ?: break
                pages++
            }
            HistoryPage(emptyList(), false)
        }

    /** The desktop owns the session model, permission mode and resume key. Re-read them at
     * send time so switching an engine on another device does not revert it here. */
    suspend fun send(
        sessionId: String,
        text: String,
        clientId: String = uuid(),
        attachments: List<TaskAttachment> = emptyList()
    ) {
        val files = attachments.toList()
        require((text.isNotBlank() || files.isNotEmpty()) && clientId.isNotBlank()) { "消息不能为空" }
        validateAttachments(files)
        val row = session(sessionId)
        if (row.string("status")?.let { it != "active" } == true) {
            throw IOException("此任务已归档或删除，无法发送消息")
        }
        val now = System.currentTimeMillis()
        val item = input(row, text.trim(), clientId, now)
        val opts = JSONObject().put("sendAtMs", now)
        if (row.has("clearedAt")) {
            if (row.isNull("clearedAt")) opts.put("expectedClearBoundaryMs", JSONObject.NULL)
            else row.millis("clearedAt")?.let { opts.put("expectedClearBoundaryMs", it) }
        }
        suspend fun enqueue() = rpc.invoke("maker:input:enqueue", args(sessionId, item, opts))
        val result = if (files.isEmpty()) enqueue() else rpc.enqueueAttachments(files, item) { enqueue() }
        val receipt = result as? JSONObject ?: throw IOException("未收到发送回执，请刷新任务查看")
        if (receipt.string("sessionId")?.let { it != sessionId } == true ||
            !receipt.optBoolean("accepted", true)
        ) throw IOException("电脑未确认接收消息，请刷新任务查看")
    }

    suspend fun stop(sessionId: String) {
        val opts = JSONObject().put("stopRequestId", uuid().take(8))
            .put("keepQueue", true).put("pauseQueue", true)
        rpc.invoke("maker:input:stop", args(sessionId, opts))
    }

    /** One request creates the task and enqueues its initial input. Never retry a write
     * automatically after disconnection, since the desktop might have accepted it. */
    suspend fun create(
        text: String,
        workingDir: String? = null,
        template: Task? = null,
        agent: String = "codex"
    ): Task {
        val prompt = text.trim()
        require(prompt.isNotEmpty()) { "请输入任务内容" }
        val kind = engine(template?.agent ?: agent)
        val profile = if (template == null) {
            rpc.invoke("maker:get-new-maker-defaults", args(kind)) as? JSONObject
        } else {
            JSONObject().put("model", template.model).put("effort", template.effort)
                .put("providerId", template.providerId)
        }
        val model = profile?.string("model")
            ?: throw IOException("请先在电脑上的 Cindy 中为该引擎选择模型")
        val sessionId = uuid()
        val now = System.currentTimeMillis()
        val folder = workingDir?.trim()?.takeIf { it.isNotEmpty() }
        val request = JSONObject()
            .put("id", sessionId)
            .put("agentKind", kind)
            .put("model", model)
            .put("providerId", profile.string("providerId"))
            .put("effort", profile.string("effort"))
            .put("permissionMode", "auto")
            .put("fastMode", false)
            .put("workingDir", folder)
            .put("workspaceKind", if (folder == null) "dialogue" else "project")
        request.put("firstMessage", input(request, prompt, uuid(), now))
        request.put("enqueueOpts", JSONObject().put("sendAtMs", now))
        val result = rpc.invoke("maker:session:create-and-enqueue", args(request)) as? JSONObject
        if (result?.string("sessionId") != sessionId || result.string("status") != "accepted") {
            throw IOException("电脑未确认创建任务，请刷新任务列表查看")
        }
        val created = result.optJSONObject("session")?.takeIf { it.string("id") == sessionId }
        return (created ?: request).task().copy(
            title = created?.string("title") ?: prompt.take(48),
            updatedAt = created?.millis("updatedAt") ?: now,
            preview = prompt.take(300),
            running = true
        )
    }

    private fun engine(kind: String?): String = when (kind) {
        "cc", "claude-code" -> "claude-code"
        "codex", "pi" -> kind
        else -> throw IOException("此引擎暂不支持，请在官方客户端操作")
    }

    private fun input(row: JSONObject, text: String, clientId: String, now: Long): JSONObject {
        val dir = row.string("workingDir").orEmpty()
        val model = row.string("model") ?: throw IOException("该任务尚未设置模型")
        val effort = row.string("effort").orEmpty()
        val permission = row.string("permissionMode") ?: "ask"
        val speed = if (row.optBoolean("fastMode") && row.string("fastModeTier") == "ultrafast" ||
            row.string("fastMode") == "ultrafast"
        ) "ultrafast" else row.optBoolean("fastMode")
        val createOpts = JSONObject()
            .put("agentKind", engine(row.string("agentKind")))
            .put("workingDir", dir).put("projectDir", row.string("projectDir"))
            .put("model", model).put("providerId", row.string("providerId"))
            .put("permissionMode", permission).put("effort", effort).put("fastMode", speed)
            .put("resumeSessionId", row.string("sdkSessionId"))
            .put("remoteHostId", row.string("remoteHostId"))
        val persisted = JSONObject().put("text", text).put("images", JSONArray()).put("files", JSONArray())
        val chat = JSONObject().put("clientId", clientId).put("role", "user")
            .put("content", text).put("isStreaming", false)
            .put("createdAt", Instant.ofEpochMilli(now).toString())
        return JSONObject()
            .put("clientId", clientId).put("text", text).put("uiLanguage", "zh-CN")
            .put("persistedContent", persisted.toString()).put("chatMessage", chat)
            .put("workingDir", dir).put("model", model).put("effort", effort)
            .put("permissionMode", permission).put("createOpts", createOpts)
    }
}
