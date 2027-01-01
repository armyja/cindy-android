package dev.armyja.cindylite.tasks

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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

/**
 * Only the prose and card boundaries invalidate the whole timeline. The visible open card
 * independently collects committed lines. Replacing or truncating the reply resets the projection.
 */
internal class StreamingReply {
    private val content = MutableStateFlow<String?>(null)
    val openCard: StateFlow<String?> = content
    var timeline by mutableStateOf("")
        private set
    private var original by mutableStateOf("")
    var text: String
        get() = original
        set(value) {
            val before = original
            original = value
            // Ordinary deltas inside an operation cannot change a visible component. A newline
            // or backtick can end the operation or fence, and must always take the full path.
            if (content.value != null && timeline.endsWith('\n') && value.startsWith(before) &&
                value.indexOf('\n', before.length) == -1 && value.indexOf('`', before.length) == -1 &&
                before.lastIndexOf('`') < before.lastIndexOf('\n')) return
            val tail = cardSegments(value).lastOrNull()
            if (tail?.open != true) {
                content.value = null
                timeline = value
            } else {
                timeline = value.dropLast(tail.text.length)
                content.value = tail.text.substring(0, tail.text.lastIndexOf('\n') + 1)
            }
        }
}
