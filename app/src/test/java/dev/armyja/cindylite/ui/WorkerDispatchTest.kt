package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolResult
import dev.armyja.cindylite.tasks.WorkerDispatch
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerTarget
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class WorkerDispatchTest : LocalizedTest() {
    private val worker = WorkerMember(
        id = "worker-1", sessionId = "worker-session-1", role = "developer", label = "reviewer",
        status = "running", agent = "codex", model = "sample", title = null,
        deviceId = null, remoteSessionId = null, deviceName = null,
        target = WorkerTarget.Local("worker-session-1")
    )
    private val workers = listOf(worker)

    private fun render(messages: List<Message>, expanded: Set<String> = emptySet()): List<Part> {
        val slices = MessageSlices<Part>().update(messages) { row -> buildList { addParts(row) } }
        return historyParts(messages, expanded, slices, workers).asReversed()
    }

    private fun toolMessage(
        id: String,
        name: String,
        input: String,
        result: String? = """{"ok":true,"target_session_id":"worker-session-1","worker_session_id":"worker-session-1","worker_id":"worker-1"}"""
    ): Message {
        val call = ToolCall(
            rowId = id, useId = "use-$id", name = name, input = input,
            result = result?.let { ToolResult("result-$id", it, failed = false, createdAt = 5L) }
        )
        return Message(id, "system", "", 4L, tool = call)
    }

    private fun dispatchInput(body: String): String = JSONObject()
        .put("target_session_id", "worker-session-1")
        .put("worker_session_id", "worker-session-1")
        .put("worker_id", "worker-1")
        .put("target", "worker-session-1")
        .put("message", body)
        .put("text", body)
        .toString()

    private val canonicalTool = "mcp__cindy_orca__send_to_worker"

    @Test fun dispatchCardStatusAndFallbacksNeverLeakMissingValues() {
        val normal = WorkerDispatch(recipient = "  开发 #reviewer ", body = "  请检查长文  ", failed = false, partial = false)
        assertEquals(DispatchCardStatus.NORMAL, dispatchCardStatus(normal))
        assertEquals("开发 #reviewer", dispatchRecipient(normal))
        assertEquals("请检查长文", dispatchBody(normal, "unavailable"))
        val missing = WorkerDispatch(recipient = "  ", body = null, failed = false, partial = true)
        assertEquals(DispatchCardStatus.UNKNOWN, dispatchCardStatus(missing))
        assertNull(dispatchRecipient(missing))
        assertEquals("unavailable", dispatchBody(missing, "unavailable"))
        val failed = WorkerDispatch(recipient = null, body = "", failed = true, partial = true)
        assertEquals(DispatchCardStatus.FAILED, dispatchCardStatus(failed))
        assertNull(dispatchRecipient(failed))
        assertEquals("unavailable", dispatchBody(failed, "unavailable"))
    }

    @Test fun bodyToggleOnlyAppearsForOverflowingOrExplicitlyExpandedCards() {
        assertFalse(workerCardCanToggle(overflow = false, override = null))
        assertFalse(workerCardCanToggle(overflow = false, override = false))
        assertTrue(workerCardCanToggle(overflow = true, override = null))
        assertTrue(workerCardCanToggle(overflow = false, override = true))
    }

    @Test fun collapsedToolsStillShowOrderedDispatchCardsAndExpandedToolsNeverDuplicateThem() {
        val shortBody = "检查发布清单"
        val messages = listOf(
            Message("user-1", "user", "开始检查", 1L),
            toolMessage("call-1", canonicalTool, dispatchInput(shortBody)),
            toolMessage("read-1", "Read", """{"path":"README.md"}""", result = """{"ok":true}"""),
            toolMessage("call-2", canonicalTool, dispatchInput("复核测试结果")),
            Message("report-1", "worker", "已完成。", 6L, author = "Worker · 审查")
        )
        val collapsed = render(messages)
        val collapsedCards = collapsed.filter { it.role == "dispatch" }
        assertEquals(listOf("dispatch/call-1/0/0", "dispatch/call-2/0/0"), collapsedCards.map { it.key })
        assertEquals(listOf("检查发布清单", "复核测试结果"), collapsedCards.map { it.dispatch?.body })
        assertTrue(collapsedCards.all { it.dispatch != null && it.card == null && it.tool == null })
        assertTrue(collapsedCards.all { it.dispatch?.recipient?.contains("worker-session-1") != true })
        assertEquals("worker", collapsed.single { it.role == "worker" }.role)
        assertNull(collapsed.single { it.role == "worker" }.dispatch)

        val expanded = render(messages, setOf("tools/call-1", "tools/read-1", "tools/call-2"))
        val expandedCards = expanded.filter { it.role == "dispatch" }
        assertEquals(collapsedCards.map { it.key }, expandedCards.map { it.key })
        assertEquals(collapsedCards.map { it.dispatch }, expandedCards.map { it.dispatch })
        assertTrue(expanded.any { it.role == "tool" && it.tool?.rowId == "read-1" })
        assertTrue(expanded.any { it.role == "tool" && it.tool?.rowId == "call-1" })
        // The Worker report and dispatched cards never merge into one part.
        assertTrue(expanded.filter { it.role == "dispatch" }.all { it.reportParts.isEmpty() })
        assertTrue(expanded.filter { it.role == "worker" }.all { it.dispatch == null })
    }

    @Test fun ordinaryToolsProduceNoDispatchCardAndLongDispatchBodyStaysWhole() {
        val ordinary = render(listOf(toolMessage("read-only", "Read", """{"path":"notes.md"}""", result = "ok")))
        assertTrue(ordinary.none { it.role == "dispatch" })
        assertTrue(ordinary.any { it.role == "tools" })

        val longBody = buildString {
            append("【派发开始】\n")
            repeat(100) { append("第 ${it + 1} 段：请核对长文本折叠、展开与选择复制。\n") }
            append("【派发结束】")
        }
        assertTrue(longBody.length > 1536)
        val rendered = render(listOf(toolMessage("call-long", canonicalTool, dispatchInput(longBody))))
        val card = rendered.single { it.role == "dispatch" }
        assertEquals("dispatch/call-long/0/0", card.key)
        assertEquals(longBody, card.dispatch?.body)
        assertEquals(longBody, card.fullText)
        assertNull(card.card)
        assertTrue(workerCardCanToggle(true, null))
    }
}
