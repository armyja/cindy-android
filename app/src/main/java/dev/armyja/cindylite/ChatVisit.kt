package dev.armyja.cindylite

/**
 * One position per entry in the link stack, even for repeated visits to the same task.
 * Keep only list keys and offsets. Message bodies stay in the session's bounded cache.
 */
internal class ChatVisit private constructor(val back: Boolean, val reading: Reading) {
    constructor() : this(false, Reading())

    fun returning() = ChatVisit(true, reading)

    class Reading {
        var key: String? = null
            private set
        var offset = 0
            private set
        var expanded: Set<String> = emptySet()
            private set

        fun save(firstKey: String?, pixels: Int, follow: Boolean, tools: Set<String>) {
            key = firstKey?.takeIf { !follow && it.startsWith("history/") }
            offset = if (key == null) 0 else pixels.coerceAtLeast(0)
            expanded = tools
        }

        fun restore(count: Int, historyKey: (Int) -> String): Pair<Int, Int>? {
            val expected = key ?: return null
            val index = (0 until count).firstOrNull { "history/" + historyKey(it) == expected } ?: return null
            return index to offset
        }
    }
}
