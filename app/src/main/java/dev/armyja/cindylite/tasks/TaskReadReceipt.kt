package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal const val TASK_READ_DWELL_MS = 200L

private fun String.validReceiptKey(limit: Int) =
    length in 1..limit && none { it.isWhitespace() || it.isISOControl() }

/** The active-session snapshot and live activity event name the same opaque revision differently. */
internal fun JSONObject.taskCompletionToken(): String? =
    (opt("activityCompletionToken") as? String ?: opt("completionToken") as? String)
        ?.takeIf { it.validReceiptKey(128) }

/** Clear only terminal attention. A read receipt must never resolve a pending interaction. */
internal suspend fun TaskRpc.markTaskRead(
    sessionId: String,
    phase: String,
    completionToken: String? = null,
    current: () -> Boolean,
): Boolean {
    if (!sessionId.validReceiptKey(512) || phase != "completed" && phase != "error") return false
    val args = JSONArray().put(sessionId).put("explicit")
    if (phase == "completed" && completionToken != null) {
        // The host treats an invalid token as absent. Never silently downgrade a guarded receipt.
        if (!completionToken.validReceiptKey(128)) return false
        args.put(completionToken)
    }
    return sendReadReceipt("notification:clear-session-attention", args, current)
}

internal suspend fun TaskRpc.markScheduleRunRead(runId: String, current: () -> Boolean): Boolean {
    if (!runId.validReceiptKey(256)) return false
    return sendReadReceipt("maker:schedule:mark-run-read", JSONArray().put(runId), current)
}

/** Both methods return void, even for a superseded revision. The next activity snapshot wins. */
private suspend fun TaskRpc.sendReadReceipt(channel: String, args: JSONArray, current: () -> Boolean): Boolean {
    currentCoroutineContext().ensureActive()
    if (!current()) return false
    val receipt = invoke(channel, args)
    currentCoroutineContext().ensureActive()
    return current() && (receipt == null || receipt === JSONObject.NULL || receipt === Unit)
}
