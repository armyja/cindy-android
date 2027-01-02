package dev.armyja.cindylite

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.*
import org.json.JSONObject

/** Owned by a single open task. Incoming events invalidate reads, never become write credentials. */
internal class QuestionState(
    private val scope: CoroutineScope,
    private val id: String,
    rpc: TaskRpc,
    private val deviceId: String? = null,
    private val current: () -> Boolean
) {
    val sessionId get() = id
    private var closed = false
    private val api = TaskQuestions(rpc, deviceId) { !closed && current() }
    private val permissions = TaskPermissions(rpc, deviceId) { !closed && current() }
    private val confirmations = ConfirmationInteractions(rpc, deviceId) { !closed && current() }
    private val reviews = PlanReviews(rpc, deviceId) { !closed && current() }
    private val setups = SetupInteractions(rpc, deviceId) { !closed && current() }
    var plan by mutableStateOf<PlanReview?>(null)
        private set
    var planError by mutableStateOf<String?>(null)
        private set
    private var approvals = emptyList<TaskPermission>()
    var permission by mutableStateOf<TaskPermission?>(null)
        private set
    private var confirmationsQueue = emptyList<PendingConfirmation>()
    var confirmation by mutableStateOf<PendingConfirmation?>(null)
        private set
    var confirmationError by mutableStateOf<String?>(null)
        private set
    var setup by mutableStateOf<SetupInfo?>(null)
        private set
    var setupError by mutableStateOf<String?>(null)
        private set
    var desktopTitle by mutableStateOf<Int?>(null)
        private set
    var desktopOnly by mutableStateOf(false)
        private set
    var permissionError by mutableStateOf<String?>(null)
        private set
    private var read: Job? = null
    private var progress: Job? = null
    private var revision = 0L
    private val dismissed = mutableSetOf<String>()
    private var queue = emptyList<QuestionBatch>()
    var pending by mutableStateOf<QuestionBatch?>(null)
        private set
    var submitting by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    val hasPending get() = permission != null || plan != null || pending != null ||
        confirmation != null || setup != null

    fun close() {
        closed = true
        read?.cancel()
        progress?.cancel()
        queue = emptyList()
        pending = null
        approvals = emptyList()
        permission = null
        confirmationsQueue = emptyList()
        confirmation = null
        confirmationError = null
        confirmations.invalidate()
        desktopOnly = false
        desktopTitle = null
        setup = null
        setupError = null
        setups.invalidate()
        permissions.invalidate()
        reviews.invalidate()
        plan = null
    }

    private fun retireInteraction(id: String) {
        dismissed.add(id)
        api.invalidate(id)
        reviews.invalidate(id)
        if (plan?.requestId == id) {
            plan = null
            planError = null
        }
        permissions.invalidate(id)
        approvals = approvals.filterNot { it.requestId == id }
        if (permission?.requestId == id) {
            permission = approvals.firstOrNull()
            permissionError = null
        }
        confirmations.invalidate(id)
        confirmationsQueue = confirmationsQueue.filterNot { it.requestId == id }
        if (confirmation?.requestId == id) {
            confirmation = confirmationsQueue.firstOrNull()
            confirmationError = null
        }
        setups.invalidate(id)
        if (setup?.requestId == id) {
            setup = null
            setupError = null
        }
        desktopOnly = false
        desktopTitle = null
    }

    suspend fun decide(request: TaskPermission, allow: Boolean): Boolean =
        decide(request, if (allow) PermissionChoice.ONCE else PermissionChoice.DENY)

    suspend fun decide(request: TaskPermission, choice: PermissionChoice): Boolean {
        if (closed || !current() || request !== permission || submitting) return false
        submitting = true
        permissionError = null
        revision++
        try {
            permissions.decide(request, choice)
            if (!current() || closed) return false
            retireInteraction(request.requestId)
            return true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!closed && current() && request === permission) {
                permissionError = (e as? PermissionIssue)?.message ?: tr(R.string.permission_api_unconfirmed)
            }
            return false
        } finally {
            submitting = false
            refresh()
        }
    }

    suspend fun confirm(request: PendingConfirmation, decision: ConfirmationDecision): Boolean {
        if (closed || !current() || request !== confirmation || submitting ||
            permission != null || plan != null || pending != null) return false
        submitting = true
        confirmationError = null
        revision++
        try {
            confirmations.decide(request, decision)
            if (closed || !current()) return false
            retireInteraction(request.requestId)
            return true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!closed && current() && request === confirmation) {
                confirmationError = (e as? ConfirmationIssue)?.message ?: tr(R.string.permission_api_unconfirmed)
            }
            return false
        } finally {
            submitting = false
            refresh()
        }
    }

    suspend fun review(request: PlanReview, accept: Boolean, feedback: String): Boolean {
        if (closed || !current() || request !== plan || submitting || permission != null) return false
        submitting = true
        planError = null
        revision++
        try {
            reviews.decide(request, accept, feedback)
            if (!current() || closed) return false
            retireInteraction(request.requestId)
            return true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!closed && current() && request === plan) {
                planError = (e as? PlanReviewIssue)?.message ?: tr(R.string.plan_review_api_unconfirmed)
            }
            return false
        } finally {
            submitting = false
            refresh()
        }
    }

    private fun disableSetup() {
        setups.invalidate()
        setup?.takeIf { it.decisions.isNotEmpty() }?.let {
            setup = it.copy(decisions = emptyList(), origin = null)
        }
    }

    suspend fun actOnSetup(request: SetupInfo, action: SetupDecision): Boolean {
        if (closed || !current() || request !== setup || submitting || action !in request.decisions ||
            permission != null || plan != null || pending != null || confirmation != null) return false
        if (request.expiresAt?.let { it <= System.currentTimeMillis() } == true) {
            invalidate()
            return false
        }
        submitting = true
        setupError = null
        revision++
        try {
            setups.decide(request, action)
            // A receipt only confirms delivery. The desktop may publish a new step under
            // the same ID, including a fresh ready state after pausing the handoff.
            return !closed && current()
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!closed && current() && request === setup) {
                setupError = (e as? SetupIssue)?.message ?: tr(R.string.setup_api_unconfirmed)
            }
            return false
        } finally {
            if (request === setup) disableSetup()
            submitting = false
            refresh()
        }
    }

    private fun applySetups(cards: List<SetupInfo>) {
        val previous = setup
        val active = cards.filter { it.decisions.isNotEmpty() }
        val next = active.firstOrNull { it.requestId == previous?.requestId } ?: active.firstOrNull()
            ?: cards.firstOrNull { it.requestId == previous?.requestId } ?: cards.firstOrNull()
        if (next?.requestId != previous?.requestId || next?.kind != previous?.kind ||
            next?.phase != previous?.phase || !next?.decisions.isNullOrEmpty()) setupError = null
        setup = next
    }

    private fun apply(items: List<QuestionBatch>) {
        queue = items.filterNot { it.requestId in dismissed }
        val previous = pending
        // An unrelated new request must not take focus from an answer being typed.
        val next = queue.firstOrNull { it.requestId == previous?.requestId } ?: queue.firstOrNull()
        if (next?.requestId != previous?.requestId || next?.questions != previous?.questions) error = null
        pending = next
    }

    /** A push is only a hint from the owning transport. Never render or resolve its payload. */
    fun onInteractionEvent(channel: String, payload: Any?): Boolean {
        if (closed || !current()) return false
        val event = payload as? JSONObject ?: return false
        if (event.string("sessionId") != id || !event.interactionScope(id, deviceId)) return false
        val request = event.optJSONObject("request")
        if (request != null && !request.interactionScope(id, deviceId)) return false
        if (request?.optJSONObject("metadata")?.interactionScope(id, deviceId) == false) return false
        when (channel) {
            "maker:interaction-request" -> invalidate()
            "maker:interaction-dismissed" -> {
                val outer = event.string("requestId")
                val inner = request?.string("requestId")
                // A conflicting hint can trigger a fresh read but cannot retire a card.
                val removed = if (outer != null && inner != null && outer != inner) null else outer ?: inner
                invalidate(removed?.takeIf { it.length <= 512 })
            }
            else -> if (event.string("phase") == "needs-interaction") invalidate() else return false
        }
        return true
    }

    fun invalidate(dismissedId: String? = null) {
        if (closed) return
        revision++
        if (!dismissedId.isNullOrBlank()) {
            retireInteraction(dismissedId)
            apply(queue)
        } else disableSetup()
        refresh()
    }

    fun refresh() {
        if (closed || !current() || read?.isActive == true || submitting) return
        read = scope.launch {
            do {
                val before = revision
                try {
                    var snapshot: org.json.JSONArray? = null
                    val items = api.load(id) { raw ->
                        snapshot = raw
                        if (before == revision && !closed && current()) {
                            approvals = permissions.snapshot(id, raw)
                            val next = approvals.firstOrNull { it === permission } ?: approvals.firstOrNull()
                            if (permission !== next && next != null) permissionError = null
                            permission = next
                            val plans = reviews.snapshot(id, raw).filterNot { it.requestId in dismissed }
                            val nextPlan = plans.firstOrNull { it === plan } ?: plans.firstOrNull()
                            if (nextPlan !== plan && nextPlan != null) planError = null
                            plan = nextPlan
                            confirmationsQueue = confirmations.snapshot(id, raw).filterNot { it.requestId in dismissed }
                            val nextConfirmation = confirmationsQueue.firstOrNull { it === confirmation }
                                ?: confirmationsQueue.firstOrNull()
                            if (nextConfirmation !== confirmation) confirmationError = null
                            confirmation = nextConfirmation
                            applySetups(setups.snapshot(id, raw).filterNot { it.requestId in dismissed })
                        }
                    }
                    ensureActive()
                    if (before == revision && !closed && current()) {
                        apply(items)
                        desktopTitle = snapshot?.let { raw ->
                            desktopRequestTitle(id, raw, dismissed + queue.map { it.requestId } +
                                confirmationsQueue.map { it.requestId } + listOfNotNull(plan?.requestId, setup?.requestId))
                        }
                        desktopOnly = permissions.hasUnsupported || desktopTitle != null
                    }
                } catch (_: Exception) {
                    // Offline and legacy hosts must not lose the displayed question on a failed read.
                    ensureActive()
                }
            } while (before != revision && current() && !closed && !submitting)
        }
    }

    fun begin(batch: QuestionBatch) {
        if (closed || !current() || batch !== pending || submitting || permission != null || plan != null) return
        progress = scope.launch {
            try {
                api.begin(batch)
            } catch (_: Exception) {
                ensureActive()
                refresh()
            }
        }
    }

    suspend fun answer(batch: QuestionBatch, answers: Map<String, QuestionAnswer>): Boolean {
        if (closed || !current() || batch !== pending || submitting || permission != null || plan != null) return false
        submitting = true
        error = null
        revision++
        try {
            api.answer(batch, answers)
            if (closed || !current()) return false
            dismissed.add(batch.requestId)
            apply(queue)
            return true
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!closed && current() && batch === pending) {
                error = (e as? QuestionIssue)?.message ?: tr(R.string.question_api_unconfirmed)
            }
            return false
        } finally {
            submitting = false
            refresh()
        }
    }
}
