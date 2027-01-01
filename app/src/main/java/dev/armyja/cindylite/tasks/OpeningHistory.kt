package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.LinkRecovery
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Only an unsuccessful, still-authorized head read can expose the text-only disk
 * preview. A successful empty page is authoritative, too. Never race disk with RPC. */
internal suspend fun historyFailurePreview(
    error: Exception, allowed: () -> Boolean, restore: suspend () -> List<Message>
): List<Message> {
    currentCoroutineContext().ensureActive()
    if (error.invalidatesWorkerHistory() || !LinkRecovery.retryable(error) || !allowed()) return emptyList()
    val rows = restore()
    currentCoroutineContext().ensureActive()
    return if (allowed()) rows else emptyList()
}

/** Confined to the foreground owner of a single head read. Patches can arrive after
 * the server took its snapshot but before the phone has decoded it. Fold them into
 * that snapshot before publishing. A view invalidation allows just one extra read,
 * never a wait for the end of a busy turn. */
internal class OpeningHistory(private val session: String) {
    private val patches = mutableListOf<WorkPatch>()
    private var invalid = false

    fun receive(change: TaskChange): Boolean {
        if (!change.historyOnly || change.sessionId != session) return false
        val patch = change.workPatch
        if (patch == null || patches.size >= 16) {
            patches.clear()
            invalid = true
        } else if (!invalid) patches += patch
        return true
    }

    private fun fold(page: TaskApi.HistoryPage): TaskApi.HistoryPage {
        var rows = page.messages
        for (patch in patches) {
            val updated = rows.applyWorkPatch(patch)
            if (updated == null) {
                invalid = true
                break
            }
            rows = updated
        }
        patches.clear()
        return if (rows === page.messages) page else page.copy(messages = rows)
    }

    suspend fun read(
        current: () -> Boolean, refreshLater: () -> Unit, fetch: suspend () -> TaskApi.HistoryPage
    ): TaskApi.HistoryPage {
        val first = fold(fetch())
        currentCoroutineContext().ensureActive()
        if (!invalid || !current()) return first
        invalid = false
        val refreshed = try {
            // A working page is already available. Do not hold it behind a second
            // desktop timeout when the connection is slow.
            withTimeoutOrNull(350L) { fold(fetch()) } ?: first.also { invalid = true }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e.invalidatesWorkerHistory() || !LinkRecovery.retryable(e)) throw e
            invalid = true
            first
        }
        currentCoroutineContext().ensureActive()
        if (invalid && current()) refreshLater()
        return refreshed
    }
}
