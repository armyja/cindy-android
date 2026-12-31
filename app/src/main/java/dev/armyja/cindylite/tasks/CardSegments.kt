package dev.armyja.cindylite.tasks

internal class CardSegment(val text: String, val card: Boolean, val open: Boolean = false) {
    override fun toString() = "CardSegment(card=$card, open=$open)"
}

/** Only a standalone info string starts a card. Leave nested examples and quoted code untouched. */
internal fun cardSegments(text: String): List<CardSegment> {
    if (!text.contains("```cindy-ui")) return emptyList()
    val result = mutableListOf<CardSegment>()
    var start = 0
    var code = 0
    var delimiter = '`'
    var body = -1
    var cursor = 0
    while (cursor < text.length) {
        val end = text.indexOf('\n', cursor).takeIf { it >= 0 } ?: text.length
        val line = text.substring(cursor, end).trim()
        val next = (end + 1).coerceAtMost(text.length)
        when {
            body >= 0 -> if (line == "```") {
                result += CardSegment(text.substring(body, cursor), true)
                start = next
                body = -1
            }
            code > 0 -> if (line.length >= code && line.all { it == delimiter }) code = 0
            line == "```cindy-ui" -> {
                if (cursor > start) result += CardSegment(text.substring(start, cursor), false)
                body = next
            }
            line.startsWith("```") || line.startsWith("~~~") -> {
                delimiter = line.first()
                code = line.takeWhile { it == delimiter }.length
            }
        }
        cursor = next
    }
    if (body >= 0) result += CardSegment(text.substring(body), true, true)
    else if (start < text.length && result.isNotEmpty()) result += CardSegment(text.substring(start), false)
    return result
}

/** Incomplete JSON has no visual effect. Keep the same UI projection between committed operations. */
internal fun visibleStream(text: String): String {
    if (text.endsWith('\n') || !text.contains("```cindy-ui")) return text
    val last = cardSegments(text).lastOrNull() ?: return text
    if (!last.open || last.text.isEmpty()) return text
    return text.substring(0, text.lastIndexOf('\n') + 1)
}
