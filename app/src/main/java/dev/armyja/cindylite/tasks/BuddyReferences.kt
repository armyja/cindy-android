package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** Offsets in the editable @name draft are UTF-16, just like Compose and the host. */
data class BuddyReference(val start: Int, val end: Int, val id: String, val name: String) {
    override fun toString() = "BuddyReference(redacted)"
}
internal data class BuddyPrompt(val text: String, val references: JSONArray?) {
    override fun toString() = "BuddyPrompt(redacted)"
}

internal fun List<BuddyReference>.shifted(delta: Int) =
    if (delta == 0 || isEmpty()) this else map { it.copy(start = it.start + delta, end = it.end + delta) }

internal fun Buddy.canReference() = referenceable && validIdentity(id, name)

private fun validIdentity(id: String, name: String) = id.matches(buddyReferenceId) && name.isNotBlank() &&
    name.length <= 128 && name.none(Char::isISOControl)

private val buddyReferenceId = Regex("[a-zA-Z0-9_-]{1,128}")
private val labelSpace = Regex("\\s+")

private fun buddyLink(name: String, href: String): String {
    val label = name.trim().replace(labelSpace, " ").replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
    return "[$label]($href)"
}

/** Only restore exact structured bot ranges. Other reference types keep their host restrictions. */
internal fun restoreBuddies(text: String, metadata: JSONArray?): Pair<String, List<BuddyReference>>? {
    if (metadata == null || metadata.length() == 0 || metadata.length() > text.length / 16) return null
    val display = StringBuilder()
    val tags = mutableListOf<BuddyReference>()
    var cursor = 0
    for (i in 0 until metadata.length()) {
        val ref = metadata.optJSONObject(i) ?: return null
        val name = ref.opt("name") as? String ?: return null
        val id = ref.opt("botId") as? String ?: return null
        val href = "cindy://bot/$id"
        if (ref.opt("kind") != "bot" || !validIdentity(id, name) || ref.opt("href") != href) return null
        val start = ref.optInt("start", -1)
        val end = ref.optInt("end", -1)
        val link = buddyLink(name, href)
        if (start < cursor || end > text.length || end - start != link.length || !text.startsWith(link, start)) return null
        display.append(text, cursor, start)
        val at = display.length
        display.append('@').append(name.trim())
        tags += BuddyReference(at, display.length, id, name.trim())
        cursor = end
    }
    return display.append(text, cursor, text.length).toString() to tags
}

/** Never infer a recipient from typed or pasted text. Recheck only on explicit sends with tags. */
internal suspend fun TaskRpc.buddyPrompt(raw: String, tags: List<BuddyReference>): BuddyPrompt {
    if (tags.isEmpty()) return BuddyPrompt(raw.trim(), null)
    val roster = WorkspaceApi(this).buddies()
    currentCoroutineContext().ensureActive()
    return buddyPrompt(raw, tags, roster)
}

internal fun buddyPrompt(raw: String, tags: List<BuddyReference>, roster: List<Buddy>): BuddyPrompt {
    if (tags.isEmpty()) return BuddyPrompt(raw.trim(), null)
    val allowed = roster.filter { it.canReference() }.associateBy { it.id }
    val wire = StringBuilder()
    val refs = JSONArray()
    var cursor = raw.indexOfFirst { !it.isWhitespace() }.coerceAtLeast(0)
    for (tag in tags) {
        if (tag.start < cursor || tag.end > raw.length || tag.end <= tag.start ||
            allowed[tag.id]?.name?.trim() != tag.name || raw.substring(tag.start, tag.end) != "@" + tag.name) {
            throw IOException(tr(R.string.buddy_reference_changed))
        }
        wire.append(raw, cursor, tag.start)
        val start = wire.length
        val href = "cindy://bot/" + tag.id
        wire.append(buddyLink(tag.name, href))
        refs.put(JSONObject().put("kind", "bot").put("href", href).put("botId", tag.id)
            .put("name", tag.name).put("start", start).put("end", wire.length))
        cursor = tag.end
    }
    return BuddyPrompt(wire.append(raw, cursor, raw.length).toString().trimEnd(), refs)
}
