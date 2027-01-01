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
    }
}
