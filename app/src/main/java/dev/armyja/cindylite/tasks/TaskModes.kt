package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Bound to one computer. A null goal is a valid reply, distinct from an unsupported channel. */
class TaskModes(private val rpc: TaskRpc) {
    internal data class Options(
        val plan: Boolean? = null,
        val supportsGoal: Boolean = false,
        val goal: Goal? = null
    )

    internal data class Limits(
        val maxTurns: Int? = null, val budgetTokens: Int? = null, val noProgressLimit: Int? = 3
    )

    internal data class Goal(
        val sessionId: String, val startedAt: Long, val objective: String, val status: String,
        val turns: Long, val tokens: Long, val maxTurns: Long?, val budget: Long?, val reason: String?
    ) {
        val canPause get() = status == "active"
        val canResume get() = status in setOf("paused", "blocked", "usageLimited")
    }

    internal enum class Action { PAUSE, RESUME, CLEAR }
    internal class Failure(message: String) : IOException(message)

    private val writes = Mutex()

    private suspend fun session(task: Task): JSONObject {
        val row = rpc.invoke("local-db:sessions:get", JSONArray().put(task.id)) as? JSONObject
            ?: throw Failure(tr(R.string.task_current_missing))
        if (row.string("id") != task.id || row.string("source") == "bot" ||
            row.optString("status", "active") != "active" || row.string("orcaRole") == "worker" ||
            row.string("agentDeviceId") != null || row.string("remoteHostId") != null ||
            !row.isNull("agentSwitchIntent") || !row.isNull("pluginEngineSwitchIntent")) {
            throw Failure(tr(R.string.task_mode_unsupported))
        }
        val remote = row.task()
        if (remote.agent !in setOf("codex", "claude-code", "pi") || remote.agent != task.agent ||
            remote.model != task.model || remote.providerId != task.providerId) {
            throw Failure(tr(R.string.task_settings_changed))
        }
        return row
    }

    private suspend fun readPlan(task: Task, row: JSONObject): Boolean? {
        // Older engines couple planning to permissionMode. Never change permissions here.
        if (row.string("permissionMode") == "plan") return null
        val caps = rpc.invoke("maker:get-capabilities", JSONArray().put(task.agent)) as? JSONObject
        if (caps?.optJSONObject("planMode")?.opt("supported") != true) return null
        return if (row.isNull("planModeEnabled")) false else row.opt("planModeEnabled") as? Boolean
    }

    private suspend fun readGoal(id: String): Goal? {
        val result = rpc.invoke("maker:goal:get-status", JSONArray().put(id))
        if (result == null || result === JSONObject.NULL) return null
        val row = result as? JSONObject
        val status = row?.string("status")
        if (row == null || row.string("sessionId") != id || status == null ||
            status !in setOf("active", "paused", "blocked", "complete", "budgetLimited", "usageLimited")) {
            throw Failure(tr(R.string.task_goal_unknown))
        }
        fun number(key: String) = (row.opt(key) as? Number)?.toLong()?.takeIf { it >= 0 }
        fun required(key: String) = number(key) ?: throw Failure(tr(R.string.task_goal_incomplete))
        return Goal(id, required("startedAt"), row.string("objective") ?: throw Failure(tr(R.string.task_goal_missing)),
            status, required("turnsUsed"), required("tokensUsed"), number("maxTurns"),
            number("budgetTokens"), row.string("lastReason"))
    }

    private suspend fun <T> optional(block: suspend () -> T): T? = try {
        block()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    internal suspend fun load(task: Task): Options = coroutineScope {
        val row = optional { session(task) } ?: return@coroutineScope Options()
        val plan = async { optional { readPlan(task, row) } }
        val goal = optional { Options(supportsGoal = true, goal = readGoal(task.id)) } ?: Options()
        goal.copy(plan = plan.await())
    }

    internal suspend fun setPlan(task: Task, enabled: Boolean) = writes.withLock {
        val before = session(task)
        val old = readPlan(task, before) ?: throw Failure(tr(R.string.task_plan_unsupported))
        if (old == enabled) return@withLock
        val result = rpc.invoke("maker:set-plan-mode", JSONArray().put(task.id).put(enabled))
        val saved = session(task)
        if (result == false || (result as? JSONObject)?.opt("ok") == false ||
            saved.opt("planModeEnabled") != enabled || saved.string("permissionMode") != before.string("permissionMode")) {
            throw Failure(tr(R.string.task_plan_unconfirmed))
        }
    }

    internal suspend fun start(task: Task, objective: String, limits: Limits?): Goal = writes.withLock {
        val text = objective.trim()
        if (text.isEmpty()) throw Failure(tr(R.string.task_goal_required))
        val input = JSONObject().put("sessionId", task.id).put("objective", text)
        if (limits != null) {
            if (listOfNotNull(limits.maxTurns, limits.budgetTokens, limits.noProgressLimit).any { it < 1 }) {
                throw Failure(tr(R.string.task_goal_invalid_limit))
            }
            input.put("limits", JSONObject().put("maxTurns", limits.maxTurns ?: JSONObject.NULL)
                .put("budgetTokens", limits.budgetTokens ?: JSONObject.NULL)
                .put("noProgressLimit", limits.noProgressLimit ?: JSONObject.NULL))
        }
        session(task)
        if (readGoal(task.id) != null) throw Failure(tr(R.string.task_goal_exists))
        applyGoal("maker:goal:set", input)
        readGoal(task.id)?.takeIf { it.objective == text }
            ?: throw Failure(tr(R.string.task_goal_start_unconfirmed))
    }

    internal suspend fun change(task: Task, expected: Goal, action: Action): Goal? = writes.withLock {
        session(task)
        val current = readGoal(task.id)
        if (current == null || current.sessionId != expected.sessionId || current.startedAt != expected.startedAt ||
            current.objective != expected.objective || current.status != expected.status) {
            throw Failure(tr(R.string.task_goal_changed))
        }
        val channel = when (action) {
            Action.PAUSE -> if (current.canPause) "maker:goal:pause" else throw Failure(tr(R.string.task_goal_cannot_pause))
            Action.RESUME -> if (current.canResume) "maker:goal:resume" else throw Failure(tr(R.string.task_goal_cannot_resume))
            Action.CLEAR -> "maker:goal:clear"
        }
        applyGoal(channel, task.id)
        val saved = readGoal(task.id)
        if (saved != null && (saved.startedAt != current.startedAt || saved.objective != current.objective)) {
            throw Failure(tr(R.string.task_goal_changed))
        }
        val confirmed = when (action) {
            Action.CLEAR -> saved == null
            Action.PAUSE -> saved?.status == "paused"
            Action.RESUME -> saved != null && saved.status in setOf("active", "complete")
        }
        if (!confirmed) throw Failure(tr(R.string.task_goal_state_unconfirmed))
        saved
    }

    private suspend fun applyGoal(channel: String, argument: Any) {
        val receipt = rpc.invoke(channel, JSONArray().put(argument)) as? JSONObject
        if (receipt?.opt("ok") != true) throw Failure(tr(R.string.task_goal_action_unconfirmed))
    }
}
