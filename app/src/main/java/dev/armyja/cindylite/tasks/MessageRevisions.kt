package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.UUID

internal class MessageActionIssue(@androidx.annotation.StringRes id: Int) : IOException(tr(id))

/** Read by database row ID, write by client ID. Neither identifier alone is a safe edit target. */
internal class MessageRevisions(private val rpc: TaskRpc) {
    private val writing = Mutex()
    private val pendingForks = mutableMapOf<Pair<String, String>, String>()

    private suspend fun guarded(block: suspend () -> Task): Task = withContext(Dispatchers.Default) {
        if (!writing.tryLock()) throw MessageActionIssue(R.string.selection_task_busy)
        try {
            block()
        } catch (error: LinkError) {
            when (error.code) {
                "SESSION_RUNNING" -> throw MessageActionIssue(R.string.selection_task_busy)
                "REWIND_TARGET_NOT_LATEST", "EDIT_NOT_LAST_MESSAGE", "MESSAGE_NOT_FOUND" -> changed()
                "NO_PRIOR_ASSISTANT", "SOURCE_NEVER_RAN", "FORK_UNSUPPORTED_HISTORY",
                "REWIND_UNSUPPORTED_HISTORY", "CODEX_FORK_STATE_UNAVAILABLE" ->
                    throw MessageActionIssue(R.string.selection_unsupported_history)
                else -> throw error
            }
        } finally {
            writing.unlock()
        }
    }

    private fun changed(): Nothing = throw MessageActionIssue(R.string.selection_message_changed)

    private suspend fun checkAnchor(task: Task, message: Message, editing: Boolean) {
        if (task.id.isBlank() || message.id.isBlank() || message.id.startsWith("pending/") ||
            message.role != "user" || message.clientId.isBlank() || !message.canFork ||
            editing && !message.canEdit) changed()
        val args = JSONArray().put(task.id).put(message.id).put(JSONObject().put("radius", 0))
        val rows = rpc.invoke("local-db:messages:around", args) as? JSONArray ?: changed()
        val row = rows.objects().singleOrNull { it.string("id") == message.id } ?: changed()
        if (row.string("sessionId") != task.id || row.message() != message) changed()
    }

    suspend fun fork(task: Task, message: Message, checkTask: suspend () -> Unit): Task = guarded {
        checkTask()
        checkAnchor(task, message, editing = false)
        val key = task.id to message.clientId
        val previous = pendingForks[key]
        val version = if (previous == null) forkVersion() else 1
        currentCoroutineContext().ensureActive()
        val child = if (version == 0) {
            rpc.invoke("maker:fork", JSONArray().put(task.id).put(message.clientId)) as? JSONObject
        } else {
            // Keep an uncertain request bound to its original ID for this connection.
            // Subsequent attempts only query status. Never replay the create.
            val requestId = previous ?: UUID.randomUUID().toString()
            val request = JSONObject().put("version", 1).put("requestId", requestId)
                .put("sourceSessionId", task.id).put("messageClientId", message.clientId)
            suspend fun requestFork(action: String): JSONObject? {
                val payload = JSONObject(request.toString()).put("action", action)
                return rpc.invoke("maker:fork", JSONArray().put(payload)) as? JSONObject
            }
            pendingForks[key] = requestId
            val reply = try {
                requestFork(if (previous == null) "create" else "status")
            } catch (e: LinkError) {
                when (e.code) {
                    "TIMEOUT", "REQUEST_TIMEOUT", "INVOKE_TIMEOUT", "RESULT_UNKNOWN", "REMOTE_RESULT_UNKNOWN" -> {
                        if (previous != null) throw e
                        currentCoroutineContext().ensureActive()
                        requestFork("status")
                    }
                    else -> {
                        if (e.code in setOf("NOT_FOUND", "INVALID_PARAMS", "PRECONDITION_FAILED",
                                "NO_PRIOR_ASSISTANT", "SOURCE_NEVER_RAN", "FORK_UNSUPPORTED_HISTORY",
                                "UNSUPPORTED_CAPABILITY", "CODEX_FORK_STATE_UNAVAILABLE")) pendingForks.remove(key)
                        throw e
                    }
                }
            }
            when (reply?.string("state")) {
                "complete" -> reply.optJSONObject("session")
                "failed", "not-sent" -> {
                    pendingForks.remove(key)
                    throw MessageActionIssue(R.string.selection_fork_failed)
                }
                else -> throw MessageActionIssue(R.string.selection_fork_unknown)
            }
        }
        if (child == null || child.string("id") == null || child.string("id") == task.id ||
            child.string("parentSessionId") != task.id || child.string("forkedAtMessageId") != message.clientId ||
            child.string("status") != "active") throw MessageActionIssue(R.string.selection_fork_unknown)
        pendingForks.remove(key)
        child.task()
    }

    private suspend fun forkVersion(): Int {
        val caps = try {
            rpc.invoke("maker:fork", JSONArray().put(JSONObject().put("action", "capabilities"))) as? JSONObject
        } catch (e: LinkError) {
            if (e.code in setOf("INVALID_PARAMS", "CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY")) return 0
            throw e
        } ?: throw MessageActionIssue(R.string.selection_unsupported_history)
        if (!caps.has("forkRequestVersion")) return 0
        if (caps.opt("forkRequestVersion") != 1) throw MessageActionIssue(R.string.selection_unsupported_history)
        return 1
    }

    /** Commit only the conversation change. The VM owns the separate, single resend. */
    suspend fun rewind(task: Task, message: Message, checkTask: suspend () -> Unit): Task = guarded {
        if (task.running || task.needsInput) throw MessageActionIssue(R.string.selection_task_busy)
        checkTask()
        checkAnchor(task, message, editing = true)
        val preview = rpc.invoke("maker:rewind:preview", JSONArray().put(task.id).put(message.clientId)) as? JSONObject
        if (preview == null || preview.opt("canRewind") != true ||
            !preview.isNull("queuedBatchMessages") && preview.optJSONArray("queuedBatchMessages")?.length() != 0 ||
            !preview.isNull("sessionId") && preview.string("sessionId") != task.id ||
            !preview.isNull("clientId") && preview.string("clientId") != message.clientId) {
            throw MessageActionIssue(R.string.selection_unsupported_history)
        }
        val projection = rpc.invoke("maker:input:get-projection", JSONArray().put(task.id)) as? JSONObject
        if (projection == null || projection.string("sessionId") != task.id ||
            projection.optJSONArray("pendingQueue")?.length() != 0 ||
            projection.optBoolean("turnInProgress") || projection.optBoolean("queueAbortPending") ||
            projection.optBoolean("queuePaused") || !projection.isNull("dispatchedInput") ||
            (projection.optJSONArray("queueInteractionLocks")?.length() ?: 0) != 0 ||
            (projection.optJSONArray("steeringQueueClientIds")?.length() ?: 0) != 0 ||
            projection.optJSONObject("queueSnapshot")?.string("dispatchClientId") != null ||
            (projection.optJSONObject("queueSnapshot")?.optJSONArray("pendingSteerClientIds")?.length() ?: 0) != 0 ||
            projection.millis("clearBoundaryMs")?.let { it != task.clearedAt } == true) {
            throw MessageActionIssue(R.string.selection_task_busy)
        }
        currentCoroutineContext().ensureActive()
        val options = JSONObject().put("requireLatestUser", true).put("allowFileRestore", false)
        val saved = rpc.invoke("maker:rewind:commit", JSONArray().put(task.id).put(message.clientId).put(options))
            as? JSONObject
        if (saved == null || saved.string("id") != task.id || saved.string("status") != "active" ||
            saved.opt("ok") == false || saved.opt("accepted") == false) {
            throw MessageActionIssue(R.string.selection_rewind_unknown)
        }
        saved.task()
    }
}
