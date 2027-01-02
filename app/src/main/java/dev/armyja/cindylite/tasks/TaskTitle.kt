package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal const val TASK_TITLE_LIMIT = 128

internal open class TaskTitleIssue(message: String) : IOException(message)
internal class TaskTitleConflict(val current: String) : TaskTitleIssue(tr(R.string.task_title_conflict))

internal fun String.isTaskTitle(): Boolean =
    isNotBlank() && length <= TASK_TITLE_LIMIT && none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

private suspend fun TaskRpc.checkTitle(task: Task) {
    currentCoroutineContext().ensureActive()
    if (task.id.isBlank()) throw TaskTitleIssue(tr(R.string.task_reopen))
    val row = invoke("local-db:sessions:get", JSONArray().put(task.id)) as? JSONObject
    val companion = row?.optJSONObject("companion")
    val role = companion?.string("role")
    if (row == null || row.string("id") != task.id || row.string("status") != "active" ||
        !row.isNull("hiddenAt") || !row.isNull("orcaRemoteLead") || row.string("orcaRole") == "worker" ||
        row.string("source") == "review" || role == "home" || role == "canonical" ||
        row.string("source") == "side-chat" && row.opt("sideChatPromoted") != true ||
        row.string("source") == "bot" && (companion?.string("id") == null ||
            role !in setOf("routine", "channel", "group"))) {
        throw TaskTitleIssue(tr(R.string.task_rename_unavailable))
    }
    if (!row.has("title") || !row.isNull("title") && row.opt("title") !is String)
        throw TaskTitleIssue(tr(R.string.task_title_unknown))
    val current = row.string("title") ?: tr(R.string.task_untitled)
    if (current != task.title) throw TaskTitleConflict(current)
    currentCoroutineContext().ensureActive()
}

/** The host reads conversation material for this request and returns a suggestion only. */
internal suspend fun TaskRpc.suggestTaskTitle(task: Task): String {
    checkTitle(task)
    val reply = invoke("maker:regenerate-title", JSONArray().put(JSONObject().put("sessionId", task.id))) as? JSONObject
    val title = reply?.string("title")?.trim()
    if (reply == null || title == null || !title.isTaskTitle() || !reply.optBoolean("ok", true) ||
        reply.has("sessionId") && reply.string("sessionId") != task.id)
        throw TaskTitleIssue(tr(R.string.task_title_suggestion_failed))
    return title
}

internal suspend fun TaskRpc.renameTask(task: Task, draft: String): String {
    val title = draft.trim()
    if (!title.isTaskTitle()) throw TaskTitleIssue(trCount(R.plurals.task_title_invalid, TASK_TITLE_LIMIT))
    // patch-meta has no compare-and-set field. Check immediately before the single write.
    checkTitle(task)
    if (title == task.title) return title
    val reply = invoke("local-db:sessions:patch-meta",
        JSONArray().put(task.id).put(JSONObject().put("title", title))) as? JSONObject
    if (reply == null || reply.string("id") != task.id || reply.string("title") != title ||
        !reply.optBoolean("ok", true) || reply.string("status")?.let { it != "active" } == true)
        throw TaskTitleIssue(tr(R.string.task_title_unconfirmed))
    return title
}
