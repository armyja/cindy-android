package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.net.LinkError
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant

enum class TaskAction { PIN, UNPIN, COMPLETE, REOPEN }

/** One standalone patch on the selected desktop. Completing in place keeps the task active. */
suspend fun TaskRpc.changeTask(task: Task, action: TaskAction): Task {
    val patch = JSONObject()
    when (action) {
        TaskAction.PIN -> patch.put("pinnedAt", Instant.ofEpochMilli(System.currentTimeMillis()).toString())
        TaskAction.UNPIN -> patch.put("pinnedAt", JSONObject.NULL)
        TaskAction.COMPLETE -> patch.put("inboxHandled",
            task.activityAt?.let { Instant.ofEpochMilli(it).toString() } ?: JSONObject.NULL)
        TaskAction.REOPEN -> {
            val handled = task.inboxHandledAt?.takeIf { task.manuallyCompleted }
                ?: throw IOException(tr(R.string.task_action_task_updated))
            patch.put("inboxHandled", JSONObject().put("reopen", Instant.ofEpochMilli(handled).toString()))
        }
    }
    val reply = try {
        invoke("local-db:sessions:patch-meta", JSONArray().put(task.id).put(patch)) as? JSONObject
    } catch (e: LinkError) {
        when (e.code) {
            "PRECONDITION_FAILED" -> throw IOException(tr(R.string.task_action_state_changed), e)
            "INVALID_PARAMS" -> throw IOException(tr(R.string.task_action_unsupported), e)
            else -> throw e
        }
    }
    fun unconfirmed(): Nothing = throw IOException(tr(R.string.task_action_unconfirmed))
    if (reply == null || reply.string("id") != task.id ||
        reply.string("status")?.let { it != "active" } == true) unconfirmed()
    // Preserve the list's preview, buddy and attention overlays, which are absent on a patch reply.
    return when (action) {
        TaskAction.PIN -> task.copy(pinnedAt = reply.millis("pinnedAt") ?: unconfirmed())
        TaskAction.UNPIN -> {
            if (!reply.has("pinnedAt") || !reply.isNull("pinnedAt")) unconfirmed()
            task.copy(pinnedAt = null)
        }
        TaskAction.COMPLETE -> {
            val handled = reply.millis("inboxHandledAt") ?: unconfirmed()
            val activity = reply.millis("lastActivityAt") ?: reply.millis("userSendAt") ?: task.activityAt
            if (activity != task.activityAt || (activity != null && handled < activity)) unconfirmed()
            task.copy(inboxHandledAt = handled)
        }
        TaskAction.REOPEN -> {
            if (!reply.has("inboxHandledAt") || !reply.isNull("inboxHandledAt")) unconfirmed()
            task.copy(inboxHandledAt = null)
        }
    }
}
