package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

internal enum class AutomationStatus { ACTIVE, PAUSED, EXPIRED, UNKNOWN }
internal enum class TriggerResult { SUBMITTED, STALE, REJECTED, UNCONFIRMED }
internal enum class RunStatus { RUNNING, SUCCESS, FAILED, ABORTED, INTERRUPTED, SKIPPED, UNKNOWN }

internal data class Automation(
    val id: String,
    val name: String?,
    val status: AutomationStatus,
    val nextAt: Long?,
    val lastAt: Long?,
    val updatedAt: Long?,
    val manual: Boolean,
    val webhook: Boolean,
) {
    override fun toString() = "Automation($status)"
}

internal data class AutomationRun(
    val id: String,
    val status: RunStatus,
    val firedAt: Long?,
    val finishedAt: Long?,
) {
    override fun toString() = "AutomationRun($status)"
}

internal fun canTriggerAutomation(status: AutomationStatus, history: List<AutomationRun>?) =
    status != AutomationStatus.UNKNOWN && history != null &&
        history.none { it.status == RunStatus.RUNNING || it.status == RunStatus.UNKNOWN }

/** Only retain summary fields. Older hosts may include scripts, prompts and run output. */
internal class AutomationApi(private val rpc: TaskRpc) {
    companion object {
        const val INITIAL = 15
        const val MAX = 100
        fun nextLimit(limit: Int) = (limit + 25).coerceAtMost(MAX)
        // Different desktops can have schedules with the same ID. Never queue a second tap.
        private val pending = ConcurrentHashMap.newKeySet<Pair<TaskRpc, String>>()
    }

    suspend fun list(): List<Automation> = schedules()

    private suspend fun schedules(checkId: String? = null): List<Automation> {
        val args = JSONArray().put(JSONObject.NULL).put(JSONObject().put("summaryOnly", true))
        return rows("maker:schedule:list", args, uniqueId = checkId) { row, id ->
            val status = when (row.string("status")) {
                "active" -> AutomationStatus.ACTIVE
                "paused" -> AutomationStatus.PAUSED
                "expired" -> AutomationStatus.EXPIRED
                else -> AutomationStatus.UNKNOWN
            }
            val manual = row.opt("manual") == true
            Automation(
                id, row.string("name")?.trim()?.take(256), status,
                row.time("nextFireAt").takeIf { status == AutomationStatus.ACTIVE && !manual },
                row.time("lastFiredAt"), row.time("updatedAt"), manual,
                manual && row.optJSONObject("webhookTrigger") != null,
            )
        }.sortedWith(compareBy<Automation> { it.status }
            .thenByDescending { it.lastAt }.thenByDescending { it.updatedAt }.thenBy { it.id })
    }

    /** A successful RPC acknowledges dispatch, never completion. Do not replay a lost reply. */
    suspend fun runNow(expected: Automation, current: () -> Boolean): TriggerResult {
        currentCoroutineContext().ensureActive()
        if (!current() || !validId(expected.id) || expected.status == AutomationStatus.UNKNOWN)
            return TriggerResult.STALE
        val key = rpc to expected.id
        if (!pending.add(key)) return TriggerResult.STALE
        return try {
            runChecked(expected, current)
        } finally {
            pending.remove(key)
        }
    }

    private suspend fun runChecked(expected: Automation, current: () -> Boolean): TriggerResult {
        try {
            val latest = schedules(expected.id).singleOrNull { it.id == expected.id }
            currentCoroutineContext().ensureActive()
            if (latest != expected || !current()) return TriggerResult.STALE
            val history = readRuns(expected.id, MAX, strict = true)
            currentCoroutineContext().ensureActive()
            if (!canTriggerAutomation(expected.status, history) || !current()) return TriggerResult.STALE
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            return TriggerResult.STALE
        }
        val result = try {
            rpc.invoke("maker:schedule:run-now", JSONArray().put(expected.id))
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            return TriggerResult.UNCONFIRMED
        }
        currentCoroutineContext().ensureActive()
        if (!current()) return TriggerResult.UNCONFIRMED
        return when {
            result == null || result === JSONObject.NULL || result === Unit || result == true -> TriggerResult.SUBMITTED
            result == false -> TriggerResult.REJECTED
            result !is JSONObject -> TriggerResult.UNCONFIRMED
            result.opt("ok") == false || result.opt("accepted") == false || !result.isNull("error") -> TriggerResult.REJECTED
            result.opt("ok") == true || result.opt("accepted") == true -> TriggerResult.SUBMITTED
            else -> TriggerResult.UNCONFIRMED
        }
    }

    suspend fun runs(scheduleId: String, limit: Int = INITIAL): List<AutomationRun> =
        readRuns(scheduleId, limit, strict = false)

    private suspend fun readRuns(scheduleId: String, limit: Int, strict: Boolean): List<AutomationRun> {
        require(validId(scheduleId) && limit in 1..MAX)
        val args = JSONArray().put(scheduleId).put(limit)
        return rows("maker:schedule:list-runs", args, strictLimit = limit.takeIf { strict }) { row, id ->
            if (row.string("scheduleId") != scheduleId) return@rows null
            val status = when (row.string("status")) {
                "running" -> RunStatus.RUNNING
                "success" -> RunStatus.SUCCESS
                "failed" -> RunStatus.FAILED
                "aborted" -> RunStatus.ABORTED
                "interrupted" -> RunStatus.INTERRUPTED
                "skipped" -> RunStatus.SKIPPED
                else -> RunStatus.UNKNOWN
            }
            AutomationRun(id, status, row.time("firedAt"), row.time("finishedAt"))
        }.sortedByDescending { it.firedAt }.take(limit)
    }

    private suspend fun <T : Any> rows(
        channel: String, args: JSONArray, uniqueId: String? = null, strictLimit: Int? = null,
        decode: (JSONObject, String) -> T?,
    ): List<T> {
        val values = rpc.invoke(channel, args) as? JSONArray ?: throw IOException()
        if (strictLimit != null && values.length() > strictLimit) throw IOException()
        val ids = hashSetOf<String>()
        return buildList {
            for (i in 0 until values.length()) {
                val row = values.optJSONObject(i) ?: continue
                val id = row.string("id")?.takeIf(::validId) ?: continue
                val item = decode(row, id) ?: continue
                if (ids.add(id)) add(item) else if (id == uniqueId) throw IOException()
            }
            // A partial or ambiguous history cannot establish that the schedule is idle.
            if (strictLimit != null && size != values.length()) throw IOException()
            if (values.length() > 0 && isEmpty()) throw IOException()
        }
    }

    private fun validId(id: String) = id.length in 1..256 && id.isNotBlank() &&
        id == id.trim() && id.none { it.isISOControl() }

    private fun JSONObject.time(key: String) = millis(key)?.takeIf { it in 1..253402300799999L }
}
