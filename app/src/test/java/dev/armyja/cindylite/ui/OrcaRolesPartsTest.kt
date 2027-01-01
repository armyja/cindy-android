package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import org.junit.Assert.*
import org.junit.Test

class OrcaRolesPartsTest : LocalizedTest() {
    private fun parts(message: Message): List<Part> {
        val out = mutableListOf<Part>()
        out.addParts(message)
        return out
    }

    @Test fun workerAndLeadStayNonEmptyWithDistinctAuthorsAndNeverBecomeCards() {
        val cardText = "处理说明\n```cindy-ui\n{\"version\":1,\"seq\":1,\"op\":\"create\"}\n```\n结束"
        val worker = Message("worker-1", "worker", cardText, 1_000L, clientId = "client-w", author = "Worker · 质量")
        val lead = Message("lead-1", "lead", cardText, 2_000L, clientId = "client-l", author = "Lead")
        val user = Message("user-1", "user", "普通用户消息", 3_000L, clientId = "client-u")

        val workerParts = parts(worker)
        val leadParts = parts(lead)
        val userParts = parts(user)

        assertTrue(workerParts.isNotEmpty())
        assertTrue(leadParts.isNotEmpty())
        assertTrue(userParts.isNotEmpty())
        assertEquals("worker", workerParts.first().role)
        assertEquals("lead", leadParts.first().role)
        assertEquals("user", userParts.first().role)
        assertEquals("Worker · 质量", workerParts.first().author)
        assertEquals("Lead", leadParts.first().author)
        assertNull(userParts.first().author)
        assertNotEquals(workerParts.first().author, leadParts.first().author)
        assertEquals("user", userParts.first().role)

        assertTrue(workerParts.all { it.role == "worker" && it.card == null })
        assertTrue(leadParts.all { it.role == "lead" && it.card == null })
        assertTrue(workerParts.joinToString("\n") { it.text }.contains("cindy-ui"))
        assertTrue(leadParts.joinToString("\n") { it.text }.contains("cindy-ui"))
        assertTrue(userParts.joinToString("\n") { it.text }.contains("普通用户消息"))
    }

    @Test fun assistantCardRenderingStaysAssistantOnlyAndFallbacksAreDistinct() {
        val cardText = "```cindy-ui\n{\"version\":1,\"seq\":1,\"op\":\"create\"}\n```"
        val assistant = parts(Message("assistant-1", "assistant", cardText, 1_000L))
        assertTrue(assistant.any { it.card != null })
        val worker = parts(Message("worker-2", "worker", cardText, 2_000L))
        val lead = parts(Message("lead-2", "lead", cardText, 3_000L))
        assertTrue(worker.isNotEmpty() && worker.all { it.card == null })
        assertTrue(lead.isNotEmpty() && lead.all { it.card == null })
    }
}
