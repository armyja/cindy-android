package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal enum class AutomationStatus { ACTIVE, PAUSED, EXPIRED, UNKNOWN }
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

/** Only retain summary fields. Older hosts may include scripts, prompts and run output. */
internal class AutomationApi(private val rpc: TaskRpc) {
    companion object {
        const val INITIAL = 15
        const val MAX = 100
        fun nextLimit(limit: Int) = (limit + 25).coerceAtMost(MAX)
    }

    suspend fun list(): List<Automation> {
        val args = JSONArray().put(JSONObject.NULL).put(JSONObject().put("summaryOnly", true))
        return rows("maker:schedule:list", args) { row, id ->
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

    suspend fun runs(scheduleId: String, limit: Int = INITIAL): List<AutomationRun> {
        require(validId(scheduleId) && limit in 1..MAX)
        val args = JSONArray().put(scheduleId).put(limit)
        return rows("maker:schedule:list-runs", args) { row, id ->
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
        channel: String, args: JSONArray, decode: (JSONObject, String) -> T?,
    ): List<T> {
        val values = rpc.invoke(channel, args) as? JSONArray ?: throw IOException()
        val ids = hashSetOf<String>()
        return buildList {
            for (i in 0 until values.length()) {
                val row = values.optJSONObject(i) ?: continue
                val id = row.string("id")?.takeIf(::validId) ?: continue
                val item = decode(row, id) ?: continue
                if (ids.add(id)) add(item)
            }
            if (values.length() > 0 && isEmpty()) throw IOException()
        }
    }

    private fun validId(id: String) = id.length in 1..256 && id.isNotBlank() &&
        id == id.trim() && id.none { it.isISOControl() }

    private fun JSONObject.time(key: String) = millis(key)?.takeIf { it in 1..253402300799999L }
}
