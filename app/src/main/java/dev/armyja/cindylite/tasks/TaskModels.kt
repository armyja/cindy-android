package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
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
    val avatar: String? = null,
    val pinnedAt: Long? = null,
    val inboxHandledAt: Long? = null,
    val activityAt: Long? = null,
    val clearedAt: Long = 0,
    val startedAt: Long? = null,
    val estimatedStart: Boolean = false,
    val contextTokens: Long? = null,
    val contextWindow: Long? = null,
    val archived: Boolean = false,
    val orcaRole: String? = null,
    val workerRunning: Boolean = false,
    // A locally resolved tool action must never become a persisted board preview.
    internal val transientToolPreview: Boolean = false
) {
    override fun toString() = "Task(redacted)"

    val contextPercent: Int? get() {
        val used = contextTokens?.takeIf { it >= 0 } ?: return null
        val capacity = contextWindow?.takeIf { it > 0 } ?: return null
        return Math.round(used.toDouble() / capacity * 100).coerceIn(0, 100).toInt()
    }
    // A turn finishing is independent of the user's explicit inbox acknowledgement.
    // Newer activity reopens a previously handled task on all devices.
    val manuallyCompleted: Boolean
        get() = inboxHandledAt != null && (activityAt == null || inboxHandledAt >= activityAt)
}

/** The desktop can patch either field independently, and a JSON null explicitly clears it. */
data class TaskContextPatch(
    val contextTokens: Long? = null,
    val contextWindow: Long? = null,
    val hasTokens: Boolean = contextTokens != null,
    val hasWindow: Boolean = contextWindow != null
)

internal fun Task.withContextPatch(change: TaskChange): Task {
    val patch = change.context?.takeIf { change.sessionId == id } ?: return this
    val used = if (patch.hasTokens) patch.contextTokens else contextTokens
    val capacity = if (patch.hasWindow) patch.contextWindow else contextWindow
    if (used == contextTokens && capacity == contextWindow) return this
    return copy(contextTokens = used, contextWindow = capacity)
}

data class Message(
    val id: String,
    val role: String,
    val text: String,
    val createdAt: Long,
    val clientId: String = "",
    val author: String? = null,
    val tool: ToolCall? = null,
    val imageIds: List<String> = emptyList(),
    val canFork: Boolean = false,
    val canEdit: Boolean = false,
    val mediaLabels: Map<String, String> = emptyMap(),
    // Peer blobs and cloud chat media IDs belong to different transports.
    val taskImages: List<String> = emptyList(),
    val deliveredFiles: List<DeliveredFile> = emptyList(),
    val orcaSenderSessionId: String? = null,
    val pictureSizes: Map<String, PictureSize> = emptyMap(),
    val automation: AutomationOrigin? = null,
    val sessionOrigin: SessionOrigin? = null,
    val work: HistoryWork? = null,
    val attachments: List<MessageAttachment> = emptyList()
)

// JSONObject.optString may return the literal string "null" for a JSON null on Android.
internal fun JSONObject.string(key: String): String? =
    (opt(key) as? String)?.takeIf { it.isNotBlank() }

internal fun JSONObject.avatarValue(): String? = optJSONObject("avatar")?.string("value")
    ?.takeIf { it.length <= 768 * 1024 }?.trim()

internal fun JSONObject.contextNumber(key: String): Long? =
    (opt(key) as? Number)?.toDouble()?.takeIf {
        it >= 0 && it <= 9_007_199_254_740_991.0 && it % 1.0 == 0.0
    }?.toLong()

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
        id = string("id") ?: throw IOException(tr(R.string.lite_missing_task_id)),
        title = string("title") ?: tr(R.string.task_untitled),
        workingDir = if (string("workspaceKind") == "dialogue") null else string("workingDir"),
        agent = if (agent == "cc") "claude-code" else agent.orEmpty(),
        model = string("model").orEmpty(),
        updatedAt = millis("updatedAt") ?: millis("createdAt") ?: 0L,
        running = unfinished && !interrupted,
        preview = previewLine(string("preview").orEmpty()),
        providerId = string("providerId"),
        effort = string("effort"),
        needsInput = waiting,
        archived = string("status") == "archived",
        completed = !unfinished && !waiting && ended > cleared && ended >= (millis("userSendAt") ?: 0),
        buddyId = buddyId,
        buddyName = teammate?.string("name") ?: creatorName,
        avatar = teammate?.avatarValue(),
        pinnedAt = millis("pinnedAt"),
        inboxHandledAt = millis("inboxHandledAt"),
        activityAt = millis("lastActivityAt") ?: millis("userSendAt"),
        clearedAt = cleared,
        startedAt = started?.takeIf { unfinished && !interrupted && it > 0 },
        contextTokens = contextNumber("contextTokens"),
        contextWindow = contextNumber("contextWindow"),
        orcaRole = string("orcaRole")
    )
}

internal fun JSONArray.objects(): Sequence<JSONObject> =
    (0 until length()).asSequence().mapNotNull { optJSONObject(it) }

internal fun JSONObject.message(): Message? {
    val id = string("id") ?: return null
    val role = string("role") ?: return null
    val raw = opt("content")
    val stored = if (role == "user") attachmentObject(opt("persistedContent")) else null
    val content = if (role == "user") attachmentObject(raw) ?: raw.takeUnless { isNull("content") } ?: stored else raw
    val fields = content as? JSONObject
    val meta = optJSONObject("agentMeta")
    if (meta?.string("parentUuid") != null) return null
    val tool = if (role == "tool_use") toolCall() else null
    val images = if (role == "assistant") assistantImages(content) else emptyList()
    val orca = if (role == "user") orcaMessage(meta, extractText(content)) else null
    val automation = if (role == "user" && orca == null) meta?.optJSONObject("origin")?.automationOrigin() else null
    val sessionOrigin = if (role == "user" && orca == null && automation == null) meta?.sessionOrigin() else null
    val attachments = if (role == "user" && orca == null && automation == null && sessionOrigin == null &&
        (isNull("agentMeta") || meta?.isOwnerInput() == true)) {
        val session = string("sessionId").orEmpty()
        fields?.userFiles(session).orEmpty().ifEmpty { stored?.userFiles(session).orEmpty() }
    } else emptyList()
    val body = (if (orca != null) orca.body else when (role) {
        "user", "assistant" -> if (attachments.isNotEmpty() && fields != null && fields.string("text") == null &&
            fields.isNull("message") && fields.isNull("content")) "" else extractText(content)
        "tool_use" -> tool?.let { tr(R.string.lite_tool_prefix, it.name.take(80)) }
        "error" -> extractText(content) ?: tr(R.string.lite_execution_failed)
        "plan_review" -> tr(R.string.plan_review_title)
        "ask_user" -> {
            fields?.string("question") ?: fields?.optJSONArray("questions")
                ?.objects()?.mapNotNull { it.string("question") }?.joinToString("\n")
        }
        else -> null
    })?.takeIf { it.isNotBlank() } ?: if (images.isNotEmpty() || attachments.isNotEmpty()) "" else return null
    val displayRole = when {
        orca != null -> orca.role
        sessionOrigin != null -> "session"
        role == "user" || role == "assistant" || role == "error" -> role
        else -> "system"
    }
    val client = string("clientId").orEmpty()
    val own = automation == null && orca == null && sessionOrigin == null && role == "user" && client.isNotBlank() && !id.startsWith("pending/") &&
        !client.startsWith("question-reply:") && !client.startsWith("remote-exec-bg:") &&
        !client.startsWith("plugin-task:") && !client.startsWith("input-handoff-result:") &&
        !client.startsWith("bot-authorization-resume:") &&
        !body.startsWith("[UI_ACTION_TRIGGER]") && !optBoolean("isStreaming") && isNull("rewindAt") &&
        (content is String || fields?.string("text") == body) &&
        (isNull("agentMeta") || meta != null && meta.isOwnerInput())
    val buddies = if (displayRole == "user" && automation == null) restoreBuddies(body,
        fields?.optJSONArray("agentReferences") ?: optJSONArray("agentReferences")) else null
    return Message(id, displayRole, buddies?.first ?: body, millis("createdAt") ?: 0, client, author = orca?.author, tool = tool,
        taskImages = images, pictureSizes = pictureSizes(content, images),
        attachments = attachments, canFork = own,
        canEdit = own && attachments.isEmpty() && buddies == null && (fields == null || fields.isPlainInput()),
        orcaSenderSessionId = orca?.senderSessionId, automation = automation, sessionOrigin = sessionOrigin)
}

// A user row may also be automation, a forwarded instruction or another member.
private fun JSONObject.isOwnerInput(): Boolean =
    !optBoolean("remoteContentTruncated") && !optBoolean("synthetic") && !optBoolean("autoResume") &&
        (isNull("origin") || optJSONObject("origin")?.string("kind") == "desktop") &&
        isNull("sourcePlugin") && isNull("imSource") && isNull("hookSource") && isNull("sharedTaskAuthor") &&
        isNull("originalSyntheticTrigger") && isNull("peerInbox") && isNull("channelGuestInput") &&
        isNull("botTaskCoordination") && isNull("feishuGuestScope") &&
        isNull("queuedBatchHeadClientId") && isNull("systemCardType")

// Resending plain text must not silently drop attachments, quotes or special commands.
private fun JSONObject.isPlainInput(): Boolean = !optBoolean("quotesEncoded") && isNull("replyQuote") &&
    listOf("files", "images", "attachments", "sessionReferences", "agentReferences",
        "slashCommandRanges", "pastedTextRanges").all { isNull(it) || optJSONArray(it)?.length() == 0 }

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
                ) tr(R.string.lite_attachment) else null
            "image", "input_image", "image_url" -> tr(R.string.lite_image)
            else -> null
        }
        else -> null
    }
}
