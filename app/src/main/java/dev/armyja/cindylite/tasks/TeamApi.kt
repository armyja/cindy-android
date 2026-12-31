package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.random.Random

data class TeamWorker(
    val id: String, val sessionId: String, val role: String, val label: String,
    val status: String, val model: String?, val agent: String, val canDispatch: Boolean,
    val buddyId: String? = null, val deviceName: String? = null,
    val providerId: String? = null, internal val deviceId: String? = null,
    internal val remoteSession: String? = null, internal val remoteAgent: Boolean = false,
    internal val modelReported: Boolean = false
)

data class TeamState(
    val enabled: Boolean, val workers: List<TeamWorker>, val roles: List<String>,
    val canCreate: Boolean, val hint: String? = null,
    val rolesEditable: Boolean = false, val roleTasks: Map<String, String> = emptyMap(),
    val canAddBuddy: Boolean = false
)

class TeamIssue(message: String) : IOException(message)

/** One instance per connected computer. All writes target an independently re-read lead. */
class TeamApi(
    private val rpc: TaskRpc, private val computerId: String?,
    private val remoteModels: (suspend (String) -> List<TeamModel>)?
) {
    constructor(rpc: TaskRpc) : this(rpc, null, null)

    private val lock = Mutex()
    private var displayedRoles: Pair<String, Map<String, String>>? = null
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
                "WORKER_LIMIT_HARD_EXCEEDED" -> tr(R.string.task_team_limit)
                "DUPLICATE_LABEL", "ALREADY_EXISTS", "WORKER_CREATION_IN_PROGRESS" -> tr(R.string.task_team_changed)
                "WORKER_NOT_FOUND", "WORKER_STATE_CHANGED" -> tr(R.string.task_team_member_changed)
                "NO_PROVIDER_FOR_AGENT", "PROVIDER_ROUTE_UNAVAILABLE" -> tr(R.string.task_team_no_model)
                "CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY" -> tr(R.string.task_team_action_unsupported)
                "PERMISSION_DENIED", "ACCESS_REVOKED" -> tr(R.string.task_team_action_denied)
                else -> failure
            })
        }
    }

    private suspend fun optional(channel: String, params: JSONArray = JSONArray()): JSONObject? = try {
        call(channel, params, tr(R.string.task_team_settings_missing)) as? JSONObject
    } catch (_: TeamIssue) {
        null
    }

    private suspend fun session(task: Task): JSONObject? {
        val row = call("local-db:sessions:get", args(task.id), tr(R.string.task_team_task_unavailable)) as? JSONObject
            ?: throw TeamIssue(tr(R.string.task_current_missing))
        if (row.string("id") != task.id) throw TeamIssue(tr(R.string.task_team_task_unknown))
        val actual = row.task()
        if (actual.agent != task.agent || actual.workingDir != task.workingDir)
            throw TeamIssue(tr(R.string.task_team_task_changed))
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
        val rows = call("local-db:orca-workflows:list-workers-by-lead", args(lead), tr(R.string.task_team_members_unavailable))
            as? JSONArray ?: throw TeamIssue(tr(R.string.task_team_members_missing))
        val ids = mutableSetOf<String>()
        val sessions = mutableSetOf(lead)
        fun invalid(): Nothing = throw TeamIssue(tr(R.string.task_team_member_unknown))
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
            val execution = row.optJSONObject("executionDevice")
            val remoteAgent = model?.string("agentDeviceId") != null || session?.string("agentDeviceId") != null ||
                session?.string("remoteHostId") != null
            val remote = !row.isNull("executionDevice") || row.string("executionDeviceId") != null || remoteAgent
            val status = row.string("status") ?: "idle"
            val agent = model?.string("agentKind") ?: ""
            val device = execution?.string("deviceId") ?: row.string("executionDeviceId")
            val remoteSession = execution?.string("remoteSessionId")
            if (device != null && row.string("executionDeviceId")?.let { it != device } == true) invalid()
            TeamWorker(id, sessionId, row.string("role") ?: "developer", row.string("label").orEmpty(),
                status, model?.string("model"), if (agent == "cc") "claude-code" else agent,
                canDispatch = !remote && status in setOf("idle", "running", "done", "error"),
                buddyId = row.optJSONObject("bot")?.string("id"), deviceName = execution?.string("deviceName"),
                providerId = model?.string("providerId"), deviceId = device, remoteSession = remoteSession,
                remoteAgent = remoteAgent || remote && device == null, modelReported = row.optJSONObject("modelIdentity") != null)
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
                val disabled = TeamState(false, emptyList(), emptyList(), false, tr(R.string.task_team_disabled))
                return@coroutineScope Snapshot(disabled, 0, false)
            }
        }
        val roles = async { optional("maker:worker-roles:get") }
        val placement = async { optional("maker:orca:remote-worker:caps") }
        val limits = async { optional("maker:collaboration-settings:get") }
        val workers = if (lead) members(task.id) else emptyList()
        val hard = limits.await()?.optInt("workerHardLimit", 8)?.takeIf { it >= 0 } ?: 8
        val raw = roles.await()
        val entries = raw?.teamRoles()
        val names = entries?.keys?.toList() ?: (builtInRoles + raw?.optJSONArray("roles")?.objects()
            ?.take(32)?.mapNotNull { it.string("role")?.trim()?.takeIf(::validTeamRole) }?.toList().orEmpty()).distinct()
        val localChoice = caps.opt("supportsOrcaWorkerAgentDevice") == true
        val companion = placement.await()
        val state = TeamState(lead, workers, names, workers.size < hard,
            if (workers.size >= hard) tr(R.string.task_team_limit) else null,
            rolesEditable = entries != null, roleTasks = entries.orEmpty().filterValues { it.isNotBlank() },
            canAddBuddy = localChoice && companion?.opt("version") == 1 && companion.opt("workerBridge") == true &&
                companion.opt("companionWorker") == true)
        Snapshot(state, hard, localChoice)
    }

    private fun remember(task: Task, state: TeamState): TeamState {
        displayedRoles = if (state.rolesEditable) task.id to state.roles.associateWith { state.roleTasks[it].orEmpty() } else null
        return state
    }

    suspend fun load(task: Task): TeamState? = lock.withLock {
        displayedRoles = null
        inspect(task)?.state?.let { remember(task, it) }
    }

    suspend fun saveRole(task: Task, role: String, initialTask: String): TeamState =
        editRole(task, role, initialTask)

    suspend fun removeRole(task: Task, role: String): TeamState = editRole(task, role, null)

    private suspend fun editRole(task: Task, role: String, draft: String?): TeamState = lock.withLock {
        val name = role.trim()
        if (!validTeamRole(name)) throw TeamIssue(tr(R.string.task_team_role_length))
        if (draft != null && (draft.length > 2000 || '\u0000' in draft)) throw TeamIssue(tr(R.string.team_role_task_limit))
        val state = inspect(task)?.state ?: throw TeamIssue(tr(R.string.task_team_unsupported))
        if (!state.rolesEditable) throw TeamIssue(tr(R.string.team_roles_unavailable))
        val current = state.roles.associateWith { state.roleTasks[it].orEmpty() }
        if (displayedRoles != (task.id to current) || draft == null && name !in current) {
            throw TeamIssue(tr(R.string.team_roles_changed))
        }
        // A thirteenth custom role silently evicts the oldest one on desktop.
        if (name !in current && name !in builtInRoles && current.keys.count { it !in builtInRoles } >= 12)
            throw TeamIssue(tr(R.string.team_role_count))
        val text = draft?.takeIf { it.isNotBlank() }.orEmpty()
        val mutation = JSONObject().put("kind", if (draft == null) "forget" else "remember").put("role", name)
        if (text.isNotEmpty()) mutation.put("task", text)
        // Omit permission, choice and model fields so the desktop preserves existing routing and defaults.
        val unknown = tr(R.string.team_roles_unconfirmed)
        displayedRoles = null
        val result = call("maker:worker-roles:apply", args(mutation), unknown) as? JSONObject
        if (result?.opt("ok") != true) throw TeamIssue(unknown)
        val after = optional("maker:worker-roles:get")?.teamRoles() ?: throw TeamIssue(unknown)
        if (if (draft == null) name in after else after[name] != text) throw TeamIssue(unknown)
        remember(task, state.copy(roles = after.keys.toList(), roleTasks = after.filterValues { it.isNotBlank() }))
    }

    private suspend fun eligible(task: Task): Snapshot {
        val info = inspect(task) ?: throw TeamIssue(tr(R.string.task_team_unsupported))
        if (!info.state.canCreate) throw TeamIssue(info.state.hint ?: tr(R.string.task_team_member_unavailable))
        return info
    }

    private suspend fun roster(state: TeamState): List<Buddy> {
        if (!state.canAddBuddy) throw TeamIssue(tr(R.string.team_buddy_unsupported))
        return try {
            WorkspaceApi(rpc).buddies().filter { buddy -> state.workers.none { it.buddyId == buddy.id } }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw TeamIssue(tr(R.string.task_buddy_list_failed))
        }
    }

    suspend fun buddies(task: Task): List<Buddy> = lock.withLock { roster(eligible(task).state) }

    private suspend fun targets(): List<TeamDevice> {
        if (computerId.isNullOrBlank() || remoteModels == null) return emptyList()
        val raw = call("maker:orca:execution-devices", JSONArray(), tr(R.string.team_devices_unavailable))
            as? JSONObject ?: throw TeamIssue(tr(R.string.team_devices_unavailable))
        return raw.teamDevices(computerId)
    }

    suspend fun devices(task: Task): List<TeamDevice> = lock.withLock {
        eligible(task)
        targets()
    }

    private suspend fun choices(device: TeamDevice?): List<TeamModel> {
        if (device == null) return readTeamModelsForDevice(rpc, computerId.orEmpty())
        if (!device.supported || remoteModels == null || device !in targets()) throw TeamIssue(tr(R.string.team_target_changed))
        return try {
            remoteModels.invoke(device.id).filter { it.deviceId == device.id }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            throw TeamIssue(tr(R.string.team_models_unavailable))
        }
    }

    suspend fun models(task: Task, device: TeamDevice? = null): List<TeamModel> = lock.withLock {
        eligible(task)
        choices(device)
    }

    suspend fun enable(task: Task, role: String, initialTask: String, device: TeamDevice? = null,
        model: TeamModel? = null, buddy: Buddy? = null): TeamState =
        add(task, role, initialTask, true, device, model, buddy)

    suspend fun create(task: Task, role: String, initialTask: String, device: TeamDevice? = null,
        model: TeamModel? = null, buddy: Buddy? = null): TeamState =
        add(task, role, initialTask, false, device, model, buddy)

    private fun label(role: String, workers: List<TeamWorker>): String {
        val base = role.lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-').take(24).ifEmpty { "worker" }
        val used = workers.map { it.label.lowercase() }.toSet()
        if (base !in used) return base
        val index = (2..999).firstOrNull { "$base-$it" !in used } ?: throw TeamIssue(tr(R.string.task_team_role_in_use))
        return "$base-$index"
    }

    private suspend fun add(task: Task, role: String, initialTask: String, enable: Boolean,
        device: TeamDevice?, model: TeamModel?, buddy: Buddy?): TeamState = lock.withLock {
        val name = role.trim()
        if (!validTeamRole(name)) throw TeamIssue(tr(R.string.task_team_role_length))
        if (buddy != null && (model != null || device != null)) throw TeamIssue(tr(R.string.team_buddy_local_only))
        if (device != null && model == null) throw TeamIssue(tr(R.string.team_device_needs_model))
        if (model != null && model !in choices(device)) throw TeamIssue(tr(R.string.team_model_changed))
        val snapshot = eligible(task)
        val state = snapshot.state
        if (state.enabled == enable) throw TeamIssue(tr(R.string.task_team_changed))
        if (buddy != null && roster(state).none {
                it.id == buddy.id && it.sessionId == buddy.sessionId && it.name == buddy.name
            }) throw TeamIssue(tr(R.string.team_buddy_changed))
        if (device != null && device !in targets()) throw TeamIssue(tr(R.string.team_target_changed))
        val label = label(name, state.workers)
        val text = initialTask.trim()
        val input = JSONObject().put("role", name).put("label", label).put("workerPermissionMode", "auto")
        val agent = model?.agent ?: task.agent
        if (snapshot.localChoice && (device == null || device.supportsAgentDevice)) input.put("agentDeviceId", JSONObject.NULL)
        if (device != null) input.put("executionDeviceId", device.id)
        if (model != null) input.put("model", model.model).put("providerId", model.providerId)
        if (buddy != null) input.put("botId", buddy.id)
        // Never hand a task to an unverified companion, execution device, provider or model.
        val explicit = model != null || buddy != null
        if (!explicit && text.isNotBlank()) input.put(if (enable) "delegateTask" else "initialTask", text)
        val unknown = tr(R.string.task_team_creation_unconfirmed)
        val reply = (if (enable) {
            call("maker:session:enable-orca", args(task.id, input.put("workerAgent", agent)), unknown)
        } else {
            input.put("leadSessionId", task.id).put("agent", agent)
            call("maker:worker:create", args(input), unknown)
        }) as? JSONObject ?: throw TeamIssue(unknown)
        val workerId = reply.string("workerId") ?: throw TeamIssue(unknown)
        val sessionId = reply.string("workerSessionId") ?: throw TeamIssue(unknown)
        if (reply.opt("ok") == false || (enable && reply.string("teamId") == null) ||
            (!enable && reply.opt("ok") != true) || reply.string("workerPermissionMode")?.let { it != "auto" } == true ||
            state.workers.any { it.id == workerId || it.sessionId == sessionId }) throw TeamIssue(unknown)
        var updated = try {
            members(task.id)
        } catch (_: TeamIssue) {
            throw TeamIssue(unknown)
        }
        var created = updated.singleOrNull { it.id == workerId && it.sessionId == sessionId &&
            it.label == label && it.role == name } ?: throw TeamIssue(unknown)
        if (created.deviceId != device?.id || created.buddyId != buddy?.id ||
            device != null && created.remoteSession == null || explicit && created.remoteAgent)
            throw TeamIssue(tr(R.string.team_identity_unconfirmed))
        if (device != null && model != null) {
            updated = confirmRemoteModel(task, created, model, updated)
            created = updated.single { it.id == workerId }
        }
        if (model != null && (created.agent != agent || created.model != model.model || created.providerId != model.providerId))
            throw TeamIssue(tr(R.string.team_identity_unconfirmed))
        val accepted = if (explicit && text.isNotBlank()) {
            try {
                assign(task, created, text, device)
                true
            } catch (_: TeamIssue) {
                false
            }
        } else reply.opt("dispatched") == true || reply.optJSONObject("dispatchOutcome")?.string("wakeKind") == "queued"
        val full = updated.size >= snapshot.hardLimit
        remember(task, state.copy(enabled = true, workers = updated, canCreate = !full, hint = when {
            text.isNotBlank() && !accepted -> tr(R.string.task_team_initial_unconfirmed)
            full -> tr(R.string.task_team_limit)
            else -> null
        }))
    }

    // The Lead's proxy initially lacks the actual provider. Its idle Worker poll runs every 15 s.
    // Wait only for missing fields, never retry creation or dispatch, and keep the original binding.
    private suspend fun confirmRemoteModel(
        task: Task, original: TeamWorker, chosen: TeamModel, initial: List<TeamWorker>
    ): List<TeamWorker> {
        fun confirmed(rows: List<TeamWorker>): Boolean {
            val current = rows.singleOrNull { it.id == original.id }
                ?: throw TeamIssue(tr(R.string.team_identity_unconfirmed))
            if (current.sessionId != original.sessionId || current.deviceId != original.deviceId ||
                current.remoteSession != original.remoteSession || current.buddyId != original.buddyId ||
                current.label != original.label || current.role != original.role || current.remoteAgent ||
                current.agent.isNotEmpty() && current.agent != chosen.agent ||
                current.model != null && current.model != chosen.model ||
                current.providerId != null && current.providerId != chosen.providerId)
                throw TeamIssue(tr(R.string.team_identity_unconfirmed))
            return current.modelReported && current.agent.isNotEmpty() && current.model != null && current.providerId != null
        }
        if (confirmed(initial)) return initial
        val result = withTimeoutOrNull(22_000L) {
            for (wait in listOf(1_000L, 2_000L, 3_000L, 4_000L, 3_000L, 3_000L, 3_000L)) {
                delay(wait)
                val latest = members(task.id)
                if (confirmed(latest)) return@withTimeoutOrNull latest
            }
            null
        }
        return result ?: throw TeamIssue(tr(R.string.team_remote_pending))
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
        assign(task, worker, text, null)
    }

    private suspend fun assign(task: Task, worker: TeamWorker, text: String, device: TeamDevice?) {
        val message = text.trim()
        if (message.isEmpty()) throw TeamIssue(tr(R.string.task_team_message_required))
        val row = session(task)
        if (row == null || row.string("orcaRole") != "lead") throw TeamIssue(tr(R.string.task_team_enable_first))
        val target = members(task.id).singleOrNull { it.id == worker.id && it.sessionId == worker.sessionId }
        if (target == null || target.buddyId != worker.buddyId || target.role != worker.role ||
            target.label != worker.label || target.deviceId != worker.deviceId || target.deviceId != device?.id ||
            target.agent != worker.agent || target.providerId != worker.providerId || target.model != worker.model ||
            target.remoteAgent || target.remoteSession != worker.remoteSession ||
            device == null && (!target.canDispatch || !worker.canDispatch) ||
            device != null && (!target.modelReported || target.remoteSession == null || device !in targets())) {
            throw TeamIssue(tr(R.string.task_team_target_changed))
        }
        val previous = uncertain?.takeIf {
            it.lead == task.id && it.worker == target.sessionId && it.text == message
        }
        val attempt = previous ?: Attempt(task.id, target.sessionId, message, snapshot(row))
        uncertain = attempt
        val unknown = tr(R.string.task_team_dispatch_unconfirmed)
        val receipt = call("maker:worker:dispatch-ui-assignment",
            args(task.id, target.sessionId, message, attempt.snapshot, false), unknown) as? JSONObject
            ?: throw TeamIssue(unknown)
        if (receipt.opt("ok") != true || receipt.string("workerId") != target.id ||
            receipt.string("workerSessionId") != target.sessionId) throw TeamIssue(unknown)
        uncertain = null
    }
}
