package dev.armyja.cindylite.benchmark

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.ChatVisit
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.QueuedInput
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskAction
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolResult
import dev.armyja.cindylite.ui.ChatArrival
import dev.armyja.cindylite.ui.ChatScreen
import dev.armyja.cindylite.ui.EffortChips
import dev.armyja.cindylite.ui.LiteTheme
import dev.armyja.cindylite.ui.LocalTaskJump
import dev.armyja.cindylite.ui.QueuePanel
import dev.armyja.cindylite.ui.TaskActionRow
import dev.armyja.cindylite.ui.TaskPanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Offline, in-memory workload. Launch with --ez streaming false for a scrolling-only baseline. */
class ChatBenchmarkActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val links = intent.getBooleanExtra("links", false)
        val controls = intent.getBooleanExtra("controls", false)
        val paging = intent.getBooleanExtra("paging", false)
        val streaming = intent.getBooleanExtra("streaming", !paging)
        setContent {
            LiteTheme {
                Surface(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    var run by remember { mutableIntStateOf(0) }
                    key(run) {
                        if (links) LinkedConversation { run++ }
                        else if (controls) OfflineControls { run++ }
                        else if (paging) PagingConversation(streaming, onReset = { run++ })
                        else Conversation(streaming, onReset = { run++ })
                    }
                }
            }
        }
    }

    // --ez links true: scroll away from the end, open a numbered link, then go back.
    @Composable
    private fun LinkedConversation(onReset: () -> Unit) {
        val firstVisit = remember { ChatVisit() }
        var page by remember { mutableStateOf<Pair<String?, ChatVisit>>(null to firstVisit) }
        val (childId, visit) = page
        val history = remember {
            List(50) { index ->
                val number = (index + 1).toString().padStart(2, '0')
                val detail = if ((index + 1) % 5 == 0) {
                    "[查看任务 $number](cindy://session/offline-task-$number)"
                } else "已同步进展"
                Message("buddy-$number", "assistant", "第 $number 条 · $detail",
                    1_735_689_600_000L + index * 30_000L, author = "小安")
            }
        }
        val messages = remember(childId) {
            if (childId == null) history else listOf(
                Message("$childId-question", "user", "任务进展如何？", history.last().createdAt),
                Message("$childId-reply", "assistant", "任务已完成，已通知小安。", history.last().createdAt + 1_000)
            )
        }
        val task = remember(childId) {
            val title = if (childId == null) "伙伴 · 小安" else "离线任务 " + childId.substringAfterLast('-')
            Task(childId ?: "offline-buddy", title, null, "codex", "离线样本", messages.last().createdAt, false, "")
        }
        val back: () -> Unit = {
            if (childId == null) finish() else page = null to firstVisit.returning()
        }
        BackHandler(enabled = childId != null, onBack = back)
        CompositionLocalProvider(LocalTaskJump provides { ref ->
            if (page.first == null) page = ref.sessionId to ChatVisit()
        }) {
            ChatArrival(visit) {
                ChatScreen(
                    task = task, messages = messages, live = "", draft = "",
                    connected = true, sending = false, loading = false, hasOlder = false,
                    readOnly = true,
                    readOnlyHint = if (childId == null) "点击任务链接进入详情" else "返回伙伴会话查看原位置",
                    onBack = back, onRefresh = onReset, onDraft = {}, onSend = {}, onStop = {}, onOlder = {}
                )
            }
        }
    }

    @Composable
    private fun PagingConversation(streaming: Boolean, onReset: () -> Unit) {
        val scope = rememberCoroutineScope()
        val pageSize = 20
        val sample = remember {
            List(4 * pageSize) { index ->
                val number = index + 1
                Message("page-$number", if (number % 2 == 1) "user" else "assistant",
                    "第 $number 条模拟消息", 1_735_689_600_000L + index * 30_000L)
            }
        }
        var count by remember { mutableIntStateOf(pageSize) }
        var requests by remember { mutableIntStateOf(0) }
        var loading by remember { mutableStateOf(false) }
        var live by remember { mutableStateOf("") }
        val history = remember(count) { sample.takeLast(count) }
        val task = remember(count, requests) {
            Task("paging", "已加载 $count 条 · 请求 $requests 次", null, "codex", "离线样本",
                sample.last().createdAt, streaming, "")
        }
        LaunchedEffect(streaming) {
            if (!streaming) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    live = if (live.length > 240) "" else live + "模拟回复继续。"
                    delay(350)
                }
            }
        }
        ChatScreen(
            task = task, messages = history, live = live, draft = "",
            connected = true, sending = false, loading = loading, hasOlder = count < sample.size,
            readOnly = true, readOnlyHint = "离线分页测试",
            onBack = { finish() }, onRefresh = onReset, onDraft = {}, onSend = {}, onStop = {},
            onOlder = {
                // Count callbacks even if a duplicate arrives while the same page is in flight.
                requests++
                if (!loading && count < sample.size) {
                    loading = true
                    scope.launch {
                        delay(300)
                        count += pageSize
                        loading = false
                    }
                }
            }
        )
    }

    @Composable
    private fun Conversation(streaming: Boolean, onReset: () -> Unit) {
        var history by remember {
            val rows = List(1_000, ::sampleMessage)
            val extra = when {
                intent.getBooleanExtra("tools", false) -> listOf(sampleTool(1), sampleTool(2))
                !streaming && intent.getBooleanExtra("table", false) ->
                    listOf(Message("grid", "assistant", sampleTable, 0))
                else -> emptyList()
            }
            mutableStateOf(rows + extra)
        }
        var draft by remember { mutableStateOf("") }
        var live by remember { mutableStateOf("") }
        var running by remember { mutableStateOf(streaming) }
        val task = remember(running) {
            Task("benchmark", "本地性能测试 · 模拟对话", null, "codex", "离线样本",
                history.last().createdAt, running, "")
        }
        // A bounded stream keeps repeated runs comparable, even if the screen stays open.
        LaunchedEffect(running, history.size) {
            if (!running) return@LaunchedEffect
            val source = if (intent.getBooleanExtra("table", false)) sampleTable else paragraph.repeat(120)
            var end = 0
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    end = if (end >= source.length) 8 else minOf(end + 8, source.length)
                    live = source.substring(0, end)
                    if (end == source.length && intent.getBooleanExtra("table", false)) break
                    delay(50)
                }
            }
        }

        fun append(role: String, text: String) {
            if (text.isNotBlank()) {
                // Use the same local-send key prefix as the handset, without invoking a transport.
                val id = (if (role == "user") "pending/" else "local-") + history.size
                history = history + Message(id, role, text, history.last().createdAt + 1_000)
            }
        }
        ChatScreen(
            task = task, messages = history, live = live, draft = draft,
            connected = true, sending = false, loading = false, hasOlder = false, taskTools = true,
            onDraft = { draft = it }, onBack = { finish() }, onRefresh = onReset, onOlder = {},
            onSend = {
                append("assistant", live)
                append("user", draft)
                live = ""
                draft = ""
                running = streaming
            },
            onStop = {
                append("assistant", live)
                live = ""
                running = false
            }
        )
    }
}

@Composable
private fun OfflineControls(reset: () -> Unit) {
    var task by remember {
        mutableStateOf(Task("demo", "整理本周进度", null, "codex", "离线样本", 1L, true, ""))
    }
    var panel by remember { mutableStateOf<TaskPanel?>(null) }
    var paused by remember { mutableStateOf(false) }
    var event by remember { mutableStateOf("右滑置顶，左滑标记完成，长按打开菜单") }
    var entries by remember {
        mutableStateOf(listOf(
            QueuedInput("demo", "a", "补充进展摘要", "排队中", false, true, true, canEdit = true),
            QueuedInput("demo", "b", "核对附件里的清单", "排队中", true, true, true, canEdit = true),
            QueuedInput("demo", "c", "最后整理报告", "排队中", false, true, true, canEdit = true)
        ))
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("离线控件测试", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = reset) { Text("重置样本") }
        }
        TaskActionRow(task, panel, Modifier.clip(RoundedCornerShape(16.dp)), colors.surfaceContainerHigh,
            reveal = { panel = it },
            open = { if (panel != null) panel = null else event = "已打开模拟任务" },
            change = { action ->
                task = when (action) {
                    TaskAction.PIN -> task.copy(pinnedAt = 2L)
                    TaskAction.UNPIN -> task.copy(pinnedAt = null)
                    TaskAction.COMPLETE -> task.copy(inboxHandledAt = 2L)
                    TaskAction.REOPEN -> task.copy(inboxHandledAt = null)
                }
                event = "模拟任务已更新"
            }) {
            Column(Modifier.padding(14.dp)) {
                Text(task.title, style = MaterialTheme.typography.titleMedium)
                Text((if (task.pinnedAt == null) "未置顶" else "已置顶") +
                    (if (task.manuallyCompleted) " · 已完成" else " · 未完成"),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(event, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { paused = true }, enabled = !paused && entries.isNotEmpty()) { Text("模拟暂停") }
        }
        if (entries.isEmpty()) Text("队列已清空") else QueuePanel(
            sessionId = "demo", entries = entries, busy = false, running = !paused, paused = paused,
            onSteer = { entries = entries - it; event = "已插话 · " + it.text },
            onCancel = { entries = entries - it; event = "已取消 · " + it.text },
            onResume = { paused = false; event = "已继续发送" },
            onEdit = { item, prompt ->
                prompt()?.let { text ->
                    entries = entries.map { if (it == item) it.copy(text = text) else it }
                    event = "已修改 · " + text
                }
            }
        )
        var effort by remember { mutableStateOf("medium") }
        Text("思考强度", style = MaterialTheme.typography.labelMedium)
        Box(Modifier.widthIn(max = 260.dp)) {
            EffortChips(listOf("minimal", "low", "medium", "high", "xhigh", "max"), effort) { effort = it }
        }
    }
}

private val sampleTable = "## 本地测试数据\n|项目|负责人|状态|计划|实际|备注|\n|---|---|:---:|---:|---:|---|\n" +
    (1..80).joinToString("\n") { "|功能 $it|伙伴 $it|**完成**|3|2|测试表格折行与横向滚动|" }

private fun sampleTool(i: Int): Message {
    val tool = ToolCall("tool-$i", "use-$i", "读取文件", """{"path":"sample-$i.md","offset":0}""",
        result = ToolResult("result-$i", if (i == 1) "本地样本\n读取成功" else "文件不存在", failed = i != 1))
    return Message(tool.rowId, "system", "使用工具 · 读取文件", 0, tool = tool)
}

private const val paragraph = "## 渲染检查\n" +
    "更新一条**模拟回复**，并在滚动时保留阅读位置。检查中文、English、数字 123 和 `inline code`。\n" +
    "```kotlin\nval points = (1..48).map { it * 2 }\n```\n" +
    "返回底部后继续输入。键盘弹出时，最后一条消息应当保持可见。\n\n"

private fun sampleMessage(index: Int): Message {
    val (role, text) = when (index % 10) {
        0, 4, 8 -> "user" to "第 ${index + 1} 条消息，帮我检查长对话中的滚动与输入。"
        1, 5 -> "system" to "使用工具 · 本地模拟"
        2 -> "assistant" to paragraph.repeat(20)
        6 -> "assistant" to "检查完毕。\n```cindy-ui\n{}\n```\n继续验证下一组数据。"
        7 -> "error" to "测试提示 · 这是一条模拟的错误消息。"
        else -> "assistant" to paragraph
    }
    return Message("history-$index", role, text, 1_735_689_600_000L + index * 30_000L)
}
