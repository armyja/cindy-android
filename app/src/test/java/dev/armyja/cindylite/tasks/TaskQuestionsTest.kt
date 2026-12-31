package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskQuestionsTest : LocalizedTest() {
    private fun item(id: String = "r", vararg questions: JSONObject) = JSONObject()
        .put("persistId", "row-$id").put("request", JSONObject()
            .put("requestId", id).put("kind", "ask_user_question")
            .put("questions", JSONArray(questions.toList().ifEmpty { listOf(simple()) })))

    private fun simple() = JSONObject().put("question", "Which?").put("id", "q")
    private val JSONObject.request get() = getJSONObject("request")
    private var snapshot: Any? = JSONArray().put(item())
    private var receipt: Any? = JSONObject().put("accepted", true)
    private var current = true
    private var onRead: () -> Unit = {}
    private var onWrite: suspend () -> Unit = {}
    private val writes = mutableListOf<JSONArray>()
    private val rpc = TaskRpc { channel, args ->
        when (channel) {
            "maker:get-pending-interactions" -> {
                assertEquals(1, args.length())
                assertEquals("s", args.getString(0))
                onRead()
                snapshot
            }
            "maker:resolve-interaction" -> {
                assertEquals(2, args.length())
                writes += args
                onWrite()
                receipt
            }
            else -> error("Unexpected RPC $channel")
        }
    }
    private val api = TaskQuestions(rpc) { current }
    private val answer = mapOf("q" to QuestionAnswer(text = "  ok  "))

    @Test fun syncUsesStableKeysAndSendsLabelsInDisplayOrder() = runTest {
        val first = simple().put("header", "Pick").put("options", JSONArray(
            """[{"label":"A","recommended":true,"description":"First"},{"label":"Other (write in)"}]"""))
        val second = JSONObject("""{"question":"More?","multiSelect":true,"options":[{"label":"C"},{"label":"B"}]}""")
        snapshot = JSONArray().put(item("r", first, second))
        val batch = api.load("s").single()
        assertFalse(batch.async)
        assertEquals(QuestionOption("A", "First", true), batch.questions.first().options.single())
        api.begin(batch)
        api.answer(batch, mapOf(
            "q" to QuestionAnswer(setOf("A"), " extra "),
            "More?" to QuestionAnswer(setOf("B", "C"), "explain")
        ))
        assertEquals("r", writes.single().getString(0))
        val decision = writes.single().getJSONObject(1)
        assertEquals(2, decision.length())
        assertEquals("ask_user_question", decision.getString("kind"))
        val values = decision.getJSONObject("answers")
        assertEquals("""["A","extra"]""", values.getString("q"))
        assertEquals("""["C","B","explain"]""", values.getString("More?"))
        assertTrue(api.load("s").isEmpty())
    }

    @Test fun asyncCanHaveNoBlockingFlagAndAnOpaqueJsonStringKey() = runTest {
        val key = """["request_user_input_async","question-1"]"""
        val async = item("r1", simple().put("id", key)).apply { request.put("delivery", "async") }
        snapshot = JSONArray().put(async).put(item("sync")).put(item("r2").apply { request.put("delivery", "async") })
        val list = api.load("s")
        assertEquals(listOf("sync", "r1", "r2"), list.map { it.requestId })
        assertTrue(list[1].async)
        api.begin(list[1])
        api.answer(list[1], mapOf(key to QuestionAnswer(text = " yes ")))
        assertEquals("r1", writes.single().getString(0))
        assertEquals("yes", writes.single().getJSONObject(1).getJSONObject("answers").getString(key))
        assertEquals(listOf("sync", "r2"), api.load("s").map { it.requestId })
    }

    @Test fun onlyAnEditSnoozesNonBlockingTimerOnce() = runTest {
        snapshot = JSONArray().put(item().apply { request.put("isBlocking", false) })
        val batch = api.load("s").single()
        assertTrue(writes.isEmpty())
        api.begin(batch)
        api.begin(api.load("s").single())
        val begin = writes.single().getJSONObject(1)
        assertTrue(begin.getBoolean("inProgress"))
        assertEquals(0, begin.getJSONObject("answers").length())
        api.answer(batch, answer)
        assertEquals(2, writes.size)
        assertFalse(writes.last().getJSONObject(1).has("inProgress"))
    }

    @Test fun validatesChoicesAndUnicodeCodePointsAndMarksOnlyOptionalSkips() = runTest {
        val choice = simple().put("answerConstraints", JSONObject("""{"required":true,"choices":["A","Other"]}"""))
        val free = simple().put("id", "free").put("answerConstraints", JSONObject("""{"required":true,"minLength":1,"maxLength":1}"""))
        val extra = simple().put("id", "extra").put("answerConstraints", JSONObject().put("required", false))
        snapshot = JSONArray().put(item("r", choice, free, extra))
        val batch = api.load("s").single()
        val (a, b, c) = batch.questions
        assertFalse(a.allowText)
        assertFalse(a.canSubmit(QuestionAnswer(setOf("A", "Other"))))
        assertFalse(a.canSubmit(QuestionAnswer(setOf("unlisted"))))
        assertFalse(a.canSubmit(QuestionAnswer(text = "A")))
        assertTrue(b.canSubmit(QuestionAnswer(text = "😀")))
        assertFalse(b.canSubmit(QuestionAnswer(text = "ab")))
        assertTrue(c.canSubmit(QuestionAnswer()))
        assertTrue(runCatching { api.answer(batch, answer) }.exceptionOrNull() is QuestionIssue)
        api.answer(batch, mapOf("q" to QuestionAnswer(setOf("Other")), "free" to QuestionAnswer(text = "😀")))
        val decision = writes.single().getJSONObject(1)
        assertEquals("Other", decision.getJSONObject("answers").getString("q"))
        assertEquals("", decision.getJSONObject("answers").getString("extra"))
        assertEquals("""["extra"]""", decision.getJSONArray("skippedKeys").toString())
    }

    @Test fun ignoresNonQuestionsPrivateFieldsAndMalformedOrInactiveCards() = runTest {
        val rows = JSONArray()
        for (kind in listOf("permission", "plan_review", "plugin_setup", "input_handoff", "issue_confirm")) {
            rows.put(item(kind).apply { request.put("kind", kind) })
        }
        for (flag in listOf("isSecret", "is_secret", "writeOnly", "sensitive")) {
            rows.put(item(flag, simple(), simple().put("id", "hidden").put(flag, true)))
        }
        rows.put(item("pass", simple().put("format", "password")))
        rows.put(item("duplicateKeys", simple(), simple()))
        rows.put(item("duplicateId")).put(item("duplicateId"))
        rows.put(item("expired").apply { request.put("expiresAtMs", 1L) })
        rows.put(item("withdrawn").apply { request.put("withdrawalReason", "closed") })
        rows.put(item("draft").put("retainedDraft", true))
        rows.put(item("foreign").put("sessionId", "different"))
        rows.put(item("normal"))
        snapshot = rows
        assertEquals("normal", api.load("s").single().requestId)
        assertTrue(writes.isEmpty())
    }

    @Test fun noSubmissionAfterWithdrawalReplacementOrSwitchDuringRecheck() = runTest {
        val old = api.load("s").single()
        val other = TaskQuestions(rpc) { true }
        other.load("s")
        assertTrue(runCatching { other.answer(old, answer) }.exceptionOrNull() is QuestionIssue)
        snapshot = JSONArray()
        assertTrue(runCatching { api.answer(old, answer) }.exceptionOrNull() is QuestionIssue)
        snapshot = JSONArray().put(item())
        val restored = api.load("s").single()
        assertNotEquals(old, restored)
        snapshot = JSONArray().put(item("r", simple().put("question", "New?")))
        assertTrue(runCatching { api.answer(restored, answer) }.exceptionOrNull() is QuestionIssue)
        val changed = api.load("s").single()
        onRead = { current = false }
        assertTrue(runCatching { api.answer(changed, answer) }.exceptionOrNull() is QuestionIssue)
        assertTrue(writes.isEmpty())
    }

    @Test fun parallelTapsSendOnlyOnceEvenIfReceiptIsLost() = runTest {
        val batch = api.load("s").single()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        onWrite = { started.complete(Unit); release.await(); throw LinkError("TIMEOUT") }
        val first = async { runCatching { api.answer(batch, answer) }.exceptionOrNull() }
        started.await()
        val second = async { runCatching { api.answer(batch, answer) }.exceptionOrNull() }
        release.complete(Unit)
        assertTrue(first.await() is LinkError)
        assertTrue(second.await() is QuestionIssue)
        assertEquals(1, writes.size)
    }

    @Test fun neitherMissingNorRejectedReceiptsCountAsSuccess() = runTest {
        for (result in listOf(null, JSONObject().put("accepted", false), JSONObject().put("accepted", "true"))) {
            receipt = result
            val batch = api.load("s").single()
            assertTrue(runCatching { api.answer(batch, answer) }.exceptionOrNull() is QuestionIssue)
            assertTrue(runCatching { api.answer(batch, answer) }.exceptionOrNull() is QuestionIssue)
        }
        assertEquals(3, writes.size)
        snapshot = JSONObject()
        assertTrue(runCatching { api.load("s") }.exceptionOrNull() is QuestionIssue)
    }
}
