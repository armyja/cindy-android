package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class Buddy(val id: String, val name: String, val detail: String, val sessionId: String? = null)
data class Attention(val taskId: String, val text: String, val kind: String)

/** Read-only views of the selected desktop. Limit reads to its public, mobile-visible roster. */
class WorkspaceApi(private val rpc: TaskRpc) {
    suspend fun buddies(): List<Buddy> {
        val client = JSONObject().put("protocolVersion", 1).put("locale", "zh-CN")
            .put("primitives", JSONArray(listOf("status", "session-link")))
        val request = JSONObject().put("collectionId", "teammates").put("client", client).put("limit", 200)
        val reply = rpc.invoke("maker:remote-resources:list", JSONArray().put(request)) as? JSONObject
        val items = reply?.takeIf { it.string("collectionId") == "teammates" }?.optJSONArray("items")
            ?: throw IOException("无法读取电脑上的伙伴列表")
        return items.objects().mapNotNull { item ->
            val ref = item.optJSONObject("ref") ?: return@mapNotNull null
            if (ref.string("collectionId") != "teammates" || ref.string("kind") != "bot") return@mapNotNull null
            val id = ref.string("id") ?: return@mapNotNull null
            val display = item.optJSONObject("display") ?: return@mapNotNull null
            val name = display.localized("title") ?: return@mapNotNull null
            // A following link points to a task watched by the buddy, not its conversation.
            val conversation = item.optJSONArray("links")?.objects()
                ?.filter { it.string("rel") == "conversation" }
                ?.mapNotNull { it.optJSONObject("target") }
                ?.firstOrNull { it.string("kind") == "session" }?.string("sessionId")
            val activity = display.optJSONObject("teammateActivity")
            val status = when {
                activity?.optBoolean("hasPendingChoice") == true -> "等待选择"
                else -> when (activity?.string("phase")) {
                    "needs-interaction" -> "等待回复"
                    "running" -> "进行中"
                    "error" -> "需要关注"
                    else -> display.optJSONObject("status")?.localized("label")
                }
            }
            val description = display.localized("subtitle") ?: display.localized("preview")
            Buddy(id, name.take(120), listOfNotNull(status, description).distinct().joinToString(" · ").take(200),
                conversation)
        }.distinctBy { it.id }.toList()
    }

    /** One activity snapshot covers all active sessions, including tasks outside the first page. */
    suspend fun pending(): List<Attention> {
        val options = JSONObject().put("summary", true).put("snapshotVersion", 2)
        val result = rpc.invoke("maker:list-active", JSONArray().put(options))
        val rows = result as? JSONArray ?: (result as? JSONObject)
            ?.takeIf { it.string("format") == "active-sessions-v2" }?.optJSONArray("sessions")
            ?: throw IOException("无法读取电脑上的任务状态")
        return rows.objects().mapNotNull { row ->
            val id = row.string("sessionId") ?: return@mapNotNull null
            val phase = row.string("activityPhase") ?: return@mapNotNull null
            if (phase != "needs-interaction" && !row.optBoolean("activityAttention")) return@mapNotNull null
            val text = when (phase) {
                "needs-interaction" -> "等待回复或确认"
                "error" -> "任务执行出错"
                "completed" -> "有新的任务结果"
                else -> return@mapNotNull null
            }
            Attention(id, row.string("activityCurrentActionSummary")?.take(120) ?: text, phase)
        }.distinctBy { it.taskId }.sortedBy { it.kind != "needs-interaction" }.toList()
    }

    private fun JSONObject.localized(key: String): String? {
        string(key)?.let { return it }
        val value = optJSONObject(key) ?: return null
        return value.optJSONObject("translations")?.string("zh-CN") ?: value.string("fallback")
    }
}
