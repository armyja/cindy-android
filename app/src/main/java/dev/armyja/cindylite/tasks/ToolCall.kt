package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Keep the tool payload separate from the text used by the timeline and copy-message action. */
data class ToolCall(
    val rowId: String,
    val useId: String?,
    val name: String,
    val input: String?,
    val inputPartial: Boolean = false,
    val result: ToolResult? = null,
    val mcpToolName: String? = null,
    val toolSummary: String? = if (inputPartial) null else extractToolSummary(name, input)
) {
    override fun toString() = "ToolCall(redacted)"
}

data class ToolResult(
    val rowId: String,
    val text: String?,
    val partial: Boolean = false,
    val failed: Boolean? = null,
    val createdAt: Long? = null
) {
    override fun toString() = "ToolResult(redacted)"
}

private fun JSONObject.useId() = string("toolUseId") ?: optJSONObject("content")?.string("toolUseId")
private fun JSONObject.topLevel() = optJSONObject("agentMeta")?.string("parentUuid") == null
private fun JSONObject.truncated() = optJSONObject("agentMeta")?.optBoolean("remoteContentTruncated") == true
private fun Any?.body() = if (this == null || this === JSONObject.NULL) null else toString()

internal fun JSONObject.toolCall(preview: Boolean = true): ToolCall? {
    if (string("role") != "tool_use" || !topLevel()) return null
    val fields = optJSONObject("content") ?: return null
    val rawInput = fields.opt("input")
    val input = rawInput.body()
    val limit = if (preview) 4096 else 512 * 1024
    val mcpToolName = fields.string("mcpToolName")
    val name = fields.string("toolName") ?: mcpToolName ?: return null
    val remotePartial = isRemoteInputPartial(this, fields)
    val partial = remotePartial || (input?.length ?: 0) > limit
    val summary = if (remotePartial) null else extractToolSummary(name, rawInput)
    return ToolCall(
        string("id") ?: return null, useId(), name,
        input?.take(limit), partial,
        mcpToolName = mcpToolName,
        toolSummary = summary
    )
}

internal fun JSONObject.toolResult(preview: Boolean = true): ToolResult? {
    if (string("role") != "tool_result" || !topLevel()) return null
    val meta = optJSONObject("agentMeta")
    val text = opt("content").body()
    val limit = if (preview) 8192 else 512 * 1024
    return ToolResult(
        string("id") ?: return null, text?.take(limit),
        truncated() || meta?.optBoolean("mobileToolResultProjected") == true ||
            (text?.length ?: 0) > limit || text?.endsWith("[tool result truncated: stored first 8KB]") == true ||
            text?.take(200)?.contains("\"tool_result_compacted\"") == true,
        meta?.opt("toolResultIsError") as? Boolean,
        millis("createdAt")
    )
}

/** Results may arrive out of order. Only legacy pairs with neither ID use immediate adjacency. */
internal fun visibleMessages(rows: List<JSONObject>, decode: (JSONObject) -> Message? = { it.message() }): List<Message> {
    val owner = mutableMapOf<String, Int>()
    val results = mutableMapOf<Int, JSONObject>()
    val ambiguous = hashSetOf<String>()
    for ((index, row) in rows.withIndex()) {
        if (!row.topLevel()) continue
        val id = row.useId() ?: continue
        when (row.string("role")) {
            "tool_use" -> if (owner.put(id, index) != null) ambiguous.add(id)
            "tool_result" -> owner[id]?.let { if (results.put(it, row) != null) ambiguous.add(id) }
        }
    }
    return rows.mapIndexedNotNull { index, row ->
        val message = decode(row) ?: return@mapIndexedNotNull null
        val call = message.tool ?: return@mapIndexedNotNull message
        val output = if (call.useId != null) results[index]
            else rows.getOrNull(index + 1)?.takeIf { it.useId() == null }
        val result = output?.toolResult()
        val images = if (result == null || result.failed == true) emptyList()
            else generatedImages(call.name, output.opt("content"))
        val files = if (result == null || result.failed == true || call.useId in ambiguous) emptyList()
            else deliveredFiles(row, output)
        message.copy(tool = call.copy(result = result), taskImages = images, deliveredFiles = files,
            attachments = if (result != null && result.failed != true && call.useId !in ambiguous)
                generatedVideos(output.opt("content")) else emptyList(),
            pictureSizes = pictureSizes(output?.opt("content"), images, tool = true))
    }.distinctBy { it.id }
}

/** Around uses the database row ID. Never bind an adjacent parallel invocation's output. */
internal suspend fun TaskRpc.readToolDetails(sessionId: String, call: ToolCall): ToolCall =
    withContext(Dispatchers.Default) {
        suspend fun around(rowId: String, radius: Int = 0): List<JSONObject> {
            val args = JSONArray().put(sessionId).put(rowId).put(JSONObject().put("radius", radius))
            val rows = invoke("local-db:messages:around", args) as? JSONArray
                ?: throw IOException(tr(R.string.lite_tool_details_failed))
            return rows.objects().filter { it.string("sessionId") == sessionId && it.topLevel() }.toList()
        }
        fun invalid(): Nothing = throw IOException(tr(R.string.lite_tool_changed))
        var updated = call
        // A result may have landed on the other side of a paginated history boundary.
        val search = call.result == null && call.useId != null
        if (call.inputPartial || call.input == null || search) {
            val rows = around(call.rowId, if (search) 16 else 0)
            val anchor = rows.singleOrNull { it.string("id") == call.rowId } ?: invalid()
            val request = anchor.toolCall(preview = false) ?: invalid()
            if (request.useId != call.useId || request.name != call.name) invalid()
            if (request.input != null && (!request.inputPartial || request.input.length > call.input.orEmpty().length)) {
                updated = request.copy(result = call.result)
            }
            if (search) {
                val result = rows.drop(rows.indexOf(anchor) + 1)
                    .takeWhile { it.string("role") != "tool_use" || it.useId() != call.useId }.lastOrNull {
                    it.string("role") == "tool_result" && it.useId() == call.useId
                }
                updated = updated.copy(result = result?.toolResult(preview = false))
            }
        }
        val old = call.result
        if (old != null && (old.partial || old.text == null)) {
            val row = around(old.rowId).singleOrNull { it.string("id") == old.rowId } ?: invalid()
            if (row.useId() != call.useId) invalid()
            val full = row.toolResult(preview = false) ?: invalid()
            if (!full.partial || full.text.orEmpty().length > old.text.orEmpty().length) {
                updated = updated.copy(result = full)
            }
        }
        updated
    }
