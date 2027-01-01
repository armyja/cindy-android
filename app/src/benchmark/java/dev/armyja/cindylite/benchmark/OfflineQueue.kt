package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.QueueStatus
import dev.armyja.cindylite.tasks.QueuedInput
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerTarget
import dev.armyja.cindylite.ui.QueuePanel

private fun offlineWorker(id: String, session: String, role: String, label: String, model: String) =
    WorkerMember(
        id = id, sessionId = session, role = role, label = label, status = "running",
        agent = "codex", model = model, title = null, deviceId = null, remoteSessionId = null,
        deviceName = null, target = WorkerTarget.Local(session)
    )

private fun offlineQueueSample(): List<QueuedInput> {
    val longText = "核对界面截图、排队顺序和插话按钮是否一致。" +
        "检查长文本在队列摘要里只显示一行，点正文能读到完整内容。" +
        "避免把不同 Worker 的消息混在一起。".repeat(4) + "【完整内容在此】"
    return listOf(
        QueuedInput(
            sessionId = "offline-queue", clientId = "worker-2",
            text = "核对界面截图与交互文案", status = QueueStatus.PENDING,
            hasAttachments = true, canSteer = true, canCancel = true,
            orcaAuthor = "审查 Worker", orcaSenderSessionId = "worker-session-2",
            canToggleHold = true, held = false, canMoveFirst = true
        ),
        QueuedInput(
            sessionId = "offline-queue", clientId = "user-1",
            text = "普通用户消息：请检查构建日志", status = QueueStatus.PENDING,
            hasAttachments = false, canSteer = true, canCancel = true, canEdit = true
        ),
        QueuedInput(
            sessionId = "offline-queue", clientId = "worker-1",
            text = longText, status = QueueStatus.PENDING,
            hasAttachments = false, canSteer = true, canCancel = true,
            orcaAuthor = "开发 Worker", orcaSenderSessionId = "worker-session-1",
            canToggleHold = true, held = false, canMoveFirst = true
        )
    )
}

/** --ez queue true. Production QueuePanel with local state only; no device or network calls. */
@Composable
internal fun OfflineQueue() {
    val workers = remember {
        listOf(
            offlineWorker("worker-1", "worker-session-1", "developer", "layout", "Codex"),
            offlineWorker("worker-2", "worker-session-2", "reviewer", "check", "Claude Code")
        )
    }
    var entries by remember { mutableStateOf(offlineQueueSample()) }
    var action by remember { mutableStateOf("本地模拟：插话、移到队首、暂停/继续、取消都可点") }
    val paused = false
    val running = true
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("离线排队样例", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            TextButton(onClick = {
                entries = offlineQueueSample()
                action = "已重置离线样例"
            }) { Text("重置样例") }
        }
        Text(action, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.BottomCenter) {
            QueuePanel(
                sessionId = "offline-queue",
                entries = entries,
                busy = false,
                running = running,
                paused = paused,
                workers = workers,
                onSteer = { item ->
                    val who = item.orcaAuthor ?: "普通用户"
                    action = "已插话：$who · ${item.text.take(24)}"
                    entries = entries.filterNot { it.clientId == item.clientId }
                },
                onCancel = { item ->
                    val who = item.orcaAuthor ?: "普通用户"
                    action = "已取消发送：$who"
                    entries = entries.filterNot { it.clientId == item.clientId }
                },
                onResume = { action = "队列已继续" },
                onEdit = { item, replacement ->
                    val text = replacement()?.trim()
                    if (text != null) {
                        entries = entries.map {
                            if (it.clientId == item.clientId) it.copy(text = text) else it
                        }
                        action = "已编辑普通用户消息"
                    }
                    text
                },
                onToggleHold = { item ->
                    val nextHeld = !(item.held || item.status == QueueStatus.HELD ||
                        item.status == QueueStatus.PAUSED)
                    entries = entries.map {
                        if (it.clientId != item.clientId) it else it.copy(
                            held = nextHeld,
                            status = if (nextHeld) QueueStatus.HELD else QueueStatus.PENDING
                        )
                    }
                    action = (if (nextHeld) "已暂停这条消息：" else "已继续这条消息：") +
                        (item.orcaAuthor ?: item.clientId)
                },
                onMoveFirst = { item ->
                    val index = entries.indexOfFirst { it.clientId == item.clientId }
                    if (index > 0) {
                        val reordered = entries.toMutableList()
                        val moved = reordered.removeAt(index)
                        reordered.add(0, moved)
                        entries = reordered
                        action = "已移到队首：" + (item.orcaAuthor ?: item.clientId)
                    }
                }
            )
        }
    }
}
