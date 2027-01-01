package dev.armyja.cindylite.benchmark

import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import dev.armyja.cindylite.ChatVisit
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolResult
import dev.armyja.cindylite.tasks.TurnRateStats
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerPreview
import dev.armyja.cindylite.tasks.WorkerTarget
import dev.armyja.cindylite.ui.ChatArrival
import dev.armyja.cindylite.ui.ChatScreen
import dev.armyja.cindylite.ui.TurnReadout
import dev.armyja.cindylite.ui.formatDuration
import org.json.JSONObject

/**
 * --ez workers true. Offline Lead + Worker preview sample.
 * Type a Lead draft, open a Worker, watch tool progress, then return with the header button
 * or system back: the Lead draft, scroll position and queue panel remain intact.
 */
@Composable
internal fun OfflineWorkers(dispatch: Boolean = false, metrics: Boolean = false) {
    val showPanel = LocalActivity.current?.intent?.getBooleanExtra("panel", false) == true
    if (showPanel) {
        OfflineWorkerPanel()
        return
    }
    val showMetrics = metrics ||
        LocalActivity.current?.intent?.getBooleanExtra("metrics", false) == true
    val visit = remember { ChatVisit() }
    val base = 1_735_689_600_000L
    val longReport = remember {
        buildString {
            append("【报告开始 · 林澈】\n")
            append("核对人：林澈；协作人：周岚、许知遥；复核范围：Worker 报告折叠、消息来源与返回 Lead。\n\n")
            repeat(14) { index ->
                append("第 ${index + 1} 节检查结论：林澈已核对第 ${index + 1} 组实现，周岚补充测试数据，许知遥确认界面折叠与搜索命中表现。")
                append("这一节包含较长的连续说明文字用于验证三行预览与展开后的完整阅读体验，而不只是折叠首片内容。\n")
            }
            append("长单行补充：").append("林澈、周岚、许知遥逐项确认 1234567890 连续内容在窄屏和放大字号下仍按实际排版测量。".repeat(8)).append("\n\n")
            append("| 检查项 | 结果 |\n| --- | --- |\n| 三行折叠 | 通过 |\n| 表格展开 | 正常 |\n\n")
            append("【报告结束 · 林澈】")
        }
    }
    val leadMessages = remember(dispatch) {
        mutableStateListOf<Message>().apply {
            if (dispatch) {
                val longDispatch = buildString {
                    append("请核对离线派发样例：\n")
                    append("1. 卡片显示接收人“开发”，不要显示会话 ID。\n")
                    append("2. 正文只展示真实派发内容，折叠时保留三行预览。\n")
                    append("3. 展开后能读到完整内容，长正文仍可正常选择。\n")
                    append("4. 普通工具保持原样，不生成派发卡片。\n")
                    append("5. 这是虚构样例，不连接真实电脑或账号。")
                }
                fun tool(
                    id: String, useId: String, at: Long, name: String, input: JSONObject,
                    resultText: String, failed: Boolean = false
                ) = Message(id, "system", "", at, tool = ToolCall(
                    rowId = id, useId = useId, name = name, input = input.toString(),
                    result = ToolResult("result-$id", resultText, failed = if (failed) true else null,
                        createdAt = at + 120)
                ))
                add(Message("dispatch-u1", "user",
                    "请核对 Lead 工具消息的派发卡片：普通工具、长派发、短包装、未知角色与失败回执。", base))
                add(tool("dispatch-normal", "use-normal", base + 100, "Run tests",
                    JSONObject().put("command", "bash scripts/test.sh"), "12 tests passed"))
                add(Message("dispatch-a1", "assistant", "普通工具执行完成，下面查看派发卡片。", base + 200))
                add(tool("dispatch-long", "use-long", base + 300,
                    "mcp__cindy_orca__send_to_worker",
                    JSONObject().put("target_session_id", "session-dev").put("message", longDispatch),
                    """{"ok":true}"""))
                add(tool("dispatch-short", "use-short", base + 400,
                    "mcp__cindy_orca__call_tool",
                    JSONObject().put("name", "send_to_worker").put("args",
                        JSONObject().put("target_session_id", "session-rev")
                            .put("message", "核对离线测试清单")),
                    """{"ok":true}"""))
                add(tool("dispatch-unknown", "use-unknown", base + 500,
                    "mcp__cindy_orca__send_to_worker",
                    JSONObject().put("target_session_id", "session-unknown-role")
                        .put("message", "发给未知角色成员：这条派发无法匹配当前团队，仅显示通用接收人。"),
                    """{"ok":true}"""))
                add(tool("dispatch-failed", "use-failed", base + 600,
                    "mcp__cindy_orca__send_to_worker",
                    JSONObject().put("target_session_id", "session-dev")
                        .put("message", "失败样例：检查失败结果回执"),
                    """{"ok":false,"errorCode":"WORKER_NOT_FOUND"}""", failed = true))
                add(Message("dispatch-a2", "assistant", "派发样例结束：卡片中不应出现会话 ID。", base + 800))
            } else {
                add(Message("lead-u1", "user", "请两位成员分别检查实现和测试覆盖。", base))
                add(Message("lead-report-long", "worker", longReport, base + 500,
                    clientId = "report-long-client", author = "Worker · 林澈"))
                add(Message("lead-a1", "assistant", "已收到完整报告，正在汇总。", base + 1_000))
                add(Message("lead-report-short", "worker", "短报告 · 周岚：已核对测试清单，未发现阻塞。",
                    base + 1_500, clientId = "report-short-client", author = "Worker · 周岚"))
            }
        }
    }
    var draft by remember { mutableStateOf("Lead 草稿 · 打开成员预览再返回仍会保留") }
    val workerRole = WorkerMember(
        id = "worker-dev", sessionId = "session-dev", role = "developer", label = "developer",
        status = "running", agent = "codex", model = "离线样本", title = "检查 Worker 预览",
        deviceId = null, remoteSessionId = null, deviceName = null,
        target = WorkerTarget.Local("session-dev")
    )
    val reviewerRole = WorkerMember(
        id = "worker-rev", sessionId = "session-rev", role = "reviewer", label = "reviewer",
        status = "done", agent = "codex", model = "离线样本", title = "核对消息来源",
        deviceId = null, remoteSessionId = null, deviceName = null,
        target = WorkerTarget.Local("session-rev")
    )
    var leadWorkers by remember { mutableStateOf(listOf(workerRole, reviewerRole)) }
    var preview by remember { mutableStateOf<WorkerPreview?>(null) }
    val token = remember { longArrayOf(0L) }

    fun workerMessages(worker: WorkerMember): List<Message> {
        val started = base + 10_000
        val brief = if (worker.id == reviewerRole.id) buildString {
            appendLine("【派发开始】请核实成员会话里派发信息和人工消息的区别。")
            appendLine("首屏只需要显示三行，点击正文可以展开。")
            appendLine("再次点击正文可以收起。")
            appendLine("确认长按选字不会误触展开。")
            appendLine("从成员会话回到 Lead 时，保留草稿和阅读位置。")
            append("【派发结束】")
        } else "请确认 Worker 预览和返回流程。"
        val call = ToolCall(
            rowId = "tool-dev", useId = "use-dev", name = "Run tests",
            input = """{"command":"bash scripts/test.sh"}""", result = null
        )
        return listOf(
            Message("worker-lead", "lead", brief, started,
                author = dev.armyja.cindylite.tr(R.string.orca_sender_lead)),
            Message("worker-owner", "user", "本人补充：保留草稿与阅读位置。", started + 500),
            Message("worker-self", "assistant", "开始检查真实消息与工具进度。", started + 1_000),
            Message("worker-peer", "worker", "同组成员已核对测试范围。", started + 1_500,
                clientId = "worker-peer-client", author = dev.armyja.cindylite.tr(R.string.orca_sender_worker),
                orcaSenderSessionId = "session-rev"),
            Message("worker-tool", "system", "", started + 2_000, tool = call)
        )
    }

    fun open(worker: WorkerMember) {
        token[0]++
        preview = WorkerPreview(
            token = token[0],
            leadSessionId = "lead-demo",
            worker = worker,
            target = worker.target,
            title = worker.title.orEmpty(),
            messages = workerMessages(worker),
            loading = false,
            hasOlder = true,
            cursor = "older-page",
            running = worker.status == "running",
            connected = true
        )
    }

    LaunchedEffect(preview?.token, preview?.running) {
        val current = preview ?: return@LaunchedEffect
        if (!current.running) return@LaunchedEffect
        kotlinx.coroutines.delay(900)
        val latest = preview
        if (latest == null || latest.token != current.token || !latest.running) return@LaunchedEffect
        val updated = latest.copy(
            messages = latest.messages.map { row ->
                val call = row.tool
                if (call != null) row.copy(tool = call.copy(result = ToolResult(
                    "result-dev", "12 tests passed", failed = false, createdAt = base + 15_000
                ))) else row
            } + Message("worker-done", "assistant", "测试完成，已把结果发回 Lead。", base + 16_000),
            running = false
        )
        preview = updated
        leadWorkers = leadWorkers.map { if (it.id == updated.worker.id) it.copy(status = "done") else it }
    }

    val lead = remember {
        Task("lead-demo", "Lead · 离线 Worker 预览", null, "codex", "离线样本",
            base + 16_000, false, "", orcaRole = "lead")
    }
    val rateTime = remember { formatDuration(72_000) }
    val rateStats = remember {
        TurnRateStats(
            latest = 32.5, average = 24.3, outputTokens = 1680L, peak = 48.6,
            samples = listOf(12.0, 18.5, 15.2, 22.0, 31.4, 28.0, 36.8, 33.1, 44.1, 38.0, 48.6, 32.5)
        )
    }
    ChatArrival(visit) {
        ChatScreen(
            task = lead,
            messages = leadMessages,
            live = "",
            draft = draft,
            connected = true,
            sending = false,
            loading = false,
            hasOlder = false,
            onDraft = { draft = it },
            onBack = {},
            onRefresh = {},
            onOlder = {},
            onSend = {
                if (draft.isNotBlank()) {
                    leadMessages.add(Message("lead-u${leadMessages.size}", "user", draft, base + 20_000L + leadMessages.size))
                    draft = ""
                }
            },
            onStop = {},
            workers = leadWorkers,
            workerPreview = preview,
            onOpenWorker = { worker -> open(worker) },
            onCloseWorker = { preview = null },
            onOlderWorker = {
                preview?.let { current ->
                    if (current.hasOlder && current.cursor != null) {
                        preview = current.copy(
                            messages = listOf(Message("worker-older", "assistant", "更早的 Worker 记录。", base + 5_000)) +
                                current.messages,
                            hasOlder = false,
                            cursor = null
                        )
                    }
                }
            },
            onRetryWorker = {
                preview = preview?.copy(issue = null, loading = false, connected = true, suspended = false)
            },
            rateSlot = if (showMetrics) {
                { modifier -> TurnReadout(rateTime, 32.5, modifier, stats = rateStats) }
            } else null
        )
    }
}
