package dev.armyja.cindylite

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.*

/** Owned by a single open task. Incoming events invalidate reads, never become write credentials. */
internal class QuestionState(
    private val scope: CoroutineScope,
    private val id: String,
    rpc: TaskRpc,
    private val current: () -> Boolean
) {
    private var closed = false
    private val api = TaskQuestions(rpc) { !closed && current() }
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

    fun close() {
        closed = true
        read?.cancel()
        progress?.cancel()
        queue = emptyList()
        pending = null
    }

    private fun apply(items: List<QuestionBatch>) {
        queue = items.filterNot { it.requestId in dismissed }
        val previous = pending
        // An unrelated new request must not take focus from an answer being typed.
        val next = queue.firstOrNull { it.requestId == previous?.requestId } ?: queue.firstOrNull()
        if (next?.requestId != previous?.requestId || next?.questions != previous?.questions) error = null
        pending = next
    }

    fun invalidate(dismissedId: String? = null) {
        revision++
        if (!dismissedId.isNullOrBlank()) {
            dismissed.add(dismissedId)
            apply(queue)
        }
        refresh()
    }

    fun refresh() {
        if (closed || !current() || read?.isActive == true || submitting) return
        read = scope.launch {
            do {
                val before = revision
                try {
                    val items = api.load(id)
                    ensureActive()
                    if (before == revision && !closed && current()) apply(items)
                } catch (_: Exception) {
                    // Offline and legacy hosts must not lose the displayed question on a failed read.
                    ensureActive()
                }
            } while (before != revision && current() && !closed && !submitting)
        }
    }

    fun begin(batch: QuestionBatch) {
        if (closed || !current() || batch !== pending || submitting) return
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
        if (closed || !current() || batch !== pending || submitting) return false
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
