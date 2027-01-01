package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import org.junit.Assert.*
import org.junit.Test

class ReplyFoldTest : LocalizedTest() {
    private val question = Message("q1", "user", "first", 1)
    private val next = question.copy(id = "q2", text = "next", createdAt = 3)
    private val answer = Message("answer/key", "assistant", "细节".repeat(2100) + "目标段落", 2)

    private fun timeline(
        rows: List<Message>, open: Set<String> = emptySet(), reveal: String? = null, columns: Int = 48
    ): List<Part> {
        val slices = rows.map { row -> buildList<Part> { addParts(row) } }
        return historyParts(rows, open, slices, replyColumns = columns, revealId = reveal)
    }

    @Test fun onlyOlderAnswersFoldAndThePreviewKeepsSelectionSource() {
        val current = answer.copy(id = "current")
        val parts = timeline(listOf(question, answer, next, current))
        val preview = parts.single { it.fold != null }
        assertEquals("answer/key/0", preview.key)
        assertTrue(preview.first && preview.last)
        assertEquals(answer.text, preview.fullText)
        assertEquals(false, preview.fold?.open)
        assertTrue(parts.count { it.key.startsWith("current/") } > 1)
        assertEquals(2, parts.count { it.role == "user" })
        assertFalse(timeline(listOf(answer, next.copy(id = "pending/1"))).any { it.fold != null })
        assertFalse(timeline(listOf(answer, next), columns = 0).any { it.fold != null })
    }

    @Test fun searchRevealsTheRightChunkAndReopeningPreservesStableKeys() {
        val rows = listOf(question, answer, next)
        val closed = timeline(rows)
        val fold = closed.single { it.fold != null }.fold!!
        val open = timeline(rows, setOf(fold.key))
        val found = timeline(rows, reveal = answer.id)
        assertEquals(open, found)
        assertTrue(found[found.matchingPart(answer.id, "目标段落")].text.contains("目标段落"))
        assertEquals(answer.text, open.asReversed().filter { it.fold != null }.joinToString("") { it.text })
        val first = open.indexOfFirst { it.key == "answer/key/0" }
        assertEquals(open.indexOfFirst { it.key == "q1/0" }, fold.neighborIndex(closed.indexOfFirst { it.fold != null }))
        assertEquals(closed.indexOfFirst { it.key == "q1/0" }, open[first].fold!!.neighborIndex(first))
        assertEquals(closed, timeline(rows))
    }

    @Test fun compactTextMediaAndInteractiveCardsStayVisible() {
        val short = answer.copy(text = "很短")
        val protected = listOf(short, answer.copy(imageIds = listOf("image")),
            answer.copy(role = "user"), answer.copy(role = "error"))
        protected.forEach { assertFalse(timeline(listOf(it, next)).any { row -> row.fold != null }) }
        val card = answer.copy(text = answer.text + "\n```cindy-ui\n" +
            """{"version":1,"seq":1,"op":"create","id":"question","kind":"button","props":{"label":"Go","send":"Go"}}""" +
            "\n```")
        val items = timeline(listOf(card, next))
        assertTrue(items.any { it.card != null })
        assertFalse(items.any { it.fold != null })
    }

    @Test fun ownLatestMessageCanCollapseAndStillQuotesTheEntireUnsplitBody() {
        val own = question.copy(clientId = "client", canFork = true, text = answer.text)
        val preview = timeline(listOf(own)).single()
        assertEquals(own.text, preview.fullText)
        assertTrue(preview.hasOwnMenu(false, true))
        val fold = requireNotNull(preview.fold)
        assertFalse(fold.open)
        val open = timeline(listOf(own), setOf(fold.key))
        assertEquals(open, timeline(listOf(own), reveal = own.id))
        assertEquals(1, open.count { it.hasOwnMenu(false, true) })
        assertEquals(own.text, open.asReversed().joinToString("") { it.text })
        assertTrue(open.all { it.fold?.open == true })
        assertFalse(timeline(listOf(own.copy(id = "pending/1"))).any { it.fold != null })
        assertFalse(timeline(listOf(own.copy(text = "line\n".repeat(8)))).any { it.fold != null })
    }

    @Test fun groupAndDirectMessagePreviewsKeepTheImageAndOnlyFoldMyText() {
        val me = question.copy(text = "明细\n".repeat(9), imageIds = listOf("photo"))
        val rows = listOf(me, answer)
        val slices = rows.map { row -> buildList<Part> { addParts(row) } }
        val parts = historyParts(rows, emptySet(), slices, chatColumns = 48)
        val preview = parts.single { it.fold != null }
        assertEquals(me.text, preview.fullText)
        assertEquals(me.imageIds, preview.cloudImages)
        assertEquals("user", preview.role)
    }

    @Test fun explicitLinesAndPaneWidthControlEligibility() {
        fun fold(text: String, columns: Int) =
            timeline(listOf(answer.copy(text = text), next), columns = columns).any { it.fold != null }
        assertFalse(fold("a\n".repeat(12), 48))
        assertTrue(fold("a\n".repeat(13), 48))
        assertTrue(fold("字".repeat(300), 40))
        assertFalse(fold("字".repeat(300), 80))
    }
}
