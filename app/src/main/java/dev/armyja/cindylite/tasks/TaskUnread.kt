package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** IDs are scoped to one computer and one task. Keep prompts and run output out of the board. */
data class UnreadRuns(val ids: List<String>, val hasFailure: Boolean = false) {
    override fun toString() = "UnreadRuns(count=${ids.size}, hasFailure=$hasFailure)"
}

internal fun validUnreadRunId(id: String): Boolean = id.length in 1..256 &&
    id.isNotBlank() && id == id.trim() && id.none { it.isISOControl() }

/** A finished turn or an inbox action alone says nothing about whether the result was read.
 * The activity snapshot supplies completed alerts only when the host requests attention. */
internal fun Task.hasUnreadResult(alert: Attention?, runs: UnreadRuns? = null): Boolean {
    val current = alert?.takeIf { it.taskId == id }
    if (archived || running || current?.kind == "running" || requiresAttention(current) || runs?.hasFailure == true)
        return false
    return current?.kind == "completed" || !runs?.ids.isNullOrEmpty()
}

/** Read one compact snapshot per computer. A failed read must not look like an empty inbox. */
internal suspend fun TaskRpc.readUnreadRunsJson(): JSONArray {
    val reply = invoke("maker:schedule:list-sidebar-index-runs", JSONArray().put(JSONObject().put("compact", true)))
    return (reply as? JSONObject)?.optJSONArray("runs") ?: throw IOException(tr(R.string.task_status_unavailable))
}

internal suspend fun TaskRpc.unreadRunsBySession(): Map<String, UnreadRuns> {
    val rows = readUnreadRunsJson()
    return withContext(Dispatchers.Default) { unreadScheduleRuns(rows) }
}

private data class RunResult(
    val id: String, val schedule: String, val session: String?, val firedAt: Long,
    val failed: Boolean, val unread: Boolean
)

private fun JSONObject.runResult(): RunResult? {
    val id = string("runId")?.takeIf(::validUnreadRunId) ?: return null
    val schedule = string("scheduleId")?.takeIf(::validUnreadRunId) ?: return null
    val session = string("sessionId")?.takeIf { it.length <= 512 && it == it.trim() && it.none(Char::isISOControl) }
    val status = string("status")
    val failed = when (status) {
        "success" -> false
        "failed", "interrupted" -> true
        else -> return null
    }
    val quiet = status == "failed" && (opt("preRunTransientQuiet") == true ||
        optJSONObject("preRunHookResult")?.opt("transientQuiet") == true)
    val recovered = failed && opt("failureRecovered") == true
    val unread = isNull("readAt") || opt("readAt") == "" || (opt("readAt") as? Number)?.toDouble() == 0.0
    return RunResult(id, schedule, session, millis("firedAt") ?: 0, failed, unread && !quiet && !recovered)
}

/** Match only the run's own session. A schedule may have changed targets since it fired.
 * A later success supersedes failures of that schedule, even when read on another device. */
internal fun unreadScheduleRuns(
    runs: JSONArray, targets: Map<String, String> = emptyMap()
): Map<String, UnreadRuns> {
    val unique = linkedMapOf<String, RunResult?>()
    for (row in runs.objects()) {
        val result = row.runResult() ?: continue
        // Reading a conflicting run ID could acknowledge the wrong task.
        unique[result.id] = if (result.id in unique && unique[result.id] != result) null else result
    }
    val order = compareBy<RunResult> { it.firedAt }.thenBy { it.id }
    val successes = unique.values.asSequence().filterNotNull().filterNot { it.failed }
        .groupingBy { it.schedule }.reduce { _, a, b -> maxOf(a, b, order) }
    val sessions = mutableMapOf<String, MutableList<RunResult>>()
    for (run in unique.values) {
        val session = run?.session ?: continue
        if (!run.unread || targets[run.schedule]?.let { it != session } == true) continue
        if (run.failed && successes[run.schedule]?.let { order.compare(it, run) > 0 } == true) continue
        sessions.getOrPut(session) { mutableListOf() }.add(run)
    }
    return sessions.mapValues { (_, results) -> UnreadRuns(results.map { it.id }, results.any { it.failed }) }
}
