package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskTitleTest : LocalizedTest() {
    private val task = Task("one", "原标题", null, "codex", "model", 3, true, "对话内容")
    private fun session(title: String = task.title) = JSONObject().put("id", task.id).put("title", title)
        .put("source", "desktop").put("status", "active")

    @Test fun suggestionSendsOnlySessionIdAndDoesNotWrite() = runTest {
        val calls = mutableListOf<String>()
        val rpc = TaskRpc { channel, args ->
            calls.add(channel)
            assertEquals(1, args.length())
            when (channel) {
                "local-db:sessions:get" -> {
                    assertEquals(task.id, args.getString(0))
                    session()
                }
                "maker:regenerate-title" -> {
                    val request = args.getJSONObject(0)
                    assertEquals(1, request.length())
                    assertEquals(task.id, request.getString("sessionId"))
                    JSONObject().put("title", "  AI 建议  ")
                }
                else -> error("Generation attempted to save a title")
            }
        }
        assertEquals("AI 建议", rpc.suggestTaskTitle(task))
        assertEquals(listOf("local-db:sessions:get", "maker:regenerate-title"), calls)
    }

    @Test fun manualEditOfGeneratedTitlePatchesOnlyTheEditedTitle() = runTest {
        val calls = mutableListOf<String>()
        val rpc = TaskRpc { channel, args ->
            calls.add(channel)
            when (channel) {
                "local-db:sessions:get" -> session()
                "maker:regenerate-title" -> JSONObject().put("title", "建议")
                "local-db:sessions:patch-meta" -> {
                    assertEquals(2, args.length())
                    assertEquals("one", args.getString(0))
                    val patch = args.getJSONObject(1)
                    assertEquals(1, patch.length())
                    assertEquals("建议标题", patch.getString("title"))
                    session("建议标题")
                }
                else -> error("Unexpected channel")
            }
        }
        val suggestion = rpc.suggestTaskTitle(task)
        assertEquals("建议标题", rpc.renameTask(task, "  ${suggestion}标题  "))
        assertEquals(listOf("local-db:sessions:get", "maker:regenerate-title",
            "local-db:sessions:get", "local-db:sessions:patch-meta"), calls)
    }

    @Test fun titleChangedDuringGenerationPreservesRemoteEditUntilExplicitReload() = runTest {
        var title = task.title
        var writes = 0
        val rpc = TaskRpc { channel, args ->
            when (channel) {
                "local-db:sessions:get" -> session(title)
                "maker:regenerate-title" -> {
                    title = "电脑上的新名称"
                    JSONObject().put("title", "候选标题")
                }
                "local-db:sessions:patch-meta" -> {
                    writes++
                    title = args.getJSONObject(1).getString("title")
                    session(title)
                }
                else -> error("Unexpected request")
            }
        }
        val suggestion = rpc.suggestTaskTitle(task)
        val error = runCatching { rpc.renameTask(task, suggestion) }.exceptionOrNull()
        assertTrue(error is TaskTitleConflict)
        assertEquals("电脑上的新名称", (error as TaskTitleConflict).current)
        assertEquals(0, writes)
        assertEquals("新名称", rpc.renameTask(task.copy(title = error.current), "新名称"))
        assertEquals(1, writes)
    }

    @Test fun generatedNullMalformedOrMisdirectedReplyNeverBecomesATitle() = runTest {
        for (reply in listOf(null, JSONObject.NULL, JSONObject().put("title", JSONObject.NULL),
            JSONObject().put("title", "  "), JSONObject().put("title", "多\n行"),
            JSONObject().put("title", "新").put("sessionId", "other"),
            JSONObject().put("title", "新").put("ok", false))) {
            val rpc = TaskRpc { channel, _ ->
                when (channel) {
                    "local-db:sessions:get" -> session()
                    "maker:regenerate-title" -> reply
                    else -> error("Unexpected request")
                }
            }
            assertTrue(runCatching { rpc.suggestTaskTitle(task) }.exceptionOrNull() is TaskTitleIssue)
        }
    }

    @Test fun invalidOrWrongSessionBlocksBothModelAndWrite() = runTest {
        for (row in listOf(session().put("id", "other"), session().put("status", "archived"),
            session().put("hiddenAt", 10), session().put("source", "review"),
            session().put("source", "bot").put("companion", JSONObject().put("role", "home")),
            session().apply { remove("title") }, session().put("title", 45), session("其他设备修改"))) {
            val rpc = TaskRpc { channel, _ ->
                assertEquals("local-db:sessions:get", channel)
                row
            }
            assertTrue(runCatching { rpc.renameTask(task, "新标题") }.exceptionOrNull() is TaskTitleIssue)
            assertTrue(runCatching { rpc.suggestTaskTitle(task) }.exceptionOrNull() is TaskTitleIssue)
        }
    }

    @Test fun invalidTitlesNeverReachTheDesktopAndUnchangedTitlesDoNotWrite() = runTest {
        var reads = 0
        val rpc = TaskRpc { channel, _ ->
            assertEquals("local-db:sessions:get", channel)
            reads++
            session()
        }
        assertTrue("文".repeat(128).isTaskTitle())
        for (title in listOf("", "   ", "a\nb", "a\u0000b", "文".repeat(129))) {
            assertTrue(runCatching { rpc.renameTask(task, title) }.exceptionOrNull() is TaskTitleIssue)
        }
        assertEquals(0, reads)
        assertEquals(task.title, rpc.renameTask(task, task.title))
        assertEquals(1, reads)
    }

    @Test fun unverifiedOrLostSaveReceiptNeverTriggersASecondPatch() = runTest {
        for (reply in listOf(null, session(), session("新").put("id", "other"), session("新").put("ok", false),
            session("新").put("status", "deleted"), LinkError("TIMEOUT"))) {
            var writes = 0
            val rpc = TaskRpc { channel, _ ->
                if (channel == "local-db:sessions:get") session() else {
                    assertEquals("local-db:sessions:patch-meta", channel)
                    writes++
                    if (reply is LinkError) throw reply
                    reply
                }
            }
            assertTrue(runCatching { rpc.renameTask(task, "新") }.isFailure)
            assertEquals(1, writes)
        }
    }

    @Test fun cancellationDuringPreflightPreventsPatch() = runTest {
        var reads = 0
        val rpc = TaskRpc { channel, _ ->
            assertEquals("local-db:sessions:get", channel)
            reads++
            currentCoroutineContext().cancel(CancellationException("dialog closed"))
            session()
        }
        val job = launch { rpc.renameTask(task, "新") }
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, reads)
    }
}
