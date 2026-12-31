package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal const val TASK_TITLE_LIMIT = 128

internal open class TaskTitleIssue(message: String) : IOException(message)
internal class TaskTitleConflict(val current: String) : TaskTitleIssue("任务标题已在其他设备修改")

internal fun String.isTaskTitle(): Boolean =
    isNotBlank() && length <= TASK_TITLE_LIMIT && none { it.isISOControl() || it == '\u2028' || it == '\u2029' }

private suspend fun TaskRpc.checkTitle(task: Task) {
    currentCoroutineContext().ensureActive()
    if (task.id.isBlank()) throw TaskTitleIssue("请重新打开任务")
    val row = invoke("local-db:sessions:get", JSONArray().put(task.id)) as? JSONObject
    val companion = row?.optJSONObject("companion")
    val role = companion?.string("role")
    if (row == null || row.string("id") != task.id || row.string("status") != "active" ||
        !row.isNull("hiddenAt") || !row.isNull("orcaRemoteLead") || row.string("orcaRole") == "worker" ||
        row.string("source") == "review" || role == "home" || role == "canonical" ||
        row.string("source") == "side-chat" && row.opt("sideChatPromoted") != true ||
        row.string("source") == "bot" && (companion?.string("id") == null ||
            role !in setOf("routine", "channel", "group"))) {
        throw TaskTitleIssue("当前任务无法改名，请重新打开任务")
    }
    if (!row.has("title") || !row.isNull("title") && row.opt("title") !is String)
        throw TaskTitleIssue("无法核对原标题，请刷新任务")
    val current = row.string("title") ?: "未命名任务"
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
        throw TaskTitleIssue("电脑未生成可用标题，可手动编辑或稍后重试")
    return title
}

internal suspend fun TaskRpc.renameTask(task: Task, draft: String): String {
    val title = draft.trim()
    if (!title.isTaskTitle()) throw TaskTitleIssue("请输入 1 到 $TASK_TITLE_LIMIT 个字符的单行标题")
    // patch-meta has no compare-and-set field. Check immediately before the single write.
    checkTitle(task)
    if (title == task.title) return title
    val reply = invoke("local-db:sessions:patch-meta",
        JSONArray().put(task.id).put(JSONObject().put("title", title))) as? JSONObject
    if (reply == null || reply.string("id") != task.id || reply.string("title") != title ||
        !reply.optBoolean("ok", true) || reply.string("status")?.let { it != "active" } == true)
        throw TaskTitleIssue("未能确认保存结果，请刷新任务查看")
    return title
}
