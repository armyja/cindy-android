package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
/** A small memory-only index, independent from eviction of the heavier conversation windows. */
internal class TaskPreviews(private val capacity: Int = 512) {
    private data class Preview(val revision: Long, val cleared: Long, val text: String)
    private val cache = LinkedHashMap<RecentHistory.Key, Preview>(32, .75f, true)

    fun clear() = cache.clear()
    fun remove(key: RecentHistory.Key) { cache.remove(key) }

    fun resolve(key: RecentHistory.Key, task: Task, messages: List<Message>? = null, live: String = ""): Task {
        val previous = cache[key]
        val revision = task.activityAt ?: task.updatedAt
        val fresh = messages?.lastOrNull {
            (it.role == "assistant" || it.role == "user") && !it.id.startsWith("pending/") &&
                (task.clearedAt == 0L || it.createdAt > task.clearedAt)
        }
        val preview = sequenceOf(
            live.takeIf { task.running },
            fresh?.text?.takeIf { fresh.createdAt >= revision },
            task.preview,
            fresh?.text?.takeIf { task.activityAt == null },
            previous?.text?.takeIf { previous.revision == revision && previous.cleared == task.clearedAt }
        ).filterNotNull().map(::previewLine).firstOrNull { it.isNotBlank() }.orEmpty()
        if (preview.isBlank()) cache.remove(key)
        else cache[key] = Preview(revision, task.clearedAt, preview)
        if (cache.size > capacity) cache.remove(cache.keys.first())
        return if (preview == task.preview) task else task.copy(preview = preview)
    }
}

private val whitespace = Regex("\\s+")
internal fun previewLine(text: String): String {
    if (text.isBlank()) return ""
    val source = text.take(1200).trim()
    if (source.startsWith("```cindy-ui")) return tr(R.string.lite_interactive)
    val body = if (source.startsWith("[客户端说明]")) source.substringAfter("\n\n", "") else source
    return body.substringBefore("```cindy-ui").take(300).replace(whitespace, " ").trim()
}
