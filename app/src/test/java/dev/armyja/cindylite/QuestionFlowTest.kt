package dev.armyja.cindylite

import dev.armyja.cindylite.tasks.QuestionAnswer
import dev.armyja.cindylite.tasks.TaskRpc
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class QuestionFlowTest : LocalizedTest() {
    private fun scenario(block: suspend CoroutineScope.() -> Unit) {
        runBlocking { withTimeout(3_000L, block) }
    }

    private fun item(kind: String, id: String, fill: JSONObject.() -> Unit) =
        JSONObject().put("sessionId", "s").put("request",
            JSONObject().put("kind", kind).put("requestId", id).apply(fill))

    private fun question(id: String = "q") = item("ask_user_question", id) {
        put("delivery", "async").put("isBlocking", false)
        put("questions", JSONArray().put(JSONObject().put("id", "field").put("question", "Which file?")))
    }

    private fun permission(id: String = "permission") = item("permission", id) {
        put("toolName", "Read").put("input", JSONObject().put("file_path", "/project/doc"))
    }

    private fun plan(id: String = "plan") = item("plan_review", id) {
        put("plan", "# Review\nInspect the chosen file.")
    }

    private fun rows(vararg items: JSONObject) = JSONArray(items.toList())
    private val answer = mapOf("field" to QuestionAnswer(text = "doc"))

    /** Hold one RPC after capturing its payload, independently of changes on the host. */
    private class Gate {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun pause() {
            entered.complete(Unit)
            release.await()
        }
    }

    private class Host(private val scope: CoroutineScope, var snapshot: JSONArray) : TaskRpc {
        var connected = true
        val state = QuestionState(scope, "s", this, "pc") { connected }
        var reads = 0
        var nextRead: Gate? = null
        var receipt: Gate? = null
        var loseReceipt = false
        val writes = mutableListOf<Pair<String, JSONObject>>()

        override suspend fun invoke(channel: String, args: JSONArray): Any = when (channel) {
            "maker:get-pending-interactions" -> {
                assertEquals("s", args.getString(0))
                reads++
                val captured = snapshot
                val gate = nextRead
                nextRead = null
                gate?.pause()
                captured
            }
            "maker:resolve-interaction" -> {
                writes += args.getString(0) to args.getJSONObject(1)
                receipt?.pause()
                if (loseReceipt) throw IOException("sensitive transport diagnostic")
                JSONObject().put("accepted", true)
            }
            else -> throw AssertionError("Unexpected channel $channel")
        }

        // Called only by the test on the same runBlocking event loop, after releasing any gates.
        suspend fun settle() {
            val parent = scope.coroutineContext.job
            while (parent.children.any()) parent.children.toList().joinAll()
        }

        suspend fun load() {
            state.refresh()
            settle()
        }
    }

    @Test fun mixedSnapshotSerializesActionsEvenWhenTheHostStillListsSettledItems() = scenario {
        val host = Host(this, rows(question(), plan(), permission()))
        val state = host.state
        host.load()
        assertEquals(1, host.reads)
        val approval = state.permission!!
        val review = state.plan!!
        val batch = state.pending!!
        assertFalse(state.review(review, true, ""))
        state.begin(batch)
        host.settle()
        assertFalse(state.answer(batch, answer))
        assertTrue(host.writes.isEmpty())

        val gate = Gate()
        host.receipt = gate
        val decision = async { state.decide(approval, false) }
        gate.entered.await()
        assertTrue(state.submitting)
        assertFalse(state.decide(approval, true))
        assertFalse(state.answer(batch, answer))
        assertFalse(state.review(review, true, ""))
        state.invalidate("unrelated")
        gate.release.complete(Unit)
        assertTrue(decision.await())
        host.settle()
        assertNull(state.permission)
        assertSame(review, state.plan)
        state.begin(batch)
        host.settle()
        assertFalse(state.answer(batch, answer))
        assertEquals(1, host.writes.size)

        assertTrue(state.review(review, false, "Clarify the steps"))
        host.settle()
        assertNull(state.plan)
        assertSame(batch, state.pending)
        assertTrue(state.answer(batch, answer))
        host.settle()
        assertFalse(state.submitting)
        assertNull(state.pending)
        assertNull(state.permission)
        assertNull(state.plan)
        assertEquals(listOf("permission", "plan", "q"), host.writes.map { it.first })
        assertEquals("deny", host.writes[0].second.getString("behavior"))
        assertEquals("Clarify the steps", host.writes[1].second.getString("reason"))
        assertEquals("doc", host.writes[2].second.getJSONObject("answers").getString("field"))
        state.close()
    }

    @Test fun dismissalsDuringReadDiscardOldSnapshotAndPreserveTheQuestionBeingTyped() = scenario {
        val host = Host(this, rows(permission(), plan(), question()))
        val state = host.state
        host.load()
        val focus = state.pending!!
        val stale = Gate()
        host.nextRead = stale
        host.snapshot = rows(plan("stale-plan"), permission("stale-permission"), question())
        state.refresh()
        stale.entered.await()
        state.invalidate("permission")
        state.invalidate("plan")
        repeat(5) { state.invalidate() }
        val fresh = Gate()
        host.nextRead = fresh
        host.snapshot = rows(question("new"), permission(), plan(), question(), permission("next"), plan("next-plan"))
        stale.release.complete(Unit)
        fresh.entered.await()
        assertNull(state.permission)
        assertNull(state.plan)
        assertSame(focus, state.pending)
        fresh.release.complete(Unit)
        host.settle()
        assertEquals(3, host.reads)
        assertEquals("next", state.permission?.requestId)
        assertEquals("next-plan", state.plan?.requestId)
        assertSame(focus, state.pending)
        state.invalidate("q")
        host.settle()
        assertEquals("new", state.pending?.requestId)
        assertTrue(host.writes.isEmpty())
        state.close()
    }

    @Test fun withdrawalDuringPreflightBlocksEveryKindOfDecision() = scenario {
        for (request in listOf(permission(), plan(), question())) {
            val id = request.getJSONObject("request").getString("requestId")
            val host = Host(this, rows(request, question("next")))
            val state = host.state
            host.load()
            val gate = Gate()
            host.nextRead = gate
            val result = async {
                when (id) {
                    "permission" -> state.decide(state.permission!!, true)
                    "plan" -> state.review(state.plan!!, true, "")
                    else -> state.answer(state.pending!!, answer)
                }
            }
            gate.entered.await()
            state.invalidate(id)
            gate.release.complete(Unit)
            assertFalse(id, result.await())
            host.settle()
            assertTrue(id, host.writes.isEmpty())
            assertNull(state.permission)
            assertNull(state.plan)
            assertEquals("next", state.pending?.requestId)
            assertFalse(state.submitting)
            state.close()
        }
    }

    @Test fun withdrawingAnAsyncQuestionAlsoStopsItsInProgressNotification() = scenario {
        val host = Host(this, rows(question(), question("next")))
        val state = host.state
        host.load()
        val gate = Gate()
        host.nextRead = gate
        state.begin(state.pending!!)
        gate.entered.await()
        state.invalidate("q")
        gate.release.complete(Unit)
        host.settle()
        assertEquals("next", state.pending?.requestId)
        assertTrue(host.writes.isEmpty())
        state.close()
    }

    @Test fun closingOrChangingConnectionDuringApprovalPreventsWritesAndRefresh() = scenario {
        for (close in listOf(true, false)) {
            val host = Host(this, rows(permission(), plan(), question()))
            val state = host.state
            host.load()
            val gate = Gate()
            host.nextRead = gate
            val decision = async { state.decide(state.permission!!, true) }
            gate.entered.await()
            if (close) state.close() else host.connected = false
            gate.release.complete(Unit)
            assertFalse(decision.await())
            host.load()
            assertEquals(2, host.reads)
            assertTrue(host.writes.isEmpty())
            state.close()
            assertNull(state.permission)
            assertNull(state.plan)
            assertNull(state.pending)
        }
    }

    @Test fun lostApprovalReceiptNeverReplaysOrHidesAnUnrelatedPlan() = scenario {
        val host = Host(this, rows(permission(), plan(), question()))
        val state = host.state
        host.load()
        val approval = state.permission!!
        host.loseReceipt = true
        assertFalse(state.decide(approval, true))
        host.settle()
        assertNull(state.permission)
        assertTrue(state.desktopOnly)
        assertFalse(state.permissionError!!.contains("sensitive transport diagnostic"))
        assertFalse(state.decide(approval, true))
        host.load()
        assertEquals("plan", state.plan?.requestId)
        assertEquals("q", state.pending?.requestId)
        assertEquals(1, host.writes.size)
        state.close()
    }
}
