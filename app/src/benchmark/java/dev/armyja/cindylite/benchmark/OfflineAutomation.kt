package dev.armyja.cindylite.benchmark

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.ui.*
import org.json.JSONArray
import org.json.JSONObject

/** Source decoding, production card and sheet with a local, non-networked host. */
@Composable
internal fun OfflineAutomation(headerWidth: Int? = null) {
    var opened by remember { mutableStateOf(false) }
    var sends by remember { mutableIntStateOf(0) }
    var expanded by remember { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    val part = remember {
        val origin = JSONObject().put("kind", "scheduler").put("scheduleName", "Morning brief").put("scheduleId", "a")
        val row = requireNotNull(JSONObject().put("id", "sample/1").put("role", "user")
            .put("createdAt", 1_800_000_000_000L).put("agentMeta", JSONObject().put("origin", origin))
            .put("content", "汇总今天的进度\n列出未完成事项\n列出待确认的问题\n最后给出建议").message())
        historyParts(listOf(row), emptySet(), listOf(buildList { addParts(row) })).single()
    }
    val host = remember {
        AutomationApi { channel, args ->
            when (channel) {
                "maker:schedule:list" -> JSONArray().put(JSONObject().put("id", "a").put("name", "Morning brief")
                    .put("status", "active").put("model", "Demo").put("timezone", "UTC")
                    .put("cronExpr", "0 9 * * *").put("nextFireAt", 1_800_089_600_000L))
                "maker:schedule:get" -> JSONObject().put("id", "a").put("prompt", "Demo instruction")
                "maker:schedule:list-runs" -> {
                    check(args.getString(0) == "a")
                    val rows = JSONArray()
                    if (sends > 0) rows.put(JSONObject().put("id", "new").put("scheduleId", "a")
                        .put("firedAt", 1_800_000_020_000L).put("status", "running"))
                    for (i in 0..1) {
                        val start = 1_800_000_000_000L - i * 86_400_000
                        rows.put(JSONObject().put("id", "daily-$i").put("scheduleId", "a")
                            .put("firedAt", start).put("finishedAt", start + 72_000L)
                            .put("status", if (i == 0) "success" else "failed"))
                    }
                    rows
                }
                "maker:schedule:run-now" -> {
                    check(args.getString(0) == "a" && sends == 0)
                    sends++
                    true
                }
                else -> error("Unexpected method")
            }
        }
    }
    val sample = remember(part, headerWidth) {
        val at = part.createdAt
        fun dispatch(n: Int, name: String, text: String) = part.copy(
            key = "dispatch/$n/0", role = "dispatch", text = text, fullText = text,
            dispatch = WorkerDispatch(name, text), reportParts = emptyList(), automation = null)
        fun source(msg: Message) = historyParts(listOf(msg), emptySet(),
            listOf(buildList { addParts(msg) })).single()
        listOf(
            source(Message("human", "user", "核对今天的进度。", at)),
            part,
            dispatch(1, "开发", "检查本轮改动。\n对照前后差异。\n补齐缺失测试。\n完成后汇报。"),
            dispatch(2, "复核", "请确认消息之间的间距。"),
            source(Message("worker", "worker", "检查完毕，测试通过。", at, author = "Worker · 开发")),
            source(Message("lead", "lead", "收到，继续核对。", at, author = "Lead")),
            source(Message("letter", "session", "测试样例已同步。", at,
                sessionOrigin = SessionOrigin(senderSessionId = "demo", senderSessionTitle = "设计复核"))),
            source(Message("answer", "assistant", "已完成核对。", at))
        ) + if (headerWidth == null) emptyList() else longReplies(at)
    }
    val cache = remember { CardLayoutCache() }
    val toggle: (String, Boolean) -> Unit = { id, flag -> expanded = expanded + (id to flag) }
    if (headerWidth != null) CheckHeaderPositions(sample) { expanded = it }
    val width = if (headerWidth == null) Modifier else Modifier.wrapContentWidth().widthIn(max = headerWidth.dp)
    Column(width.fillMaxSize().safeDrawingPadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 12.dp, vertical = 4.dp)) {
        Text("Submissions $sends")
        for (original in sample) key(original.key) {
            val fold = original.fold
            val row = if (fold == null) original else original.copy(fold = fold.copy(open = expanded[fold.id] == true))
            val bounds = if (row.automation != null) Modifier.testTag(HEADER_BOUNDS) else Modifier
            Column(bounds.timelineSpacing(row)) {
                if (row.dispatch != null) {
                    WorkerDispatchPart(row, requireNotNull(row.dispatch), expanded, null, toggle, { _, _ -> }, null)
                } else MessagePart(row, null, { _, _ -> }, cache, reportOverrides = expanded,
                    taskActionsEnabled = headerWidth != null,
                    onReplyToggle = { if (fold != null) toggle(fold.id, expanded[fold.id] != true) },
                    openAutomation = {
                        check(it.automation?.id == "a")
                        opened = true
                    }, onReportExpanded = toggle)
            }
        }
    }
    if (opened) AutomationDetailSheet("Demo PC", part.automation?.name,
        read = { host.detail(requireNotNull(part.automation?.id), it) },
        submit = { host.runNow(it) { opened } },
        configuration = { host.configuration("a") },
        close = { opened = false })
}
