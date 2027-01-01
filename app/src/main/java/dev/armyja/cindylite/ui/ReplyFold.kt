package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message

/** A stable header represents one message, even when its body spans several lazy rows. */
internal data class ReplyFold(val id: String, val open: Boolean, val fragments: Int) {
    val key get() = "answer/$id"
}

internal fun lastReplyBoundary(messages: List<Message>): Int = messages.indexOfLast {
    it.role == "user" && it.tool == null && !it.id.startsWith("pending/")
}

/** Estimate line count from the actual pane and font, without measuring off-screen paragraphs.
 * Stop as soon as the threshold is met. The preview itself is laid out by Compose. */
private fun isLongReply(text: String, columns: Int, limit: Int = 12): Boolean {
    if (text.length < limit || columns <= 0) return false
    var lines = 1
    var used = 0
    for (c in text.trimEnd()) {
        if (c == '\n') {
            lines++
            used = 0
        } else {
            val width = when {
                c.isLowSurrogate() -> 0
                c.code >= 0x2e80 -> 2
                else -> 1
            }
            if (used + width > columns) {
                lines++
                used = 0
            }
            used += width
        }
        if (lines > limit) return true
    }
    return false
}

internal fun ownReplyFold(
    row: Message, parts: List<Part>, columns: Int, chatColumns: Int, expanded: Set<String>, revealId: String?
): ReplyFold? {
    if (row.role != "user" || row.automation != null || row.id.startsWith("pending/") ||
        row.tool != null || parts.isEmpty() || (!row.canFork && chatColumns <= 0)) return null
    // The right-aligned bubble has a 90% width cap, plus its own horizontal padding.
    val width = ((chatColumns.takeIf { it > 0 } ?: columns) * 9 / 10 - 3).coerceAtLeast(0)
    if (!isLongReply(row.text, width, limit = 8)) return null
    return ReplyFold(row.id, row.id == revealId || "answer/" + row.id in expanded, parts.size)
}

internal fun historicalReply(
    row: Message, parts: List<Part>, columns: Int, expanded: Set<String>, revealId: String?
): ReplyFold? {
    if (row.role != "assistant" || row.tool != null || parts.isEmpty() ||
        row.imageIds.isNotEmpty() || row.taskImages.isNotEmpty() || row.deliveredFiles.isNotEmpty() ||
        parts.any { it.card != null } || !isLongReply(row.text, columns)) return null
    return ReplyFold(row.id, row.id == revealId || "answer/" + row.id in expanded, parts.size)
}

/** A reversed list adds the extra fragments below the tapped header, moving the index
 * of the stable neighbor above it. Apply both changes in the same layout pass. */
internal fun ReplyFold.neighborIndex(headerIndex: Int): Int =
    headerIndex + 1 + if (open) 1 - fragments else fragments - 1
