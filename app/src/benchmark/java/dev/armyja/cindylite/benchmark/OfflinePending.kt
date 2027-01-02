package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.ui.BoardAvatar
import dev.armyja.cindylite.ui.BoardDates
import dev.armyja.cindylite.ui.BoardPendingHint
import dev.armyja.cindylite.ui.BoardRow
import dev.armyja.cindylite.ui.Group
import dev.armyja.cindylite.ui.GroupHeader
import dev.armyja.cindylite.ui.LocalContinuousMotion
import dev.armyja.cindylite.ui.boardEntries
import dev.armyja.cindylite.ui.boardSections
import dev.armyja.cindylite.ui.dockClearance
import dev.armyja.cindylite.ui.rememberRunningAngle
import dev.armyja.cindylite.uiLanguageTag
import java.time.LocalDate

/** --ez pending true. Reuses production BoardPendingHint, GroupHeader, BoardRow and BoardAvatar
 * with fictional tasks to verify scroll hide/show, overflow >3 cap, insertion, click-to-expand
 * and duplicate pinned keys without depending on new filter logic. */
@Composable
internal fun OfflinePending() {
    val today = remember { LocalDate.now() }
    val dates = remember { BoardDates(uiLanguageTag()) }
    val scroll = rememberLazyListState()
    val pc = remember { Computer("offline-pending", "示例电脑", "macos", true, true, false) }
    val now = remember { System.currentTimeMillis() }
    var extraCount by remember { mutableIntStateOf(0) }
    var pendingEnabled by remember { mutableStateOf(true) }
    var folded by remember { mutableIntStateOf(0) }
    val motion = LocalContinuousMotion.current

    val board = remember(extraCount, pendingEnabled) {
        val pendingTasks = if (!pendingEnabled) emptyList() else buildList {
            // 1) Buddy avatar + pinned (also appears in PINNED to verify cross-group key isolation).
            add(Task(
                id = "p-buddy", title = "需要确认方案 · 置顶伙伴任务", workingDir = "/demo/app",
                agent = "codex", model = "离线样本", updatedAt = now - 60_000,
                running = true, preview = "等待确认界面修改方案", pinnedAt = now - 30_000,
                buddyId = "b-lin", buddyName = "小林"
            ))
            // 2) Error attention task.
            add(Task(
                id = "p-error", title = "执行失败 · 构建检查", workingDir = "/demo/ci",
                agent = "claude-code", model = "离线样本", updatedAt = now - 120_000,
                running = false, preview = "单元测试出现异常，请检查"
            ))
            // 3) Pi task awaiting input.
            add(Task(
                id = "p-pi", title = "待回复 · 接口字段核对", workingDir = "/demo/api",
                agent = "pi", model = "离线样本", updatedAt = now - 180_000,
                running = false, preview = "请确认兼容字段策略", needsInput = true
            ))
            // 4) Fourth item confirms the capsule still caps at 3 overlapping avatars.
            add(Task(
                id = "p-fourth", title = "待确认 · 第四条溢出样例", workingDir = "/demo/docs",
                agent = "codex", model = "离线样本", updatedAt = now - 240_000,
                running = false, preview = "超出三条后胶囊不增加图标或角标"
            ))
            repeat(extraCount) { idx ->
                add(Task(
                    id = "p-extra-$idx", title = "新增待处理 #${idx + 1}", workingDir = "/demo/live",
                    agent = if (idx % 2 == 0) "codex" else "pi", model = "离线样本",
                    updatedAt = now + (idx + 1) * 1_000L, running = false,
                    preview = "插入后不会强制滚回顶部，仅更新提示", needsInput = true
                ))
            }
        }
        val filler = List(22) { idx ->
            Task(
                id = "r-$idx", title = "普通任务 #${idx + 1}", workingDir = "/demo/work",
                agent = when (idx % 3) { 0 -> "codex"; 1 -> "claude-code"; else -> "pi" },
                model = "离线样本", updatedAt = now - (idx + 10) * 60_000L,
                running = idx == 0, preview = "向下滚动可验证待处理离屏提示自动出现",
                pinnedAt = if (idx == 1) now - 900_000L else null
            )
        }
        val alerts = if (!pendingEnabled) emptyList() else listOf(
            Attention("p-buddy", "等待确认", "needs-interaction"),
            Attention("p-error", "构建出错", "error"),
            Attention("p-fourth", "等待确认", "needs-interaction")
        )
        BoardSnapshot(pc, pendingTasks + filler, alerts)
    }
    val entries = remember(board) { boardEntries(listOf(board)) }
    val sections = remember(entries, today) { boardSections(entries, today) }
    val pendingRows = sections.groups[Group.ACTION].orEmpty()
    val actionMask = 1 shl Group.ACTION.ordinal
    val actionCollapsed = folded and actionMask != 0
    val angle = rememberRunningAngle(scroll, sections.groups, folded)
    // Preceding summary item lives at index 0, so section/ACTION starts at index 1.
    val actionSectionIndex = if (pendingRows.isEmpty()) -1 else 1
    val colors = MaterialTheme.colorScheme

    Column(Modifier.fillMaxSize().background(colors.background)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Text("离线任务列表 · 待处理提示样例", style = MaterialTheme.typography.titleMedium)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = { pendingEnabled = true; extraCount++ }) {
                    Text("新增待处理")
                }
                TextButton(onClick = { folded = folded xor actionMask }, enabled = pendingRows.isNotEmpty()) {
                    Text(if (actionCollapsed) "展开待处理" else "折叠待处理")
                }
                TextButton(onClick = { pendingEnabled = !pendingEnabled }) {
                    Text(if (pendingEnabled) "清空" else "恢复")
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                state = scroll,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = dockClearance)
            ) {
                item(key = "offline-summary", contentType = "summary") {
                    Text(
                        "待处理 ${pendingRows.size} 项 · 共 ${sections.count} 个任务（前置摘要行）",
                        Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
                for (section in Group.entries) {
                    val rows = sections.groups[section] ?: continue
                    val mask = 1 shl section.ordinal
                    val collapsed = folded and mask != 0
                    item(key = "section/$section", contentType = "section") {
                        GroupHeader(section, rows.size, collapsed, motion) { folded = folded xor mask }
                    }
                    if (!collapsed) itemsIndexed(rows, key = { _, entry -> entry.rowKey(section) },
                        contentType = { _, _ -> "task" }) { i, entry ->
                        BoardRow(
                            entry = entry,
                            section = section,
                            today = today,
                            dates = dates,
                            compact = false,
                            last = i == rows.lastIndex,
                            buddy = entry.task.buddyName,
                            avatar = entry.task.avatar,
                            showComputer = false,
                            term = "",
                            runningAngle = angle
                        )
                    }
                }
            }
            BoardPendingHint(
                scroll = scroll,
                pending = pendingRows,
                collapsed = actionCollapsed,
                sectionIndex = actionSectionIndex,
                onExpand = { folded = folded and actionMask.inv() },
                avatar = { entry, size ->
                    BoardAvatar(entry, entry.task.buddyName, entry.task.avatar, size)
                }
            )
        }
    }
}
