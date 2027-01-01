package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.ui.ChatScreen
import kotlinx.coroutines.delay

// Observe only this in-memory benchmark's Compose tree. There are no production test hooks.
private fun SemanticsNode.replyLength(): Int {
    val own = config.getOrNull(SemanticsProperties.Text)?.firstOrNull { it.text.startsWith("平") }
    if (own != null) return own.length
    for (child in children) {
        val size = child.replyLength()
        if (size > 0) return size
    }
    return 0
}

@Composable
internal fun OfflineSmooth(checked: ((String) -> Unit)? = null) {
    val root = LocalView.current as? RootForTest
    val initial = "平滑展示收到的一整批中文和 English words。"
    val final = initial + "最后一批直接完成，不能漏掉结尾。"
    var history by remember { mutableStateOf(emptyList<Message>()) }
    var live by remember { mutableStateOf("") }
    var receipt by remember { mutableStateOf("等待首批") }
    LaunchedEffect(root) {
        delay(650)
        val steps = mutableListOf<Int>()
        val start = withFrameNanos { it }
        live = initial
        var elapsed = 0L
        do {
            val frame = withFrameNanos { it }
            elapsed = (frame - start) / 1_000_000
            val length = root?.semanticsOwner?.unmergedRootSemanticsNode?.replyLength() ?: 0
            if (length > 0 && steps.lastOrNull() != length) steps.add(length)
        } while (steps.lastOrNull() != initial.length && elapsed < 1200)
        delay(250)
        live = final
        withFrameNanos { }
        history = listOf(Message("reply", "assistant", final, 1))
        live = ""
        repeat(3) { withFrameNanos { } }
        val result = root?.semanticsOwner?.unmergedRootSemanticsNode?.replyLength()
        receipt = "steps=" + steps.joinToString(",") + " ms=$elapsed final=$result/" + final.length
        checked?.invoke(receipt)
    }
    Column {
        Text(receipt)
        ChatScreen(
            task = Task("smooth", "流式样例", null, "codex", "离线样本", 1, history.isEmpty(), ""),
            messages = history, live = live, draft = "", connected = true, sending = false,
            loading = false, hasOlder = false, readOnly = true, readOnlyHint = "离线回看",
            onBack = {}, onRefresh = {}, onDraft = {}, onSend = {}, onStop = {}, onOlder = {}
        )
    }
}
