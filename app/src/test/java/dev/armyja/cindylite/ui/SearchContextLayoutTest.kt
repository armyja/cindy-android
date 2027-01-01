package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.ContextMessage
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.SearchContext
import org.junit.Assert.*
import org.junit.Test

class SearchContextLayoutTest : LocalizedTest() {
    @Test fun linksPreferClientIdentityAndDoNotJumpToAnotherMessageOnAnAmbiguousId() {
        val legacy = Message("target", "user", "legacy", 1, "first")
        val requested = Message("row", "user", "requested", 2, "target")
        val rows = listOf(legacy, requested)
        assertSame(requested, rows.linkedMessage("target", false))
        assertSame(requested, rows.linkedMessage("target", true))
        assertNull((rows + requested.copy(id = "duplicate")).linkedMessage("target", false))
        assertSame(legacy, listOf(legacy).linkedMessage("target", false))
        assertNull(listOf(legacy).linkedMessage("target", true))
        assertNull(rows.linkedMessage("older", false))
        assertNull(rows.linkedMessage(null, false))
        assertNull(rows.linkedMessage("", false))
    }

    @Test fun bothTimelineOrdersOpenTheChunkWithTheKeyword() {
        val target = Message("row", "assistant", "previous text ".repeat(560) + "Needle", 123)
        val layout = SearchContextLayout(SearchContext(listOf(ContextMessage(target, false)), 0), "needle")
        val chunks = layout.chunks.single()
        assertTrue(layout.focus > 0)
        assertTrue(chunks[layout.focus].text.contains("Needle"))
        val timeline = chunks.asReversed()
        assertEquals(0, timeline.matchingPart("row", "needle"))
        assertEquals(timeline.lastIndex, timeline.matchingPart("row", "different"))
        assertEquals(-1, timeline.matchingPart("absent", "Needle"))
    }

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
