package dev.armyja.cindylite

import dev.armyja.cindylite.tasks.SetupDecision
import dev.armyja.cindylite.tasks.TaskRpc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class QuestionSetupTest : LocalizedTest() {
    private fun item(id: String, kind: String, fill: JSONObject.() -> Unit) = JSONObject().put("request",
        JSONObject().put("kind", kind).put("requestId", id).apply(fill))
    private fun rows(vararg items: JSONObject) = JSONArray(items.toList())
    private fun plugin() = item("plugin", "plugin_setup") {
        put("revision", 1)
        put("ghost", JSONObject().put("id", "editor").put("name", "Editor"))
        put("steps", JSONArray().put(JSONObject().put("phase", "pending")))
    }
    private fun handoff(revision: Int, until: Long? = null) = item("input", "input_handoff") {
        put("revision", revision)
        put("phase", if (until != null) "finishing" else "ready")
        if (until != null) put("finishingUntil", until)
        put("stepNumber", 1)
        put("purpose", "Complete the form")
        put("controls", JSONArray())
        put("source", JSONObject().put("app", "Editor"))
    }

    private class Host(scope: CoroutineScope, var live: JSONArray) : TaskRpc {
        var active = true
        val state = QuestionState(scope, "s", this, "pc") { active }
        var reads = 0
        var onRead: suspend () -> Unit = {}
        var onWrite: suspend () -> Unit = {}
        val writes = mutableListOf<JSONObject>()

        override suspend fun invoke(channel: String, args: JSONArray): Any = when (channel) {
            "maker:get-pending-interactions" -> {
                assertEquals("s", args.getString(0))
                reads++
                val snapshot = live
                onRead()
                snapshot
            }
            "maker:resolve-interaction" -> {
                writes.add(args.getJSONObject(1))
                onWrite()
                JSONObject().put("accepted", true)
            }
            else -> throw AssertionError("Unexpected RPC $channel")
        }
    }

    @Test fun stayRechecksTheSameRequestAndDoesNotDismissItsNextStep() = runTest {
        val host = Host(this, rows(handoff(1, System.currentTimeMillis() + 60000)))
        val state = host.state
        state.refresh()
        testScheduler.advanceUntilIdle()
        val first = state.setup!!
        val receipt = CompletableDeferred<Unit>()
        host.onWrite = {
            host.live = rows(handoff(2))
            receipt.await()
        }
        assertFalse(state.actOnSetup(first, SetupDecision.SKIP))
        val sent = async { state.actOnSetup(first, SetupDecision.STAY) }
        testScheduler.runCurrent()
        assertTrue(state.submitting)
        assertFalse(state.actOnSetup(first, SetupDecision.STAY))
        receipt.complete(Unit)
        assertTrue(sent.await())
        testScheduler.advanceUntilIdle()
        assertFalse(state.submitting)
        val next = state.setup!!
        assertEquals(first.requestId, next.requestId)
        assertEquals(listOf(SetupDecision.SKIP), next.decisions)
        assertFalse(state.actOnSetup(first, SetupDecision.STAY))
        host.onWrite = { host.live = rows() }
        assertTrue(state.actOnSetup(next, SetupDecision.SKIP))
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("stay", "cancel"), host.writes.map { it.getString("action") })
        assertNull(state.setup)
        assertNull(state.setupError)
        state.close()
    }

    @Test fun aLostReplyLeavesOneReadOnlyCardAndANonSensitiveError() = runTest {
        val host = Host(this, rows(plugin()))
        val state = host.state
        state.refresh()
        testScheduler.advanceUntilIdle()
        val old = state.setup!!
        host.onWrite = { throw IOException("private details") }
        assertFalse(state.actOnSetup(old, SetupDecision.CANCEL))
        testScheduler.advanceUntilIdle()
        state.refresh()
        testScheduler.advanceUntilIdle()
        assertTrue(state.setup!!.decisions.isEmpty())
        assertEquals(tr(R.string.setup_api_unconfirmed), state.setupError)
        assertFalse(state.actOnSetup(state.setup!!, SetupDecision.CANCEL))
        assertFalse(state.actOnSetup(old, SetupDecision.CANCEL))
        assertEquals(1, host.writes.size)
        state.invalidate("plugin")
        testScheduler.advanceUntilIdle()
        assertNull(state.setup)
        assertNull(state.setupError)
        assertFalse(state.desktopOnly)
        state.close()
    }

    @Test fun anUnavailableRefreshCannotRestoreAnActionAfterReceipt() = runTest {
        val host = Host(this, rows(plugin()))
        val state = host.state
        state.refresh()
        testScheduler.advanceUntilIdle()
        val old = state.setup!!
        host.onWrite = { host.onRead = { throw IOException() } }
        assertTrue(state.actOnSetup(old, SetupDecision.CANCEL))
        testScheduler.advanceUntilIdle()
        assertTrue(state.setup!!.decisions.isEmpty())
        assertFalse(state.actOnSetup(old, SetupDecision.CANCEL))
        assertEquals(1, host.writes.size)
        state.close()
    }

    @Test fun higherPriorityRequestsKeepTheirIdentityAndBlockSetupUntilDismissed() = runTest {
        val host = Host(this, rows(
            handoff(1, 1L), plugin(),
            item("permission", "permission") {
                put("toolName", "Read")
                put("input", JSONObject().put("file_path", "/project/doc"))
            },
            item("plan", "plan_review") { put("plan", "Read the file") },
            item("question", "ask_user_question") {
                put("questions", JSONArray().put(JSONObject().put("id", "field").put("question", "Which file?")))
            }
        ))
        val state = host.state
        state.refresh()
        testScheduler.advanceUntilIdle()
        val batch = state.pending!!
        val card = state.setup!!
        assertEquals("plugin", card.requestId)
        assertNotNull(state.permission)
        assertNotNull(state.plan)
        for (id in listOf("permission", "plan", "question")) {
            assertSame(batch, state.pending)
            assertSame(card, state.setup)
            assertFalse(state.actOnSetup(card, SetupDecision.CANCEL))
            state.invalidate(id)
            testScheduler.advanceUntilIdle()
        }
        assertTrue(host.writes.isEmpty())
        assertTrue(state.actOnSetup(card, SetupDecision.CANCEL))
        testScheduler.advanceUntilIdle()
        assertEquals(1, host.writes.size)
        state.invalidate("plugin")
        testScheduler.advanceUntilIdle()
        val expired = state.setup!!
        assertTrue(expired.decisions.isEmpty())
        assertFalse(state.actOnSetup(expired, SetupDecision.STAY))
        state.close()
    }

    @Test fun dismissalsConnectionChangesAndClosureWhileRecheckingStopTheWrite() = runTest {
        for (change in listOf("dismiss", "update", "offline", "close")) {
            val host = Host(this, rows(plugin()))
            val state = host.state
            state.refresh()
            testScheduler.advanceUntilIdle()
            val card = state.setup!!
            val gate = CompletableDeferred<Unit>()
            host.onRead = { gate.await() }
            val sent = async { state.actOnSetup(card, SetupDecision.CANCEL) }
            testScheduler.runCurrent()
            assertEquals(2, host.reads)
            when (change) {
                "dismiss" -> state.invalidate("plugin")
                "update" -> state.invalidate()
                "offline" -> host.active = false
                else -> state.close()
            }
            gate.complete(Unit)
            assertFalse(change, sent.await())
            testScheduler.advanceUntilIdle()
            assertFalse(change, state.actOnSetup(card, SetupDecision.CANCEL))
            assertTrue(change, host.writes.isEmpty())
            assertFalse(state.submitting)
            if (change == "dismiss" || change == "close") assertNull(state.setup)
            state.close()
            assertNull(state.setupError)
        }
    }
}
