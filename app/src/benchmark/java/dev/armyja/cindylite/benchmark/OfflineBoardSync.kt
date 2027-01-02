package dev.armyja.cindylite.benchmark

import android.util.Log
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Attention
import dev.armyja.cindylite.tasks.BoardAttentionOp
import dev.armyja.cindylite.tasks.BoardAttentionOverlay
import dev.armyja.cindylite.tasks.BoardLightSyncOutcome
import dev.armyja.cindylite.tasks.BoardSnapshot
import dev.armyja.cindylite.tasks.OrcaBoardSyncMode
import dev.armyja.cindylite.tasks.OrcaBoardSyncPeer
import dev.armyja.cindylite.tasks.OrcaBoardSyncPlanner
import dev.armyja.cindylite.tasks.OrcaTaskRunningOverlay
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskAlerts
import dev.armyja.cindylite.tasks.TaskReadState
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.UnreadRuns
import dev.armyja.cindylite.tasks.WorkspaceApi
import dev.armyja.cindylite.tasks.awaitBoardSyncDelay
import dev.armyja.cindylite.tasks.decidePushRefresh
import dev.armyja.cindylite.tasks.mergeLightBoardSnapshot
import dev.armyja.cindylite.tasks.shouldAcceptBufferedAttentionPush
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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger

/**
 * --ez boardSync true [--ez deviceGate true].
 * Bounded, deterministic 3-computer lightweight sync benchmark reusing production
 * OrcaBoardSyncPlanner, overlays, WorkspaceApi.boardAlerts, TaskReadState, BoardRow,
 * GroupHeader and BoardPendingHint. Logs CindyLiteQA with actual simulated RPC counts.
 * Holds foreground when [holdOpen] is true (deviceGate=true) for gfx sampling.
 */
@Composable
internal fun OfflineBoardSync(holdOpen: Boolean, done: () -> Unit) {
    val today = remember { LocalDate.now() }
    val dates = remember { BoardDates(uiLanguageTag()) }
    val scroll = rememberLazyListState()
    val motion = LocalContinuousMotion.current
    val now = remember { System.currentTimeMillis() }

    val mac = remember { Computer("mac-sim", "示例 Mac", "macos", true, true, false) }
    val win = remember { Computer("win-sim", "示例 Windows", "windows", true, true, false) }
    val linux = remember { Computer("linux-sim", "示例 Linux", "linux", true, true, false) }

    val macNeed = remember {
        Task(
            id = "m-need", title = "Mac 待确认 · 方案审查", workingDir = "/demo/mac",
            agent = "codex", model = "离线样本", updatedAt = now - 30_000L,
            running = false, preview = "等待确认改动", buddyId = "b-lin", buddyName = "小林"
        )
    }
    val macRun = remember {
        Task(
            id = "m-run", title = "Mac 运行任务 · 构建检查", workingDir = "/demo/mac",
            agent = "claude-code", model = "离线样本", updatedAt = now - 20_000L,
            running = true, preview = "正在运行"
        )
    }
    val winRun = remember {
        Task(
            id = "w-run", title = "Win 运行任务 · 同步验证", workingDir = "C:\\demo\\win",
            agent = "codex", model = "离线样本", updatedAt = now - 15_000L,
            running = true, preview = "持续渲染以采集帧率"
        )
    }
    val winDone = remember {
        Task(
            id = "w-done", title = "Win 完成任务 · 定时摘要", workingDir = "C:\\demo\\win",
            agent = "pi", model = "离线样本", updatedAt = now - 90_000L,
            running = false, preview = "等待已读回执"
        )
    }
    // Deliberately reuse IDs from mac-sim on win-sim to prove cross-device overlay isolation.
    val winSharedNeed = remember {
        Task(
            id = "m-need", title = "Win 同名任务 · 保持独立", workingDir = "C:\\demo\\win",
            agent = "pi", model = "离线样本", updatedAt = now - 60_000L,
            running = false, preview = "不应被 Mac 事件影响"
        )
    }
    val winSharedRun = remember {
        Task(
            id = "m-run", title = "Win 同名运行 · 保持运行", workingDir = "C:\\demo\\win",
            agent = "codex", model = "离线样本", updatedAt = now - 50_000L,
            running = true, preview = "不应被 Mac 停止推送影响"
        )
    }
    val linuxTasks = remember {
        List(14) { idx ->
            Task(
                id = "l-$idx", title = "Linux 空闲任务 #${idx + 1}", workingDir = "/demo/linux",
                agent = when (idx % 3) { 0 -> "codex"; 1 -> "claude-code"; else -> "pi" },
                model = "离线样本", updatedAt = now - (idx + 5) * 60_000L,
                running = false, preview = "空闲退避与滚动绘制样本"
            )
        }
    }

    var boards by remember {
        mutableStateOf(
            listOf(
                BoardSnapshot(
                    win, listOf(winRun, winDone, winSharedNeed, winSharedRun),
                    listOf(
                        Attention("w-done", "结果就绪", "completed", "v1"),
                        Attention("m-need", "Win 待处理", "needs-interaction")
                    ),
                    inboxUnavailable = false,
                    unreadRuns = mapOf("w-done" to UnreadRuns(listOf("run-w1")))
                ),
                BoardSnapshot(linux, linuxTasks, emptyList(), inboxUnavailable = false)
            )
        )
    }
    var folded by remember { mutableIntStateOf(0) }
    var phaseLabel by remember { mutableStateOf("准备离线三机同步") }
    var summary by remember { mutableStateOf("等待断言…") }
    var activeSync by remember { mutableStateOf(true) }

    val entries = remember(boards) { boardEntries(boards) }
    val sections = remember(entries, today) { boardSections(entries, today) }
    val pendingRows = sections.groups[Group.ACTION].orEmpty()
    val actionMask = 1 shl Group.ACTION.ordinal
    val actionCollapsed = folded and actionMask != 0
    val angle = rememberRunningAngle(scroll, sections.groups, folded)
    val actionSectionIndex = if (pendingRows.isEmpty()) -1 else 1
    val colors = MaterialTheme.colorScheme

    DisposableEffect(Unit) {
        onDispose { activeSync = false }
    }

    LaunchedEffect(Unit) {
        val requestCount = AtomicInteger(0)
        var drawnFrames = 0
        suspend fun tickFrames(count: Int) {
            repeat(count) {
                withFrameNanos { }
                drawnFrames++
            }
        }
        fun countedRpc(handler: suspend (String, JSONArray) -> Any): TaskRpc = TaskRpc { channel, args ->
            if (!activeSync) error("RPC after leaving")
            requestCount.incrementAndGet()
            handler(channel, args)
        }

        val planner = OrcaBoardSyncPlanner()
        val runningOverlay = OrcaTaskRunningOverlay()
        val attentionOverlay = BoardAttentionOverlay()
        planner.noteCollected(win.id, 0L)
        planner.noteCollected(linux.id, 0L)

        // Phase 1: missing snapshot on mac-sim runs first (2 real WorkspaceApi.boardAlerts RPCs).
        phaseLabel = "1/5 快照优先 · mac-sim"
        val p1Peers = listOf(
            OrcaBoardSyncPeer(mac.id, hasSnapshot = false, active = false),
            OrcaBoardSyncPeer(win.id, hasSnapshot = true, active = true),
            OrcaBoardSyncPeer(linux.id, hasSnapshot = true, active = false)
        )
        val plan1 = planner.decide(true, true, false, p1Peers, 0L)
        planner.markStarted(plan1, 0L)
        val macApi = WorkspaceApi(countedRpc { channel, _ ->
            when (channel) {
                "maker:list-active" -> JSONObject().put("format", "active-sessions-v2").put(
                    "sessions", JSONArray().put(
                        JSONObject().put("sessionId", "m-need")
                            .put("activityPhase", "needs-interaction")
                            .put("activityAttention", true)
                            .put("activityCurrentActionSummary", "等待确认改动")
                    )
                )
                "maker:schedule:list-sidebar-index-runs" -> JSONObject().put("runs", JSONArray())
                else -> error("unexpected mac RPC $channel")
            }
        })
        val macAlerts = macApi.boardAlerts(listOf(macNeed, macRun), emptyList(), null)
        val macBoard1 = mergeLightBoardSnapshot(null, mac, listOf(macNeed, macRun), macAlerts)
        planner.applyOutcome(plan1, 0L, BoardLightSyncOutcome.MERGED)
        val snapshotOk = plan1.deviceId == mac.id &&
            plan1.mode == OrcaBoardSyncMode.SNAPSHOT &&
            plan1.delayMs == 0L &&
            !macAlerts.incomplete &&
            macAlerts.runsAuthoritative &&
            macBoard1.attention.any { it.taskId == "m-need" && it.kind == "needs-interaction" }
        boards = listOf(macBoard1) + boards
        tickFrames(8)

        // Phase 2: active polling on win-sim (2 RPCs), idle backoff on linux-sim (2 RPCs),
        // and unreachable failure isolation on mac-sim.
        phaseLabel = "2/5 活跃与空闲退避"
        val p2Peers = listOf(
            OrcaBoardSyncPeer(mac.id, hasSnapshot = true, active = false),
            OrcaBoardSyncPeer(win.id, hasSnapshot = true, active = true),
            OrcaBoardSyncPeer(linux.id, hasSnapshot = true, active = false)
        )
        val winNext = planner.decide(true, true, false, p2Peers, 0L)
        val planWin = planner.decide(true, true, false, p2Peers, 5_000L)
        planner.markStarted(planWin, 5_000L)
        val winApi = WorkspaceApi(countedRpc { channel, _ ->
            when (channel) {
                "maker:list-active" -> JSONObject().put("format", "active-sessions-v2").put(
                    "sessions", JSONArray()
                        .put(
                            JSONObject().put("sessionId", "w-done")
                                .put("activityPhase", "completed")
                                .put("activityAttention", true)
                                .put("completionToken", "v1")
                        )
                        .put(
                            JSONObject().put("sessionId", "m-need")
                                .put("activityPhase", "needs-interaction")
                                .put("activityAttention", true)
                        )
                )
                "maker:schedule:list-sidebar-index-runs" -> JSONObject().put(
                    "runs", JSONArray().put(
                        JSONObject().put("runId", "run-w1")
                            .put("scheduleId", "sched-1")
                            .put("sessionId", "w-done")
                            .put("status", "success")
                    )
                )
                else -> error("unexpected win RPC $channel")
            }
        })
        val prevWin = boards.first { it.computer.id == win.id }
        val winAlerts = winApi.boardAlerts(prevWin.tasks, emptyList(), prevWin)
        val winBoard2 = mergeLightBoardSnapshot(prevWin, win, prevWin.tasks, winAlerts)
        planner.applyOutcome(planWin, 5_000L, BoardLightSyncOutcome.MERGED)

        val idlePlanner = OrcaBoardSyncPlanner()
        idlePlanner.noteCollected(linux.id, 1_000L)
        val idleDelays = mutableListOf<Long?>()
        repeat(4) {
            val idlePlan = idlePlanner.decide(
                true, true, false,
                listOf(OrcaBoardSyncPeer(linux.id, hasSnapshot = true, active = false)),
                1_000L
            )
            idleDelays += idlePlan.delayMs
            idlePlanner.markStarted(idlePlan, 1_000L)
            idlePlanner.markFinished(idlePlan, 1_000L, success = true)
        }
        val linuxApi = WorkspaceApi(countedRpc { channel, _ ->
            when (channel) {
                "maker:list-active" -> JSONObject().put("format", "active-sessions-v2").put("sessions", JSONArray())
                "maker:schedule:list-sidebar-index-runs" -> JSONObject().put("runs", JSONArray())
                else -> error("unexpected linux RPC $channel")
            }
        })
        val prevLinux = boards.first { it.computer.id == linux.id }
        val linuxPlan = planner.decide(
            true, true, false,
            listOf(OrcaBoardSyncPeer(linux.id, hasSnapshot = true, active = false)),
            30_000L
        )
        planner.markStarted(linuxPlan, 30_000L)
        val linuxAlerts = linuxApi.boardAlerts(prevLinux.tasks, emptyList(), prevLinux)
        val linuxBoard2 = mergeLightBoardSnapshot(prevLinux, linux, prevLinux.tasks, linuxAlerts)
        planner.applyOutcome(linuxPlan, 30_000L, BoardLightSyncOutcome.MERGED)

        // Failure on active mac-sim backs off mac-sim without slowing active win-sim.
        val failPlanner = OrcaBoardSyncPlanner()
        val failMac = OrcaBoardSyncPeer(mac.id, hasSnapshot = true, active = true)
        val failWin = OrcaBoardSyncPeer(win.id, hasSnapshot = true, active = true)
        val macFailPlan = failPlanner.decide(true, true, false, listOf(failMac), 1_000L)
        failPlanner.markStarted(macFailPlan, 1_000L)
        failPlanner.applyOutcome(macFailPlan, 1_000L, BoardLightSyncOutcome.FAILED)
        val macBackedOff = failPlanner.decide(true, true, false, listOf(failMac), 1_000L).delayMs
        val winUnaffected = failPlanner.decide(true, true, false, listOf(failMac, failWin), 1_000L).deviceId

        val backoffOk = winNext.deviceId == win.id &&
            winNext.mode == OrcaBoardSyncMode.ACTIVE &&
            winNext.delayMs == 5_000L &&
            planWin.deviceId == win.id &&
            planWin.delayMs == 0L &&
            idleDelays == listOf(30_000L, 60_000L, 120_000L, 300_000L) &&
            macBackedOff == 30_000L &&
            winUnaffected == win.id
        boards = listOf(macBoard1, winBoard2, linuxBoard2)
        tickFrames(8)

        // Phase 3: push coalescing, buffered push guard, confirmed read receipt (2 RPCs).
        phaseLabel = "3/5 推送合并与已读回执"
        val normalPush = decidePushRefresh(false, urgent = false, currentUrgent = false, 0L, 1_000L)
        val urgentPull = decidePushRefresh(true, urgent = true, currentUrgent = false, normalPush.deadlineMs, 1_200L)
        val urgentBurst = decidePushRefresh(true, urgent = true, currentUrgent = true, urgentPull.deadlineMs, 1_350L)
        val acceptPush = shouldAcceptBufferedAttentionPush(
            pushValid = true, sameSession = false, sameAccountAndProtocol = true,
            sameGeneration = true, deviceAvailable = true, foreground = true,
            allDevices = true, signingOut = false
        )
        val rejectBgPush = !shouldAcceptBufferedAttentionPush(
            pushValid = true, sameSession = false, sameAccountAndProtocol = true,
            sameGeneration = true, deviceAvailable = true, foreground = false,
            allDevices = true, signingOut = false
        )
        val pushOk = normalPush.delayMs == 1_500L &&
            urgentPull.reschedule && urgentPull.delayMs == 300L &&
            !urgentBurst.reschedule && acceptPush && rejectBgPush

        val receiptRpc = countedRpc { channel, args ->
            when (channel) {
                "notification:clear-session-attention" -> {
                    check(args.getString(0) == "w-done" && args.getString(2) == "v1")
                    JSONObject.NULL
                }
                "maker:schedule:mark-run-read" -> {
                    check(args.getString(0) == "run-w1")
                    JSONObject.NULL
                }
                else -> error("unexpected receipt RPC $channel")
            }
        }
        val readTarget = TaskReadState("w-done", Attention("w-done", "结果就绪", "completed", "v1"), UnreadRuns(listOf("run-w1")))
        val sentReceipt = readTarget.send(receiptRpc, sameAccountAndDevice = { true }, current = { activeSync })
        val winBoard3 = sentReceipt.applyTo(winBoard2)
        val receiptOk = sentReceipt.alert != null &&
            sentReceipt.runs?.ids == listOf("run-w1") &&
            winBoard3.attention.none { it.taskId == "w-done" } &&
            "w-done" !in winBoard3.unreadRuns
        boards = listOf(macBoard1, winBoard3, linuxBoard2)
        tickFrames(8)

        // Phase 4: stale out-of-order response vs live stop/receipt + cross-device isolation.
        phaseLabel = "4/5 乱序旧回包与跨机隔离"
        val macRunReadRev = runningOverlay.revision(mac.id)
        val macAttnReadRev = attentionOverlay.revision(mac.id)
        val winRunReadRev = runningOverlay.revision(win.id)
        val winAttnReadRev = attentionOverlay.revision(win.id)

        // Live updates arrive while the stale mac-sim response is in flight.
        runningOverlay.record(mac.id, "m-run", running = false, startedAt = null, fallbackStart = now)
        attentionOverlay.record(mac.id, BoardAttentionOp.LivePhase("m-need", "completed", true, "t2", "已完成"))
        attentionOverlay.record(
            mac.id,
            BoardAttentionOp.ReadReceipt(TaskReadState("m-need", Attention("m-need", "已完成", "completed", "t2"), null))
        )
        // Stale conditional clear for t1 must not corrupt or re-light t2.
        attentionOverlay.record(mac.id, BoardAttentionOp.LivePhase("m-need", "completed", false, "t1"))

        val staleMacTasks = listOf(macNeed, macRun.copy(running = true))
        val staleMacAlerts = TaskAlerts(
            items = listOf(Attention("m-need", "旧待确认", "needs-interaction")),
            extraTasks = emptyList(), incomplete = false, unreadRuns = emptyMap(), runsAuthoritative = true
        )
        val mergedStaleMac = mergeLightBoardSnapshot(macBoard1, mac, staleMacTasks, staleMacAlerts)
        val replayedMac = attentionOverlay.overlay(
            mac.id,
            mergedStaleMac.copy(tasks = runningOverlay.overlay(mac.id, mergedStaleMac.tasks, macRunReadRev)),
            macAttnReadRev
        )
        val replayedWin = attentionOverlay.overlay(
            win.id,
            winBoard3.copy(tasks = runningOverlay.overlay(win.id, winBoard3.tasks, winRunReadRev)),
            winAttnReadRev
        )
        val staleOk = replayedMac.tasks.single { it.id == "m-run" }.running.not() &&
            replayedMac.attention.none { it.taskId == "m-need" }
        val isolationOk = replayedWin.tasks.single { it.id == "m-run" }.running &&
            replayedWin.attention.any { it.taskId == "m-need" && it.kind == "needs-interaction" }
        boards = listOf(replayedMac, replayedWin, linuxBoard2)
        tickFrames(8)

        // Phase 5: wake signal and strict stop after leaving (no extra RPCs).
        phaseLabel = "5/5 唤醒与离开停请求"
        val wake = Channel<Unit>(Channel.CONFLATED)
        var wokeEarly = false
        val waiter = launch { wokeEarly = awaitBoardSyncDelay(30_000L, wake) }
        delay(50L)
        wake.trySend(Unit)
        waiter.join()
        val wakeOk = wokeEarly

        val requestsBeforeLeave = requestCount.get()
        activeSync = false
        val stopHidden = planner.decide(false, true, false, p2Peers, 60_000L)
        val stopBg = planner.decide(true, false, false, p2Peers, 60_000L)
        val stopCollecting = planner.decide(true, true, true, p2Peers, 60_000L)
        delay(200L)
        tickFrames(10)
        val totalRequests = requestCount.get()
        val stoppedOk = stopHidden.mode == OrcaBoardSyncMode.STOPPED &&
            stopHidden.deviceId == null &&
            stopBg.mode == OrcaBoardSyncMode.STOPPED &&
            stopCollecting.mode == OrcaBoardSyncMode.STOPPED &&
            totalRequests == requestsBeforeLeave &&
            totalRequests > 0

        // Drive a bounded real scroll pass so gfx sampling sees list layout/draw frames.
        if (entries.isNotEmpty()) {
            scroll.animateScrollToItem(entries.lastIndex.coerceAtMost(8))
            tickFrames(6)
            scroll.animateScrollToItem(0)
            tickFrames(6)
        }

        val ok = snapshotOk && backoffOk && pushOk && receiptOk && staleOk && isolationOk && wakeOk && stoppedOk
        phaseLabel = if (ok) "三机轻量同步验证通过" else "三机轻量同步验证失败"
        summary = "requests=$totalRequests · snapshot=$snapshotOk · backoff=$backoffOk · push=$pushOk · " +
            "receipt=$receiptOk · stale=$staleOk · isolation=$isolationOk · wake=$wakeOk · stopped=$stoppedOk"
        Log.i(
            "CindyLiteQA",
            "boardSync=$ok requests=$totalRequests snapshot=$snapshotOk backoff=$backoffOk " +
                "push=$pushOk receipt=$receiptOk stale=$staleOk isolation=$isolationOk " +
                "wake=$wakeOk stopped=$stoppedOk frames=$drawnFrames"
        )
        if (!holdOpen) done()
    }

    Column(Modifier.fillMaxSize().background(colors.background)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(phaseLabel, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                Text(if (holdOpen) "保持前台" else "自动退出", style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant)
            }
            Text(summary, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
        Box(Modifier.fillMaxWidth().weight(1f)) {
            LazyColumn(
                state = scroll,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(bottom = dockClearance)
            ) {
                item(key = "board-sync-summary", contentType = "summary") {
                    Text(
                        "三台虚构电脑 · ${sections.count} 个任务 · 待处理 ${pendingRows.size} 项",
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
                    if (!collapsed) itemsIndexed(
                        rows,
                        key = { _, entry -> entry.rowKey(section) },
                        contentType = { _, _ -> "task" }
                    ) { i, entry ->
                        BoardRow(
                            entry = entry,
                            section = section,
                            today = today,
                            dates = dates,
                            compact = false,
                            last = i == rows.lastIndex,
                            buddy = entry.task.buddyName,
                            avatar = entry.task.avatar,
                            showComputer = true,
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
