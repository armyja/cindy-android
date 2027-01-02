package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import dev.armyja.cindylite.ui.BoardRefresh
import dev.armyja.cindylite.ui.LocalContinuousMotion
import dev.armyja.cindylite.ui.ListTransition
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
import dev.armyja.cindylite.ui.ListSectionHeader
import dev.armyja.cindylite.ui.rememberBoardDates
import java.time.LocalDate
import java.time.ZoneId

/** --ez roster true. Production roster rows and pure unread merge with local mark-read simulation. */
@Composable
internal fun OfflineRoster() {
    val mac = remember { Computer("offline-mac", "MacBook", "darwin", true, true, false) }
    val writer = remember {
        CompanionActor("00000000-0000-0000-0000-000000000401", "offline-writer", "小安", mac.id, "🐱")
    }
    val day = LocalDate.now()
    val dates = rememberBoardDates()
    val morning = day.atTime(9, 41).atZone(ZoneId.systemDefault())
    val now = morning.toInstant().toEpochMilli()
    var cloudRead by remember { mutableStateOf(false) }
    var topicRead by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("点按未读伙伴模拟标记，任务未读不再点亮伙伴") }
    val cloud = remember(cloudRead) {
        listOf(CloudPartner(
            actor = writer,
            unread = !cloudRead,
            preview = "云端私信：请确认初稿",
            messageAt = now,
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
    var people by remember { mutableStateOf(true) }
    var groups by remember { mutableStateOf(true) }
    val motion = LocalContinuousMotion.current
    var refreshes by remember { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("离线伙伴未读样例", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = {
                cloudRead = false
                topicRead = false
                note = "已重置离线样例"
            }) { Text("重置样例") }
        }
        Text(note, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        BoardRefresh(onRefresh = {
            refreshes++
            kotlinx.coroutines.delay(2000)
            note = "已刷新 $refreshes 次"
        }) {
            LazyColumn(Modifier.fillMaxSize(), overscrollEffect = null) {
                item(key = "section/buddies") {
                    ListTransition(motion) {
                        ListSectionHeader("伙伴", rows.size, !people, motion) { people = !people }
                    }
                }
                if (people) itemsIndexed(rows, key = { _, row -> row.key }) { index, row ->
                    ListTransition(motion) {
                        RosterRow(index, rows.size, row.title, row.detail, false, row.unread, row.avatar,
                            stamp = dates.stamp(morning.takeIf { row.messageAt != null }, day),
                            onLongClick = { note = "Long press " + row.title }) {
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
                item(key = "section/groups") {
                    ListTransition(motion) {
                        ListSectionHeader("群聊", 2, !groups, motion) { groups = !groups }
                    }
                }
                if (groups) {
                    item(key = "group/1") {
                        ListTransition(motion) {
                            RosterRow(0, 2, "设计讨论", "下一版改动已确认", true, true,
                                stamp = dates.stamp(morning.minusDays(1), day)) { note = "Group" }
                        }
                    }
                    item(key = "group/2") {
                        ListTransition(motion) {
                            RosterRow(1, 2, "名字很长的测试群聊用于检查年份时间还有未读点的位置", "已归档", true, false,
                                stamp = dates.stamp(morning.minusYears(1), day)) { note = "Older" }
                        }
                    }
                }
            }
        }
    }
}
