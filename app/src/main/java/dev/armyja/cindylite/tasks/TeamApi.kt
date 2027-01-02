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
    internal val modelReported: Boolean = false, val reachable: Boolean = true
)

data class TeamState(
    val enabled: Boolean, val workers: List<TeamWorker>, val roles: List<String>,
    val canCreate: Boolean, val hint: String? = null,
    val rolesEditable: Boolean = false, val roleTasks: Map<String, String> = emptyMap(),
    val canAddBuddy: Boolean = false,
    val canUpdateWorker: Boolean = false, val canEndTeam: Boolean = false,
    val softLimitReached: Boolean = false
)

class TeamIssue(message: String, internal val code: String? = null) : IOException(message)

/** One instance per connected computer. All writes target an independently re-read lead. */
class TeamApi internal constructor(
    private val rpc: TaskRpc, private val computerId: String?,
    private val remoteModels: (suspend (String) -> List<TeamModel>)?,
    private val remoteFavorites: (suspend (String, FavoriteChange?) -> List<SavedModel>)?
) {
    constructor(rpc: TaskRpc, computerId: String?, remoteModels: (suspend (String) -> List<TeamModel>)?) :
        this(rpc, computerId, remoteModels, null)
    constructor(rpc: TaskRpc) : this(rpc, null, null)

    private val lock = Mutex()
    private var displayedRoles: Pair<String, Map<String, String>>? = null
    private val usedSnapshots = mutableSetOf<Long>()
    private class Attempt(val lead: String, val worker: String, val text: String, val snapshot: Long)
    private var uncertain: Attempt? = null

    private fun args(vararg parts: Any) = JSONArray().apply { parts.forEach { put(it) } }

    private fun errorMessage(code: String?, failure: String): String = when (code) {
        "WORKER_LIMIT_HARD_EXCEEDED" -> tr(R.string.task_team_limit)
        "DUPLICATE_LABEL" -> tr(R.string.team_duplicate_label)
        "ALREADY_EXISTS", "WORKER_CREATION_IN_PROGRESS" -> tr(R.string.task_team_changed)
        "WORKER_NOT_FOUND", "WORKER_STATE_CHANGED" -> tr(R.string.task_team_member_changed)
        "ALREADY_IDLE" -> tr(R.string.team_worker_already_idle)
        "NO_PROVIDER_FOR_AGENT", "PROVIDER_ROUTE_UNAVAILABLE" -> tr(R.string.task_team_no_model)
        "CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY", "REMOTE_WORKER_NOT_SUPPORTED" ->
            tr(R.string.task_team_action_unsupported)
        "PERMISSION_DENIED", "ACCESS_REVOKED" -> tr(R.string.task_team_action_denied)
        "INVALID_PARAMS", "INVALID_ARGS" -> tr(R.string.team_invalid_params)
        "NOT_ENABLED" -> tr(R.string.task_team_disabled)
        "PRECONDITION_FAILED" -> tr(R.string.task_team_enable_first)
        else -> failure
    }

    private suspend fun call(channel: String, params: JSONArray, failure: String): Any? {
        currentCoroutineContext().ensureActive()
        return try {
            rpc.invoke(channel, params)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val code = (e as? LinkError)?.code
            throw TeamIssue(errorMessage(code, failure), code)
        }
    }

    private fun checked(reply: Any?, failure: String): JSONObject {
        val result = reply as? JSONObject ?: throw TeamIssue(failure)
        if (result.opt("ok") != true) {
            val code = result.opt("errorCode") as? String ?: result.opt("code") as? String
            throw TeamIssue(errorMessage(code, failure), code)
        }
        return result
    }

    private suspend fun optionalJson(channel: String, params: JSONArray): JSONObject? = try {
        call(channel, params, tr(R.string.task_team_settings_missing)) as? JSONObject
    } catch (e: CancellationException) {
        throw e
    } catch (_: TeamIssue) {
        null
    }

    private suspend fun optionalArray(channel: String, params: JSONArray): JSONArray? = try {
        currentCoroutineContext().ensureActive()
        rpc.invoke(channel, params) as? JSONArray
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun optional(channel: String, params: JSONArray = JSONArray()): JSONObject? =
        optionalJson(channel, params)

    private data class SessionRow(val row: JSONObject, val lead: Boolean, val writable: Boolean)

    private suspend fun session(task: Task): SessionRow? {
        val row = call("local-db:sessions:get", args(task.id), tr(R.string.task_team_task_unavailable)) as? JSONObject
            ?: throw TeamIssue(tr(R.string.task_current_missing))
        if (row.string("id") != task.id) throw TeamIssue(tr(R.string.task_team_task_unknown))
        val actual = row.task()
        if (actual.agent != task.agent || actual.workingDir != task.workingDir)
            throw TeamIssue(tr(R.string.task_team_task_changed))
        if (actual.agent !in setOf("codex", "claude-code", "pi", "acp")) return null
        if (row.string("orcaRole") == "worker") return null
        val remoteLead = row.opt("orcaRemoteLead")
        if (when (remoteLead) {
                null, JSONObject.NULL -> false
                is String -> remoteLead.isNotBlank()
                else -> true
            }) return null
        val workspaceOk = when (row.string("workspaceKind")) {
            "dialogue" -> true
            "project" -> actual.workingDir != null
            else -> false
        }
        if (!workspaceOk) return null
        val lead = row.string("orcaRole") == "lead"
        val status = if (row.has("status")) row.opt("status") as? String else "active"
        val source = row.string("source")
        val safeSource = source !in setOf("bot", "review")
        val localTarget = row.string("remoteHostId") == null && row.string("agentDeviceId") == null
        val writable = status == "active" && safeSource && localTarget
        if (lead) return SessionRow(row, lead = true, writable = writable)
        if (!writable) return null
        return SessionRow(row, lead = false, writable = true)
    }

    private suspend fun capabilitiesAgent(agent: String): String {
        if (agent != "acp") return agent
        val raw = optionalArray("maker:list-available-agents", JSONArray()) ?: return "claude-code"
        return (0 until raw.length()).asSequence()
            .mapNotNull { (raw.opt(it) as? String)?.trim()?.takeIf(String::isNotEmpty) }
            .firstOrNull() ?: "claude-code"
    }

    private fun trimmed(obj: JSONObject?, key: String): String? =
        (obj?.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun workerAgent(value: String?): String = when (value) {
        "codex" -> "codex"
        "pi" -> "pi"
        "acp" -> "acp"
        "claude-code", "cc" -> "claude-code"
        else -> "claude-code"
    }

    private fun modelIdentity(row: JSONObject): JSONObject? {
        val identity = row.optJSONObject("modelIdentity") ?: return null
        val agent = identity.opt("agentKind") as? String ?: return null
        if (agent !in setOf("codex", "claude-code", "cc", "pi", "acp")) return null
        if (identity.opt("model") !is String) return null
        if (identity.has("effort") && !identity.isNull("effort") && identity.opt("effort") !is String) return null
        return identity
    }

    private suspend fun members(lead: String): List<TeamWorker> {
        val rows = call("local-db:orca-workflows:list-workers-by-lead", args(lead), tr(R.string.task_team_members_unavailable))
            as? JSONArray ?: throw TeamIssue(tr(R.string.task_team_members_missing))
        val ids = mutableSetOf<String>()
        val sessions = mutableSetOf(lead)
        fun invalid(): Nothing = throw TeamIssue(tr(R.string.task_team_member_unknown))
        val result = mutableListOf<TeamWorker>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: invalid()
            val session = row.optJSONObject("session")
            if (row.opt("archived") == true) continue
            if (session?.has("status") == true && session.opt("status") != "active") continue
            val id = trimmed(row, "id") ?: invalid()
            val sessionId = trimmed(row, "sessionId") ?: invalid()
            if (id == lead || !ids.add(id) || !sessions.add(sessionId) ||
                row.string("leadSessionId")?.let { it.trim() != lead } == true ||
                session?.string("id")?.let { it.trim() != sessionId } == true ||
                session?.string("orcaLeadSessionId")?.let { it.trim() != lead } == true) invalid()
            val identity = modelIdentity(row)
            val model = identity ?: session
            val execution = row.optJSONObject("executionDevice")
            val executionId = trimmed(row, "executionDeviceId")
            val executionPresent = row.has("executionDevice") && !row.isNull("executionDevice")
            val device = trimmed(execution, "deviceId") ?: executionId
            val remoteSession = trimmed(execution, "remoteSessionId")
            if (executionPresent && execution == null) invalid()
            if (device != null && executionId != null && device != executionId) invalid()
            val remoteAgent = trimmed(identity, "agentDeviceId") != null ||
                trimmed(session, "agentDeviceId") != null || trimmed(session, "remoteHostId") != null
            val hasRemoteExecution = executionPresent || executionId != null
            val reachable = execution?.opt("reachable") != false
            val rawStatus = row.string("status")?.trim()
            val status = when (rawStatus) {
                "running", "done", "error", "idle" -> rawStatus
                else -> "idle"
            }
            val role = trimmed(row, "role") ?: "developer"
            val label = trimmed(row, "label").orEmpty()
            val agent = workerAgent(trimmed(identity, "agentKind") ?: trimmed(session, "agentKind"))
            val modelName = trimmed(identity, "model") ?: trimmed(session, "model")
            val providerId = trimmed(identity, "providerId") ?: trimmed(session, "providerId")
            val remoteBindingComplete = !hasRemoteExecution || device != null && remoteSession != null
            result += TeamWorker(
                id = id, sessionId = sessionId, role = role, label = label, status = status,
                model = modelName, agent = agent,
                canDispatch = reachable && remoteBindingComplete,
                buddyId = trimmed(row.optJSONObject("bot"), "id"),
                deviceName = trimmed(execution, "deviceName"),
                providerId = providerId, deviceId = device, remoteSession = remoteSession,
                remoteAgent = remoteAgent || hasRemoteExecution && device == null,
                modelReported = identity != null, reachable = reachable
            )
        }
        return result
    }

    private class Snapshot(
        val state: TeamState, val hardLimit: Int, val softLimit: Int,
        val localChoice: Boolean, val writable: Boolean, val lead: Boolean
    )

    private fun limit(value: Any?, fallback: Int): Int {
        val number = value as? Number ?: return fallback
        val d = number.toDouble()
        if (!d.isFinite() || d < 0 || d > Int.MAX_VALUE || d % 1.0 != 0.0) return fallback
        return d.toInt()
    }

    private suspend fun inspect(task: Task): Snapshot? = coroutineScope {
        val info = session(task) ?: return@coroutineScope null
        val row = info.row
        val lead = info.lead
        val caps = optional("maker:get-capabilities", args(capabilitiesAgent(task.agent)))
            ?: return@coroutineScope null
        if (caps.opt("supportsOrcaWorkerPermissionMode") != true) return@coroutineScope null
        val canUpdate = caps.opt("supportsOrcaWorkerUpdate") == true
        if (!lead) {
            val kind = row.getString("workspaceKind")
            val policy = optional("maker:plugins:get-state",
                args("collab", row.string("workingDir") ?: JSONObject.NULL, kind)) ?: return@coroutineScope null
            if (kind == "dialogue" && policy.string("collabWorkspaceKind") != kind) return@coroutineScope null
            if (policy.opt("effectiveEnabled") != true) {
                val disabled = TeamState(false, emptyList(), emptyList(), false, tr(R.string.task_team_disabled),
                    canUpdateWorker = canUpdate)
                return@coroutineScope Snapshot(disabled, 0, 0, false, false, false)
            }
        }
        val roles = async { optional("maker:worker-roles:get") }
        val placement = async { optional("maker:orca:remote-worker:caps") }
        val limits = async { optional("maker:collaboration-settings:get") }
        val workers = if (lead) members(task.id) else emptyList()
        val settings = limits.await()
        val hard = limit(settings?.opt("workerHardLimit"), 8)
        val soft = limit(settings?.opt("workerSoftLimit"), 5)
        val raw = roles.await()
        val entries = raw?.teamRoles()
        val names = entries?.keys?.toList() ?: (builtInRoles + raw?.optJSONArray("roles")?.objects()
            ?.take(32)?.mapNotNull { it.string("role")?.trim()?.takeIf(::validTeamRole) }?.toList().orEmpty()).distinct()
        val localChoice = caps.opt("supportsOrcaWorkerAgentDevice") == true
        val companion = placement.await()
        val writable = info.writable
        val full = workers.size >= hard
        val softReached = workers.size >= soft
        val hint = when {
            lead && !writable -> tr(R.string.team_read_only_hint)
            full -> tr(R.string.team_hard_limit_hint, hard)
            lead && softReached -> tr(R.string.team_soft_limit_hint, soft)
            else -> null
        }
        val state = TeamState(
            enabled = lead, workers = workers, roles = names,
            canCreate = writable && !full,
            hint = hint,
            rolesEditable = entries != null && writable,
            roleTasks = entries.orEmpty().filterValues { it.isNotBlank() },
            canAddBuddy = writable && localChoice && companion?.opt("version") == 1 &&
                companion.opt("workerBridge") == true && companion.opt("companionWorker") == true,
            canUpdateWorker = canUpdate,
            canEndTeam = lead && writable,
            softLimitReached = !full && softReached
        )
        Snapshot(state, hard, soft, localChoice, writable, lead)
    }

    private fun remember(task: Task, state: TeamState): TeamState {
        displayedRoles = if (state.rolesEditable) task.id to state.roles.associateWith { state.roleTasks[it].orEmpty() } else null
        return state
    }

    private fun withWorkers(
        snapshot: Snapshot, workers: List<TeamWorker>, enabled: Boolean = snapshot.lead,
        extraHint: String? = null
    ): TeamState {
        val full = workers.size >= snapshot.hardLimit
        val softReached = workers.size >= snapshot.softLimit
        val canWrite = snapshot.writable && enabled
        val hint = when {
            extraHint != null -> extraHint
            enabled && !snapshot.writable -> tr(R.string.team_read_only_hint)
            full -> tr(R.string.team_hard_limit_hint, snapshot.hardLimit)
            enabled && softReached -> tr(R.string.team_soft_limit_hint, snapshot.softLimit)
            else -> null
        }
        return snapshot.state.copy(
            enabled = enabled, workers = workers,
            canCreate = enabled && canWrite && !full,
            hint = hint,
            rolesEditable = snapshot.state.rolesEditable && canWrite,
            canEndTeam = enabled && canWrite,
            softLimitReached = !full && softReached
        )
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
        val snapshot = inspect(task) ?: throw TeamIssue(tr(R.string.task_team_unsupported))
        val state = snapshot.state
        if (!state.rolesEditable) throw TeamIssue(tr(R.string.team_roles_unavailable))
        if (!snapshot.writable) throw TeamIssue(tr(R.string.team_read_only_hint))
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
            // ACP plugin engines are limited to the Lead computer; never offer them on a remote executor.
            remoteModels.invoke(device.id).filter { it.deviceId == device.id && it.agent != "acp" }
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

    internal fun favorites(task: Task, device: TeamDevice?) = ModelFavorites { change ->
        if (device == null) rpc.modelFavorites(change, includeFast = true)
        else {
            if (!device.supported || remoteFavorites == null) throw TeamIssue(tr(R.string.team_target_changed))
            if (change != null) lock.withLock {
                eligible(task)
                if (device !in targets()) throw TeamIssue(tr(R.string.team_target_changed))
            }
            remoteFavorites.invoke(device.id, change)
        }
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
        if (model?.agent == "acp" && (device != null || !isLocalPlugin(model.providerId)))
            throw TeamIssue(tr(R.string.task_team_action_unsupported))
        if (model != null && (model.copy(effort = null) !in choices(device) ||
                model.effort != null && model.effort !in model.efforts))
            throw TeamIssue(tr(R.string.team_model_changed))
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
        if (model != null) {
            input.put("model", model.model).put("providerId", model.providerId)
            (model.effort ?: model.defaultEffort).takeIf { it.isNotBlank() }?.let { input.put("effort", it) }
        }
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
        remember(task, withWorkers(snapshot, updated, enabled = true,
            extraHint = if (text.isNotBlank() && !accepted) tr(R.string.task_team_initial_unconfirmed) else null))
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

    private fun sameWorker(shown: TeamWorker, current: TeamWorker): Boolean =
        shown.id == current.id && shown.sessionId == current.sessionId &&
            shown.role == current.role && shown.label == current.label &&
            shown.status == current.status && shown.model == current.model &&
            shown.agent == current.agent && shown.providerId == current.providerId &&
            shown.buddyId == current.buddyId && shown.deviceId == current.deviceId &&
            shown.remoteSession == current.remoteSession && shown.remoteAgent == current.remoteAgent

    private fun requireWritableLead(info: Snapshot): TeamState {
        val state = info.state
        if (!info.lead || !state.enabled) throw TeamIssue(tr(R.string.task_team_enable_first))
        if (!info.writable || !state.canEndTeam) throw TeamIssue(tr(R.string.team_read_only_hint))
        return state
    }

    private fun targetWorker(info: Snapshot, worker: TeamWorker): TeamWorker {
        val current = info.state.workers.singleOrNull {
            it.id == worker.id && it.sessionId == worker.sessionId
        } ?: throw TeamIssue(tr(R.string.task_team_target_changed))
        if (!sameWorker(worker, current)) throw TeamIssue(tr(R.string.task_team_target_changed))
        return current
    }

    private fun validTeamLabel(label: String): Boolean =
        label.length in 1..32 && label.all { it.isLetterOrDigit() || it == '_' || it == '-' } &&
            label.all { it.code < 128 }

    private suspend fun refreshMembers(task: Task, failure: String): List<TeamWorker> = try {
        members(task.id)
    } catch (e: CancellationException) {
        throw e
    } catch (_: TeamIssue) {
        throw TeamIssue(failure)
    }

    suspend fun idleWorker(task: Task, worker: TeamWorker): TeamState = lock.withLock {
        val info = inspect(task) ?: throw TeamIssue(tr(R.string.task_team_unsupported))
        requireWritableLead(info)
        val current = targetWorker(info, worker)
        if (current.status == "idle") throw TeamIssue(tr(R.string.team_worker_already_idle))
        if (!current.reachable) throw TeamIssue(tr(R.string.team_worker_unreachable))
        if (!current.canDispatch) throw TeamIssue(tr(R.string.task_team_target_changed))
        val unknown = tr(R.string.team_action_unconfirmed_idle)
        val body = JSONObject().put("leadSessionId", task.id).put("workerId", current.id)
        try {
            checked(call("maker:worker:idle", args(body), unknown), unknown).string("workerId")?.let {
                if (it != current.id) throw TeamIssue(unknown)
            }
        } catch (e: TeamIssue) {
            if (e.code != "ALREADY_IDLE") throw e
        }
        val updated = refreshMembers(task, unknown)
        val after = updated.singleOrNull { it.id == current.id && it.sessionId == current.sessionId }
            ?: throw TeamIssue(unknown)
        if (after.status != "idle" || after.role != current.role || after.label != current.label ||
            after.deviceId != current.deviceId || after.remoteSession != current.remoteSession ||
            after.buddyId != current.buddyId || after.agent != current.agent ||
            after.providerId != current.providerId || after.model != current.model) {
            throw TeamIssue(unknown)
        }
        remember(task, withWorkers(info, updated, enabled = true))
    }

    suspend fun archiveWorker(task: Task, worker: TeamWorker): TeamState = lock.withLock {
        val info = inspect(task) ?: throw TeamIssue(tr(R.string.task_team_unsupported))
        requireWritableLead(info)
        val current = targetWorker(info, worker)
        val unknown = tr(R.string.team_action_unconfirmed_archive)
        val body = JSONObject().put("leadSessionId", task.id).put("workerId", current.id)
        checked(call("maker:worker:archive", args(body), unknown), unknown).string("workerId")?.let {
            if (it != current.id) throw TeamIssue(unknown)
        }
        val updated = refreshMembers(task, unknown)
        if (updated.any { it.id == current.id || it.sessionId == current.sessionId }) throw TeamIssue(unknown)
        if (uncertain?.worker == current.sessionId) uncertain = null
        remember(task, withWorkers(info, updated, enabled = true))
    }

    suspend fun updateWorker(task: Task, worker: TeamWorker, role: String, label: String): TeamState = lock.withLock {
        val nextRole = role.trim()
        if (!validTeamRole(nextRole)) throw TeamIssue(tr(R.string.task_team_role_length))
        val rawLabel = label.trim()
        val nextLabel = rawLabel.takeIf { it.isNotEmpty() }?.lowercase()
        if (nextLabel != null && !validTeamLabel(nextLabel)) throw TeamIssue(tr(R.string.team_worker_label_invalid))
        val info = inspect(task) ?: throw TeamIssue(tr(R.string.task_team_unsupported))
        val state = requireWritableLead(info)
        if (!state.canUpdateWorker) throw TeamIssue(tr(R.string.team_update_unsupported))
        val current = targetWorker(info, worker)
        val expectedLabel = nextLabel ?: current.label
        val unknown = tr(R.string.team_action_unconfirmed_update)
        val body = JSONObject().put("leadSessionId", task.id).put("workerId", current.id).put("role", nextRole)
        if (nextLabel != null) body.put("label", nextLabel)
        val reply = checked(call("maker:worker:update", args(body), unknown), unknown)
        reply.string("workerId")?.let { if (it != current.id) throw TeamIssue(unknown) }
        reply.string("role")?.let { if (it != nextRole) throw TeamIssue(unknown) }
        if (reply.has("label") && !reply.isNull("label")) {
            val returned = reply.string("label")?.trim()?.lowercase()
            if (returned != expectedLabel.lowercase()) throw TeamIssue(unknown)
        }
        val updated = refreshMembers(task, unknown)
        val after = updated.singleOrNull { it.id == current.id && it.sessionId == current.sessionId }
            ?: throw TeamIssue(unknown)
        if (after.role != nextRole || after.label != expectedLabel ||
            after.deviceId != current.deviceId || after.remoteSession != current.remoteSession ||
            after.buddyId != current.buddyId || after.agent != current.agent ||
            after.providerId != current.providerId || after.model != current.model) {
            throw TeamIssue(unknown)
        }
        remember(task, withWorkers(info, updated, enabled = true))
    }

    suspend fun endTeam(task: Task): Unit = lock.withLock {
        val info = inspect(task) ?: throw TeamIssue(tr(R.string.task_team_unsupported))
        requireWritableLead(info)
        val unknown = tr(R.string.team_action_unconfirmed_end)
        checked(call("maker:session:disable-orca", args(task.id), unknown), unknown)
        val row = try {
            call("local-db:sessions:get", args(task.id), unknown) as? JSONObject
        } catch (e: CancellationException) {
            throw e
        } catch (_: TeamIssue) {
            null
        } ?: throw TeamIssue(unknown)
        if (row.string("id") != task.id) throw TeamIssue(unknown)
        if (row.string("orcaRole") == "lead") throw TeamIssue(unknown)
        displayedRoles = null
        uncertain = null
    }

    suspend fun dispatch(task: Task, worker: TeamWorker, text: String): Unit = lock.withLock {
        assign(task, worker, text, null)
    }

    private suspend fun assign(task: Task, worker: TeamWorker, text: String, device: TeamDevice?) {
        val message = text.trim()
        if (message.isEmpty()) throw TeamIssue(tr(R.string.task_team_message_required))
        val info = session(task)
        if (info == null || !info.lead) throw TeamIssue(tr(R.string.task_team_enable_first))
        if (!info.writable) throw TeamIssue(tr(R.string.team_read_only_hint))
        val caps = optional("maker:get-capabilities", args(capabilitiesAgent(task.agent)))
            ?: throw TeamIssue(tr(R.string.task_team_action_unsupported))
        if (caps.opt("supportsOrcaWorkerPermissionMode") != true)
            throw TeamIssue(tr(R.string.task_team_action_unsupported))
        val target = members(task.id).singleOrNull { it.id == worker.id && it.sessionId == worker.sessionId }
        if (target == null || !sameWorker(worker, target) ||
            target.deviceId != worker.deviceId ||
            device != null && target.deviceId != device.id ||
            target.agent != worker.agent || target.providerId != worker.providerId || target.model != worker.model ||
            target.remoteSession != worker.remoteSession) {
            throw TeamIssue(tr(R.string.task_team_target_changed))
        }
        if (!target.reachable) throw TeamIssue(tr(R.string.team_worker_unreachable))
        if (device == null && (!target.canDispatch || !worker.canDispatch) ||
            device != null && (!target.canDispatch || !worker.canDispatch || !target.modelReported ||
                target.remoteSession == null || device !in targets())) {
            throw TeamIssue(tr(R.string.task_team_target_changed))
        }
        val previous = uncertain?.takeIf {
            it.lead == task.id && it.worker == target.sessionId && it.text == message
        }
        val attempt = previous ?: Attempt(task.id, target.sessionId, message, snapshot(info.row))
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
