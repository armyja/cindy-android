package dev.armyja.cindylite.ui

/** Bound the markdown source parsed and laid out while a Worker card is collapsed. */
internal const val WORKER_CARD_PREVIEW_MAX_CHARS = 768
internal const val WORKER_CARD_PREVIEW_MAX_SOURCE_LINES = 24

internal data class MarkdownPreviewSlice(val text: String, val truncated: Boolean)

/**
 * Take enough leading markdown for a three-line preview without feeding an entire long
 * report/dispatch into collapsed-card parsing. Leading blank lines are ignored the same
 * way [markdownBlocks] ignores them. Whole lines are preferred so inline markdown tokens
 * at normal line endings stay complete; a single giant line is bounded to maxChars.
 */
internal fun markdownPreviewSlice(
    source: String,
    startsInCode: Boolean = false,
    maxChars: Int = WORKER_CARD_PREVIEW_MAX_CHARS,
    maxLines: Int = WORKER_CARD_PREVIEW_MAX_SOURCE_LINES
): MarkdownPreviewSlice {
    if (source.isEmpty()) return MarkdownPreviewSlice("", false)
    val charLimit = maxChars.coerceAtLeast(1)
    val lineLimit = maxLines.coerceAtLeast(1)
    if (!startsInCode && source.length <= charLimit && source.isBlank()) {
        return MarkdownPreviewSlice("", false)
    }
    var start = 0
    if (!startsInCode) {
        // Match markdownBlocks: skip leading truly empty lines; a whitespace-only line is
        // still part of the following prose block and keeps the same blank visual line.
        while (start < source.length) {
            val newline = source.indexOf('\n', start)
            val lineEnd = if (newline < 0) source.length else newline
            if (lineEnd > start) break
            if (newline < 0) return MarkdownPreviewSlice("", false)
            start = newline + 1
        }
    }
    if (start >= source.length) return MarkdownPreviewSlice("", false)
    var end = start
    var lines = 0
    val charEnd = if (source.length - start <= charLimit) source.length else start + charLimit
    while (end < charEnd && lines < lineLimit) {
        if (source[end] == '\n') lines++
        end++
    }
    if (end >= source.length) return MarkdownPreviewSlice(source.substring(start), false)
    var cut = end
    if (cut > start && source[cut - 1] != '\n') {
        val previous = source.lastIndexOf('\n', cut - 1)
        if (previous >= start && previous + 1 - start >= charLimit / 2) cut = previous + 1
    }
    if (cut > start && source[cut - 1].isHighSurrogate()) cut--
    if (cut <= start) return MarkdownPreviewSlice("", true)
    var hasContent = cut < source.length
    if (hasContent && !startsInCode) {
        hasContent = false
        var index = cut
        while (index < source.length) {
            if (!source[index].isWhitespace()) {
                hasContent = true
                break
            }
            index++
        }
    }
    return MarkdownPreviewSlice(source.substring(start, cut), hasContent)
}
