package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.im.ChatLine
import dev.armyja.cindylite.im.ChatSnippet
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.ui.BoardDates
import dev.armyja.cindylite.ui.BoardEntry
import dev.armyja.cindylite.ui.BoardRow
import dev.armyja.cindylite.ui.RosterRow
import dev.armyja.cindylite.ui.Timeline
import dev.armyja.cindylite.uiLanguageTag
import org.json.JSONObject
import java.time.LocalDate

/** Only the preview should change. Keep the exact same task list throughout. */
@Composable
internal fun OfflinePreviews() {
    val entry = remember {
        val pc = Computer("test", "Test", "macos", true, true, false)
        val task = JSONObject().put("id", "s").put("title", "Task")
            .put("preview", "[#20654](https://example.invalid/issue) **Test**").task()
        BoardEntry(pc, task, null)
    }
    val dates = remember { BoardDates(uiLanguageTag()) }
    val previews = remember { TaskPreviews() }
    val key = RecentHistory.Key("demo", entry.computer.id, "s")
    val preview by remember { derivedStateOf { previews.displayed(key, entry.task) } }
    val batches = remember {
        val now = System.currentTimeMillis()
        fun batch(id: String, live: Boolean, descriptor: String): Message {
            val start = now - if (live) 7000 else 96000
            val payload = JSONObject("""{"version":1,"baseRevision":"before","item":{"type":"work","key":"$id",
                "summary":{"key":"$id","firstMessageId":"$id-start","lastMessageId":"$id-end","revision":"r",
                "startedAtMs":$start,"endedAtMs":${if (live) 0 else start + 35000},
                "isStreaming":$live,"hasRunningTools":true,"toolCount":1,
                "lines":[{"kind":"tool","key":"$id-call","toolName":"Bash","descriptor":$descriptor}]}}}""")
            return Message("$id-start", "work", "", start, work = requireNotNull(payload.workPatch("s")).work)
        }
        listOf(batch("first", false, """{"kind":"command","command":"git status"}"""),
            batch("second", true, """{"kind":"command","command":"cat /demo/App.kt"}"""))
    }
    fun push(event: String) {
        val frame = JSONObject().put("sessionId", "s").put("event", JSONObject(event))
        previews.push(key, entry.task, TaskPush.parse("maker:event", frame))
    }
    fun snippet(raw: String) = ChatSnippet(null, ChatLine("id", "1", "test", "Test", "bot", raw, 10, false)).text
    Column(Modifier.safeDrawingPadding().padding(vertical = 16.dp).widthIn(max = 410.dp)) {
        BoardRow(entry, entry.section, LocalDate.now(), dates, true, true, null, null, false, "", null, preview)
        RosterRow(0, 1, "Partner", snippet("**简短回复** · [文档](https://example.invalid/p"), false, false, open = null)
        RosterRow(0, 1, "Group", snippet("# 进度\n- [x] `Sync` 已完成"), true, false, open = null)
        Row {
            TextButton(onClick = { push("""{"type":"text","data":{"text":"**Streaming**","isFullText":true}}""") }) { Text("Text") }
            TextButton(onClick = { push("""{"type":"tool_use","data":{"toolName":"Edit","input":{"file_path":"/src/Example.kt"}}}""") }) { Text("Tool") }
            TextButton(onClick = { previews.resolve(key, entry.task, readEpoch = 0) }) { Text("Stale") }
            TextButton(onClick = { previews.clear() }) { Text("Clear") }
        }
        Row {
            batches.forEachIndexed { index, row ->
                TextButton(onClick = {
                    previews.push(key, entry.task, listOf(TaskChange("s", historyOnly = true,
                        workPatch = WorkPatch("before", requireNotNull(row.work)))))
                }) { Text("Batch ${index + 1}") }
            }
        }
        Timeline(batches, "", running = true, loading = false, hasOlder = false, connected = false,
            onOlder = {}, modifier = Modifier.fillMaxWidth().weight(1f), entrance = null,
            controller = null, cursor = null, historyBusy = false, failed = false,
            room = null, liveCard = null, liveMessageId = null)
    }
}
