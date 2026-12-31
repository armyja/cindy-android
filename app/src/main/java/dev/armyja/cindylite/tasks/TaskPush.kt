package dev.armyja.cindylite.tasks

import org.json.JSONObject

/** A null sessionId refreshes the task list. Streaming changes can be rendered without a read. */
data class TaskChange(
    val sessionId: String?,
    val refresh: Boolean = true,
    val running: Boolean? = null,
    val text: String? = null,
    val append: Boolean = false,
    val messageId: String? = null
)

object TaskPush {
    fun parse(channel: String, payload: Any?): List<TaskChange> {
        val obj = payload as? JSONObject ?: return emptyList()
        val id = obj.string("sessionId")
        if (channel == "local-db:sessions:created") return listOf(TaskChange(null))
        if (id == null) return emptyList()
        val change = when (channel) {
            "maker:event:batch" -> {
                return obj.optJSONArray("events")?.objects()
                    ?.filter { it.string("sessionId") == id }
                    ?.mapNotNull { event(id, it) }?.toList().orEmpty()
            }
            "maker:event" -> event(id, obj)
            "maker:session-sync" -> {
                val live = event(id, obj)
                if (obj.optBoolean("resyncRequired")) live?.copy(refresh = true) ?: TaskChange(id)
                else live
            }
            "local-db:sessions:activity" -> when (obj.string("phase")) {
                "running" -> TaskChange(id, refresh = false, running = true)
                "needs-interaction" -> TaskChange(id, running = obj.optBoolean("isTurnRunning", true))
                "completed", "error" -> TaskChange(id, running = false)
                else -> null
            }
            "maker:status-changed" -> TaskChange(id, running = when (obj.string("status")) {
                "closed" -> false
                "running" -> true
                else -> null
            })
            "local-db:sessions:patched", "local-db:messages:created", "local-db:messages:deleted",
            "local-db:session:error-persisted", "maker:interaction-request",
            "maker:interaction-dismissed", "maker:input:projection" -> TaskChange(id)
            else -> null
        }
        return listOfNotNull(change)
    }

    private fun event(id: String, wrapper: JSONObject): TaskChange? {
        val event = wrapper.optJSONObject("event") ?: return null
        if (event.string("turnScope") == "background" ||
            event.optJSONObject("agentMeta")?.string("parentUuid") != null
        ) return null
        val data = event.optJSONObject("data")
        return when (event.string("type")) {
            "text" -> {
                val text = data?.opt("text") as? String
                val final = data?.optBoolean("isFinal") == true
                if (data == null || text.isNullOrEmpty() || data.optBoolean("__deviceLinkTruncated")
                    || event.optBoolean("__deviceLinkTruncated")
                ) return if (final || !text.isNullOrEmpty()) TaskChange(id) else null
                TaskChange(
                    sessionId = id,
                    refresh = final,
                    running = if (final) null else true,
                    text = text,
                    append = !final && !data.optBoolean("isFullText"),
                    messageId = wrapper.string("persistId") ?: data.string("agentMessageId")
                )
            }
            "status" -> (data?.opt("isRunning") as? Boolean)?.let {
                TaskChange(id, refresh = !it, running = it)
            }
            "done", "error" -> TaskChange(id, running = false)
            "ask_user", "plan_review" -> TaskChange(id)
            else -> null
        }
    }
}
