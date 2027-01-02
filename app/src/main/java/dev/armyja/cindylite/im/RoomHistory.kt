package dev.armyja.cindylite.im

import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.PictureSize
import dev.armyja.cindylite.tasks.RecentHistory
import dev.armyja.cindylite.tasks.retainedChars

/** A single publication for a cloud timeline. Task history never retains chat metadata. */
internal data class RoomRows(
    val messages: List<Message> = emptyList(),
    val lines: Map<String, ChatLine> = emptyMap(),
    val removedQuotes: Set<String> = emptySet()
)

/** Missing from a page is not proof of deletion. Keep only tombstones referenced
 * by a visible quote, never a growing list of all deleted messages. */
internal fun Map<String, ChatLine>.removedReferences(previous: Set<String>, deleted: Set<String>): Set<String> {
    if (previous.isEmpty() && deleted.isEmpty()) return emptySet()
    return values.mapNotNullTo(linkedSetOf()) { row ->
        row.quote?.messageId?.takeIf { it in deleted || it in previous }
    }
}

/** Immutable, process-local view data. Neither a read receipt nor a permission grant. */
internal data class RoomWindow(
    val rows: RoomRows,
    val cursor: String?,
    val newestSequence: String?,
    val sampleSize: Int,
    val clearedAt: Long,
    val members: Map<String, ChatMember>,
    val bounds: Map<String, PictureSize>
)

/** Share a single budget between group and companion windows. Keep the cost with
 * each entry so an insertion never walks every previously cached conversation. */
internal class RoomHistory(private val budget: Int = 1_200_000) {
    private class Entry(val window: RoomWindow, val cost: Int)
    private val windows = LinkedHashMap<RecentHistory.Key, Entry>(16, .75f, true)
    private var used = 0
    private fun boundsCost(id: String) = 48 + id.length

    operator fun get(key: RecentHistory.Key): RoomWindow? = windows[key]?.window

    fun put(
        key: RecentHistory.Key, rows: RoomRows, cursor: String?, newestSequence: String?,
        sampleSize: Int, clearedAt: Long, directory: Map<String, ChatMember>,
        sizeOf: (String) -> PictureSize?
    ) {
        remove(key)
        if (key.owner.isEmpty() || key.source != "cloud" || key.worker != null ||
            rows.messages.size !in 1..350) return
        val group = key.id.startsWith("group/")
        val room = key.id.substringAfter('/')
        if (group && (rows.lines.size != rows.messages.size || !chatUuid.matches(room))) return
        if (!group && !key.id.startsWith("buddy/")) return
        val members = linkedMapOf<String, ChatMember>()
        val sizes = linkedMapOf<String, PictureSize>()
        var cost = 128 + key.id.length + key.owner.length + cursor.orEmpty().length +
            rows.removedQuotes.sumOf { 24 + it.length }
        val ids = HashSet<String>(rows.messages.size)
        for (message in rows.messages.asReversed()) {
            if (!ids.add(message.id) || message.id.startsWith("pending/") ||
                clearedAt > 0 && message.createdAt <= clearedAt) return
            cost += 96 + message.id.length + message.retainedChars() + message.author.orEmpty().length +
                message.mediaLabels.values.sumOf { it.length } + 24 * message.pictureSizes.size
            if (group) {
                val line = rows.lines[message.id] ?: return
                if (line.id != message.id || line.roomId != room || line.threadRootId != null ||
                    line.createdAt != message.createdAt || line.text != message.text || line.imageIds != message.imageIds ||
                    line.pictureSizes != message.pictureSizes || line.mediaLabels != message.mediaLabels) return
                cost += line.metadataCost()
                if (cost > budget / 2) return
                fun includeMember(id: String) {
                    if (members.size >= 128 || id in members) return
                    val member = directory[id]?.takeIf { it.id == id } ?: return
                    val weight = 64 + id.length + member.name.length + member.kind.length +
                        member.role.length + member.avatar.orEmpty().length
                    if (weight <= 4608) {
                        members[id] = member
                        cost += weight
                    }
                }
                includeMember(line.authorId)
                line.mentionIds?.forEach(::includeMember)
                for (id in message.imageIds) {
                    if (sizes.size >= 256) break
                    if (id in message.pictureSizes || id in sizes) continue
                    val size = sizeOf(id) ?: continue
                    sizes[id] = size
                    cost += boundsCost(id)
                }
            }
            if (cost > budget / 2) return
        }
        // Private conversations retain their previous text-only behavior.
        val window = RoomWindow(if (group) rows else RoomRows(rows.messages), cursor,
            if (group) newestSequence else null, if (group) sampleSize else 0, clearedAt, members, sizes)
        windows[key] = Entry(window, cost)
        used += cost
        while (windows.size > 12 || used > budget) remove(windows.keys.first())
    }

    fun remove(key: RecentHistory.Key) {
        used -= windows.remove(key)?.cost ?: 0
    }

    fun clearBounds() {
        windows.replaceAll { _, entry ->
            if (entry.window.bounds.isEmpty()) entry
            else {
                val freed = entry.window.bounds.keys.sumOf(::boundsCost)
                used -= freed
                Entry(entry.window.copy(bounds = emptyMap()), entry.cost - freed)
            }
        }
    }

    fun clear() {
        windows.clear()
        used = 0
    }
}

private fun ChatLine.metadataCost(): Int =
    160 + seq.length + authorId.length + author.length + kind.length + title.orEmpty().length +
        (if (editText === text) 0 else editText.length) + authorAvatar.orEmpty().length +
        (quote?.let { it.messageId.length + it.author.length + it.excerpt.length + 32 } ?: 0) +
        reactions.sumOf { it.emoji.length + 24 } + mentionIds.orEmpty().sumOf { it.length + 16 } +
        mentionAudience.orEmpty().length
