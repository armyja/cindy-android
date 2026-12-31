package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.time.format.DateTimeParseException

data class Task(
    val id: String,
    val title: String,
    val workingDir: String?,
    val agent: String,
    val model: String,
    val updatedAt: Long,
    val running: Boolean,
    val preview: String,
    val providerId: String? = null,
    val effort: String? = null,
    val needsInput: Boolean = false,
    val completed: Boolean = false,
    val buddyId: String? = null,
    val buddyName: String? = null,
    val avatar: String? = null
)

data class Message(
    val id: String,
    val role: String,
    val text: String,
    val createdAt: Long,
    val clientId: String = "",
    val author: String? = null
)

// JSONObject.optString may return the literal string "null" for a JSON null on Android.
internal fun JSONObject.string(key: String): String? =
    (opt(key) as? String)?.takeIf { it.isNotBlank() }

internal fun JSONObject.avatarValue(): String? = optJSONObject("avatar")?.string("value")
    ?.takeIf { it.length <= 768 * 1024 }?.trim()

internal fun JSONObject.millis(key: String): Long? {
    return when (val value = opt(key)) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull() ?: try {
            Instant.parse(value).toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        } catch (_: ArithmeticException) {
            null
        }
        else -> null
    }
}

internal fun JSONObject.task(): Task {
    val agent = string("agentKind")
    val started = millis("activeTurnStartedAt")
    val ended = millis("lastTurnEndedAt") ?: 0
    val cleared = millis("clearedAt") ?: 0
    val unfinished = started != null && started > maxOf(ended, cleared)
    val interrupted = unfinished && started == millis("interruptedTurnStartedAt")
    val waiting = optBoolean("orcaHasPendingQuestion") ||
        (interrupted && started == millis("interruptedAwaitingAnswerAt"))
    // A task may have been delegated by a different bot from the one executing it.
    val teammate = optJSONObject("taskTeammate")?.takeIf { it.string("id") != null }
    val creator = optJSONObject("createdBySession")
    val buddyId = teammate?.string("id") ?: optJSONObject("companion")?.string("id")
        ?: creator?.string("botId")
    val creatorName = creator?.takeIf { buddyId != null && it.string("botId") == buddyId }
        ?.string("botName")
    return Task(
        id = string("id") ?: throw IOException("电脑返回的任务缺少编号"),
        title = string("title") ?: "未命名任务",
        workingDir = if (string("workspaceKind") == "dialogue") null else string("workingDir"),
        agent = if (agent == "cc") "claude-code" else agent.orEmpty(),
        model = string("model").orEmpty(),
        updatedAt = millis("updatedAt") ?: millis("createdAt") ?: 0L,
        running = unfinished && !interrupted,
        preview = (string("preview") ?: string("summary")).orEmpty().take(300),
        providerId = string("providerId"),
        effort = string("effort"),
        needsInput = waiting,
        completed = !unfinished && !waiting && ended > cleared && ended >= (millis("userSendAt") ?: 0),
        buddyId = buddyId,
        buddyName = teammate?.string("name") ?: creatorName,
        avatar = teammate?.avatarValue()
    )
}

internal fun JSONArray.objects(): Sequence<JSONObject> =
    (0 until length()).asSequence().mapNotNull { optJSONObject(it) }

internal fun JSONObject.message(): Message? {
    val id = string("id") ?: return null
    val role = string("role") ?: return null
    val content = opt("content")
    val fields = content as? JSONObject
    val meta = optJSONObject("agentMeta")
    if (meta?.string("parentUuid") != null) return null
    val body = when (role) {
        "user", "assistant" -> extractText(content)
        "tool_use" -> fields?.string("toolName")?.let { "使用工具 · " + it.take(80) }
        "error" -> extractText(content) ?: "执行出错，请在电脑上查看详情"
        "ask_user", "plan_review" -> {
            val prompt = fields?.string("question") ?: fields?.optJSONArray("questions")
                ?.objects()?.mapNotNull { it.string("question") }?.joinToString("\n")
            listOfNotNull(prompt, "请在 Cindy 官方客户端查看并处理此请求").joinToString("\n")
        }
        else -> null
    }?.takeIf { it.isNotBlank() } ?: return null
    val displayRole = if (role == "user" || role == "assistant" || role == "error") role else "system"
    return Message(id, displayRole, body, millis("createdAt") ?: 0, string("clientId").orEmpty())
}

// Only render visible chat blocks. Arbitrary nested objects may contain tool inputs, raw
// files or reasoning, none of which should become chat text via a JSON dump.
private fun extractText(value: Any?, depth: Int = 0): String? {
    if (depth > 4) return null
    return when (value) {
        is String -> value
        is JSONArray -> (0 until value.length()).mapNotNull { index ->
            extractText(value.opt(index), depth + 1)?.takeIf { it.isNotBlank() }
        }.joinToString("\n").ifBlank { null }
        is JSONObject -> when (value.string("type")) {
            null, "text", "input_text", "output_text", "error", "message" ->
                value.string("text") ?: value.string("message") ?: value.string("error")
                ?: extractText(value.opt("content"), depth + 1)
                ?: if ((value.optJSONArray("images")?.length() ?: 0) > 0 ||
                    (value.optJSONArray("files")?.length() ?: 0) > 0
                ) "［附件］" else null
            "image", "input_image", "image_url" -> "［图片］"
            else -> null
        }
        else -> null
    }
}
