package dev.armyja.cindylite.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.armyja.cindylite.im.ChatMember
import java.text.Normalizer

// Use the same UTF-16 offsets as TextFieldValue. The separating space is not part of a mention.
internal data class GroupMention(val member: ChatMember, val start: Int, val end: Int)
internal data class GroupMentionQuery(val start: Int, val end: Int, val query: String)
internal data class GroupMentionEdit(val value: TextFieldValue, val mentions: List<GroupMention>)

internal fun Char.latinWord() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'
internal fun String.canStartMention(at: Int) = at == 0 || (!this[at - 1].latinWord() && this[at - 1] !in ".%+-")
private fun String.searchKey() = Normalizer.normalize(this, Normalizer.Form.NFKC).lowercase()
private fun ChatMember.eligible() = !mine && id.isNotBlank() && name.isNotBlank()

internal fun groupMentionQuery(
    value: TextFieldValue, mentions: List<GroupMention> = emptyList(), candidates: List<ChatMember> = emptyList()
): GroupMentionQuery? {
    if (!value.selection.collapsed) return null
    val text = value.text
    val end = value.selection.end
    if (end == 0 || text[end - 1].isWhitespace()) return null
    var at = end - 1
    while (at >= 0 && text[at] != '@' && text[at] != '＠') at--
    if (at < 0 || !text.canStartMention(at) || mentions.any { at in it.start until it.end }) return null
    val query = text.substring(at + 1, end)
    // Ordinary sentences should stop matching after a space. Allow real multi-word names.
    if (query.length > 32 || query.any { it.isWhitespace() }) {
        val prefix = query.searchKey()
        if (candidates.none { it.eligible() && it.name.trim().searchKey().startsWith(prefix) }) return null
    }
    return GroupMentionQuery(at, end, query)
}

internal fun filterGroupMentionCandidates(query: String, candidates: List<ChatMember>): List<ChatMember> {
    val key = query.trim().searchKey()
    if (key.isEmpty()) return candidates.filter { it.eligible() }
    val first = ArrayList<ChatMember>()
    val others = ArrayList<ChatMember>()
    for (member in candidates) {
        if (!member.eligible()) continue
        val index = member.name.trim().searchKey().indexOf(key)
        if (index == 0) first.add(member) else if (index > 0) others.add(member)
    }
    first.addAll(others)
    return first
}

private fun GroupMention.matches(text: String): Boolean {
    val label = member.name.trim()
    return member.eligible() && start in text.indices && end == start + 1 + label.length &&
        text[start] == '@' && text.canStartMention(start) && text.startsWith(label, start + 1) &&
        !(label.last().latinWord() && text.getOrNull(end)?.latinWord() == true)
}

private fun List<GroupMention>.afterEdit(text: String, start: Int, end: Int, delta: Int) = mapNotNull { old ->
    val next = when {
        old.end <= start -> old
        old.start >= end -> old.copy(start = old.start + delta, end = old.end + delta)
        else -> return@mapNotNull null
    }
    next.takeIf { it.matches(text) }
}

internal fun insertGroupMention(
    value: TextFieldValue, mentions: List<GroupMention>, member: ChatMember,
    candidates: List<ChatMember> = listOf(member)
): GroupMentionEdit {
    if (!member.eligible()) return GroupMentionEdit(value, mentions)
    val query = groupMentionQuery(value, mentions, candidates)
    val start = query?.start ?: value.selection.min
    val end = query?.end ?: value.selection.max
    val text = value.text
    val leading = if (text.canStartMention(start)) "" else " "
    val trailing = if (text.getOrNull(end) == ' ') "" else " "
    val token = "@" + member.name.trim()
    val next = text.replaceRange(start, end, leading + token + trailing)
    val at = start + leading.length
    val pick = GroupMention(member, at, at + token.length)
    val kept = mentions.afterEdit(next, start, end, next.length - text.length)
    return GroupMentionEdit(TextFieldValue(next, TextRange(pick.end + 1)), (kept + pick).sortedBy { it.start })
}

internal fun updateGroupMentions(
    before: TextFieldValue, after: TextFieldValue, mentions: List<GroupMention>
): List<GroupMention> {
    val old = before.text
    val text = after.text
    if (mentions.isEmpty() || old == text) return mentions
    val delta = text.length - old.length
    // Prefer the actual selection when equal labels appear together. A plain prefix diff
    // cannot tell whether the user deleted the first or the second "@Alex ".
    var start = before.selection.min
    var end = before.selection.max
    if (before.selection.collapsed && delta < 0) {
        if (after.selection.end == end) end -= delta else start += delta
    }
    if (start >= 0 && end <= old.length && start <= end + delta && after.selection.end == end + delta &&
        old.regionMatches(0, text, 0, start) && old.regionMatches(end, text, end + delta, old.length - end)) {
        return mentions.afterEdit(text, start, end, delta)
    }
    // IMEs can replace arbitrary composing text outside the last caret position.
    start = 0
    while (start < minOf(old.length, text.length) && old[start] == text[start]) start++
    end = old.length
    while (end > start && end + delta > start && old[end - 1] == text[end + delta - 1]) end--
    return mentions.afterEdit(text, start, end, delta)
}

/** Restore only the explicit recipients saved with this draft, never the whole roster.
 * For identical labels the saved recipient order is the order of first appearance. */
internal fun restoreGroupMentions(text: String, members: List<ChatMember>): List<GroupMention> {
    if (members.isEmpty() || '@' !in text) return emptyList()
    val byName = members.filter { it.eligible() }.distinctBy { it.id }.groupBy { it.name.trim() }
    val labels = byName.keys.sortedByDescending { it.length }
    val matches = mutableListOf<GroupMention>()
    var at = text.indexOf('@')
    while (at >= 0) {
        val label = labels.firstOrNull { name ->
            GroupMention(byName.getValue(name).first(), at, at + 1 + name.length).matches(text)
        }
        if (label != null) matches.add(GroupMention(byName.getValue(label).first(), at, at + 1 + label.length))
        at = text.indexOf('@', at + 1 + (label?.length ?: 0))
    }
    if (byName.values.none { it.size > 1 }) return matches
    val count = matches.groupingBy { it.member.name.trim() }.eachCount()
    val used = mutableMapOf<String, Int>()
    return matches.mapNotNull {
        val label = it.member.name.trim()
        val sameName = byName.getValue(label)
        if (sameName.size == 1) return@mapNotNull it
        if (sameName.size != count[label]) return@mapNotNull null
        val index = used[label] ?: 0
        used[label] = index + 1
        it.copy(member = sameName[index])
    }
}
