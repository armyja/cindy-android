package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.auth.SessionVault
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class AnswerInteractionsTest {
    private val task = RecentHistory.Key("account", "device", "task")
    private val card = AnswerAddress(task, "answer", 0)
    private class Vault : SessionVault {
        override val deviceId = "test"
        var data: String? = null
        override fun read() = data
        override fun write(refreshToken: String?) { data = refreshToken }
    }

    @Test fun receiptsAreScopedAndOnlyPersistAcceptedDigests() = runTest {
        val vault = Vault()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val actions = AnswerInteractions(this, vault, dispatcher)
        assertFalse(actions.ready)
        testScheduler.advanceUntilIdle()
        assertTrue(actions.ready)
        val fields = actions.fields(card)
        fields.update("input", "private input")
        assertEquals("private input", actions.fields(card).values["input"])
        val token = card.token("Ready")
        assertNull(vault.data)
        actions.accept(token)
        actions.accept(token)
        testScheduler.advanceUntilIdle()
        assertEquals(token, vault.data)
        val renewed = AnswerInteractions(this, vault, dispatcher)
        testScheduler.advanceUntilIdle()
        assertTrue(renewed.fields(card).values.isEmpty())
        assertTrue(renewed.submitted(card.token("  Ready\n")))
        assertFalse(renewed.submitted(card.token("Changed")))
        for (other in listOf(card.copy(ordinal = 1), card.copy(message = "other"),
            card.copy(task = task.copy(owner = "other")), card.copy(task = task.copy(source = "other")),
            card.copy(task = task.copy(id = "other")))) {
            assertFalse(renewed.submitted(other.token("Ready")))
            assertTrue(actions.fields(other).values.isEmpty())
        }
        actions.clear()
        testScheduler.advanceUntilIdle()
        assertTrue(fields.values.isEmpty())
        assertNull(vault.data)
    }

    @Test fun submissionMustReferToTheSameClosedAssistantCard() {
        fun block(value: String) = "```cindy-ui\n$value\n```"
        val row = Message("answer", "assistant", block("a") + "\nprose\n" + block("b"), 1)
        assertTrue(card.matches(listOf(row), "a\n"))
        assertFalse(card.matches(listOf(row), "b\n"))
        assertTrue(card.copy(ordinal = 1).matches(listOf(row), "b\n"))
        assertFalse(card.matches(listOf(row, row), "a\n"))
        assertFalse(card.matches(listOf(row.copy(role = "user")), "a\n"))
        assertFalse(card.matches(listOf(row.copy(id = "other")), "a\n"))
        assertFalse(card.matches(listOf(row.copy(text = block("a").dropLast(3))), "a\n"))
    }

    @Test fun discardedOrOversizedValuesCannotEnterCardState() {
        val fields = AnswerFields()
        fields.update("\$width", 1)
        fields.update("payload", JSONObject())
        fields.update("long", "x".repeat(16001))
        assertTrue(fields.values.isEmpty())
        fields.update("choice", false)
        fields.update("count", 4)
        assertEquals(mapOf("choice" to false, "count" to 4), fields.values)
        fields.clear()
        assertTrue(fields.values.isEmpty())
    }

    @Test fun boundsApplyToBothTreeDepthAndExpandedListCost() {
        val node = AnswerNode("a", "text", JSONObject(), emptyList())
        assertTrue(renderableRepeat(listOf(node), 48))
        assertFalse(renderableRepeat(listOf(node), 49))
        assertFalse(renderableRepeat(List(3) { node }, 40))
        assertFalse(renderableRepeat(listOf(node.copy(kind = "repeat")), 1))
        assertFalse(renderableCard(List(481) { node }))
        assertTrue(renderableCard(List(12) { node }))
        var parent = node
        repeat(16) { parent = node.copy(children = listOf(parent)) }
        assertFalse(renderableCard(listOf(parent)))
    }
}
