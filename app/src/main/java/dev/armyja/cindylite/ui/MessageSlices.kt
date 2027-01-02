package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message

/** Cache only the currently loaded immutable window. A history prepend keeps the
 * suffix by identity. A refresh with edits or new snapshots is matched by ID and value. */
internal class MessageSlices<T> {
    private var source: List<Message> = emptyList()
    private var result: List<List<T>> = emptyList()
    var prepended = 0
        private set

    fun update(messages: List<Message>, split: (Message) -> List<T>): List<List<T>> {
        prepended = 0
        if (messages === source) return result
        fun parts(row: Message) = if (row.tool != null) emptyList() else split(row)
        val added = messages.size - source.size
        val rows = when {
            source.isEmpty() -> messages.map(::parts)
            messages.isEmpty() -> emptyList()
            added > 0 && source.indices.all { messages[added + it] === source[it] } -> {
                prepended = added
                buildList(messages.size) {
                    for (i in 0 until added) add(parts(messages[i]))
                    addAll(result)
                }
            }
            added > 0 && source.indices.all { messages[it] === source[it] } ->
                buildList(messages.size) {
                    addAll(result)
                    for (i in source.size until messages.size) add(parts(messages[i]))
                }
            else -> {
                val indices = HashMap<String, Int>(source.size)
                source.forEachIndexed { i, row -> if (row.tool == null) indices[row.id] = i }
                messages.map { row ->
                    val i = indices[row.id]
                    if (i != null && source[i] == row) result[i] else parts(row)
                }
            }
        }
        source = messages
        result = rows
        return rows
    }
}
