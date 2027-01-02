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
        val afterThinking = requireNotNull(payload.workPatch("s")).work
        assertEquals("Edit", afterThinking.lastToolName)
        assertFalse(afterThinking.hasThinkingTail)
        assertEquals("编辑文件", row.copy(work = afterThinking).previewText())
        assertEquals("工作记录", row.copy(work = patch.work.copy(lastToolName = "private")).previewText())
    }

    @Test fun summaryAndPatchUseTheSameSanitizedLabelAndOnlyTheStreamingFlagStartsAClock() {
        val summary = JSONObject("""{"key":"g","firstMessageId":"a","lastMessageId":"b","revision":"two",
            "isStreaming":false,"hasRunningTools":true,"toolCount":1,"lines":[{"kind":"tool","key":"c1",
            "toolName":"Bash","descriptor":{"kind":"command","command":"git status","intent":{"action":"gitStatus"}}}]}""")
        val payload = JSONObject("""{"version":1,"baseRevision":"one","item":{"type":"work","key":"g"}}""")
        payload.getJSONObject("item").put("summary", summary)
        val patch = requireNotNull(payload.workPatch("s"))
        val cache = TaskPreviews()
        cache.push(key, task, listOf(TaskChange("s", workPatch = patch, historyOnly = true)))
        assertEquals("git status", cache.displayed(key, task))
        val row = Message("a", "work", "", 55, work = patch.work)
        assertEquals("git status", cache.resolve(key, task, listOf(row)).preview)
        summary.getJSONArray("lines").put(JSONObject("""{"kind":"thinking","text":"hidden"}"""))
        val withThinking = requireNotNull(payload.workPatch("s")).work
        assertEquals("git status", row.copy(work = withThinking).previewText())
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

    @Test fun pushPatchAndResolvePreserveSpecificLabelForMatchedInvocation() {
        val cache = TaskPreviews()
        val old = listOf(Message("m0", "assistant", "before", 30))
        cache.resolve(key, task, old)
        val toolFrame = JSONObject("""{"sessionId":"s","persistId":"p1","event":{"type":"tool_use",
            "data":{"toolName":"Bash","toolUseId":"u1","input":{"command":"git status"}}}}""")
        cache.push(key, task, TaskPush.parse("maker:event", toolFrame))
        assertEquals("git status", cache.displayed(key, task))

        // local-db:messages:created enriches clientId for the same call without raw input.
        val created = Message("p1", "tool_use", "", 50, clientId = "c1",
            tool = ToolCall("p1", "u1", "Bash", null))
        cache.push(key, task, listOf(TaskChange("s", previewRow = created)))
        assertEquals("git status", cache.displayed(key, task))

        // workPatch with matching line.key and null lastToolLabel must not downgrade.
        val work = HistoryWork("s", "g1", "w1", "w2", 50, 0, true, 1, "r1",
            null, null, emptyList(), null, lastToolName = "Bash", lastToolKey = "c1", lastToolLabel = null)
        cache.push(key, task, listOf(TaskChange("s", workPatch = WorkPatch("r0", work), historyOnly = true)))
        assertEquals("git status", cache.displayed(key, task))

        // resolve covering the pending overlay keeps the specific label in cache.
        val workRow = Message("w1", "work", "", 50, work = work)
        assertEquals("git status", cache.resolve(key, task, old + workRow).preview)
        // Silent refresh with generic label string still does not downgrade the same line.key.
        val genericWork = work.copy(revision = "r2", end = 60, streaming = false, lastToolLabel = "运行命令")
        assertEquals("git status", cache.resolve(key, task.copy(activityAt = 60),
            old + Message("w1", "work", "", 50, work = genericWork)).preview)

        // Direct line.key match against toolUseId without an intermediate created message.
        val otherKey = key.copy(id = "s2")
        val otherTask = task.copy(id = "s2")
        cache.push(otherKey, otherTask, TaskPush.parse("maker:event",
            JSONObject("""{"sessionId":"s2","persistId":"p2","event":{"type":"tool_use",
                "data":{"toolName":"Edit","toolUseId":"u2","input":{"file_path":"/src/App.kt"}}}}""")))
        val matched = HistoryWork("s2", "g2", "a2", "b2", 55, 0, true, 1, "r1",
            null, null, emptyList(), null, lastToolName = "Edit", lastToolKey = "u2", lastToolLabel = null)
        cache.push(otherKey, otherTask, listOf(TaskChange("s2", workPatch = WorkPatch("r0", matched), historyOnly = true)))
        assertEquals("编辑 App.kt", cache.displayed(otherKey, otherTask))
        assertEquals("编辑 App.kt", cache.resolve(otherKey, otherTask,
            listOf(Message("a2", "work", "", 55, work = matched))).preview)
    }

    @Test fun silentRefreshAndWorkPatchPreserveCachedSpecificLabelAndAllowNewSpecificLabel() {
        val cache = TaskPreviews()
        val initial = HistoryWork("s", "g", "w1", "w2", 50, 0, true, 1, "r1",
            null, null, emptyList(), null, lastToolName = "Edit", lastToolKey = "k1", lastToolLabel = "编辑 App.kt")
        assertEquals("编辑 App.kt", cache.resolve(key, task.copy(preview = "编辑文件"),
            listOf(Message("w1", "work", "", 50, work = initial))).preview)

        // Incoming workPatch after cache (active is empty) with null label keeps cached summary.
        val stripped = initial.copy(revision = "r2", end = 55, streaming = false, lastToolLabel = null)
        cache.push(key, task, listOf(TaskChange("s", workPatch = WorkPatch("r1", stripped), historyOnly = true)))
        assertEquals("编辑 App.kt", cache.displayed(key, task))

        // Resolve with stripped summary still returns cached specific summary.
        assertEquals("编辑 App.kt", cache.resolve(key, task.copy(activityAt = 55, preview = "编辑文件"),
            listOf(Message("w1", "work", "", 55, work = stripped))).preview)

        // Same line.key with a newer specific summary updates normally.
        val updated = stripped.copy(revision = "r3", lastToolLabel = "编辑 Main.kt")
        assertEquals("编辑 Main.kt", cache.resolve(key, task.copy(activityAt = 56),
            listOf(Message("w1", "work", "", 56, work = updated))).preview)
    }

    @Test fun switchingToolsThinkingAndNewTurnsNeverReusePreviousSpecificLabel() {
        val cache = TaskPreviews()
        val first = HistoryWork("s", "g", "w1", "w2", 50, 0, true, 1, "r1",
            null, null, emptyList(), null, lastToolName = "Bash", lastToolKey = "k1", lastToolLabel = "git status")
        assertEquals("git status", cache.resolve(key, task, listOf(Message("w1", "work", "", 50, work = first))).preview)

        // Consecutive same-name tool with a different line.key must show generic label.
        val second = first.copy(revision = "r2", lastToolKey = "k2", lastToolLabel = null)
        assertEquals("运行命令", cache.resolve(key, task.copy(activityAt = 55),
            listOf(Message("w1", "work", "", 55, work = second))).preview)

        // Different tool name must never reuse even if the key collides.
        cache.resolve(key, task, listOf(Message("w1", "work", "", 50, work = first)))
        val differentTool = first.copy(revision = "r3", lastToolName = "Edit", lastToolKey = "k1", lastToolLabel = null)
        assertEquals("编辑文件", cache.resolve(key, task.copy(activityAt = 56),
            listOf(Message("w1", "work", "", 56, work = differentTool))).preview)

        // Consecutive tool_use pushes with same name and different useId must not reuse.
        cache.clear()
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("p1", "u1", "Edit",
            """{"file_path":"/src/App.kt"}"""))))
        assertEquals("编辑 App.kt", cache.displayed(key, task))
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("p2", "u2", "Edit", null))))
        assertEquals("编辑文件", cache.displayed(key, task))

        // Trailing thinking keeps the previous safe tool label for the same work.
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("p3", "u3", "Bash",
            """{"command":"git status"}"""))))
        assertEquals("git status", cache.displayed(key, task))
        val thinkingTail = first.copy(revision = "r4", firstId = "p3", lastId = "p3",
            lastToolName = null, lastToolKey = null, lastToolLabel = null, hasThinkingTail = true)
        cache.push(key, task, listOf(TaskChange("s", workPatch = WorkPatch("r3", thinkingTail), historyOnly = true)))
        assertEquals("git status", cache.displayed(key, task))

        // Assistant text clears tool state completely.
        cache.push(key, task, listOf(TaskChange("s", text = "完成", messageId = "a1")))
        assertEquals("完成", cache.displayed(key, task))
        cache.push(key, task, listOf(TaskChange("s", workPatch = WorkPatch("r4",
            first.copy(revision = "r5", lastToolLabel = null)), historyOnly = true)))
        assertEquals("运行命令", cache.displayed(key, task))
    }

    @Test fun weakIdentityStaleReadsClearAndCrossScopeNeverLeakSpecificLabels() {
        val cache = TaskPreviews()
        // Weak identity: two input-less/null-id tool_use events must not reuse.
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("", null, "Bash",
            """{"command":"git status"}"""))))
        assertEquals("git status", cache.displayed(key, task))
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("", null, "Bash", null))))
        assertEquals("运行命令", cache.displayed(key, task))

        // Missing lastToolKey with unrelated lastId must not reuse.
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("p1", "u1", "Bash",
            """{"command":"git status"}"""))))
        val unrelatedWork = HistoryWork("s", "g", "a", "other", 55, 0, true, 1, "r1",
            null, null, emptyList(), null, lastToolName = "Bash", lastToolKey = null, lastToolLabel = null)
        cache.push(key, task, listOf(TaskChange("s", workPatch = WorkPatch("r0", unrelatedWork), historyOnly = true)))
        assertEquals("运行命令", cache.displayed(key, task))

        // Missing lastToolKey matching the exact same tool_use rowId == lastId may reuse.
        cache.clear()
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("p1", "u1", "Bash",
            """{"command":"git status"}"""))))
        val exactRowWork = unrelatedWork.copy(firstId = "p1", lastId = "p1")
        cache.push(key, task, listOf(TaskChange("s", workPatch = WorkPatch("r0", exactRowWork), historyOnly = true)))
        assertEquals("git status", cache.displayed(key, task))

        // Conflicting clientId / useId never match.
        cache.clear()
        cache.push(key, task, listOf(TaskChange("s", previewRow = Message("p1", "tool_use", "", 50,
            clientId = "c1", tool = ToolCall("p1", "u1", "Bash", """{"command":"git status"}""")))))
        cache.push(key, task, listOf(TaskChange("s", previewRow = Message("p1", "tool_use", "", 51,
            clientId = "c2", tool = ToolCall("p1", "u1", "Bash", null)))))
        assertEquals("运行命令", cache.displayed(key, task))

        // Active clear and cross-scope isolation invalidate reuse even for the same line.key.
        cache.clear()
        val cachedWork = HistoryWork("s", "g", "w1", "w2", 50, 50, false, 1, "r1",
            null, null, emptyList(), null, lastToolName = "Bash", lastToolKey = "k1", lastToolLabel = "git status")
        assertEquals("git status", cache.resolve(key, task, listOf(Message("w1", "work", "", 50, work = cachedWork))).preview)
        val afterClear = cachedWork.copy(revision = "r2", start = 60, end = 60, lastToolLabel = null)

        // Cross-account / cross-device / cross-session isolation while key holds cached specific label.
        assertEquals("运行命令", cache.resolve(key.copy(owner = "other"), task,
            listOf(Message("w1", "work", "", 60, work = afterClear))).preview)
        assertEquals("运行命令", cache.resolve(key.copy(source = "pc2"), task,
            listOf(Message("w1", "work", "", 60, work = afterClear))).preview)
        assertEquals("运行命令", cache.resolve(key.copy(id = "other"), task.copy(id = "other"),
            listOf(Message("w1", "work", "", 60, work = afterClear.copy(session = "other")))).preview)

        // Active clear invalidates specific label even for the same line.key afterwards.
        val clearedTask = task.copy(clearedAt = 50, activityAt = 60)
        assertEquals("运行命令", cache.resolve(key, clearedTask,
            listOf(Message("w1", "work", "", 60, work = afterClear))).preview)

        // Stale readEpoch cannot undo pending specific label.
        cache.clear()
        val beforePush = cache.epoch
        cache.push(key, task, listOf(TaskChange("s", previewTool = ToolCall("p1", "u1", "Bash",
            """{"command":"git status"}"""))))
        assertEquals("git status", cache.resolve(key, task,
            listOf(Message("w1", "work", "", 55, work = afterClear.copy(lastToolKey = "k2"))),
            readEpoch = beforePush).preview)
    }

    @Test fun toolResultWithoutNamePreservesSpecificLabelOnlyOnMatchingUseId() {
        val cache = TaskPreviews()
        cache.push(key, task, TaskPush.parse("maker:event",
            JSONObject("""{"sessionId":"s","persistId":"p1","event":{"type":"tool_use",
                "data":{"toolName":"Edit","toolUseId":"u1","input":{"file_path":"/src/App.kt"}}}}""")))
        assertEquals("编辑 App.kt", cache.displayed(key, task))
        // Matching tool_result without toolName keeps label and does not poison rowId.
        cache.push(key, task, TaskPush.parse("maker:event",
            JSONObject("""{"sessionId":"s","persistId":"res99","event":{"type":"tool_result",
                "data":{"toolUseId":"u1","output":"private"}}}""")))
        assertEquals("编辑 App.kt", cache.displayed(key, task))
        // A work patch referencing the result row id must not match the call.
        val resultKeyWork = HistoryWork("s", "g", "w1", "w2", 55, 55, false, 1, "r1",
            null, null, emptyList(), null, lastToolName = "Edit", lastToolKey = "res99", lastToolLabel = null)
        cache.push(key, task, listOf(TaskChange("s", workPatch = WorkPatch("r0", resultKeyWork), historyOnly = true)))
        assertEquals("编辑文件", cache.displayed(key, task))
    }
}
