package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskPreviewsTest : LocalizedTest() {
    private val task = Task("s", "title", null, "codex", "model", 42, false, "", activityAt = 41)
    private val key = RecentHistory.Key("owner", "device", task.id)

    @Test fun onlyReusesTheSameActivityWithinTheSameAccountAndDevice() {
        val previews = TaskPreviews()
        previews.resolve(key, task.copy(preview = "last"))
        assertEquals("last", previews.resolve(key, task).preview)
        assertEquals("", previews.resolve(key.copy(source = "other"), task).preview)
        assertEquals("", previews.resolve(key.copy(owner = "other"), task).preview)
        assertEquals("", previews.resolve(key, task.copy(activityAt = 45)).preview)
        previews.resolve(key, task.copy(preview = "last"))
        assertEquals("", previews.resolve(key, task.copy(clearedAt = 41)).preview)
    }

    @Test fun avoidsUnstructuredSystemRowsAndClientMetadata() {
        val cache = TaskPreviews()
        val history = listOf(
            Message("user", "user", "hi", 41),
            Message("answer", "assistant", "first\nsecond", 42),
            Message("tool", "system", "使用工具 · Test", 43),
            Message("pending/1", "user", "not sent", 44)
        )
        assertEquals("first second", cache.resolve(key, task, history).preview)
        assertEquals("stream", cache.resolve(key, task.copy(running = true), history, "stream").preview)
        assertEquals("", JSONObject("""{"id":"s","summary":"wrong"}""").task().preview)
        assertEquals("hello", previewLine("[客户端说明] hidden\n\nhello"))
        assertEquals("［互动内容］", previewLine("```cindy-ui\n{}\n```"))
    }

    @Test fun evictionAndLogoutRemoveCachedText() {
        val cache = TaskPreviews(1)
        cache.resolve(key, task.copy(preview = "first"))
        cache.resolve(key.copy(id = "j"), task.copy(id = "j", preview = "second"))
        assertEquals("", cache.resolve(key, task).preview)
        cache.clear()
        assertEquals("", cache.resolve(key.copy(id = "j"), task.copy(id = "j")).preview)
    }

    @Test fun lateResultUsesSafeLabelEvenWhenTheCallPrecedesNewerText() {
        val cache = TaskPreviews()
        val call = ToolCall("tool", "t", "Read", """{"file_path":"/private/demo.kt"}""",
            result = ToolResult("result", "not for the board", createdAt = 55))
        val list = listOf(Message("t", "system", "", 30, tool = call), Message("a", "assistant", "Earlier", 48))
        val fresh = cache.resolve(key, task.copy(preview = "old"), list)
        assertEquals("读取 demo.kt", fresh.preview)
        assertEquals(fresh.preview, cache.resolve(key, task.copy(preview = "stale", activityAt = 50)).preview)
        assertEquals("New", cache.resolve(key, task.copy(preview = "New", activityAt = 56)).preview)
    }

    @Test fun taskActivityAfterTextDoesNotMakeHostSnippetBetterThanHistory() {
        val cache = TaskPreviews()
        val text = Message("a", "assistant", "**新消息**", 40)
        val host = task.copy(preview = "old")
        assertEquals("新消息", cache.resolve(key, host, listOf(text)).preview)
        assertEquals("新消息", cache.resolve(key, host).preview)
        assertEquals("old", cache.resolve(key, host.copy(clearedAt = 40), listOf(text)).preview)
    }

    @Test fun pushesAreImmediateAndLateReadsCannotUndoThem() {
        val cache = TaskPreviews()
        val old = listOf(Message("a", "user", "earlier", 41))
        cache.resolve(key, task, old)
        val started = cache.epoch
        cache.push(key, task, listOf(TaskChange("s", text = "**新的", messageId = "r"),
            TaskChange("s", text = "回复**", messageId = "r", append = true)))
        assertEquals("新的回复", cache.displayed(key, task))
        assertEquals("新的回复", cache.resolve(key, task.copy(activityAt = 80), readEpoch = started).preview)
        assertEquals("新的回复", cache.resolve(key, task, old, readEpoch = started).preview)
        assertEquals("", cache.displayed(key.copy(source = "pc2"), task))
        assertEquals("", cache.displayed(key.copy(owner = "other"), task))
        val confirmed = old + Message("r", "assistant", "答复完成", 90)
        assertEquals("答复完成", cache.resolve(key, task, confirmed).preview)
        assertEquals("答复完成", cache.resolve(key, task.copy(activityAt = 90)).preview)
    }

    @Test fun actualToolFramesAndWorkPatchSupersedePreviousText() {
        val cache = TaskPreviews()
        val old = listOf(Message("a", "assistant", "first", 37))
        cache.resolve(key, task, old)
        val frame = JSONObject("""{"sessionId":"s","event":{"type":"tool_use","data":{"toolName":"Edit",
            "toolUseId":"t","input":{"file_path":"/private/src/App.kt","body":"not visible"}}}}""")
        val result = JSONObject("""{"sessionId":"s","event":{"type":"tool_result","data":{"toolUseId":"t",
            "output":"sensitive result"}}}""")
        cache.push(key, task, TaskPush.parse("maker:event", frame))
        assertEquals("编辑 App.kt", cache.displayed(key, task))
        cache.push(key, task, TaskPush.parse("maker:event", result))
        assertEquals("编辑 App.kt", cache.resolve(key, task, old, "first").preview)
        val work = HistoryWork("s", "g", "u", "r", 55, 0, true, 3, "a", null, null, emptyList(), null)
        val workRow = Message("u", "work", "", 55, work = work)
        val ready = cache.resolve(key, task, old + workRow)
        assertEquals("正在工作", ready.preview)
        val patch = WorkPatch("a", work.copy(revision = "b", end = 80, streaming = false))
        cache.push(key, ready, listOf(TaskChange("s", workPatch = patch, historyOnly = true)))
        assertEquals("工作记录", cache.displayed(key, ready))
        assertEquals("工作记录", cache.resolve(key, ready, (old + workRow).applyWorkPatch(patch)).preview)
    }

    @Test fun workLineUpdatesUseOnlyTheFinalOperationAndNeverSurfaceItsPayload() {
        val payload = JSONObject("""{"version":1,"baseRevision":"one","item":{"type":"work","key":"g",
            "summary":{"key":"g","firstMessageId":"a","lastMessageId":"b","revision":"two",
            "contentRevision":"body","toolCount":2,"lines":[{"kind":"thinking","text":"private"},
            {"kind":"tool","toolName":"Edit","descriptor":{"path":"private.txt","diff":"private"}}]}}}""")
        val patch = requireNotNull(payload.workPatch("s"))
        assertEquals("body", patch.work.contentRevision)
        val cache = TaskPreviews()
        cache.push(key, task, listOf(TaskChange("s", workPatch = patch, historyOnly = true)))
        assertEquals("编辑文件", cache.displayed(key, task))
        val row = Message("a", "work", "", 55, work = patch.work)
        assertEquals("编辑文件", cache.resolve(key, task, listOf(row)).preview)
        val lines = payload.getJSONObject("item").getJSONObject("summary").getJSONArray("lines")
        lines.put(JSONObject("""{"kind":"thinking","text":"private"}"""))
        assertNull(payload.workPatch("s")!!.work.lastToolName)
        assertEquals("工作记录", row.copy(work = patch.work.copy(lastToolName = "private")).previewText())
    }

    @Test fun boundCreatedMessageAndAttachmentOnlyReceiptUpdateTheRow() {
        val cache = TaskPreviews()
        val frame = JSONObject("""{"sessionId":"s","message":{"sessionId":"s","role":"user",
            "id":"one","content":{"text":"[Next](url)"}}}""")
        fun deliver() = cache.push(key, task, TaskPush.parse("local-db:messages:created", frame))
        deliver()
        assertEquals("Next", cache.displayed(key, task))
        frame.getJSONObject("message").put("sessionId", "other").put("content", "wrong")
        deliver()
        assertEquals("Next", cache.displayed(key, task))
        val pending = Message("pending/1", "user", "", 55, attachments = listOf(MessageAttachment("movie.mp4", "video/mp4")))
        cache.push(key, task, listOf(TaskChange("s", previewRow = pending)))
        assertTrue(cache.displayed(key, task).contains("movie.mp4"))
        assertEquals("", cache.displayed(key, task.copy(clearedAt = 60)))
        cache.clear()
        assertEquals("", cache.displayed(key, task))
    }
}
