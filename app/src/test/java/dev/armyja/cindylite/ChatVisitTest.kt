package dev.armyja.cindylite

import org.junit.Assert.*
import org.junit.Test

class ChatVisitTest {
    @Test fun reverseListRestoresTheSameMessageEvenWhenNewerRowsArrive() {
        val room = ChatVisit()
        room.reading.save("history/message-28/1", 37, false, setOf("tools/first"))
        val returned = room.returning()
        val history = listOf("new/0", "message-29/0", "message-28/1", "message-28/0")
        assertEquals(2 to 37, returned.reading.restore(history.size, history::get))
        assertEquals(setOf("tools/first"), returned.reading.expanded)
        assertFalse(room.back)
        assertTrue(returned.back)
    }

    @Test fun eachNestedLinkHasItsOwnReadingPosition() {
        val room = ChatVisit()
        val linked = ChatVisit()
        room.reading.save("history/a/0", 18, false, emptySet())
        linked.reading.save("history/a/0", 75, false, emptySet())
        assertEquals(0 to 75, linked.returning().reading.restore(1) { "a/0" })
        assertEquals(0 to 18, room.returning().reading.restore(1) { "a/0" })
        assertNull(ChatVisit().reading.restore(1) { "a/0" })
    }

    @Test fun removedMessagesAndTransientStreamRowsCannotAnchorAnUnrelatedRow() {
        val page = ChatVisit()
        page.reading.save("history/old/0", 28, false, emptySet())
        assertNull(page.returning().reading.restore(1) { "new/0" })
        for (key in listOf("waiting", "live/stream/0", null)) {
            page.reading.save(key, 42, false, emptySet())
            assertNull(page.returning().reading.restore(1) { "stream/0" })
        }
        page.reading.save("history/old/0", 3, true, emptySet())
        assertNull(page.returning().reading.restore(1) { "old/0" })
    }
}
