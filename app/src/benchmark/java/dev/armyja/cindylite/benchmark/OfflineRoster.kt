package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.BuddyUnread
import dev.armyja.cindylite.tasks.CloudPartner
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.UnreadRuns
import dev.armyja.cindylite.tasks.buildBuddyRoster
import dev.armyja.cindylite.ui.RosterRow

/** --ez roster true. Production roster rows and pure unread merge with local mark-read simulation. */
@Composable
internal fun OfflineRoster() {
    val mac = remember { Computer("offline-mac", "MacBook", "darwin", true, true, false) }
    val writer = remember {
        CompanionActor("00000000-0000-0000-0000-000000000401", "offline-writer", "小安", mac.id, "🐱")
    }
    val now = 1_750_000_000_000L
    var cloudRead by remember { mutableStateOf(false) }
    var topicRead by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("点按未读伙伴模拟标记，任务未读不再点亮伙伴") }
    val cloud = remember(cloudRead) {
        listOf(CloudPartner(
            actor = writer,
            unread = !cloudRead,
            preview = "云端私信：请确认初稿",
            confirmedMainReadAt = if (cloudRead) now + 300 else null
        ))
    }
    val local = remember(topicRead) {
        mapOf(mac to listOf(
            Buddy("offline-writer", "小安", "", "room-writer", "🐱", "电脑主会话：等待确认",
                BuddyUnread(lastReplyAt = now + 300, lastReadAt = now + 100, unreadCount = 1)),
            Buddy("offline-reader", "小舟", "", "room-reader", "🐰", "任务结果已整理，任务页单独提醒",
                BuddyUnread(lastReplyAt = now + 50, lastReadAt = now + 50, unreadCount = 0)),
            Buddy("offline-topic", "阿禾", "", "room-topic", "🌿", "话题里有新回复",
                BuddyUnread(lastReplyAt = now + 70, lastReadAt = now + 70, unreadCount = 0,
                    topicUnreadCount = if (topicRead) 0 else 1)),
            Buddy("offline-quiet", "青禾", "", "room-quiet", "🌾", "暂无新消息", BuddyUnread())
        ))
    }
    val boards = remember {
        listOf(
            BoardSnapshot(
                computer = mac,
                tasks = listOf(
                    Task("offline-task", "整理交付清单", null, "codex", "离线样本", now + 80, false, "",
                        buddyId = "offline-reader")
                ),
                attention = listOf(Attention("offline-task", "已完成", "completed")),
                unreadRuns = mapOf("offline-task" to UnreadRuns(listOf("offline-run-1")))
            )
        )
    }
    val rows = remember(cloud, local, boards) {
        buildBuddyRoster(cloud, local, boards, account = "offline", cloudAccount = "offline")
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("离线伙伴未读样例", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = {
                cloudRead = false
                topicRead = false
                note = "已重置离线样例"
            }) { Text("重置样例") }
        }
        Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        rows.forEachIndexed { index, row ->
            RosterRow(index, rows.size, row.title, row.detail, false, row.unread, row.avatar) {
                when {
                    row.actor != null -> {
                        if (!cloudRead) {
                            cloudRead = true
                            note = "已模拟云端确认已读：${row.title}（本地旧主聊游标同步抑制）"
                        } else note = "${row.title} 已是已读状态"
                    }
                    row.buddy?.id == "offline-topic" -> {
                        if (!topicRead) {
                            topicRead = true
                            note = "已模拟话题已读：${row.title}"
                        } else note = "${row.title} 已是已读状态"
                    }
                    row.buddy?.id == "offline-reader" -> {
                        note = "任务未读留在任务页，不点亮伙伴主行或伙伴 Tab"
                    }
                    row.unread -> {
                        note = "该伙伴仍有未读消息"
                    }
                    else -> note = "${row.title} 已是已读状态"
                }
            }
        }
    }
}
