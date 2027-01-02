package dev.armyja.cindylite

import dev.armyja.cindylite.tasks.QuestionAnswer
import dev.armyja.cindylite.tasks.ConfirmationDecision
import dev.armyja.cindylite.tasks.PermissionChoice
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

    private fun permission() = JSONObject("""{"request":{"requestId":"p","kind":"permission",
        "toolName":"Read","input":{"path":"sample.txt"},
        "suggestions":[{"type":"codexSessionApproval","destination":"session"}]}}""")

    private fun diagnostic(id: String) = JSONObject().put("request", JSONObject()
        .put("kind", "phone_diagnostics").put("requestId", id).put("revision", 1)
        .put("purpose", "Review device status").put("computerName", "Desktop"))

    @Test fun oneSnapshotQueuesDecisionsWithoutReplacingAnUnchangedQuestion() = runTest {
        val writes = mutableListOf<String>()
        var reads = 0
        val rows = JSONArray().put(diagnostic("a")).put(item("q")).put(diagnostic("b"))
        val state = QuestionState(this, "s", TaskRpc { name, args ->
            when (name) {
                "maker:get-pending-interactions" -> {
                    assertEquals("s", args.getString(0))
                    reads++
                    JSONArray(rows.toString())
                }
                "maker:resolve-interaction" -> {
                    val id = args.getString(0)
                    val data = args.getJSONObject(1)
                    writes.add(id)
                    if (id == "p") {
                        assertEquals("allow", data.getString("behavior"))
                        assertEquals("session", data.getJSONArray("permissionUpdates").getJSONObject(0)
                            .getString("destination"))
                    }
                    if (id == "a") assertEquals("declined", data.getString("action"))
                    JSONObject().put("accepted", true)
                }
                else -> error("Unexpected RPC")
            }
        }, "pc") { true }
        state.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals(1, reads)
        val first = requireNotNull(state.confirmation)
        val question = requireNotNull(state.pending)
        assertFalse(state.desktopOnly)
        val deny = ConfirmationDecision.DeclinePhoneDiagnostics
        assertFalse(state.confirm(first, deny))
        rows.put(permission())
        state.onInteractionEvent("maker:interaction-request", JSONObject().put("sessionId", "s"))
        testScheduler.advanceUntilIdle()
        assertEquals(2, reads)
        assertSame(question, state.pending)
        assertSame(first, state.confirmation)
        assertFalse(state.answer(question, answer))
        assertFalse(state.confirm(first, deny))
        assertTrue(writes.isEmpty())
        assertTrue(state.decide(requireNotNull(state.permission), PermissionChoice.SESSION))
        testScheduler.advanceUntilIdle()
        assertNull(state.permission)
        assertSame(question, state.pending)
        assertTrue(state.answer(question, answer))
        testScheduler.advanceUntilIdle()
        assertTrue(state.confirm(first, deny))
        testScheduler.advanceUntilIdle()
        assertFalse(state.confirm(first, deny))
        assertEquals("b", state.confirmation?.requestId)
        state.invalidate("b")
        testScheduler.advanceUntilIdle()
        assertFalse(state.hasPending)
        assertFalse(state.desktopOnly)
        assertEquals(listOf("p", "q", "a"), writes)
        state.close()
    }

    @Test fun otherComputerAndExpiredWrapperCannotSupplyAnInputOrDismissAValidCard() = runTest {
        val rows = JSONArray()
            .put(item("a").put("sourceDeviceId", "wrong"))
            .put(item("b").put("expiresAtMs", 1))
            .put(item("c").apply { getJSONObject("request").put("desktopOnly", true) })
            .put(item("d").apply { getJSONObject("request").put("metadata", JSONObject().put("deviceId", "wrong")) })
            .put(item("valid").put("deviceId", "pc"))
        val state = QuestionState(this, "s", TaskRpc { name, _ ->
            assertEquals("maker:get-pending-interactions", name)
            rows
        }, "pc") { true }
        state.refresh()
        testScheduler.advanceUntilIdle()
        assertEquals("valid", state.pending?.requestId)
        val dismissal = JSONObject().put("sessionId", "s").put("requestId", "valid")
            .put("request", JSONObject().put("sourceDeviceId", "wrong"))
        assertFalse(state.onInteractionEvent("maker:interaction-dismissed", dismissal))
        assertEquals("valid", state.pending?.requestId)
        state.close()
    }

    @Test fun retiredAndSameIdEditedConfirmationsCannotBeSubmittedOrBecomeQuestions() = runTest {
        var writes = 0
        var foreground = true
        val row = diagnostic("d")
        val state = QuestionState(this, "s", TaskRpc { name, _ ->
            if (name == "maker:get-pending-interactions") JSONArray().put(row)
            else { writes++; JSONObject().put("accepted", true) }
        }, "pc") { foreground }
        state.refresh()
        testScheduler.advanceUntilIdle()
        val old = requireNotNull(state.confirmation)
        val action = ConfirmationDecision.DeclinePhoneDiagnostics
        foreground = false
        assertFalse(state.confirm(old, action))
        foreground = true
        row.getJSONObject("request").put("revision", 2)
        assertFalse(state.confirm(old, action))
        testScheduler.advanceUntilIdle()
        val next = requireNotNull(state.confirmation)
        assertNotSame(old, next)
        assertFalse(state.confirm(old, action))
        state.invalidate("d")
        assertFalse(state.confirm(next, action))
        testScheduler.advanceUntilIdle()
        assertNull(state.confirmation)
        assertEquals(0, writes)
        state.close()
    }

    @Test fun scopedPushHintsCanOnlyRefreshOrDismissAndNeverAuthorize() = runTest {
        var active = true
        var reads = 0
        val state = QuestionState(this, "s", TaskRpc { name, args ->
            assertEquals("maker:get-pending-interactions", name)
            assertEquals("s", args.getString(0))
            reads++
            JSONArray().put(item("from-host")).put(item("next"))
        }, "pc") { active }
        fun event() = JSONObject().put("sessionId", "s").put("sourceDeviceId", "pc")
        val request = "maker:interaction-request"
        val dismiss = "maker:interaction-dismissed"
        assertFalse(state.onInteractionEvent(request, event().put("sessionId", "other")))
        assertFalse(state.onInteractionEvent(request, event().put("sourceDeviceId", "other")))
        assertFalse(state.onInteractionEvent(request, event().put("request", JSONObject().put("sessionId", "w"))))
        assertFalse(state.onInteractionEvent("maker:input:projection", event()))
        active = false
        assertFalse(state.onInteractionEvent(request, event()))
        testScheduler.advanceUntilIdle()
        assertEquals(0, reads)
        active = true
        assertTrue(state.onInteractionEvent(request, item("untrusted").put("sessionId", "s")))
        testScheduler.advanceUntilIdle()
        assertEquals("from-host", state.pending?.requestId)
        assertTrue(state.onInteractionEvent(dismiss, event().put("requestId", "from-host")
            .put("request", JSONObject().put("requestId", "next"))))
        testScheduler.advanceUntilIdle()
        assertEquals("from-host", state.pending?.requestId)
        assertTrue(state.onInteractionEvent(dismiss, event().put("requestId", "from-host")))
        assertEquals("next", state.pending?.requestId)
        testScheduler.advanceUntilIdle()
        assertTrue(state.onInteractionEvent("local-db:sessions:activity", event().put("phase", "needs-interaction")))
        testScheduler.advanceUntilIdle()
        assertEquals(4, reads)
        assertEquals("next", state.pending?.requestId)
        state.close()
        assertFalse(state.onInteractionEvent(request, event()))
    }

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
