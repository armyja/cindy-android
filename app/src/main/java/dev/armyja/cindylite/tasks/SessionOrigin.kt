package dev.armyja.cindylite.tasks

import org.json.JSONObject

/** A nested group speaker origin carried by `agentMeta.origin.groupRequest/groupThread`. */
data class SessionOriginGroup(
    val groupId: String,
    val groupName: String? = null,
    val speakerId: String,
    val speakerName: String? = null,
    val messageId: String? = null,
    val threadRootId: String? = null,
    val replyAsTeammate: Boolean = false
)

/** Structured origin of a message sent by another partner, task, or group member. */
data class SessionOrigin(
    val senderSessionId: String? = null,
    val senderMessageClientId: String? = null,
    val senderSessionTitle: String? = null,
    val senderBotId: String? = null,
    val senderBotName: String? = null,
    val groupRequest: SessionOriginGroup? = null,
    val groupThread: SessionOriginGroup? = null,
    val mirrorBuddy: Boolean = false
) {
    /** Safely split `deviceId::sessionId`; null means malformed or unavailable. */
    fun target(): SessionOriginTarget? = parseSessionOriginTarget(senderSessionId)
}

data class SessionOriginTarget(val deviceId: String?, val sessionId: String)

data class MirrorSessionMessage(val origin: SessionOrigin, val text: String)

private const val MAX_SESSION_FIELD = 512
private const val MAX_SOURCE_NAME = 80
private const val MAX_MESSAGE_CLIENT_ID = 256
private val mirrorPrefix = Regex("""^〔来自(伙伴|任务)(?:「([^」\r\n]{1,80})」)?〕(?:\r?\n([\s\S]*))?$""")

private fun isSourceIdForbidden(char: Char): Boolean {
    val code = char.code
    if (char.isWhitespace() || char.isISOControl() || char == '\u2028' || char == '\u2029') return true
    if (code in 0x200E..0x200F || code == 0x061C || code in 0x202A..0x202E || code in 0x2066..0x2069) return true
    return char == '/' || char == '\\'
}

private fun validSourceId(value: String, maxLength: Int): String? {
    if (value.isEmpty() || value.length > maxLength) return null
    if (value.any(::isSourceIdForbidden) || ".." in value) return null
    return value
}

private fun cleanSessionId(value: Any?): String? {
    val text = value as? String ?: return null
    val trimmed = text.trim(' ')
    return validSourceId(trimmed, MAX_SESSION_FIELD)
}

/**
 * Sanitize and bound a display name without constructing an arbitrarily large intermediate
 * string. Only the visible prefix needed for the 80-code-unit limit plus an ellipsis is kept.
 */
private fun cleanSessionName(value: Any?): String? {
    val raw = value as? String ?: return null
    if (raw.isEmpty()) return null
    val output = StringBuilder(MAX_SOURCE_NAME + 1)
    var pendingSpace = false
    var truncated = false
    for (char in raw) {
        val isSpace = char.code < 0x20 || char.code == 0x7F || char == '\u2028' || char == '\u2029' ||
            char.isWhitespace()
        if (isSpace) {
            if (output.isNotEmpty()) pendingSpace = true
            continue
        }
        if (output.length >= MAX_SOURCE_NAME) {
            truncated = true
            break
        }
        if (pendingSpace) {
            if (output.length >= MAX_SOURCE_NAME) {
                truncated = true
                break
            }
            output.append(' ')
            pendingSpace = false
        }
        if (output.length >= MAX_SOURCE_NAME) {
            truncated = true
            break
        }
        output.append(if (char == '「' || char == '」') '"' else char)
    }
    if (output.isEmpty()) return null
    return if (truncated) output.substring(0, MAX_SOURCE_NAME - 1) + "…" else output.toString()
}

private fun cleanMessageClientId(value: Any?): String? {
    val text = value as? String ?: return null
    return validSourceId(text.trim(' '), MAX_MESSAGE_CLIENT_ID)
}

private fun readGroupOrigin(value: Any?, replyAsTeammateAllowed: Boolean): SessionOriginGroup? {
    val raw = value as? JSONObject ?: return null
    val groupId = cleanSessionId(raw.opt("groupId")) ?: return null
    val speakerId = cleanSessionId(raw.opt("speakerId")) ?: return null
    return SessionOriginGroup(
        groupId = groupId,
        groupName = cleanSessionName(raw.opt("groupName")),
        speakerId = speakerId,
        speakerName = cleanSessionName(raw.opt("speakerName")),
        messageId = cleanMessageClientId(raw.opt("messageId")),
        threadRootId = cleanMessageClientId(raw.opt("threadRootId")),
        replyAsTeammate = replyAsTeammateAllowed && raw.opt("replyAsTeammate") == true
    )
}

/**
 * Parse structured `agentMeta.origin.kind=session`. A session marker with incomplete
 * fields still returns a non-null SessionOrigin so callers never classify it as own input.
 */
internal fun JSONObject.sessionOrigin(): SessionOrigin? {
    val origin = optJSONObject("origin") ?: return null
    if (origin.opt("kind") != "session") return null
    val explicitSession = origin.has("senderSessionId") && origin.opt("senderSessionId") != JSONObject.NULL
    val rawSessionId = cleanSessionId(origin.opt("senderSessionId"))
    val sessionTarget = if (rawSessionId != null) parseSessionOriginTarget(rawSessionId) else null
    val invalidSession = explicitSession && sessionTarget == null
    val botId = if (invalidSession) null else cleanSessionId(origin.opt("senderBotId"))
    return SessionOrigin(
        senderSessionId = if (invalidSession) null else rawSessionId,
        senderMessageClientId = if (invalidSession) null else cleanMessageClientId(origin.opt("senderMessageClientId")),
        senderSessionTitle = cleanSessionName(origin.opt("senderSessionTitle")),
        senderBotId = botId,
        senderBotName = if (invalidSession) cleanSessionName(origin.opt("senderBotName"))
            else if (botId != null) cleanSessionName(origin.opt("senderBotName")) else null,
        groupRequest = if (invalidSession) null else readGroupOrigin(origin.opt("groupRequest"), replyAsTeammateAllowed = false),
        groupThread = if (invalidSession) null else readGroupOrigin(origin.opt("groupThread"), replyAsTeammateAllowed = true)
    )
}

/** Parse `deviceId::sessionId` without guessing names or accepting an ambiguous/unsafe id. */
internal fun parseSessionOriginTarget(sessionId: String?): SessionOriginTarget? {
    val raw = sessionId?.trim(' ') ?: return null
    val safe = validSourceId(raw, MAX_SESSION_FIELD) ?: return null
    val first = safe.indexOf("::")
    if (first < 0) return SessionOriginTarget(deviceId = null, sessionId = safe)
    if (first == 0 || first == safe.length - 2 || safe.indexOf("::", first + 1) >= 0) return null
    val deviceId = validSourceId(safe.substring(0, first), MAX_SESSION_FIELD) ?: return null
    val session = validSourceId(safe.substring(first + 2), MAX_SESSION_FIELD) ?: return null
    return SessionOriginTarget(deviceId = deviceId, sessionId = session)
}

/**
 * Parse the cloud mirror text wrapper only. Callers must independently verify that the
 * row is a trusted imported direct/private message before using this result.
 */
internal fun parseMirrorSessionMessage(text: String): MirrorSessionMessage? {
    val match = mirrorPrefix.matchEntire(text) ?: return null
    val partner = match.groupValues[1] == "伙伴"
    val name = match.groupValues[2].takeIf { it.isNotEmpty() }?.let(::cleanSessionName)
    val body = match.groupValues.getOrNull(3).orEmpty()
    if (body.isBlank()) return null
    val origin = if (partner) SessionOrigin(senderBotName = name, mirrorBuddy = true)
        else SessionOrigin(senderSessionTitle = name, mirrorBuddy = false)
    return MirrorSessionMessage(origin, body)
}

internal fun parseMirrorSessionOrigin(text: String): SessionOrigin? =
    parseMirrorSessionMessage(text)?.origin

/**
 * Only a trusted server-imported direct chat row written as the human transport author can
 * turn a mirror text prefix into a session origin. Ordinary, group, bot, and forged rows stay
 * exactly as they were.
 */
internal fun trustedMirrorSessionMessage(
    text: String,
    imported: Boolean,
    mine: Boolean,
    kind: String,
    direct: Boolean
): MirrorSessionMessage? {
    if (!direct || !imported || !mine || kind != "human") return null
    return parseMirrorSessionMessage(text)
}
