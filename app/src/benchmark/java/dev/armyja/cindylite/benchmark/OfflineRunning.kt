package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.OrcaTaskRunningOverlay
import dev.armyja.cindylite.tasks.OrcaWorkerActivityEvent
import dev.armyja.cindylite.tasks.OrcaWorkerActivityStore
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.indexOrcaWorkers
import dev.armyja.cindylite.ui.TaskActionRow
import dev.armyja.cindylite.ui.TaskPanel
import dev.armyja.cindylite.ui.BoardDates
import dev.armyja.cindylite.ui.BoardRow
import dev.armyja.cindylite.ui.Group
import dev.armyja.cindylite.ui.GroupHeader
import dev.armyja.cindylite.ui.rememberRunningAngle
import dev.armyja.cindylite.ui.LocalContinuousMotion
import dev.armyja.cindylite.ui.ListTransition
import dev.armyja.cindylite.ui.listPlacement
import dev.armyja.cindylite.ui.boardEntries
import dev.armyja.cindylite.ui.boardSections
import dev.armyja.cindylite.uiLanguageTag
import java.time.LocalDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** --ez running true. Reuses production rows, sections and running ring motion with fictional data. */
@Composable
internal fun OfflineRunning(checked: ((String) -> Unit)? = null) {
    var stopped by remember { mutableStateOf(false) }
    val today = remember { LocalDate.now() }
    val dates = remember { BoardDates(uiLanguageTag()) }
    val scroll = rememberLazyListState()
    val pc = remember { Computer("offline", "示例电脑", "macos", true, true, false) }
    val now = remember { System.currentTimeMillis() }
    val tasks = remember(stopped, checked) {
        // Start a list read before both pushes. The delayed reply has the opposite
        // status and must not roll the Lead's ring or the ordinary task back.
        val workers = OrcaWorkerActivityStore()
        val activity = OrcaTaskRunningOverlay()
        fun snapshot(active: Boolean) = indexOrcaWorkers(listOf(
            JSONObject().put("id", "offline-lead").put("orcaRole", "lead"),
            JSONObject().put("id", "offline-worker").put("orcaRole", "worker")
                .put("orcaLeadSessionId", "offline-lead").put("isTurnRunning", active)
        ), pc.id)
        workers.updateSnapshot(pc.id, snapshot(!stopped), 1, 2)
        val readRevision = activity.revision(pc.id)
        workers.applyActivity(pc.id, OrcaWorkerActivityEvent("offline-worker", stopped), 3)
        workers.applyActivity(pc.id, OrcaWorkerActivityEvent("offline-worker", !stopped), 5)
        activity.record(pc.id, "offline-running", !stopped, null, now - 20_000)
        workers.updateSnapshot(pc.id, snapshot(stopped), 4, 6)
        val examples = listOf(
            // Pinned Lead: Lead itself is idle, but its Worker is running; appears in both groups.
            Task(
                id = "offline-lead", title = "Lead · 置顶且成员运行中", workingDir = null,
                agent = "codex", model = "离线样本", updatedAt = now - 45_000, running = false,
                preview = "等待两位成员汇总结果", pinnedAt = now - 10_000,
                orcaRole = "lead"
            ),
            // Ordinary running task.
            Task(
                id = "offline-running", title = "普通运行中任务", workingDir = null,
                agent = "claude-code", model = "离线样本", updatedAt = now - 20_000,
                running = stopped, preview = "正在检查测试与日志", buddyId = "sample", buddyName = "小安"
            ),
            // Static row without activity.
            Task(
                id = "offline-idle", title = "静止任务", workingDir = null,
                agent = "codex", model = "离线样本", updatedAt = now - 240_000,
                running = false, preview = "上次对话已完成"
            )
        )
        val live = workers.applyTasks(pc.id, activity.overlay(pc.id, examples, readRevision))
        if (checked == null) live else live + List(44) { live.last().copy(id = "idle-$it") }
    }
    val board = remember(tasks) { BoardSnapshot(pc, tasks, emptyList()) }
    val entries = remember(board) { boardEntries(listOf(board)) }
    val sections = remember(entries, today) { boardSections(entries, today) }
    var folded by remember { mutableStateOf(0) }
    var exposed by remember { mutableStateOf<Pair<String, TaskPanel>?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    val motion = LocalContinuousMotion.current
    val angle = rememberRunningAngle(scroll, sections.groups, folded)
    if (checked != null) {
        val current by rememberUpdatedState(angle)
        LaunchedEffect(scroll) {
            delay(600)
            var frames = 0
            withTimeoutOrNull(1000) { snapshotFlow { current?.value }.collect { if (it != null) frames++ } }
            scroll.scrollToItem(scroll.layoutInfo.totalItemsCount - 1)
            delay(300)
            checked("updates=$frames stoppedOffscreen=" + (current == null))
        }
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().background(colors.background)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("离线任务列表 · 运行中样例", style = MaterialTheme.typography.titleMedium)
                Text(
                    "置顶 Lead 空闲但有 Worker 运行 / 普通运行中 / 静止行",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant
                )
            }
            TextButton(onClick = { stopped = !stopped }) {
                Text(if (stopped) "恢复运行" else "模拟停止")
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = scroll, contentPadding = androidx.compose.foundation.layout.PaddingValues(
            bottom = 16.dp)) {
            for (section in Group.entries) {
                val rows = sections.groups[section] ?: continue
                val mask = 1 shl section.ordinal
                val collapsed = folded and mask != 0
                item(key = "offline-section/${section.name}") {
                    ListTransition(motion) {
                        GroupHeader(section, rows.size, collapsed, motion) { folded = folded xor mask }
                    }
                }
                if (collapsed) continue
                itemsIndexed(rows, key = { _, entry -> entry.rowKey(section) }) { index, entry ->
                    val key = entry.rowKey(section)
                    TaskActionRow(entry.task, exposed?.takeIf { it.first == key }?.second,
                        Modifier.listPlacement(this, motion),
                        if (selected == entry.key) colors.primaryContainer else colors.background,
                        reveal = { panel -> exposed = panel?.let { key to it } },
                        open = { if (exposed != null) exposed = null else selected = entry.key },
                        change = { exposed = null }) {
                        BoardRow(
                            entry = entry,
                            section = section,
                            today = today,
                            dates = dates,
                            compact = false,
                            last = index == rows.lastIndex,
                            buddy = null,
                            avatar = null,
                            showComputer = false,
                            term = "",
                            runningAngle = angle
                        )
                    }
                }
            }
        }
    }
}
