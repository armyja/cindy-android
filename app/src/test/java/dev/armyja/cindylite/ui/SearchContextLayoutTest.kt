package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.ContextMessage
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.SearchContext
import org.junit.Assert.*
import org.junit.Test

class SearchContextLayoutTest : LocalizedTest() {
    @Test fun startsAtFirstMatchingChunkAfterLongMessagesAndCards() {
        fun row(id: String, text: String) = ContextMessage(Message(id, "assistant", text, 42), partial = false)
        val previous = row("previous", "Before\n```cindy-ui\n{}\n```\n" + "long text ".repeat(350))
        val target = row("target", "**Here** " + "more ".repeat(1800))
        val after = row("after", "Another message")
        val layout = SearchContextLayout(SearchContext(listOf(previous, target, after), 1))
        val chunks = layout.chunks.flatten()
        assertTrue(layout.focus > 2)
        assertTrue(chunks.take(layout.focus).any { it.card != null })
        assertEquals("target/0", chunks[layout.focus].key)
        assertTrue(chunks[layout.focus].first)
        assertFalse(chunks[layout.focus].last)
        assertEquals(target.message.text, chunks[layout.focus].fullText)
        assertEquals("after/0", chunks.last().key)
    }
}
