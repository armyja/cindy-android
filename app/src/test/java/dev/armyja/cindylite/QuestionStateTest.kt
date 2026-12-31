package dev.armyja.cindylite

import dev.armyja.cindylite.tasks.QuestionAnswer
import dev.armyja.cindylite.tasks.TaskRpc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QuestionStateTest : LocalizedTest() {
    private fun item(id: String) = JSONObject().put("request", JSONObject()
        .put("kind", "ask_user_question").put("requestId", id)
        .put("questions", JSONArray().put(JSONObject().put("question", "Pick").put("id", "q"))))
    private val answer = mapOf("q" to QuestionAnswer(text = "option"))

    @Test fun dismissDuringInitialReadCannotResurrectAnOldCard() = runTest {
        val first = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        val state = QuestionState(this, "s", TaskRpc { _, _ ->
            if (++reads == 1) {
                first.complete(Unit)
                gate.await()
                JSONArray().put(item("old"))
            } else JSONArray().put(item("old")).put(item("new"))
        }) { true }
        state.refresh()
        first.await()
        state.invalidate("old")
        gate.complete(Unit)
        testScheduler.advanceUntilIdle()
        assertEquals(2, reads)
        assertEquals("new", state.pending?.requestId)
        state.close()
    }

    @Test fun aDoubleTapOnlyWritesOnceAndAnUnrelatedDismissalPreservesTheNextCard() = runTest {
        val receipt = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        var writes = 0
        val state = QuestionState(this, "s", TaskRpc { channel, _ ->
            if (channel == "maker:get-pending-interactions") JSONArray().put(item("one")).put(item("two"))
            else {
                writes++
                waiting.complete(Unit)
                receipt.await()
                JSONObject().put("accepted", true)
            }
        }) { true }
        state.refresh()
        testScheduler.advanceUntilIdle()
        val one = state.pending!!
        val first = async { state.answer(one, answer) }
        waiting.await()
        assertFalse(state.answer(one, answer))
        state.invalidate("one")
        receipt.complete(Unit)
        assertTrue(first.await())
        testScheduler.advanceUntilIdle()
        assertEquals("two", state.pending?.requestId)
        assertEquals(1, writes)
        state.close()
        assertNull(state.pending)
        assertFalse(state.answer(one, answer))
    }

    @Test fun unconfirmedWriteRefreshesWithoutPostingTheAnswerAsChat() = runTest {
        val calls = mutableListOf<String>()
        val state = QuestionState(this, "s", TaskRpc { channel, _ ->
            calls += channel
            if (channel == "maker:get-pending-interactions") JSONArray().put(item("one"))
            else throw java.io.IOException("private error")
        }) { true }
        state.refresh()
        testScheduler.advanceUntilIdle()
        val old = state.pending!!
        assertFalse(state.answer(old, answer))
        testScheduler.advanceUntilIdle()
        assertNotSame(old, state.pending)
        assertNotNull(state.error)
        assertFalse(state.error!!.contains("private"))
        assertEquals(1, calls.count { it == "maker:resolve-interaction" })
        assertEquals(0, calls.count { it != "maker:get-pending-interactions" && it != "maker:resolve-interaction" })
        assertFalse(state.answer(old, answer))
        state.close()
    }
}
