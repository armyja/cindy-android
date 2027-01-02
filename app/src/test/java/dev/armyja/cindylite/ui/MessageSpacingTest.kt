package dev.armyja.cindylite.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.AutomationOrigin
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.SessionOrigin
import org.junit.Assert.*
import org.junit.Test

class MessageSpacingTest : LocalizedTest() {
    private val both = Modifier.padding(vertical = 3.dp)
    private fun row(role: String) = Part("id/0", role, 10, "line", "line", true, true, false, 0)

    @Test fun adjacentTopLevelEntriesShareBothEdges() {
        for (role in listOf("user", "assistant", "system", "error", "tools", "pictures", "file", "videos",
            "dispatch", "worker", "automation", "lead", "session")) {
            assertEquals(role, both, Modifier.timelineSpacing(row(role)))
        }
        assertEquals(Modifier, Modifier.timelineSpacing(row("tool")))
        assertEquals(Modifier, Modifier.timelineSpacing(row("more")))
        assertEquals(Modifier, Modifier.timelineSpacing(row("assistant").copy(workGroup = "g")))
    }

    @Test fun splittingOrFoldingNeverInsertsWhitespaceInsideAMessage() {
        val body = "段落及文字\n".repeat(900)
        val source = Message("m", "assistant", body, 20)
        val chunks = buildList { splitMessage(source, body, 1536) }
        assertTrue(chunks.size > 2)
        assertEquals(Modifier.padding(top = 3.dp), Modifier.timelineSpacing(chunks.first()))
        assertEquals(Modifier.padding(bottom = 3.dp), Modifier.timelineSpacing(chunks.last()))
        chunks.drop(1).dropLast(1).forEach { assertEquals(Modifier, Modifier.timelineSpacing(it)) }
        for (message in listOf(source.copy(role = "worker"), source.copy(role = "lead"),
            source.copy(role = "session", sessionOrigin = SessionOrigin(senderSessionId = "elsewhere")),
            source.copy(role = "user", automation = AutomationOrigin("a", "Schedule")))) {
            val parts = buildList { addParts(message) }
            val card = historyParts(listOf(message), emptySet(), listOf(parts)).single()
            assertTrue(card.reportParts.size > 1)
            assertEquals(both, Modifier.timelineSpacing(card))
        }
    }
}
