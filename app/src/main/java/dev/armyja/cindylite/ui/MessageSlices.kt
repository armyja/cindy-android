package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message

/**
 * Retain only the most recent window of split message bodies. A new page, an edit, a tool
 * disclosure or an optimistic send need not re-run Markdown and table splitting over history.
 * Tool summaries depend on adjacent rows, so they stay outside the cache.
 */
internal class MessageSlices<T> {
    private class Entry<T>(val row: Message, val parts: List<T>)
    private var previous = hashMapOf<String, Entry<T>>()
    private var source: List<Message>? = null
    private var result: List<List<T>> = emptyList()

    fun update(messages: List<Message>, split: (Message) -> List<T>): List<List<T>> {
        if (messages === source) return result
        val next = HashMap<String, Entry<T>>(messages.size)
        val rows = messages.map { row ->
            if (row.tool != null) emptyList() else {
                val entry = previous[row.id]?.takeIf { it.row == row } ?: Entry(row, split(row))
                next[row.id] = entry
                entry.parts
            }
        }
        previous = next
        source = messages
        result = rows
        return rows
    }
}
