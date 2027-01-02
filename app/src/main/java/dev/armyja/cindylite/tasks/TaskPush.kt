package dev.armyja.cindylite.tasks

import org.json.JSONObject
import kotlin.math.roundToInt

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
    val hostTurn: HostTurn? = null,
    val context: TaskContextPatch? = null,
    val workerChanged: Boolean = false,
    val tokenSpeed: TokenSpeedReport? = null,
    val outputTokens: Long? = null,
    val generationDurationMs: Double? = null,
    val historyOnly: Boolean = false,
    val workPatch: WorkPatch? = null,
    val previewTool: ToolCall? = null,
    val previewRow: Message? = null
)

data class HostTurn(val runtime: String, val sequence: Long)

data class TokenSpeedReport(
    val measurement: Boolean = false,
    val latestRate: Double? = null,
    val latestNull: Boolean = false,
    val kind: String? = null,
    val identifier: String? = null,
    val measuredAt: Double? = null,
    val atMs: Double? = null,
    val averageKnown: Boolean = false,
    val average: Double? = null,
    val tokens: Long? = null,
    val elapsedMs: Double? = null,
    val totalTokens: Long? = null,
    val peak: Double? = null,
    val streaming: Boolean? = null,
    val legacyRate: Double? = null,
    val trace: Boolean = false,
    val traceThinkingTokens: Long? = null,
    val traceOutputTokens: Long? = null,
    val traceRequests: Long? = null,
    val requestIndex: Long? = null,
    val requestThinkingTokens: Long? = null,
    val requestOutputTokens: Long? = null
) {
    val reportedRate: Double? get() = if (measurement) latestRate else legacyRate
    val hasData: Boolean
        get() = measurement || latestNull || legacyRate != null || averageKnown || tokens != null ||
            totalTokens != null || elapsedMs != null || peak != null || streaming != null ||
            trace || requestIndex != null
}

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

private const val MAX_RATE_SAMPLES = 60
private const val MAX_RATE_SAMPLE_KEYS = 128
private const val MIN_LEGACY_SAMPLE_MS = 1000.0

private fun Any?.finiteNonNegative(): Double? {
    val number = this as? Number ?: return null
    val value = number.toDouble()
    return value.takeIf { it.isFinite() && it >= 0.0 }
}

private fun Any?.positiveRate(): Double? = finiteNonNegative()?.takeIf { it > 0.0 }

private fun Any?.tokenCount(): Long? {
    val value = finiteNonNegative() ?: return null
    if (value > 9_007_199_254_740_991.0 || value % 1.0 != 0.0) return null
    return value.toLong()
}

private fun Any?.requestOrdinal(): Long? {
    val number = this as? Number ?: return null
    val value = number.toDouble()
    if (!value.isFinite() || value < 1.0 || value > 9_007_199_254_740_991.0) return null
    return kotlin.math.floor(value).toLong()
}

private fun Any?.nonNegativeOrdinal(): Long? {
    val number = this as? Number ?: return null
    val value = number.toDouble()
    if (!value.isFinite() || value < 0.0 || value > 9_007_199_254_740_991.0) return null
    return kotlin.math.floor(value).toLong()
}

/** One instance per task and turn. Tool waits carry the previous reading forward. */
internal class TurnRateTracker {
    private var latest: Double? = null
    private var measured = false
    private var reliable = true
    private var baseline: GenerationCounters? = null
    private var previous: GenerationCounters? = null

    private val samples = mutableListOf<Double>()
    private val sampleKeys = linkedSetOf<String>()
    private var peak: Double? = null
    private var average: Double? = null
    private var outputTokens: Long? = null
    private var lastRequest = false
    private var thinkingPercent: Int? = null
    private var turnThinkingTokens: Long? = null
    private var turnThinkingOutputTokens: Long? = null
    private var lastRequestIndex: Long? = null
    private var lastLegacySampleAt: Double? = null
    private var lastSampleKey: String? = null
    private var hostTurn: HostTurn? = null

    fun reset() {
        latest = null
        measured = false
        reliable = true
        baseline = null
        previous = null
        samples.clear()
        sampleKeys.clear()
        peak = null
        average = null
        outputTokens = null
        lastRequest = false
        thinkingPercent = null
        turnThinkingTokens = null
        turnThinkingOutputTokens = null
        lastRequestIndex = null
        lastLegacySampleAt = null
        lastSampleKey = null
        hostTurn = null
    }

    fun stats(): TurnRateStats = TurnRateStats(
        latest = latest,
        average = average,
        outputTokens = outputTokens,
        peak = peak,
        samples = samples.toList(),
        lastRequest = lastRequest,
        thinkingPercent = thinkingPercent
    )

    fun update(change: TaskChange): Double? {
        if (change.running == false) {
            reset()
            return null
        }
        change.hostTurn?.let { mark ->
            if (hostTurn != null && hostTurn != mark) reset()
            hostTurn = mark
        }
        val speed = change.tokenSpeed
        val validRate = change.tokenRate?.takeIf { it.isFinite() && it > 0.0 }
        if (validRate != null) {
            measured = true
            latest = validRate
        }
        change.generationReliable?.let { reliable = it }
        var computedRate: Double? = null
        var computedKey: String? = null
        if (measured) {
            // Never replace a desktop measurement with a calculated estimate.
        } else if (!reliable) {
            previous = null
            baseline = null
        } else {
            val sample = change.generation
            if (sample != null) {
                val prior = previous
                val start = baseline
                previous = sample
                if (start == null || prior == null || sample.durationMs < prior.durationMs ||
                    sample.outputTokens < prior.outputTokens) {
                    baseline = sample
                } else if (sample.outputTokens != prior.outputTokens) {
                    val duration = sample.durationMs - start.durationMs
                    if (duration == 0.0) {
                        baseline = sample
                    } else if (duration >= 1000.0) {
                        val rate = (sample.outputTokens - start.outputTokens) * 1000.0 / duration
                        if (rate.isFinite() && rate > 0.0) {
                            latest = rate
                            computedRate = rate
                            computedKey = "gen:${sample.outputTokens}:${sample.durationMs}:$rate"
                        }
                        baseline = sample
                    }
                }
            }
        }
        updateStats(change, speed, validRate, computedRate, computedKey)
        return latest
    }

    private fun updateStats(
        change: TaskChange, speed: TokenSpeedReport?, validRate: Double?,
        computedRate: Double?, computedKey: String?
    ) {
        if (speed != null) {
            lastRequest = speed.measurement && !speed.latestNull &&
                speed.latestRate != null && speed.kind == "request"
            if (speed.measurement && speed.latestNull) latest = null
        } else if (validRate != null) {
            lastRequest = false
        }
        if (speed != null && speed.measurement) {
            val rate = speed.latestRate
            if (rate != null) {
                updatePeak(rate)
                val key = speed.identifier?.let { "id:$it" }
                    ?: speed.atMs?.let { "ms:$it" }
                    ?: speed.measuredAt?.let { "at:$it" }
                    ?: "rate:${speed.kind}:$rate"
                addSample(key, rate, replaceLast = true)
            }
        } else if (speed != null) {
            val rate = validRate ?: speed.legacyRate
            if (rate != null) {
                updatePeak(rate)
                val elapsed = speed.elapsedMs
                if (elapsed != null) {
                    val previousAt = lastLegacySampleAt
                    val eligible = previousAt == null && elapsed >= MIN_LEGACY_SAMPLE_MS ||
                        previousAt != null && elapsed >= previousAt &&
                        elapsed - previousAt >= MIN_LEGACY_SAMPLE_MS
                    if (eligible) {
                        val key = "legacy:$elapsed:${speed.tokens ?: "x"}:$rate"
                        if (addSample(key, rate)) lastLegacySampleAt = elapsed
                    }
                }
            }
        }
        speed?.peak?.takeIf { it > 0.0 }?.let(::updatePeak)
        if (computedRate != null && computedKey != null) {
            updatePeak(computedRate)
            addSample(computedKey, computedRate)
            lastRequest = false
        }

        val reportedOutput = change.outputTokens ?: change.generation?.outputTokens?.tokenCount()
        val reportedDuration = change.generationDurationMs ?: change.generation?.durationMs
        val trustedOutput = reportedOutput?.takeIf { reliable }
        val trustedDuration = reportedDuration?.takeIf { reliable }
        val speedOutput = speed?.let { it.totalTokens ?: it.tokens }
        when {
            speedOutput != null -> outputTokens = speedOutput
            speed == null && !reliable -> outputTokens = null
            trustedOutput != null -> outputTokens = trustedOutput
        }

        val knownAverage = speed?.takeIf { it.averageKnown }
        if (knownAverage != null) {
            average = knownAverage.average
        } else if (speed == null && !reliable) {
            average = null
        } else {
            val averageOutput = speed?.tokens?.toDouble() ?: trustedOutput?.toDouble()
            val duration = speed?.elapsedMs ?: trustedDuration
            if (averageOutput != null || duration != null) {
                average = if (averageOutput != null && duration != null &&
                    averageOutput > 0.0 && duration > 0.0
                ) averageOutput * 1000.0 / duration else null
            }
        }

        if (speed != null && speed.trace) {
            applyThinking(speed.traceThinkingTokens, speed.traceOutputTokens)
            val validTrace = speed.traceThinkingTokens != null && speed.traceOutputTokens != null &&
                speed.traceOutputTokens > 0L
            turnThinkingTokens = if (validTrace) speed.traceThinkingTokens else null
            turnThinkingOutputTokens = if (validTrace) speed.traceOutputTokens else null
            lastRequestIndex = speed.traceRequests ?: 0L
        } else {
            val index = speed?.requestIndex
            if (index != null) {
                val previousIndex = lastRequestIndex
                if (previousIndex == null || index > previousIndex) {
                    val thinking = speed.requestThinkingTokens
                    val output = speed.requestOutputTokens
                    if (thinking != null && output != null && output > 0L) {
                        val baseThinking = if (previousIndex == null) 0L else turnThinkingTokens ?: 0L
                        val baseOutput = if (previousIndex == null) 0L else turnThinkingOutputTokens ?: 0L
                        val totalThinking = baseThinking + thinking
                        val totalOutput = baseOutput + output
                        if (totalThinking >= 0L && totalOutput > 0L) {
                            turnThinkingTokens = totalThinking
                            turnThinkingOutputTokens = totalOutput
                            thinkingPercent = percent(totalThinking, totalOutput)
                        } else {
                            turnThinkingTokens = null
                            turnThinkingOutputTokens = null
                            thinkingPercent = null
                        }
                    } else {
                        turnThinkingTokens = null
                        turnThinkingOutputTokens = null
                        thinkingPercent = null
                    }
                    lastRequestIndex = index
                }
            }
        }
    }

    private fun updatePeak(rate: Double) {
        if (rate.isFinite() && rate > 0.0 && (peak == null || rate > peak!!)) peak = rate
    }

    private fun addSample(key: String, rate: Double, replaceLast: Boolean = false): Boolean {
        if (!rate.isFinite() || rate <= 0.0) return false
        if (key in sampleKeys) {
            if (replaceLast && key == lastSampleKey && samples.isNotEmpty()) {
                samples[samples.lastIndex] = rate
                return true
            }
            return false
        }
        sampleKeys.add(key)
        while (sampleKeys.size > MAX_RATE_SAMPLE_KEYS) sampleKeys.remove(sampleKeys.first())
        if (samples.size >= MAX_RATE_SAMPLES) samples.removeAt(0)
        samples.add(rate)
        lastSampleKey = key
        return true
    }

    private fun applyThinking(thinking: Long?, output: Long?) {
        thinkingPercent = if (thinking != null && output != null && output > 0L && thinking >= 0L) {
            percent(thinking, output)
        } else null
    }

    private fun percent(thinking: Long, output: Long): Int? =
        if (output > 0L && thinking >= 0L) {
            ((thinking.toDouble() * 100.0 / output.toDouble()).roundToInt()).coerceIn(0, 100)
        } else null
}

object TaskPush {
    private val usageFields = setOf("totalMoney", "totalCostUsd", "totalCostUsdIsApproximate",
        "totalTokenUsage", "contextTokens", "contextWindow")

    fun parse(channel: String, payload: Any?): List<TaskChange> {
        val obj = payload as? JSONObject ?: return emptyList()
        if (channel == "maker:orca:worker-changed") {
            val lead = obj.string("leadSessionId") ?: return emptyList()
            return listOf(TaskChange(lead, refresh = false, workerChanged = true))
        }
        val id = obj.string("sessionId")
        if (channel == "local-db:sessions:created") return listOf(TaskChange(null))
        if (id == null) return emptyList()
        val change = when (channel) {
            "maker:history-view-changed" -> TaskChange(id, historyOnly = true)
            "maker:history-work-patch" -> TaskChange(id, historyOnly = true, workPatch = obj.workPatch(id))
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
            "local-db:sessions:patched" -> {
                val patch = obj.optJSONObject("patch")
                val refresh = patch == null || patch.length() == 0 ||
                    patch.keys().asSequence().any { it !in usageFields }
                TaskChange(id, refresh = refresh, context = patch?.sessionContext())
            }
            "local-db:messages:created" -> {
                val row = obj.optJSONObject("message") ?: obj.optJSONObject("row") ?: obj
                val summary = row.takeIf { it.string("sessionId") == id &&
                    it.string("role") in setOf("user", "assistant", "tool_use") }?.message()
                TaskChange(id, previewRow = summary)
            }
            "local-db:messages:deleted",
            "local-db:session:error-persisted", "maker:interaction-request",
            "maker:interaction-dismissed", "maker:input:projection" -> TaskChange(id)
            else -> null
        }
        return listOfNotNull(change)
    }

    private fun JSONObject.sessionContext(): TaskContextPatch? {
        val hasTokens = has("contextTokens")
        val hasWindow = has("contextWindow")
        if (!hasTokens && !hasWindow) return null
        val tokens = contextNumber("contextTokens")
        val window = contextNumber("contextWindow")
        if (hasTokens && tokens == null && !isNull("contextTokens")) return null
        if (hasWindow && window == null && !isNull("contextWindow")) return null
        return TaskContextPatch(tokens, window, hasTokens, hasWindow)
    }

    // A running status reports the most recent model request, including after compaction.
    // Initial zero readings are placeholders. An unknown window retains the previous capacity.
    private fun JSONObject.liveContext(source: String?, running: Boolean?): TaskContextPatch? {
        if (running == null || !running && string("status") != "Done") return null
        val tokens = contextNumber("contextTokens") ?: return null
        val reported = contextNumber("contextWindow")
        if (reported == null && !isNull("contextWindow")) return null
        val window = reported?.takeIf { it > 0 }
        if (tokens == 0L) {
            val compacted = opt("contextSnapshotAuthoritative") == true
            if (window == null || !compacted && (running || source == "pi")) return null
        }
        return TaskContextPatch(tokens, window)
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
                    messageId = wrapper.string("persistId") ?: data.string("agentMessageId"),
                    hostTurn = mark
                )
            }
            "status" -> {
                val running = data?.opt("isRunning") as? Boolean
                if (running == false && event.continuesTurn()) return null
                val report = data?.takeUnless { it.optBoolean("skipTurnReset") }
                val speedObject = report?.optJSONObject("tokenSpeed")
                val speed = speedObject?.tokenSpeedReport()?.takeIf { it.hasData }
                val rate = speed?.reportedRate
                val generation = if (speed == null) report?.generationCounters() else null
                val reliable = report?.opt("generationReliable") as? Boolean
                val hasOutput = report != null && report.has("outputTokens") && !report.isNull("outputTokens")
                val hasDuration = report != null && report.has("generationDurationMs") &&
                    !report.isNull("generationDurationMs")
                val output = if (hasOutput) report?.opt("outputTokens").tokenCount() else null
                val duration = if (hasDuration) report?.opt("generationDurationMs").finiteNonNegative() else null
                val countersValid = (!hasOutput || output != null) && (!hasDuration || duration != null)
                val outputTokens = if (countersValid) output else null
                val generationDuration = if (countersValid) duration else null
                if (running == null && rate == null && generation == null && reliable == null &&
                    speed == null && outputTokens == null) null else
                    TaskChange(id, refresh = running == false, running = running, tokenRate = rate,
                        generation = generation, generationReliable = reliable, hostTurn = mark,
                        context = report?.liveContext(event.string("source"), running),
                        tokenSpeed = speed, outputTokens = outputTokens,
                        generationDurationMs = generationDuration)
            }
            "done" -> if (event.continuesTurn()) null else TaskChange(id, running = false, hostTurn = mark)
            "error" -> {
                val terminal = (data?.opt("isTerminal") as? Boolean) ?: (data?.opt("willRetry") != true)
                if (!terminal || event.continuesTurn()) null else TaskChange(id, running = false, hostTurn = mark)
            }
            "tool_use", "tool_result", "tool_result_full" -> {
                // Only the tool name and a bounded preview of *inputs* reach the labeler.
                // A tool result body never belongs on the task board.
                val invocation = event.string("type") == "tool_use"
                val rawInput = if (invocation) {
                    data?.opt("input")?.takeUnless { it === JSONObject.NULL }?.toString()
                } else null
                val inputPartial = rawInput != null && (
                    event.optJSONObject("agentMeta")?.optBoolean("remoteContentTruncated") == true ||
                        event.optBoolean("__deviceLinkTruncated") ||
                        data?.optBoolean("__deviceLinkTruncated") == true ||
                        data?.optBoolean("mobilePayloadProjected") == true ||
                        data?.optJSONObject("mobileToolInputProjection")?.optBoolean("projected") == true ||
                        wrapper.optBoolean("__deviceLinkTruncated") ||
                        wrapper.optJSONObject("mobileToolInputProjection")?.optBoolean("projected") == true ||
                        rawInput.length > 4096
                    )
                // The result's persistId belongs to a different row, not to the invocation.
                val tool = ToolCall(if (invocation) wrapper.string("persistId").orEmpty() else "", data?.string("toolUseId"),
                    (data?.string("toolName") ?: data?.string("name")).orEmpty().take(128),
                    rawInput?.take(4096), inputPartial,
                    mcpToolName = data?.string("mcpToolName")?.take(128))
                TaskChange(id, previewTool = tool, hostTurn = mark)
            }
            "ask_user", "plan_review" -> TaskChange(id)
            else -> null
        }
    }

    private fun JSONObject.continuesTurn(): Boolean {
        val id = (opt("turnContinuationId") as? Number)?.toDouble() ?: return false
        return id >= 0 && id <= 9_007_199_254_740_991.0 && id % 1.0 == 0.0
    }

    private fun JSONObject.counter(key: String): Double? = opt(key).finiteNonNegative()

    private fun JSONObject.generationCounters(): GenerationCounters? {
        val tokens = counter("outputTokens") ?: return null
        val elapsed = counter("generationDurationMs") ?: return null
        return GenerationCounters(tokens, elapsed)
    }

    private fun JSONObject.tokenSpeedReport(): TokenSpeedReport {
        val measurement = optJSONObject("measurement")
        val measurementPresent = measurement != null
        val latestObject = measurement?.optJSONObject("latest")
        val latestDeclaredNull = measurement != null && measurement.has("latest") && measurement.isNull("latest")
        val rawKind = latestObject?.opt("kind")
        val kind = rawKind as? String
        val kindValid = rawKind == null || rawKind === JSONObject.NULL ||
            kind == "stream" || kind == "request"
        val latestRate = if (latestObject != null && kindValid) {
            latestObject.opt("rate").positiveRate()
        } else null
        val latestKind = if (latestRate != null) {
            if (kind == "request") "request" else "stream"
        } else null
        val identifier = latestObject?.string("id")
            ?: latestObject?.string("measurementId")
            ?: latestObject?.string("sampleId")
            ?: measurement?.string("id")
            ?: measurement?.string("sampleId")
        val measuredAt = if (latestRate != null) latestObject?.opt("measuredAt").finiteNonNegative() else null
        val atMs = if (latestRate != null) latestObject?.opt("atMs").finiteNonNegative() else null
        val legacyRate = if (!measurementPresent) {
            opt("rate").positiveRate()?.takeIf { opt("streaming") != false }
        } else null
        var averageKnown = false
        var average: Double? = null
        if (measurement != null) {
            if (measurement.has("average")) {
                averageKnown = true
                average = if (measurement.isNull("average")) null
                else measurement.opt("average").finiteNonNegative()
            }
        } else if (has("average") && !isNull("average")) {
            val legacyAverage = opt("average").finiteNonNegative()
            if (legacyAverage != null) {
                averageKnown = true
                average = legacyAverage
            }
        }
        val tokens = opt("tokens").tokenCount()
        val elapsedMs = opt("elapsedMs").finiteNonNegative()
        val rawTotal = opt("totalOutputTokens").tokenCount()
        val totalTokens = rawTotal?.takeIf { tokens == null || it >= tokens }
        val peak = opt("peak").finiteNonNegative()
        val streaming = opt("streaming") as? Boolean
        val trace = optJSONObject("trace")
        val traceThinking = trace?.opt("reportedThinkingTokens").tokenCount()
        val traceOutput = trace?.opt("reportedOutputTokens").tokenCount()
        val traceRequests = trace?.opt("requests")?.nonNegativeOrdinal()
        val request = optJSONObject("request")
        val requestIndex = request?.opt("index").requestOrdinal()
        val requestThinking = if (requestIndex != null) request?.opt("thinkingTokens").tokenCount() else null
        val requestOutput = if (requestIndex != null) request?.opt("outputTokens").tokenCount() else null
        return TokenSpeedReport(
            measurement = measurementPresent,
            latestRate = latestRate,
            latestNull = latestDeclaredNull,
            kind = latestKind,
            identifier = identifier,
            measuredAt = measuredAt,
            atMs = atMs,
            averageKnown = averageKnown,
            average = average,
            tokens = tokens,
            elapsedMs = elapsedMs,
            totalTokens = totalTokens,
            peak = peak,
            streaming = streaming,
            legacyRate = legacyRate,
            trace = trace != null,
            traceThinkingTokens = traceThinking,
            traceOutputTokens = traceOutput,
            traceRequests = traceRequests,
            requestIndex = requestIndex,
            requestThinkingTokens = requestThinking,
            requestOutputTokens = requestOutput
        )
    }
}
