package dev.armyja.cindylite.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.availableDesktops

internal fun boardTaskKey(computer: String, task: String) = "task/${computer.length}/$computer/$task"

/** Keep the order of local matches when body hits arrive. A hit may add a task outside the
 * loaded page, but never overrides local flags, alert state, or the selected computer. */
internal fun boardSearchRows(
    entries: List<BoardEntry>,
    query: String,
    hits: List<BoardSearchHit>,
    computers: List<Computer>,
    archived: Boolean,
    buddies: Map<Computer, List<Buddy>> = emptyMap()
): List<BoardEntry> {
    val term = query.trim()
    if (term.isEmpty()) return entries
    if (hits.isEmpty()) return entries.filter { it.matchesText(term) }
    val devices = computers.availableDesktops().associateBy { it.id }
    val privateRooms = buddies.flatMap { (pc, people) ->
        people.mapNotNull { person -> person.sessionId?.let { boardTaskKey(pc.id, it) } }
    }.toHashSet()
    val body = linkedMapOf<String, BoardSearchHit>()
    for (hit in hits) {
        val pc = devices[hit.computer.id] ?: continue
        if (hit.task.archived != archived || hit.task.id.isBlank()) continue
        val key = boardTaskKey(pc.id, hit.task.id)
        if (key !in privateRooms) body.putIfAbsent(key, hit.copy(computer = pc))
    }
    val matches = ArrayList<BoardEntry>()
    val contentOnly = ArrayList<BoardEntry>()
    for (entry in entries) {
        val hit = body.remove(entry.key)
        val local = entry.matchesText(term)
        if (hit == null && !local) continue
        val row = if (hit == null) entry else entry.copy(hit = hit.copy(task = entry.task))
        if (local) matches.add(row) else contentOnly.add(row)
    }
    matches.addAll(contentOnly)
    for (hit in body.values) matches.add(BoardEntry(hit.computer, hit.task, null, hit, listed = false))
    return matches
}

private val spaces = Regex("""\s+""")

/** Keep enough preceding context to identify a match on a narrow screen. Never parse
 * remote search results as HTML or Markdown. */
internal fun boardExcerpt(value: String, query: String): String {
    val text = value.trim().replace(spaces, " ")
    val term = query.trim().replace(spaces, " ")
    val index = text.indexOf(term, ignoreCase = true)
    if (index <= 12 || text.codePointCount(0, index) <= 12) return text
    val start = text.offsetByCodePoints(index, -12)
    return "…" + text.substring(start).trimStart()
}

internal fun boardHighlight(value: String, query: String, accent: Color): AnnotatedString {
    val term = query.trim().replace(spaces, " ")
    if (term.isEmpty()) return AnnotatedString(value)
    val style = SpanStyle(color = accent, background = accent.copy(alpha = .12f), fontWeight = FontWeight.SemiBold)
    return buildAnnotatedString {
        append(value)
        var start = value.indexOf(term, ignoreCase = true)
        while (start >= 0) {
            val end = start + term.length
            addStyle(style, start, end)
            start = value.indexOf(term, end, ignoreCase = true)
        }
    }
}
