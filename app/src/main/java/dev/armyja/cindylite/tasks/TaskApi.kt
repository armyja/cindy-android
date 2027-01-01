package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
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
    private var deviceId: String? = null

    constructor(rpc: TaskRpc, deviceId: String?) : this(rpc) {
        this.deviceId = deviceId
    }

    companion object {
        // Do not request session-list-messages-v1. Only the open task needs message bodies.
        val capabilities = listOf(
            "maker-event-batch-v1", "session-text-snapshot-v1", "compact-message-history-v1",
            "tool-result-event-text-optional-v1", "tool-use-event-input-optional-v1",
            "orca-worker-activity-v1"
        )
        private const val PAGE_SIZE = 48
        private const val OLDER_PAGE_SIZE = 20
    }

    internal data class TaskPage(val tasks: List<Task>, val workers: OrcaWorkerSnapshot)

    suspend fun subscribe(sessionId: String? = null) {
        val request = topics(sessionId)
            .put("controllerName", "Cindy Lite")
            .put("capabilities", JSONArray(capabilities))
        val result = rpc.invoke("device-link:subscribe", args(request))
        if (result is JSONObject && !result.optBoolean("ok", true)) {
            throw IOException(tr(R.string.task_updates_rejected))
        }
    }

    suspend fun unsubscribe(sessionId: String? = null) {
        rpc.invoke("device-link:unsubscribe", args(topics(sessionId)))
    }

    private fun topics(id: String?) =
        JSONObject().put("topics", args(if (id == null) "sessions" else "session:" + id))

    suspend fun list(): List<Task> = page("active").tasks
    internal suspend fun archived(): List<Task> = page("archived").tasks

    internal suspend fun page(status: String = "active"): TaskPage = withContext(Dispatchers.Default) {
        val options = JSONObject().put("taskPage", true).put("fresh", true).put("includePinned", true)
        val result = rpc.invoke("local-db:sessions:list", args(80, status, options))
        val raw = result as? JSONArray ?: (result as? JSONObject)?.optJSONArray("sessions")
            ?: throw IOException(tr(R.string.task_list_unreadable))
        val rows = raw.objects().toList()
        val workers = indexOrcaWorkers(rows, deviceId)
        val tasks = rows
            .filter { it.isTaskSource(status) }
            .map { it.task() }
            .distinctBy { it.id }
        TaskPage(workers.applyTo(tasks), workers)
    }

    suspend fun projects(): List<String> {
        val rows = rpc.invoke("local-db:recent-workdirs:list", JSONArray()) as? JSONArray
            ?: throw IOException(tr(R.string.task_recent_projects_unreadable))
        return rows.objects().filter { it.optBoolean("exists", true) }
            .mapNotNull { it.string("path") }.distinct().toList()
    }

    private suspend fun session(id: String): JSONObject {
        val row = rpc.invoke("local-db:sessions:get", args(id)) as? JSONObject
        if (row == null || row.string("id") != id) throw IOException(tr(R.string.task_not_found))
        return row
    }

    suspend fun get(sessionId: String) = session(sessionId).task()

    /** A hit beyond the board page must still be a visible task when opened. */
    internal suspend fun searchTask(id: String, archived: Boolean): Task {
        val row = session(id)
        val status = if (archived) "archived" else "active"
        if (!row.isSearchTask(status)) throw IOException(tr(R.string.task_not_found))
        return row.task()
    }

    /** Unlike taskPage, a direct lookup can return private conversations and auxiliary sessions. */
    internal suspend fun visibleTask(sessionId: String): Task? {
        val row = session(sessionId)
        if (!row.isTaskSource()) return null
        if (row.string("source") == null || row.string("status") == null)
            throw IOException(tr(R.string.task_visibility_unknown))
        return row.task()
    }

    data class HistoryPage(val messages: List<Message>, val before: String?) {
        val hasOlder get() = before != null
    }

    /** The database cursor is the row ID, not the client-provided message ID. */
    suspend fun history(sessionId: String, before: String? = null): HistoryPage =
        withContext(Dispatchers.Default) {
            var cursor = before
            // The newest page is also the reconnect overlap window. Limit older, speculative
            // reads separately so a long tool payload has fewer round-trips before it fits.
            var limit = if (before == null) PAGE_SIZE else OLDER_PAGE_SIZE
            val seen = mutableSetOf<String>()
            before?.let(seen::add)
            while (seen.size < 5) {
                val opts = JSONObject().put("limit", limit).put("before", cursor)
                val rows = try {
                    rpc.invoke("local-db:messages:list", args(sessionId, opts)) as? JSONArray
                        ?: throw IOException(tr(R.string.task_conversation_unreadable))
                } catch (e: LinkError) {
                    if (limit <= 1 || e.code != "PAYLOAD_TOO_LARGE") throw e
                    limit = if (before != null && limit <= 5) 1 else limit / 2
                    continue
                }
                // Host sends newest first, including internal rows. Preserve insertion order
                // for equally-timed messages by reversing rather than sorting by timestamp.
                val page = rows.objects().filter {
                    it.string("sessionId") == sessionId && it.string("id") != null
                }.toList()
                if (page.any { it.string("id") in seen }) return@withContext HistoryPage(emptyList(), null)
                val visible = rpc.restoreDeliveries(sessionId, page, visibleMessages(page.asReversed()), cursor != null)
                val trimmed = page.firstOrNull()?.optJSONObject("agentMeta")
                    ?.optBoolean("remoteRowsTrimmed") == true
                val more = trimmed || rows.length() >= limit
                // Cursor through raw database rows, including invisible tool results and metadata.
                val next = page.lastOrNull()?.string("id")?.takeIf { more }
                if (visible.isNotEmpty() || next == null) return@withContext HistoryPage(visible, next)
                cursor = next
                seen.add(next)
            }
            // Yield between batches of hidden pages without declaring the conversation exhausted.
            HistoryPage(emptyList(), cursor)
        }

    suspend fun toolDetails(sessionId: String, call: ToolCall): ToolCall =
        rpc.readToolDetails(sessionId, call)

    private val revisions = MessageRevisions(rpc)

    internal suspend fun forkMessage(task: Task, message: Message): Task =
        revisions.fork(task, message) { checkRevisionSource(task, editing = false) }

    internal suspend fun rewindMessage(task: Task, message: Message): Task =
        revisions.rewind(task, message) { checkRevisionSource(task, editing = true) }

    private suspend fun checkRevisionSource(task: Task, editing: Boolean) {
        val row = session(task.id)
        if (!row.isTaskSource() || row.string("status") != "active" || row.string("source") == null ||
            row.string("remoteHostId") != null || row.string("agentDeviceId") != null) {
            throw MessageActionIssue(R.string.selection_task_changed)
        }
        val current = row.task()
        if (current.clearedAt != task.clearedAt || current.agent != task.agent ||
            current.providerId != task.providerId || current.model != task.model) {
            throw MessageActionIssue(R.string.selection_task_changed)
        }
        if (editing) {
            if (current.running || current.needsInput) throw MessageActionIssue(R.string.selection_task_busy)
            if (current.model.isBlank()) throw MessageActionIssue(R.string.selection_task_changed)
            followUpKind(row)
        }
    }

    /** The desktop owns the session model, permission mode and resume key. Re-read them at
     * send time so switching an engine on another device does not revert it here. */
    suspend fun send(
        sessionId: String,
        text: String,
        clientId: String = uuid(),
        attachments: List<TaskAttachment> = emptyList(),
        plugin: ComposerPlugin? = null,
        references: List<BuddyReference> = emptyList(),
        onQueue: ((QueueSnapshot) -> Unit)? = null
    ) {
        val files = attachments.toList()
        require((text.isNotBlank() || files.isNotEmpty()) && clientId.isNotBlank()) { tr(R.string.task_empty_message) }
        validateAttachments(files)
        val prompt = rpc.buddyPrompt(text, references)
        val row = session(sessionId)
        if (row.string("status")?.let { it != "active" } == true) {
            throw IOException(tr(R.string.task_archived_or_deleted))
        }
        val now = System.currentTimeMillis()
        val item = input(row, prompt.text, clientId, now, followUpKind(row), prompt.references)
        if (plugin != null) item.put("text", rpc.pluginPrompt(prompt.text, row.task().workingDir, plugin))
        val opts = JSONObject().put("sendAtMs", now)
        if (row.has("clearedAt")) {
            if (row.isNull("clearedAt")) opts.put("expectedClearBoundaryMs", JSONObject.NULL)
            else row.millis("clearedAt")?.let { opts.put("expectedClearBoundaryMs", it) }
        }
        suspend fun enqueue() = rpc.invoke("maker:input:enqueue", args(sessionId, item, opts))
        val result = if (files.isEmpty()) enqueue() else rpc.enqueueAttachments(files, item) { enqueue() }
        val receipt = result as? JSONObject ?: throw IOException(tr(R.string.task_send_no_receipt))
        if (receipt.string("sessionId")?.let { it != sessionId } == true ||
            !receipt.optBoolean("accepted", true)
        ) throw IOException(tr(R.string.task_send_unconfirmed))
        // Some hosts acknowledge the send without a projection. A missing projection
        // must never turn a successful send into a retry.
        if (onQueue != null && receipt.has("pendingQueue")) {
            val snapshot = withContext(Dispatchers.Default) {
                runCatching { TaskQueue.parse(sessionId, receipt) }.getOrNull()
            }
            if (snapshot != null) onQueue(snapshot)
        }
    }

    /**
     * The only user-input path allowed to target a verified Worker session. Ordinary [send]
     * keeps rejecting Worker/ACP task sources. The caller must have re-read the member table and
     * target session first; this method re-checks the row against that verification and never
     * retries a write.
     */
    internal suspend fun sendWorker(
        expected: VerifiedWorker,
        sessionId: String,
        text: String,
        leadSessionId: String,
        leadDeviceId: String,
        clientId: String = uuid(),
        upload: WorkerUpload? = null,
        references: JSONArray? = null,
        onQueue: ((QueueSnapshot) -> Unit)? = null
    ) {
        val trimmed = text.trim()
        require((trimmed.isNotEmpty() || upload != null) && clientId.isNotBlank()) { tr(R.string.task_empty_message) }
        if (sessionId.isBlank() || leadSessionId.isBlank() || leadDeviceId.isBlank() ||
            expected.member.id.isBlank() || expected.member.sessionId.isBlank() || expected.task.id != sessionId
        ) throw IOException(tr(R.string.worker_changed))
        val target = expected.member.target
        val targetSession = when (target) {
            is WorkerTarget.Local -> target.sessionId
            is WorkerTarget.Remote -> target.remoteSessionId
            is WorkerTarget.Unavailable -> throw WorkerIssue(target.reason)
        }
        if (targetSession != sessionId) throw IOException(tr(R.string.worker_changed))
        val row = session(sessionId)
        if (row.string("id") != sessionId || row.string("status") != "active") throw IOException(tr(R.string.worker_changed))
        val role = row.string("orcaRole")
        val rowLead = row.string("orcaLeadSessionId")
        if (role == "lead" || (role != null && role != "worker")) throw IOException(tr(R.string.worker_changed))
        if (rowLead != null && rowLead != leadSessionId) throw IOException(tr(R.string.worker_changed))
        when (target) {
            is WorkerTarget.Local -> {
                // A mislabelled remote/SSH row must never receive a local Worker message.
                if (row.string("remoteHostId") != null || !row.isNull("orcaRemoteLead") || role == null && rowLead != null)
                    throw IOException(tr(R.string.worker_changed))
                val hosts = listOfNotNull(row.string("deviceLinkDeviceId"), row.string("canonicalDeviceId"))
                if (hosts.isNotEmpty() && leadDeviceId !in hosts) throw IOException(tr(R.string.worker_wrong_host))
            }
            is WorkerTarget.Remote -> {
                if (expected.member.deviceId != target.deviceId) throw IOException(tr(R.string.worker_changed))
                val remoteLead = row.optJSONObject("orcaRemoteLead") ?: throw IOException(tr(R.string.worker_changed))
                if (!remoteLead.isNull("releasedAt")) throw IOException(tr(R.string.worker_changed))
                if (remoteLead.string("leadSessionId") != leadSessionId ||
                    remoteLead.string("leadDeviceId") != leadDeviceId
                ) throw IOException(tr(R.string.worker_wrong_host))
            }
            is WorkerTarget.Unavailable -> throw WorkerIssue(target.reason)
        }
        val kind = row.string("agentKind")
        if (kind == "acp" && !isPluginProvider(row.string("providerId"))) {
            throw IOException(tr(R.string.task_plugin_engine_unknown))
        }
        // Use the same mobile user-input protocol as an opened session. For ACP the desktop
        // resolves the plugin engine from this session row; the explicit acp enqueue type is
        // reserved for companion/Worker dispatch and other controlled callers.
        val queueKind = when (kind) {
            "cc", "claude-code" -> "claude-code"
            "codex" -> "codex"
            "pi" -> "pi"
            "acp" -> "claude-code"
            else -> throw IOException(tr(R.string.task_engine_unsupported))
        }
        val now = System.currentTimeMillis()
        val item = input(row, trimmed, clientId, now, queueKind, references)
        val opts = JSONObject().put("sendAtMs", now)
        if (row.has("clearedAt")) {
            if (row.isNull("clearedAt")) opts.put("expectedClearBoundaryMs", JSONObject.NULL)
            else row.millis("clearedAt")?.let { opts.put("expectedClearBoundaryMs", it) }
        }
        suspend fun enqueue() = rpc.invoke("maker:input:enqueue", args(sessionId, item, opts))
        val result = if (upload == null) enqueue() else upload.enqueue(item, ::enqueue)
        val receipt = result as? JSONObject ?: throw IOException(tr(R.string.task_send_no_receipt))
        if (receipt.string("sessionId")?.let { it != sessionId } == true || !receipt.optBoolean("accepted", true)) {
            throw IOException(tr(R.string.task_send_unconfirmed))
        }
        if (onQueue != null && receipt.has("pendingQueue")) {
            val snapshot = withContext(Dispatchers.Default) {
                runCatching { TaskQueue.parse(sessionId, receipt) }.getOrNull()
            }
            if (snapshot != null) onQueue(snapshot)
        }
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
        require(prompt.isNotEmpty()) { tr(R.string.task_prompt_required) }
        val kind = engine(template?.agent ?: agent)
        val profile = if (template == null) {
            rpc.invoke("maker:get-new-maker-defaults", args(kind)) as? JSONObject
        } else {
            JSONObject().put("model", template.model).put("effort", template.effort)
                .put("providerId", template.providerId)
        }
        val model = profile?.string("model")
            ?: throw IOException(tr(R.string.task_choose_model_first))
        return submitCreation(prompt, workingDir, kind, model, profile.string("providerId"),
            profile.string("effort"), "auto")
    }

    internal suspend fun create(
        text: String, workingDir: String?, option: NewTaskOption, effort: String, permission: String,
        references: List<BuddyReference> = emptyList()
    ): Task {
        val prompt = text.trim()
        require(prompt.isNotEmpty()) { tr(R.string.task_prompt_required) }
        val prepared = rpc.buddyPrompt(text, references)
        val route = option.model
        validateNewTaskOption(rpc, option, effort, permission)
        return submitCreation(prepared.text, workingDir, route.agent, route.model, route.providerId,
            effort.takeIf { it.isNotEmpty() || route.agent == "acp" }, permission, prepared.references)
    }

    private suspend fun submitCreation(
        prompt: String, workingDir: String?, kind: String, model: String, provider: String?,
        effort: String?, permission: String, references: JSONArray? = null
    ): Task {
        val sessionId = uuid()
        val now = System.currentTimeMillis()
        val folder = workingDir?.trim()?.takeIf { it.isNotEmpty() }
        val request = JSONObject()
            .put("id", sessionId)
            .put("agentKind", kind)
            .put("model", model)
            .put("providerId", provider)
            .put("effort", effort)
            .put("permissionMode", permission)
            .put("fastMode", false)
            .put("workingDir", folder)
            .put("workspaceKind", if (folder == null) "dialogue" else "project")
        val queueKind = if (kind == "acp") "claude-code" else engine(kind)
        request.put("firstMessage", input(request, prompt, uuid(), now, queueKind, references))
        request.put("enqueueOpts", JSONObject().put("sendAtMs", now))
        val result = rpc.invoke("maker:session:create-and-enqueue", args(request)) as? JSONObject
        if (result?.string("sessionId") != sessionId || result.string("status") != "accepted") {
            throw IOException(tr(R.string.task_creation_unconfirmed))
        }
        val created = result.optJSONObject("session")?.takeIf { it.string("id") == sessionId }
        return (created ?: request).task().copy(
            title = created?.string("title") ?: prompt.take(48),
            updatedAt = created?.millis("updatedAt") ?: now,
            preview = prompt.take(300),
            running = true,
            startedAt = created?.millis("activeTurnStartedAt") ?: now
        )
    }

    private fun engine(kind: String?): String = when (kind) {
        "cc", "claude-code" -> "claude-code"
        "codex", "pi" -> kind
        else -> throw IOException(tr(R.string.task_engine_unsupported))
    }

    private fun followUpKind(row: JSONObject): String {
        val kind = row.string("agentKind")
        if (kind != "acp") return engine(kind)
        if (!row.isTaskSource() || row.string("orcaRole") == "worker" || !row.isNull("orcaRemoteLead")) {
            throw IOException(tr(R.string.task_worker_message_source))
        }
        val movesToPeer = listOf("agentSwitchIntent", "pluginEngineSwitchIntent").any { key ->
            val intent = row.optJSONObject(key) ?: return@any false
            intent.string("agentDeviceId") != null || intent.string("targetAgentDeviceId") != null
        }
        if (row.string("agentDeviceId") != null || row.string("remoteHostId") != null || movesToPeer) {
            throw IOException(tr(R.string.task_plugin_host_mismatch))
        }
        if (!isPluginProvider(row.string("providerId"))) {
            throw IOException(tr(R.string.task_plugin_engine_unknown))
        }
        // Follow the mobile user-input protocol. The desktop resolves the actual ACP
        // engine from this session's database row. The explicit ACP enqueue type is
        // reserved for companion and Worker messages.
        return "claude-code"
    }

    private fun isPluginProvider(provider: String?): Boolean {
        if (provider == null || !provider.startsWith("acp-plugin:") ||
            provider.any { it.isWhitespace() || it.isISOControl() }) return false
        val route = provider.removePrefix("acp-plugin:")
        val key = route.substringBefore('@')
        val separator = key.lastIndexOf(':')
        if (separator <= 0 || separator == key.lastIndex) return false
        if ('@' !in route) return true
        val host = route.substringAfter('@')
        return host.length in 1..128 && '@' !in host && '~' !in key.substring(separator + 1)
    }

    private fun input(
        row: JSONObject, text: String, clientId: String, now: Long,
        queueKind: String = engine(row.string("agentKind")), references: JSONArray? = null
    ): JSONObject {
        val dir = row.string("workingDir").orEmpty()
        val model = row.string("model") ?: throw IOException(tr(R.string.task_model_not_set))
        val effort = row.string("effort").orEmpty()
        val permission = row.string("permissionMode") ?: "ask"
        val speed = if (row.optBoolean("fastMode") && row.string("fastModeTier") == "ultrafast" ||
            row.string("fastMode") == "ultrafast"
        ) "ultrafast" else row.optBoolean("fastMode")
        val createOpts = JSONObject()
            .put("agentKind", queueKind)
            .put("workingDir", dir).put("projectDir", row.string("projectDir"))
            .put("model", model).put("providerId", row.string("providerId"))
            .put("permissionMode", permission).put("effort", effort).put("fastMode", speed)
            .put("resumeSessionId", row.string("sdkSessionId"))
            .put("remoteHostId", row.string("remoteHostId"))
        (row.opt("planModeEnabled") as? Boolean)?.let { createOpts.put("planMode", it) }
        val persisted = JSONObject().put("text", text).put("images", JSONArray()).put("files", JSONArray())
            .put("agentReferences", references)
        val chat = JSONObject().put("clientId", clientId).put("role", "user")
            .put("content", text).put("isStreaming", false)
            .put("createdAt", Instant.ofEpochMilli(now).toString())
        return JSONObject()
            .put("clientId", clientId).put("text", text).put("uiLanguage", uiLanguageTag())
            .put("agentReferences", references)
            .put("persistedContent", persisted.toString()).put("chatMessage", chat)
            .put("workingDir", dir).put("model", model).put("effort", effort)
            .put("permissionMode", permission).put("createOpts", createOpts)
    }
}

// Home conversations are accessed through the roster. Only these bot roles denote tasks.
internal fun JSONObject.isTaskSource(status: String = "active"): Boolean {
    val companion = optJSONObject("companion")
    if (string("id") == null || (string("status") ?: "active") != status || !isNull("hiddenAt") ||
        string("orcaRole") == "worker" || !isNull("orcaRemoteLead") ||
        companion?.string("role") in setOf("home", "canonical")) return false
    return when (string("source")) {
        "review" -> false
        "side-chat" -> opt("sideChatPromoted") == true
        "bot" -> companion?.string("id") != null && when (companion.string("role")) {
            "routine", "channel", "group" -> true
            else -> false
        }
        else -> true
    }
}
