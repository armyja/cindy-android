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

internal class QuestionIssue(message: String) : IOException(message)

internal data class QuestionOption(
    val label: String,
    val description: String? = null,
    val recommended: Boolean = false
) {
    override fun toString() = "QuestionOption(redacted)"
}

internal data class QuestionAnswer(val selected: Set<String> = emptySet(), val text: String = "") {
    override fun toString() = "QuestionAnswer(redacted)"
}

internal data class TaskQuestion(
    val key: String,
    val question: String,
    val header: String? = null,
    val options: List<QuestionOption> = emptyList(),
    val multiSelect: Boolean = false,
    val required: Boolean = true,
    val allowText: Boolean = true,
    val minLength: Int? = null,
    val maxLength: Int? = null
) {
    override fun toString() = "TaskQuestion(redacted)"

    fun canSubmit(answer: QuestionAnswer): Boolean = encode(answer) != null

    internal fun encode(answer: QuestionAnswer): String? {
        val text = answer.text.trim()
        if (!allowText && text.isNotEmpty()) return null
        if (!multiSelect && answer.selected.size > 1) return null
        // Preserve wire labels, including whitespace, and the order in which options were offered.
        val parts = options.mapNotNull { it.label.takeIf(answer.selected::contains) }
        if (parts.size != answer.selected.size) return null
        if (parts.isEmpty() && text.isEmpty()) return if (required) null else ""
        val value = when {
            multiSelect || (parts.isNotEmpty() && text.isNotEmpty()) ->
                JSONArray(parts).apply { if (text.isNotEmpty()) put(text) }.toString()
            else -> parts.firstOrNull() ?: text
        }
        val length = value.codePointCount(0, value.length)
        return value.takeIf { length in (minLength ?: 0)..(maxLength ?: Int.MAX_VALUE) }
    }
}

internal data class QuestionBatch(
    val sessionId: String,
    val requestId: String,
    val async: Boolean,
    val questions: List<TaskQuestion>,
    internal val nonBlocking: Boolean = false,
    internal val persistId: String? = null,
    internal val toolUseId: String? = null,
    internal val expiresAt: Long? = null,
    internal val origin: Any = Any()
) {
    override fun toString() = "QuestionBatch(redacted)"
}

/** One instance per open session on a particular desktop connection. Never replay a write. */
internal class TaskQuestions(
    private val rpc: TaskRpc,
    private val deviceId: String? = null,
    private val current: () -> Boolean
) {
    private val lock = Mutex()
    private var session: String? = null
    private var pending = emptyMap<String, QuestionBatch>()
    private val started = mutableSetOf<String>()
    private val settled = mutableSetOf<String>()

    /** Runs on the owning task's main dispatcher, including while a recheck suspends. */
    fun invalidate(requestId: String) {
        settled.add(requestId)
        pending = pending - requestId
        started.remove(requestId)
    }

    suspend fun load(sessionId: String, onSnapshot: (JSONArray) -> Unit = {}): List<QuestionBatch> = lock.withLock {
        onSnapshot(refresh(sessionId))
        pending.values.sortedBy { it.async }
    }

    /** Only an actual edit to a non-blocking question may stop its desktop timer. */
    suspend fun begin(batch: QuestionBatch) = lock.withLock {
        if (!batch.nonBlocking || batch.requestId in started) return@withLock
        recheck(batch)
        val decision = questionDecision(JSONObject()).put("inProgress", true)
        resolve(batch, decision)
        started.add(batch.requestId)
        Unit
    }

    suspend fun answer(batch: QuestionBatch, answers: Map<String, QuestionAnswer>) = lock.withLock {
        requirePending(batch)
        val decision = batch.decision(answers)
        recheck(batch)
        // Invalidate the displayed copy even if the receipt is lost. A fresh user action on a
        // newly loaded pending card is required to try again. No fallback to chat/queue sends.
        pending = pending - batch.requestId
        resolve(batch, decision)
        settled.add(batch.requestId)
        Unit
    }

    private suspend fun resolve(batch: QuestionBatch, decision: JSONObject) {
        val args = JSONArray().put(batch.requestId).put(decision)
        checkCurrent(batch.sessionId)
        if (batch.expired()) staleQuestion()
        val receipt = rpc.invoke("maker:resolve-interaction", args) as? JSONObject
        checkCurrent(batch.sessionId)
        if (receipt == null || !receipt.interactionScope(batch.sessionId, deviceId, batch.requestId) ||
            receipt.has("ok") && receipt.opt("ok") != true || !receipt.isNull("error") ||
            receipt.has("kind") && receipt.opt("kind") != "ask_user_question") {
            throw QuestionIssue(tr(R.string.question_api_unconfirmed))
        }
        when (receipt.opt("accepted")) {
            true -> Unit
            false -> throw QuestionIssue(tr(R.string.question_api_rejected))
            else -> throw QuestionIssue(tr(R.string.question_api_unconfirmed))
        }
    }

    private suspend fun checkCurrent(sessionId: String) {
        currentCoroutineContext().ensureActive()
        if (sessionId.isBlank() || (session != null && session != sessionId) || !current()) staleQuestion()
    }

    private suspend fun requirePending(batch: QuestionBatch) {
        checkCurrent(batch.sessionId)
        if (pending[batch.requestId] != batch || batch.expired()) staleQuestion()
    }

    private suspend fun recheck(batch: QuestionBatch) {
        // The write RPC only takes a request ID. Verify the complete live interaction in this
        // session, including question text, answer keys, choices and constraints, just beforehand.
        requirePending(batch)
        refresh(batch.sessionId)
        requirePending(batch)
    }

    private suspend fun refresh(sessionId: String): JSONArray {
        checkCurrent(sessionId)
        session = sessionId
        val data = rpc.invoke("maker:get-pending-interactions", JSONArray().put(sessionId))
        checkCurrent(sessionId)
        if (data !is JSONArray) throw QuestionIssue(tr(R.string.question_api_invalid))
        val next = linkedMapOf<String, QuestionBatch>()
        val seen = mutableSetOf<String>()
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            val request = item.optJSONObject("request") ?: continue
            val id = request.string("requestId") ?: continue
            if (!seen.add(id)) {
                next.remove(id)
                continue
            }
            if (id in settled) continue
            val candidate = parseBatch(item, request, sessionId, deviceId, id) ?: continue
            val prior = pending[id]
            // Reuse a card only while continuously pending on this instance. The opaque origin
            // prevents a card from another desktop or an earlier session being submitted here.
            next[id] = if (prior != null && candidate.copy(origin = prior.origin) == prior) prior else candidate
        }
        pending = next
        started.retainAll(next.keys)
        return data
    }
}

private fun staleQuestion(): Nothing = throw QuestionIssue(tr(R.string.question_api_stale))

private fun QuestionBatch.expired() = expiresAt != null && expiresAt <= System.currentTimeMillis()

private fun questionDecision(answers: JSONObject) =
    JSONObject().put("kind", "ask_user_question").put("answers", answers)

private fun QuestionBatch.decision(answers: Map<String, QuestionAnswer>): JSONObject {
    fun invalid(): Nothing = throw QuestionIssue(tr(R.string.question_api_answer_invalid))
    if (answers.keys.any { key -> questions.none { it.key == key } }) invalid()
    val encoded = JSONObject()
    val skipped = JSONArray()
    for (q in questions) {
        val value = q.encode(answers[q.key] ?: QuestionAnswer()) ?: invalid()
        encoded.put(q.key, value)
        if (value.isEmpty()) skipped.put(q.key)
    }
    return questionDecision(encoded).apply { if (skipped.length() > 0) put("skippedKeys", skipped) }
}

private val interactionDeviceKeys = listOf(
    "deviceId", "agentDeviceId", "targetDeviceId", "sourceDeviceId", "controllerDeviceId"
)

internal fun JSONObject.interactionScope(session: String, device: String?, id: String? = null): Boolean =
    (!has("sessionId") || opt("sessionId") == session) &&
        (id == null || !has("requestId") || opt("requestId") == id) &&
        interactionDeviceKeys.all { isNull(it) || device != null && opt(it) == device }

private val questionDeadlineKeys = listOf("expiresAt", "expiresAtMs", "deadlineAt", "deadlineAtMs", "timeoutDeadlineAt")
private val questionBlockers = listOf("resolved", "dismissed", "withdrawn", "expired", "retainedDraft",
    "terminal", "cancelled", "canceled", "disabled", "readOnly", "desktopOnly", "localOnly")

private fun parseBatch(item: JSONObject, request: JSONObject, sessionId: String, deviceId: String?, id: String): QuestionBatch? {
    if (request.string("kind") != "ask_user_question") return null
    val metadata = request.optJSONObject("metadata")
    if (!request.isNull("metadata") && metadata == null) return null
    var deadline: Long? = null
    for (obj in listOfNotNull(item, request, metadata)) {
        if (!obj.interactionScope(sessionId, deviceId, id) || obj.privateField() ||
            !obj.isNull("withdrawalReason") || !obj.isNull("decision") || !obj.isNull("resolvedAt") ||
            !obj.isNull("dismissedAt") || obj.has("status") && obj.opt("status") != "pending" ||
            obj.has("canResolve") && obj.opt("canResolve") != true ||
            questionBlockers.any { !obj.isNull(it) && obj.opt(it) != false }) return null
        for (field in questionDeadlineKeys) {
            if (obj.isNull(field)) continue
            val value = obj.millis(field) ?: return null
            deadline = minOf(deadline ?: value, value)
        }
    }
    if (request.string("delivery") !in listOf(null, "sync", "async")) return null
    val raw = request.optJSONArray("questions") ?: return null
    if (raw.length() == 0) return null
    val questions = (0 until raw.length()).map { parseQuestion(raw.optJSONObject(it) ?: return null) ?: return null }
    if (questions.distinctBy { it.key }.size != questions.size) return null
    return QuestionBatch(
        sessionId, id, request.opt("delivery") == "async", questions,
        nonBlocking = request.opt("isBlocking") == false,
        persistId = item.string("persistId"),
        toolUseId = request.string("toolUseId"),
        expiresAt = deadline
    ).takeUnless { it.expired() }
}

private fun JSONObject.privateField(): Boolean {
    if (listOf("isSecret", "is_secret", "secret", "sensitive", "isSensitive", "writeOnly", "password",
            "credential").any { !isNull(it) && opt(it) != false }) return true
    return listOf("format", "type", "inputType", "kind").any {
        string(it)?.lowercase() in setOf("secret", "password", "credential", "credentials", "input_handoff")
    }
}

private fun parseQuestion(obj: JSONObject): TaskQuestion? {
    val text = obj.string("question") ?: return null
    val key = obj.string("id") ?: text
    if (obj.privateField() || key in setOf("__proto__", "prototype", "constructor")) return null
    val rules = obj.optJSONObject("answerConstraints")
    if (rules == null && !obj.isNull("answerConstraints")) return null
    if (rules != null && (rules.privateField() || rules.opt("required") !is Boolean)) return null
    val min = rules?.limit("minLength")
    val max = rules?.limit("maxLength")
    if ((min ?: 0) < 0 || (max ?: Int.MAX_VALUE) < (min ?: 0)) return null
    val choices = if (rules != null && !rules.isNull("choices")) {
        val raw = rules.optJSONArray("choices") ?: return null
        (0 until raw.length()).map { (raw.opt(it) as? String)?.takeIf(String::isNotBlank) ?: return null }
    } else null
    val multi = obj.opt("multiSelect") == true
    if (multi && choices != null) return null
    val options = mutableListOf<QuestionOption>()
    val raw = obj.optJSONArray("options")
    if (raw == null && !obj.isNull("options")) return null
    if (raw != null) for (i in 0 until raw.length()) {
        val option = raw.optJSONObject(i) ?: return null
        val label = option.string("label") ?: return null
        if (option.privateField()) return null
        if (choices == null && otherOption.containsMatchIn(label.trim())) continue
        if (choices == null || label in choices) {
            options.add(QuestionOption(label, option.string("description"), option.opt("recommended") == true))
        }
    }
    if (choices != null) {
        if (choices.isEmpty()) return null
        for (label in choices) if (options.none { it.label == label }) options.add(QuestionOption(label))
    }
    if (options.distinctBy { it.label }.size != options.size) return null
    return TaskQuestion(key, text, obj.string("header"), options, multi, rules?.opt("required") != false,
        choices == null, min, max)
}

private fun JSONObject.limit(key: String): Int? {
    if (isNull(key)) return null
    val number = opt(key) as? Number ?: return -1
    return number.toInt().takeIf { it.toDouble() == number.toDouble() } ?: -1
}

// Generic “Other” choices are represented by the text field unless the desktop restricts choices.
private val otherOption = Regex(
    """^(?:其他(?:答案|选项)?|其它(?:答案|选项)?|other|others|something else|その他|기타)(?:$|\s*[（(【\[：:，,、.。—－…-])""",
    RegexOption.IGNORE_CASE
)
