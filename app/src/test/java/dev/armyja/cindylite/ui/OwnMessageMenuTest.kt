package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.Message
import org.junit.Assert.*
import org.junit.Test

class OwnMessageMenuTest {
    private fun own(id: String) = Message(id, "user", "body-$id", 1, "client-$id", canFork = true, canEdit = true)
    private fun Message.selection() = MessageSelection(text, id, clientId, true)
    private fun Message.parts() = buildList<Part> { addParts(this@parts) }

    @Test fun onlyOneButtonForTheFullOwnerMessageAndNoneOnSyntheticRows() {
        val long = own("a").copy(text = "part ".repeat(800)).parts()
        assertTrue(long.size > 1)
        assertEquals(1, long.count { it.hasOwnMenu(false, true) })
        assertTrue(long.first().hasOwnMenu(false, true))
        assertFalse(long.first().hasOwnMenu(false, false))
        for (row in listOf(own("pending/1"), own("x").copy(canFork = false),
            own("y").copy(role = "worker"), own("z").copy(role = "assistant"))) {
            assertFalse(row.parts().first().hasOwnMenu(false, true))
        }
    }

    @Test fun imageOnlyPrivateMessagesStillHaveAnActionButNeverDuplicateGroupMenu() {
        val part = Message("a", "user", "", 1, imageIds = listOf("img")).parts().single()
        assertTrue(part.hasOwnMenu(true, false))
        assertFalse(part.hasOwnMenu(false, false))
        assertFalse(part.copy(role = "assistant").hasOwnMenu(true, false))
    }

    @Test fun preserveDraftAndUseUnicodeLimitForPrivateQuotes() {
        assertEquals("@Bob hi\n> a\n> b\n", quotedDraft("@Bob hi", "a\r\nb", true))
        assertEquals("first\n> next\n", quotedDraft("first\n", "next", false))
        assertNull(quotedDraft("", "\n", true))
        assertNotNull(quotedDraft("", "🍎".repeat(7997), true))
        assertNull(quotedDraft("", "🍎".repeat(7998), true))
        assertNotNull(quotedDraft("", "🍎".repeat(7998), false))
    }

    @Test fun firstMiddleLastRichOrStaleOwnerMessagesUseTheSameRulesAsTextSelection() {
        val first = own("1")
        val middle = own("2")
        val last = own("3")
        val rows = listOf(first, middle, last)
        assertTrue(revisionOptions(rows, first.selection(), false).isEmpty())
        assertEquals(setOf(Revision.FORK), revisionOptions(rows, first.selection(), true))
        assertEquals(setOf(Revision.FORK), revisionOptions(rows, middle.selection(), false))
        assertEquals(setOf(Revision.FORK, Revision.EDIT), revisionOptions(rows, last.selection(), false))
        assertEquals(setOf(Revision.FORK), revisionOptions(
            listOf(first, last.copy(canEdit = false)), last.selection(), false))
        assertTrue(revisionOptions(rows, last.copy(text = "changed").selection(), true).isEmpty())
        assertTrue(revisionOptions(rows + last, last.selection(), true).isEmpty())
    }
}
