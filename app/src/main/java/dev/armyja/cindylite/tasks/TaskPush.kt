package dev.armyja.cindylite.tasks

import org.json.JSONObject

/** A null sessionId refreshes the task list. Streaming changes can be rendered without a read. */
data class TaskChange(
    val sessionId: String?,
    val refresh: Boolean = true,
    val running: Boolean? = null,
    val text: String? = null,
    val append: Boolean = false,
    val messageId: String? = null,
    val tokenRate: Double? = null,
    val startedAt: Long? = null,
    val generation: GenerationCounters? = null,
    val generationReliable: Boolean? = null,
    val hostTurn: HostTurn? = null
)

data class HostTurn(val runtime: String, val sequence: Long)

/** The desktop's persisted task start can span several independent execution segments.
 * Count from the first observation on this client, ignoring late events from old segments. */
internal class SegmentClock(now: Long) {
    var since = now
        private set
    private var current: HostTurn? = null
    private val retired = linkedSetOf<String>()

    fun accept(mark: HostTurn?, now: Long): Boolean {
        val previous = current
        if (mark == null || mark == previous) return true
        if (previous != null) {
            if (previous.runtime == mark.runtime && mark.sequence < previous.sequence || mark.runtime in retired)
                return false
            if (previous.runtime != mark.runtime) {
                if (retired.size >= 16) retired.remove(retired.first())
                retired.add(previous.runtime)
            }
            since = now
        }
        current = mark
        return true
    }
}

data class GenerationCounters(val outputTokens: Double, val durationMs: Double)

/** One instance per task and turn. Tool waits carry the previous reading forward. */
internal class TurnRateTracker {
    private var latest: Double? = null
    private var measured = false
    private var reliable = true
    private var baseline: GenerationCounters? = null
    private var previous: GenerationCounters? = null

    fun reset() {
        latest = null
        measured = false
        reliable = true
        baseline = null
        previous = null
    }

    fun update(change: TaskChange): Double? {
        if (change.running == false) {
            reset()
            return null
        }
        change.tokenRate?.takeIf { it.isFinite() && it > 0 }?.let {
            measured = true
            latest = it
        }
        // Never replace a desktop measurement with a calculated estimate.
        if (measured) return latest
        change.generationReliable?.let { reliable = it }
        if (!reliable) {
            previous = null
            baseline = null
            return latest
        }
        val sample = change.generation ?: return latest
        val prior = previous
        val start = baseline
        previous = sample
        if (start == null || prior == null || sample.durationMs < prior.durationMs ||
            sample.outputTokens < prior.outputTokens) {
            baseline = sample
            return latest
        }
        if (sample.outputTokens == prior.outputTokens) return latest
        val duration = sample.durationMs - start.durationMs
        if (duration == 0.0) {
            baseline = sample
        } else if (duration >= 1000.0) {
            val rate = (sample.outputTokens - start.outputTokens) * 1000.0 / duration
            if (rate.isFinite() && rate > 0) latest = rate
            baseline = sample
        }
        return latest
    }
}

object TaskPush {
    fun parse(channel: String, payload: Any?): List<TaskChange> {
        val obj = payload as? JSONObject ?: return emptyList()
        val id = obj.string("sessionId")
        if (channel == "local-db:sessions:created") return listOf(TaskChange(null))
        if (id == null) return emptyList()
        val change = when (channel) {
            "maker:event:batch" -> {
                return obj.optJSONArray("events")?.objects()
                    ?.filter { it.string("sessionId") == id }
                    ?.mapNotNull { event(id, it) }?.toList().orEmpty()
            }
            "maker:event" -> event(id, obj)
            "maker:session-sync" -> {
                val live = event(id, obj)
                if (obj.optBoolean("resyncRequired")) live?.copy(refresh = true) ?: TaskChange(id)
                else live
            }
            "local-db:sessions:activity" -> when (obj.string("phase")) {
                "running" -> TaskChange(id, refresh = false, running = true,
                    startedAt = obj.millis("turnStartedAtMs") ?: obj.millis("activeTurnStartedAt"))
                "needs-interaction" -> TaskChange(id, running = obj.optBoolean("isTurnRunning", true))
                "completed", "error" -> TaskChange(id, running = false)
                else -> null
            }
            "maker:status-changed" -> TaskChange(id, running = when (obj.string("status")) {
                "closed" -> false
                "running" -> true
                else -> null
            })
            "local-db:sessions:patched", "local-db:messages:created", "local-db:messages:deleted",
            "local-db:session:error-persisted", "maker:interaction-request",
            "maker:interaction-dismissed", "maker:input:projection" -> TaskChange(id)
            else -> null
        }
        return listOfNotNull(change)
    }

    private fun event(id: String, wrapper: JSONObject): TaskChange? {
        val event = wrapper.optJSONObject("event") ?: return null
        if (event.string("turnScope") == "background" ||
            event.optJSONObject("agentMeta")?.string("parentUuid") != null
        ) return null
        val data = event.optJSONObject("data")
        val mark = event.optJSONObject("hostTurn")?.let {
            val runtime = it.string("runtime")?.takeIf { value -> value.length <= 64 }
            val seq = (it.opt("seq") as? Number)?.toLong()
            if (runtime != null && seq != null && seq > 0) HostTurn(runtime, seq) else null
        }
        return when (event.string("type")) {
            "text" -> {
                val text = data?.opt("text") as? String
                val final = data?.optBoolean("isFinal") == true
                if (data == null || text.isNullOrEmpty() || data.optBoolean("__deviceLinkTruncated")
                    || event.optBoolean("__deviceLinkTruncated")
                ) return if (final || !text.isNullOrEmpty()) TaskChange(id) else null
                TaskChange(
                    sessionId = id,
                    refresh = final,
                    running = if (final) null else true,
                    text = text,
                    append = !final && !data.optBoolean("isFullText"),
                    messageId = wrapper.string("persistId") ?: data.string("agentMessageId")
                )
            }
            "status" -> {
                val running = data?.opt("isRunning") as? Boolean
                if (running == false && event.continuesTurn()) return null
                val report = data?.takeUnless { it.optBoolean("skipTurnReset") }
                val speed = report?.optJSONObject("tokenSpeed")
                val rate = speed?.reportedRate()
                val generation = if (speed == null) report?.generationCounters() else null
                val reliable = report?.opt("generationReliable") as? Boolean
                if (running == null && rate == null && generation == null && reliable == null) null else
                    TaskChange(id, refresh = running == false, running = running, tokenRate = rate,
                        generation = generation, generationReliable = reliable, hostTurn = mark)
            }
            "done" -> if (event.continuesTurn()) null else TaskChange(id, running = false, hostTurn = mark)
            "error" -> {
                val terminal = (data?.opt("isTerminal") as? Boolean) ?: (data?.opt("willRetry") != true)
                if (!terminal || event.continuesTurn()) null else TaskChange(id, running = false, hostTurn = mark)
            }
            "ask_user", "plan_review", "tool_use", "tool_result", "tool_result_full" -> TaskChange(id)
            else -> null
        }
    }

    private fun JSONObject.continuesTurn(): Boolean {
        val id = (opt("turnContinuationId") as? Number)?.toDouble() ?: return false
        return id >= 0 && id <= 9_007_199_254_740_991.0 && id % 1.0 == 0.0
    }

    private fun JSONObject.counter(key: String): Double? =
        (opt(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }

    private fun JSONObject.reportedRate(): Double? {
        val measurement = optJSONObject("measurement")
        val rate = if (measurement != null) measurement.optJSONObject("latest")?.counter("rate")
            else counter("rate")?.takeIf { opt("streaming") != false }
        return rate?.takeIf { it > 0 }
    }

    private fun JSONObject.generationCounters(): GenerationCounters? {
        val tokens = counter("outputTokens") ?: return null
        val elapsed = counter("generationDurationMs") ?: return null
        return GenerationCounters(tokens, elapsed)
    }
}
