package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal class PlanReviewIssue(message: String) : IOException(message)

internal data class PlanReview(
    val sessionId: String,
    val requestId: String,
    val plan: String,
    val canAccept: Boolean,
    val canRequestChanges: Boolean,
    val expiresAt: Long? = null,
    internal val origin: Any = Any()
) {
    override fun toString() = "PlanReview(redacted)"
}

private class ReviewEntry(val card: PlanReview, val wire: String?)
private fun stalePlan(): Nothing = throw PlanReviewIssue(tr(R.string.plan_review_api_stale))
private val hiddenCharacters = Regex("""[\x00-\x08\x0B\x0C\x0E-\x1F\x7F-\x9F\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF\uFFFD]|\r(?!\n)""")
private val dismissalReasons = setOf("no_listener_attached", "no_interaction_resolver", "interaction_resolver_error", "user_rejected")
private val deadlines = setOf("expiresAt", "expiresAtMs", "deadlineAt", "deadlineAtMs", "timeoutDeadlineAt")
private val scopeFields = deadlines + setOf("requestId", "sessionId", "deviceId", "persistId", "status")
private val requestFields = scopeFields + setOf("kind", "toolUseId", "plan", "planFilePath", "canAccept", "canRequestChanges")
private fun String.validReviewId() = length in 1..512 && none { it.isWhitespace() || it.isISOControl() } &&
    !hiddenCharacters.containsMatchIn(this) && this !in setOf("__proto__", "prototype", "constructor")

/** One connection and one task. Unknown extensions can be displayed but cannot authorize a write. */
internal class PlanReviews(
    private val rpc: TaskRpc,
    private val deviceId: String?,
    private val current: () -> Boolean
) {
    private val write = Mutex()
    private var session: String? = null
    private var pending = emptyMap<String, ReviewEntry>()
    private val retired = hashSetOf<String>()

    @Synchronized
    fun invalidate(requestId: String? = null) {
        if (requestId.isNullOrBlank()) pending = emptyMap() else {
            pending = pending - requestId
            retired.add(requestId)
        }
    }

    @Synchronized
    fun snapshot(sessionId: String, items: JSONArray): List<PlanReview> {
        if (!current() || !sessionId.validReviewId() || session != null && sessionId != session ||
            deviceId != null && (!deviceId.validReviewId() || deviceId.length > 128 ||
                deviceId.startsWith("[") || deviceId.startsWith("share:"))) {
            invalidate()
            return emptyList()
        }
        session = sessionId
        val seen = hashSetOf<String>()
        val next = linkedMapOf<String, ReviewEntry>()
        for (item in items.objects()) {
            val id = item.optJSONObject("request")?.string("requestId") ?: continue
            if (!seen.add(id)) {
                next.remove(id)
                continue
            }
            if (id in retired || !id.validReviewId()) continue
            val entry = parse(sessionId, id, item) ?: continue
            next[id] = pending[id]?.takeIf { entry.wire != null && entry.wire == it.wire } ?: entry
        }
        pending = next
        return next.values.map { it.card }
    }

    private fun inScope(row: JSONObject, sessionId: String, id: String): Boolean =
        (!row.has("sessionId") || row.opt("sessionId") == sessionId) &&
            (!row.has("requestId") || row.opt("requestId") == id) &&
            listOf("deviceId", "agentDeviceId", "targetDeviceId", "sourceDeviceId").all {
                row.isNull(it) || deviceId != null && row.opt(it) == deviceId
            }

    private fun parse(sessionId: String, id: String, item: JSONObject): ReviewEntry? {
        val request = item.optJSONObject("request") ?: return null
        if (request.string("kind") != "plan_review" || request.string("requestId") != id) return null
        var expires: Long? = null
        for (row in listOfNotNull(item, request, request.optJSONObject("metadata"))) {
            if (!inScope(row, sessionId, id) || row.has("status") && row.opt("status") != "pending" ||
                !row.isNull("decision") || !row.isNull("withdrawalReason") ||
                listOf("resolved", "expired", "dismissed", "withdrawn", "retainedDraft", "cancelled", "migrated",
                    "isSecret", "sensitive", "isSensitive").any { row.opt(it) == true }) return null
            for (key in deadlines) if (!row.isNull(key)) {
                val at = row.millis(key) ?: return null
                if (at <= System.currentTimeMillis()) return null
                expires = minOf(expires ?: at, at)
            }
        }
        val raw = request.string("plan") ?: return null
        val complete = raw.length <= 64000 && !hiddenCharacters.containsMatchIn(raw) &&
            !Regex("""(?i)\[(?:truncated|omitted|redacted)]""").containsMatchIn(raw) &&
            item.keys().asSequence().all { it == "request" || it in scopeFields } &&
            request.keys().asSequence().all { it in requestFields } &&
            listOf(item, request).all { row -> row.keys().asSequence().all { key ->
                key == "request" || key == "plan" || row.isNull(key) ||
                    when (key) {
                        in deadlines -> row.opt(key) is String || row.opt(key) is Number
                        "canAccept", "canRequestChanges" -> row.opt(key) is Boolean
                        else -> row.string(key)?.let { it.length <= 4096 && !hiddenCharacters.containsMatchIn(it) } == true
                    }
            } }
        val actionable = deviceId != null && complete
        val plan = if (complete) raw else hiddenCharacters.replace(raw.take(64000), "�") +
            if (raw.length > 64000) "\n…" else ""
        val card = PlanReview(sessionId, id, plan,
            actionable && (!request.has("canAccept") || request.opt("canAccept") == true),
            actionable && (!request.has("canRequestChanges") || request.opt("canRequestChanges") == true), expires)
        return ReviewEntry(card, if (complete) item.toString() else null)
    }

    @Synchronized
    private fun checked(request: PlanReview): ReviewEntry {
        if (!current() || request.sessionId != session ||
            request.expiresAt?.let { it <= System.currentTimeMillis() } == true) stalePlan()
        return pending[request.requestId]?.takeIf { it.card === request && it.wire != null } ?: stalePlan()
    }

    suspend fun decide(request: PlanReview, accept: Boolean, feedback: String): Unit = write.withLock {
        currentCoroutineContext().ensureActive()
        val selected = checked(request)
        if (accept && !request.canAccept || !accept && !request.canRequestChanges) stalePlan()
        val text = feedback.trim()
        if (accept && feedback.isNotEmpty() || !accept && (text.isBlank() || text.length > 4000 ||
                text in dismissalReasons || hiddenCharacters.containsMatchIn(text))) {
            throw PlanReviewIssue(tr(R.string.plan_review_api_feedback))
        }
        val id = request.requestId
        val sid = request.sessionId
        val live = rpc.invoke("maker:get-pending-interactions", JSONArray().put(sid)) as? JSONArray
        currentCoroutineContext().ensureActive()
        val item = live?.objects()?.singleOrNull { it.optJSONObject("request")?.string("requestId") == id }
        val verified = item?.let { parse(sid, id, it) }
        if (verified == null || verified.wire != selected.wire) {
            synchronized(this) {
                if (pending[id] === selected) pending = pending - id
            }
            stalePlan()
        }
        val decision = JSONObject().put("kind", "plan_review")
        if (accept) decision.put("behavior", "allow").put("editedPlan", request.plan)
        else decision.put("behavior", "deny").put("reason", text)
        synchronized(this) {
            checked(request)
            // Never reuse a tap, even if the desktop runs the plan but its reply is lost.
            invalidate(id)
        }
        currentCoroutineContext().ensureActive()
        if (!current()) stalePlan()
        val result = rpc.invoke("maker:resolve-interaction", JSONArray().put(id).put(decision)) as? JSONObject
        currentCoroutineContext().ensureActive()
        if (!current()) stalePlan()
        if (result?.opt("accepted") == false) throw PlanReviewIssue(tr(R.string.plan_review_api_rejected))
        if (result == null || result.opt("accepted") != true || !inScope(result, sid, id) ||
            !result.isNull("error") || result.has("ok") && result.opt("ok") != true)
            throw PlanReviewIssue(tr(R.string.plan_review_api_unconfirmed))
    }
}
