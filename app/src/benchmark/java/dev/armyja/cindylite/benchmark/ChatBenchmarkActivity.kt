package dev.armyja.cindylite.benchmark

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.ui.ChatScreen
import dev.armyja.cindylite.ui.LiteTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Offline, in-memory workload. Launch with --ez streaming false for a scrolling-only baseline. */
class ChatBenchmarkActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val streaming = intent.getBooleanExtra("streaming", true)
        setContent {
            LiteTheme {
                Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    var run by remember { mutableIntStateOf(0) }
                    key(run) { Conversation(streaming, onReset = { run++ }) }
                }
            }
        }
    }

    @Composable
    private fun Conversation(streaming: Boolean, onReset: () -> Unit) {
        var history by remember { mutableStateOf(List(1_000, ::sampleMessage)) }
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

private val sampleTable = "## 本地测试数据\n|项目|负责人|状态|计划|实际|备注|\n|---|---|:---:|---:|---:|---|\n" +
    (1..80).joinToString("\n") { "|功能 $it|伙伴 $it|**完成**|3|2|测试表格折行与横向滚动|" }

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
