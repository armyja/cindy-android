package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder

internal enum class TaskMenuAction(val status: String) {
    ARCHIVE("archived"), RESTORE("active"), DELETE("deleted")
}

/** Match Cindy's link grammar, including punctuation that Markdown might trim. */
internal fun taskLink(sessionId: String, deviceId: String, messageId: String? = null): String? {
    if (sessionId.length.toLong() + deviceId.length + messageId.orEmpty().length > 8192) return null
    fun part(id: String) = URLEncoder.encode(id, "UTF-8")
        .replace("+", "%20").replace(".", "%2E").replace("*", "%2A").replace("%7E", "~")
    val link = "cindy://session/${part(sessionId)}?device=${part(deviceId)}" +
        messageId?.let { "&message=${part(it)}" }.orEmpty()
    return link.takeIf { parseTaskReference(it) == TaskReference(sessionId, deviceId, messageId = messageId) }
}

private fun menuChanged(): Nothing = throw IOException(tr(R.string.task_action_task_updated))

/** The caller owns the link to the selected computer and the confirmation UI. */
internal suspend fun TaskRpc.applyTaskMenu(task: Task, action: TaskMenuAction) {
    currentCoroutineContext().ensureActive()
    val expected = if (task.archived) "archived" else "active"
    if (task.id.isBlank() || task.id.length > 512 || action.status == expected) menuChanged()
    // patch-meta has no atomic version check. Recheck the identity just before the write.
    val row = invoke("local-db:sessions:get", JSONArray().put(task.id)) as? JSONObject ?: menuChanged()
    if (row.string("id") != task.id || row.string("status") != expected || row.string("source") == null ||
        !row.isTaskSource(expected) || row.opt("sideChatClosePending") == true ||
        !row.has("title") || !row.isNull("title") && row.opt("title") !is String) menuChanged()
    val latest = row.task()
    if (latest.title != task.title) menuChanged()
    if (action == TaskMenuAction.ARCHIVE && latest.running) throw IOException(tr(R.string.menu_api_busy))
    if (action == TaskMenuAction.DELETE && (
            latest.running && !task.running || latest.clearedAt != task.clearedAt ||
                latest.activityAt != task.activityAt
            )) menuChanged()

    val patch = JSONObject().put("status", action.status)
    if (action == TaskMenuAction.DELETE && row.opt("sideChatPromoted") == true) {
        // A promoted follow-up must still be an independent task at the time of deletion.
        patch.put("deleteTarget", "task")
    }
    currentCoroutineContext().ensureActive()
    val receipt = try {
        invoke("local-db:sessions:patch-meta", JSONArray().put(task.id).put(patch))
    } catch (error: IOException) {
        if (error is LoginRequired) throw error
        if (error is LinkError) {
            if (error.message.orEmpty().contains("Task is still running or preparing to run and cannot be archived.")) {
                throw IOException(tr(R.string.menu_api_busy), error)
            }
            when (error.code) {
                "TIMEOUT", "REQUEST_TIMEOUT", "INVOKE_TIMEOUT", "RESULT_UNKNOWN",
                "REMOTE_RESULT_UNKNOWN", "PAYLOAD_TOO_LARGE" -> Unit
                else -> throw error
            }
        }
        if (action != TaskMenuAction.DELETE) throw IOException(tr(R.string.task_action_unconfirmed), error)
        null
    }
    currentCoroutineContext().ensureActive()
    if (receipt.confirmsStatus(task.id, action.status)) return
    if (action != TaskMenuAction.DELETE) throw IOException(tr(R.string.task_action_unconfirmed))

    // An absent task in the ordinary list could just be archived. Only a positive
    // deletion receipt for this ID is conclusive. Never replay the write.
    val status = try {
        invoke("local-db:sessions:delete-status:v1", JSONArray().put(task.id))
    } catch (error: IOException) {
        if (error is LoginRequired || error is LinkError && error.code in setOf(
                "ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED", "PERMISSION_DENIED"
            )) throw error
        throw IOException(tr(R.string.menu_api_delete_unknown), error)
    }
    currentCoroutineContext().ensureActive()
    if (!status.confirmsStatus(task.id, action.status)) throw IOException(tr(R.string.menu_api_delete_unknown))
}

private fun Any?.confirmsStatus(id: String, status: String): Boolean =
    this is JSONObject && string("id") == id && string("status") == status &&
        (!has("ok") || opt("ok") == true) && isNull("error")
