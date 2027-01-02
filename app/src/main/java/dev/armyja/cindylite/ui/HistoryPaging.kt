package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.im.ChatLine

/** Join once per immutable cloud snapshot, including continuation chunks. Never
 * consult a separately arriving directory to decide whether a row has a header. */
internal fun List<Part>.withGroupLines(lines: Map<String, ChatLine>): List<Part> = map { part ->
    val line = lines[part.key.substringBeforeLast('/')]
    if (line == null) part else part.copy(groupLine = line)
}

/** In a reversed list, increasing indices lead to older rows. Count only content,
 * never the retry and anchor slots. Use the new content count even before remeasure. */
internal fun needsOlderPage(
    contentCount: Int, oldest: Int, visibleCount: Int, visiblePixels: Int, viewport: Int,
    movingOlder: Boolean, canReadNewer: Boolean, canReadOlder: Boolean
): Boolean {
    if (viewport <= 0 || oldest < 0 || visibleCount <= 0) return false
    if (!canReadNewer && canReadOlder) return false
    val remaining = (contentCount - oldest - 1).coerceAtLeast(0)
    if (remaining == 0) return true
    if (visiblePixels <= 0) return false
    val screens = if (movingOlder) 2f else 1.25f
    val ahead = (viewport.toFloat() / visiblePixels * visibleCount * screens).toInt().coerceIn(5, 44)
    return remaining <= ahead
}

/** A database page can start halfway through a turn. Prepending may extend that
 * turn's tools or change its gallery. Everything from the first complete turn
 * onwards has the same fold, gallery and tool neighbours and keeps its Part objects. */
internal class TimelineHistory(private val compact: Boolean) {
    private val slices = MessageSlices<Part>()
    private var lastOptions: Options? = null
    private var parts: List<Part> = emptyList()

    private data class Options(
        val expanded: Set<String>, val workers: List<WorkerMember>, val columns: Int,
        val revealId: String?, val chatColumns: Int
    )

    fun project(
        messages: List<Message>, expanded: Set<String>, workers: List<WorkerMember> = emptyList(),
        columns: Int = 0, revealId: String? = null, chatColumns: Int = 0
    ): List<Part> {
        val options = Options(expanded, workers, columns, revealId, chatColumns)
        val rows = slices.update(messages) { row ->
            buildList { addParts(row, compactAssistantChunks = compact) }
        }
        val added = slices.prepended
        val boundary = if (added > 0 && options == lastOptions) {
            (added until messages.size).firstOrNull { i ->
                val row = messages[i]
                row.role == "user" && row.tool == null && !row.id.startsWith("pending/") && rows[i].isNotEmpty()
            }
        } else null
        val keepThrough = if (boundary == null) -1 else {
            val key = rows[boundary].first().key
            parts.indexOfLast { it.key == key }
        }
        parts = if (boundary != null && keepThrough >= 0) {
            val older = historyParts(messages.subList(0, boundary), expanded, rows.subList(0, boundary),
                workers, columns, revealId, chatColumns, followedByUser = true)
            buildList(keepThrough + 1 + older.size) {
                for (index in 0..keepThrough) add(parts[index])
                addAll(older)
            }
        } else historyParts(messages, expanded, rows, workers, columns, revealId, chatColumns)
        lastOptions = options
        return parts
    }
}
