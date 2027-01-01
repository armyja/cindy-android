package dev.armyja.cindylite.tasks

/** Session-only cache. Do not retain queued sends or large transcripts. */
internal class RecentHistory(private val budget: Int = 1_200_000) {
    data class Key(val owner: String, val source: String, val id: String)
    data class Window(val rows: List<Message>, val cursor: String?)
    private val pages = LinkedHashMap<Key, Window>(16, 0.75f, true)
    fun get(key: Key) = pages[key]

    fun put(key: Key, messages: List<Message>, cursor: String?) {
        val rows = messages.filterNot { it.id.startsWith("pending/") }
        pages.remove(key)
        if (rows.isEmpty() || rows.size > 350 || rows.sumOf { it.charCount() } > budget / 2) return
        pages[key] = Window(rows, cursor)
        while (pages.size > 12 || pages.values.sumOf { w -> w.rows.sumOf { it.charCount() } } > budget) {
            pages.remove(pages.keys.first())
        }
    }

    private fun Message.charCount() = text.length + tool?.input.orEmpty().length + tool?.result?.text.orEmpty().length +
        taskImages.sumOf { it.length } +
        deliveredFiles.sumOf { it.url.length + it.name.length + it.title.orEmpty().length }

    fun remove(key: Key) { pages.remove(key) }
    fun clear() = pages.clear()
}
