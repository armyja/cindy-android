package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.random.Random

data class TeamWorker(
    val id: String, val sessionId: String, val role: String, val label: String,
    val status: String, val model: String?, val agent: String, val canDispatch: Boolean
)

data class TeamState(
    val enabled: Boolean, val workers: List<TeamWorker>, val roles: List<String>,
    val canCreate: Boolean, val hint: String? = null
)

class TeamIssue(message: String) : IOException(message)

/** One instance per connected computer. All writes target an independently re-read lead. */
class TeamApi(private val rpc: TaskRpc) {
    private val lock = Mutex()
    private val usedSnapshots = mutableSetOf<Long>()
    private class Attempt(val lead: String, val worker: String, val text: String, val snapshot: Long)
    private var uncertain: Attempt? = null

    private fun args(vararg parts: Any) = JSONArray().apply { parts.forEach { put(it) } }

    private suspend fun call(channel: String, params: JSONArray, failure: String): Any? {
        currentCoroutineContext().ensureActive()
        return try {
            rpc.invoke(channel, params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw TeamIssue(when ((e as? LinkError)?.code) {
                "WORKER_LIMIT_HARD_EXCEEDED" -> "团队人数已达电脑设置的上限"
                "DUPLICATE_LABEL", "ALREADY_EXISTS", "WORKER_CREATION_IN_PROGRESS" -> "协同状态已变化，请刷新成员列表"
                "WORKER_NOT_FOUND", "WORKER_STATE_CHANGED" -> "成员状态已变化，请刷新后重试"
                "NO_PROVIDER_FOR_AGENT", "PROVIDER_ROUTE_UNAVAILABLE" -> "电脑上没有此引擎可用的模型"
                "CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY" -> "电脑端暂不支持这项协同操作"
                "PERMISSION_DENIED", "ACCESS_REVOKED" -> "电脑未授权这项协同操作"
                else -> failure
            })
        }
    }

    private suspend fun optional(channel: String, params: JSONArray = JSONArray()): JSONObject? = try {
        call(channel, params, "电脑未返回协同设置") as? JSONObject
    } catch (_: TeamIssue) {
        null
    }

    private suspend fun session(task: Task): JSONObject? {
        val row = call("local-db:sessions:get", args(task.id), "无法读取当前任务") as? JSONObject
            ?: throw TeamIssue("电脑上找不到当前任务")
        if (row.string("id") != task.id) throw TeamIssue("无法核对当前任务，请刷新后重试")
        val actual = row.task()
        if (actual.agent != task.agent || actual.workingDir != task.workingDir)
            throw TeamIssue("任务位置或引擎已变化，请刷新任务")
        if (actual.agent !in setOf("codex", "claude-code", "pi") ||
            row.optString("status", "active") != "active" || row.string("source") in setOf("bot", "review") ||
            row.string("orcaRole") == "worker" || !row.isNull("orcaRemoteLead") ||
            row.string("remoteHostId") != null || row.string("agentDeviceId") != null) return null
        return when (row.string("workspaceKind")) {
            "dialogue" -> row
            "project" -> row.takeIf { actual.workingDir != null }
            else -> null
        }
    }

    private suspend fun members(lead: String): List<TeamWorker> {
        val rows = call("local-db:orca-workflows:list-workers-by-lead", args(lead), "无法读取协同成员")
            as? JSONArray ?: throw TeamIssue("电脑未返回成员列表")
        val ids = mutableSetOf<String>()
        val sessions = mutableSetOf(lead)
        fun invalid(): Nothing = throw TeamIssue("无法核对成员身份，请刷新后重试")
        return List(rows.length()) { index ->
            val row = rows.optJSONObject(index) ?: invalid()
            val id = row.string("id") ?: invalid()
            val sessionId = row.string("sessionId") ?: invalid()
            val session = row.optJSONObject("session")
            if (!ids.add(id) || !sessions.add(sessionId) ||
                row.string("leadSessionId")?.let { it != lead } == true ||
                session?.string("id")?.let { it != sessionId } == true ||
                session?.string("orcaLeadSessionId")?.let { it != lead } == true) invalid()
            val model = row.optJSONObject("modelIdentity") ?: session
            val remote = !row.isNull("executionDevice") || row.string("executionDeviceId") != null ||
                model?.string("agentDeviceId") != null || session?.string("agentDeviceId") != null ||
                session?.string("remoteHostId") != null
            val status = row.string("status") ?: "idle"
            val agent = model?.string("agentKind") ?: ""
            TeamWorker(id, sessionId, row.string("role") ?: "developer", row.string("label").orEmpty(),
                status, model?.string("model"), if (agent == "cc") "claude-code" else agent,
                canDispatch = !remote && status in setOf("idle", "running", "done", "error"))
        }
    }

    private class Snapshot(val state: TeamState, val hardLimit: Int, val localChoice: Boolean)

    private suspend fun inspect(task: Task): Snapshot? = coroutineScope {
        val row = session(task) ?: return@coroutineScope null
        val lead = row.string("orcaRole") == "lead"
        val caps = optional("maker:get-capabilities", args(task.agent)) ?: return@coroutineScope null
        if (caps.opt("supportsOrcaWorkerPermissionMode") != true) return@coroutineScope null
        if (!lead) {
            val kind = row.getString("workspaceKind")
            val policy = optional("maker:plugins:get-state",
                args("collab", row.string("workingDir") ?: JSONObject.NULL, kind)) ?: return@coroutineScope null
            if (kind == "dialogue" && policy.string("collabWorkspaceKind") != kind) return@coroutineScope null
            if (policy.opt("effectiveEnabled") != true) {
                val disabled = TeamState(false, emptyList(), emptyList(), false, "电脑端未为此任务开启协同功能")
                return@coroutineScope Snapshot(disabled, 0, false)
            }
        }
        val roles = async {
            val custom = optional("maker:worker-roles:get")?.optJSONArray("roles")?.objects()
                ?.mapNotNull { it.string("role")?.trim() }?.filter(::validRole)?.toList().orEmpty()
            (listOf("reviewer", "developer", "tester") + custom).distinct()
        }
        val limits = async { optional("maker:collaboration-settings:get") }
        val workers = if (lead) members(task.id) else emptyList()
        val hard = limits.await()?.optInt("workerHardLimit", 8)?.takeIf { it >= 0 } ?: 8
        val state = TeamState(lead, workers, roles.await(), workers.size < hard,
            if (workers.size >= hard) "团队人数已达电脑设置的上限" else null)
        Snapshot(state, hard, caps.opt("supportsOrcaWorkerAgentDevice") == true)
    }

    suspend fun load(task: Task): TeamState? = lock.withLock { inspect(task)?.state }

    suspend fun enable(task: Task, role: String, initialTask: String): TeamState =
        add(task, role, initialTask, enable = true)

    suspend fun create(task: Task, role: String, initialTask: String): TeamState =
        add(task, role, initialTask, enable = false)

    private fun validRole(role: String) = role.length in 1..32 && role.none { it.isISOControl() }

    private fun label(role: String, workers: List<TeamWorker>): String {
        val base = role.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').take(24).ifEmpty { "worker" }
        val used = workers.map { it.label.lowercase() }.toSet()
        if (base !in used) return base
        val index = (2..999).firstOrNull { "$base-$it" !in used } ?: throw TeamIssue("请换一个角色名")
        return "$base-$index"
    }

    private suspend fun add(task: Task, role: String, initialTask: String, enable: Boolean): TeamState = lock.withLock {
        val name = role.trim()
        if (!validRole(name)) throw TeamIssue("角色名应为 1 至 32 个字符")
        val snapshot = inspect(task) ?: throw TeamIssue("当前任务暂不支持协同模式")
        val state = snapshot.state
        if (state.enabled == enable) throw TeamIssue("协同状态已变化，请刷新成员列表")
        if (!state.canCreate) throw TeamIssue(state.hint ?: "暂时无法新增成员")
        val label = label(name, state.workers)
        val text = initialTask.trim()
        val input = JSONObject().put("role", name).put("label", label).put("workerPermissionMode", "auto")
        // Let the host resolve its default model. Never pass a remote directory or execution device.
        if (snapshot.localChoice) input.put("agentDeviceId", JSONObject.NULL)
        if (text.isNotBlank()) input.put(if (enable) "delegateTask" else "initialTask", text)
        val unknown = "未能确认成员是否已创建，请先刷新成员列表，避免重复创建"
        val reply = (if (enable) {
            call("maker:session:enable-orca", args(task.id, input.put("workerAgent", task.agent)), unknown)
        } else {
            input.put("leadSessionId", task.id).put("agent", task.agent)
            call("maker:worker:create", args(input), unknown)
        }) as? JSONObject ?: throw TeamIssue(unknown)
        val workerId = reply.string("workerId") ?: throw TeamIssue(unknown)
        val sessionId = reply.string("workerSessionId") ?: throw TeamIssue(unknown)
        if (reply.opt("ok") == false || (enable && reply.string("teamId") == null) ||
            (!enable && reply.opt("ok") != true) || reply.string("workerPermissionMode")?.let { it != "auto" } == true ||
            state.workers.any { it.id == workerId || it.sessionId == sessionId }) throw TeamIssue(unknown)
        val updated = try {
            members(task.id)
        } catch (_: TeamIssue) {
            throw TeamIssue(unknown)
        }
        if (updated.none { it.id == workerId && it.sessionId == sessionId && it.label == label && it.role == name }) {
            throw TeamIssue(unknown)
        }
        val accepted = reply.opt("dispatched") == true ||
            reply.optJSONObject("dispatchOutcome")?.string("wakeKind") == "queued"
        val full = updated.size >= snapshot.hardLimit
        state.copy(enabled = true, workers = updated, canCreate = !full, hint = when {
            text.isNotBlank() && !accepted -> "成员已创建，首次派发未确认，请先查看成员任务"
            full -> "团队人数已达电脑设置的上限"
            else -> null
        })
    }

    // The host deduplicates UI assignments by lead, worker session and this history timestamp.
    private fun snapshot(row: JSONObject): Long {
        val latest = System.currentTimeMillis() - 1
        val base = listOf("userSendAt", "lastActivityAt", "updatedAt", "createdAt")
            .firstNotNullOfOrNull { row.millis(it)?.takeIf { value -> value > 0 } } ?: latest
        val end = minOf(base, latest)
        var stamp = Random.nextLong(maxOf(0, end - 59_999), end + 1)
        while (!usedSnapshots.add(stamp)) stamp = if (stamp == 0L) latest else stamp - 1
        return stamp
    }

    suspend fun dispatch(task: Task, worker: TeamWorker, text: String): Unit = lock.withLock {
        val message = text.trim()
        if (message.isEmpty()) throw TeamIssue("请填写派发内容")
        val row = session(task)
        if (row == null || row.string("orcaRole") != "lead") throw TeamIssue("请先开启协同模式")
        val target = members(task.id).singleOrNull { it.id == worker.id && it.sessionId == worker.sessionId }
        if (target == null || !target.canDispatch || !worker.canDispatch || target.role != worker.role ||
            target.label != worker.label) throw TeamIssue("成员已变化或不可用，请刷新后重试")
        val previous = uncertain?.takeIf {
            it.lead == task.id && it.worker == target.sessionId && it.text == message
        }
        val attempt = previous ?: Attempt(task.id, target.sessionId, message, snapshot(row))
        uncertain = attempt
        val unknown = "电脑未确认派发，请查看成员任务，避免重复发送"
        val receipt = call("maker:worker:dispatch-ui-assignment",
            args(task.id, target.sessionId, message, attempt.snapshot, false), unknown) as? JSONObject
            ?: throw TeamIssue(unknown)
        if (receipt.opt("ok") != true || receipt.string("workerId") != target.id ||
            receipt.string("workerSessionId") != target.sessionId) throw TeamIssue(unknown)
        uncertain = null
    }
}
