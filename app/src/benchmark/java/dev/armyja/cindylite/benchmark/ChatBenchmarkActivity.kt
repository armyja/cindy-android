package dev.armyja.cindylite.benchmark

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.armyja.cindylite.ChatVisit
import dev.armyja.cindylite.QuestionState
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.taskLink
import dev.armyja.cindylite.tasks.UsageSource
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.ui.QuestionPrompt
import dev.armyja.cindylite.ui.PermissionPrompt
import dev.armyja.cindylite.ui.SetupInfoCard
import dev.armyja.cindylite.ui.ComputerFolder
import dev.armyja.cindylite.ui.LocalOpenFolder
import dev.armyja.cindylite.tasks.ComputerFiles
import dev.armyja.cindylite.ui.PlanReviewPrompt
import dev.armyja.cindylite.ui.InlineAnswer
import dev.armyja.cindylite.tasks.CardSegment
import dev.armyja.cindylite.tasks.StreamingReply
import dev.armyja.cindylite.ui.UsageHistoryPanel
import dev.armyja.cindylite.tasks.UsageHistory
import dev.armyja.cindylite.tasks.UsageDay
import dev.armyja.cindylite.tasks.UsageSnapshot
import java.time.LocalDate
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import dev.armyja.cindylite.ui.TaskOptionsSheet
import org.json.JSONArray
import org.json.JSONObject
import dev.armyja.cindylite.Tab
import dev.armyja.cindylite.ui.Dock
import dev.armyja.cindylite.ui.dockBackdrop
import dev.armyja.cindylite.ui.captureDock
import dev.armyja.cindylite.ui.dockClearance
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.QueuedInput
import dev.armyja.cindylite.tasks.QueueStatus
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskAttachment
import dev.armyja.cindylite.ui.CloudMedia
import dev.armyja.cindylite.ui.TurnActivitySlot
import dev.armyja.cindylite.ui.TurnReadout
import dev.armyja.cindylite.ui.formatDuration
import dev.armyja.cindylite.tasks.TaskAction
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ToolResult
import dev.armyja.cindylite.ui.ChatArrival
import dev.armyja.cindylite.ui.ChatScreen
import dev.armyja.cindylite.ui.EffortChips
import dev.armyja.cindylite.ui.LiteTheme
import dev.armyja.cindylite.ui.MarkdownBody
import dev.armyja.cindylite.ui.LocalTaskJump
import dev.armyja.cindylite.ui.QueuePanel
import dev.armyja.cindylite.ui.TaskActionRow
import dev.armyja.cindylite.ui.TaskPanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Offline, in-memory workload. Launch with --ez streaming false for a scrolling-only baseline. */
class ChatBenchmarkActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Scoped to this offline window. Leave the device's brightness policy untouched.
        window.attributes = window.attributes.apply { screenBrightness = 1f / 255f }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val deviceGate = intent.getBooleanExtra("deviceGate", false)
        val links = intent.getBooleanExtra("links", false)
        val controls = intent.getBooleanExtra("controls", false)
        val paging = intent.getBooleanExtra("paging", false)
        val toolAnchor = intent.getBooleanExtra("toolAnchor", false)
        val streaming = intent.getBooleanExtra("streaming", !paging && !toolAnchor)
        val light = intent.getBooleanExtra("light", false)
        setContent {
            LiteTheme(dark = !light, fontStep = intent.getIntExtra("fontStep", 2),
                motion = !intent.getBooleanExtra("noMotion", false)) {
                Surface(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
                    var run by remember { mutableIntStateOf(0) }
                    key(run) {
                        if (intent.getBooleanExtra("workers", false) || intent.getBooleanExtra("dispatch", false))
                            OfflineWorkers(intent.getBooleanExtra("dispatch", false))
                        else if (intent.getBooleanExtra("readReceipt", false))
                            OfflineReadReceipt(intent.getBooleanExtra("restart", false))
                        else if (intent.getBooleanExtra("markdown", false)) OfflineMarkdown()
                        else if (intent.getBooleanExtra("answers", false)) OfflineAnswers()
                        else if (intent.getBooleanExtra("historyCache", false))
                            OfflineHistory(intent.getBooleanExtra("restart", false)) { finish() }
                        else if (intent.getBooleanExtra("opening", false)) OfflineOpening { finish() }
                        else if (intent.getBooleanExtra("coldPage", false)) OfflineColdPage { finish() }
                        else if (intent.getBooleanExtra("taskVideo", false)) OfflineVideo()
                        else if (intent.getBooleanExtra("summaries", false)) OfflinePreviews()
                        else if (intent.getBooleanExtra("boardSync", false))
                            OfflineBoardSync(holdOpen = deviceGate) { finish() }
                        else if (intent.getBooleanExtra("historyView", false))
                            OfflineHistoryView(intent.getBooleanExtra("legacy", false)) { if (!deviceGate) finish() }
                        else if (intent.getBooleanExtra("workerGrowth", false)) OfflineWorkerGrowth { finish() }
                        else if (intent.getBooleanExtra("insertions", false)) OfflineGrowth(insertions = true) { finish() }
                        else if (intent.getBooleanExtra("growth", false)) OfflineGrowth { if (!deviceGate) finish() }
                        else if (intent.getBooleanExtra("smooth", false)) OfflineSmooth()
                        else if (intent.getBooleanExtra("verify", false)) OfflineVerification { finish() }
                        else if (intent.getBooleanExtra("commands", false)) OfflineCommands()
                        else if (intent.getBooleanExtra("picker", false)) OfflineModelPicker()
                        else if (intent.getBooleanExtra("composer", false)) OfflineComposer()
                        else if (intent.getBooleanExtra("headers", false))
                            OfflineAutomation(headerWidth = intent.getIntExtra("headerWidth", 320))
                        else if (intent.getBooleanExtra("automation", false)) OfflineAutomation()
                        else if (intent.getBooleanExtra("letters", false)) OfflineLetters()
                        else if (intent.getBooleanExtra("filters", false)) OfflineFilters()
                        else if (intent.getBooleanExtra("pending", false)) OfflinePending()
                        else if (intent.getBooleanExtra("cache", false)) OfflineCache(intent.getBooleanExtra("seed", false))
                        else if (intent.getBooleanExtra("pictures", false)) OfflinePictures()
                        else if (intent.getBooleanExtra("queue", false)) OfflineQueue()
                        else if (intent.getBooleanExtra("panes", false)) OfflinePanes { finish() }
                        else if (intent.getBooleanExtra("roster", false)) OfflineRoster()
                        else if (intent.getBooleanExtra("running", false)) OfflineRunning()
                        else if (intent.getBooleanExtra("group", false)) OfflineGroup()
                        else if (intent.getBooleanExtra("warmGroup", false)) OfflineWarmGroup()
                        else if (intent.getBooleanExtra("buddySettings", false)) OfflineBuddy(settings = true)
                        else if (intent.getBooleanExtra("buddy", false)) OfflineBuddy(intent.getBooleanExtra("long", false))
                        else if (intent.getBooleanExtra("ownMenu", false)) OfflineOwnMenu()
                        else if (intent.getBooleanExtra("files", false)) OfflineFiles()
                        else if (intent.getBooleanExtra("cards", false)) OfflineCards()
                        else if (intent.getBooleanExtra("plan", false)) OfflineApproval(plan = true)
                        else if (intent.getBooleanExtra("interactions", false)) OfflineInteractions()
                        else if (intent.getBooleanExtra("approval", false)) OfflineApproval()
                        else if (intent.getBooleanExtra("setup", false)) OfflineSetup()
                        else if (intent.getBooleanExtra("folder", false)) OfflineFolder()
                        else if (intent.getBooleanExtra("paths", false)) OfflinePaths { finish() }
                        else if (intent.getBooleanExtra("usage", false)) OfflineUsage()
                        else if (intent.getBooleanExtra("rates", false)) OfflineRates()
                        else if (intent.getBooleanExtra("questions", false)) OfflineQuestions()
                        else if (intent.getBooleanExtra("options", false)) OfflineMenu()
                        else if (links) LinkedConversation { run++ }
                        else if (controls) OfflineControls { run++ }
                        else if (paging) PagingConversation(streaming, onReset = { run++ })
                        else if (toolAnchor) ToolConversation(streaming, onReset = { run++ })
                        else if (intent.getBooleanExtra("plugin", false)) OfflinePlugin()
                        else if (intent.getBooleanExtra("answerMedia", false)) OfflineAnswerMedia()
                        else if (intent.getBooleanExtra("art", false)) OfflineArt()
                        else if (intent.getBooleanExtra("media", false)) MediaSample()
                        else if (intent.getBooleanExtra("dock", false)) DockSample()
                        else if (intent.getBooleanExtra("profile", false)) OfflineProfile(intent.getBooleanExtra("narrow", false))
                        else OfflinePathScope { Conversation(streaming, onReset = { run++ }) }
                    }
                }
            }
        }
    }

    @Composable
    private fun OfflineAnswers() {
        val history = remember {
            val long = (1..85).joinToString("\n") { "第 $it 段，运行 **命令 `git status`** 后，逐行核对结果。" }
            listOf(
                Message("question-1", "user", "第一问，先看哪里？", 1),
                Message("first", "assistant", long, 2),
                Message("question-2", "user", "第二问，接下来呢？", 3),
                Message("second", "assistant", "接下来核实变更。", 4),
                Message("question-3", "user", "第三问，给我总结。", 5),
                Message("newest", "assistant", (1..13).joinToString("\n") { "最新回复，第 $it 行。" }, 6)
            )
        }
        ChatScreen(
            task = Task("answer-demo", "历史长回复", null, "codex", "离线样本", 6, false, ""),
            messages = history, live = "", draft = "", connected = true, sending = false,
            loading = false, hasOlder = false, readOnly = true, readOnlyHint = "离线回看",
            onBack = { finish() }, onRefresh = {}, onDraft = {}, onSend = {}, onStop = {}, onOlder = {}
        )
    }

    @Composable
    private fun OfflineMarkdown() {
        Column(Modifier.padding(16.dp)) {
            SelectionContainer {
                MarkdownBody(
                    "普通正文，运行 `git status` 查看状态。\n" +
                        "**加粗段落，运行 `git status` 查看状态。**\n" +
                        "保留 **`a*b`** 与 __`user_id`__，还有 `**原样**`。\n" +
                        "英文单引号 'hello'，网址 `https://example.org`。\n" +
                        "```kotlin\nval preview = true\n```",
                    startsInCode = false, error = false
                )
            }
        }
    }

    @Composable
    private fun OfflineApproval(plan: Boolean = false) {
        val scope = rememberCoroutineScope()
        var receipt by remember { mutableStateOf("Pending") }
        val state = remember {
            val data = if (plan) JSONArray("""[{"request":{"requestId":"sample","kind":"plan_review",
                "plan":"## 核对变更\n\n1. 整理清单\n2. 运行测试"}}]""")
            else JSONArray("""[{"request":{"requestId":"sample","kind":"permission",
                "toolName":"exec","description":"查看项目文件","input":{"command":"ls -la","cwd":"/work"}}}]""")
            val rpc = TaskRpc { channel, args ->
                delay(100)
                when (channel) {
                    "maker:get-pending-interactions" -> data
                    "maker:resolve-interaction" -> {
                        check(data.length() == 1 && args.getString(0) == "sample")
                        val decision = args.getJSONObject(1)
                        check(decision.getString("kind") == if (plan) "plan_review" else "permission")
                        if (plan) {
                            if (decision.getString("behavior") == "allow") {
                                check(decision.getString("editedPlan") == data.getJSONObject(0)
                                    .getJSONObject("request").getString("plan"))
                            } else check(decision.getString("reason").isNotBlank())
                        }
                        receipt = decision.getString("behavior")
                        data.remove(0)
                        JSONObject().put("accepted", true)
                    }
                    else -> error("Unexpected request")
                }
            }
            QuestionState(scope, "demo", rpc, "desktop") { true }
        }
        DisposableEffect(state) {
            state.refresh()
            onDispose { state.close() }
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
            Text(receipt)
            state.plan?.let {
                PlanReviewPrompt(it, "Desktop", true, state.submitting, { request, accept, feedback ->
                    scope.launch { state.review(request, accept, feedback) }
                }, state.planError)
            }
            state.permission?.let {
                PermissionPrompt(it, "Desktop", true, state.submitting, { request, allow ->
                    scope.launch { state.decide(request, allow) }
                }, state.permissionError)
            }
        }
    }

    @Composable
    private fun OfflineSetup() {
        val scope = rememberCoroutineScope()
        var receipt by remember { mutableStateOf("Pending") }
        val state = remember {
            val request = JSONObject("""{"kind":"plugin_setup","requestId":"setup","revision":1,
                "ghost":{"id":"demo","name":"Demo"},"steps":[{"phase":"pending"}]}""")
            val handoff = JSONObject("""{"kind":"input_handoff","requestId":"input","revision":2,"phase":"finishing",
                "purpose":"Fill","source":{"app":"Editor"},"stepNumber":1,"controls":[]}""")
            val row = JSONObject().put("sessionId", "demo").put("request", request)
            val data = JSONArray().put(row)
            val rpc = TaskRpc { channel, args ->
                delay(80)
                when (channel) {
                    "maker:get-pending-interactions" -> data
                    "maker:resolve-interaction" -> {
                        val current = row.getJSONObject("request")
                        val decision = args.getJSONObject(1)
                        val revision = current.getInt("revision")
                        check(data.length() == 1 && args.getString(0) == current.getString("requestId"))
                        check(decision.length() == 3 && decision.getString("kind") == current.getString("kind"))
                        check(decision.getInt("expectedRevision") == revision)
                        val action = decision.getString("action")
                        check(action == if (revision == 2) "stay" else "cancel")
                        receipt = "$revision $action"
                        when (revision) {
                            1 -> row.put("request", handoff.put("finishingUntil", System.currentTimeMillis() + 60_000))
                            2 -> handoff.put("phase", "ready").put("revision", 3).remove("finishingUntil")
                            3 -> data.remove(0)
                        }
                        JSONObject().put("accepted", true)
                    }
                    else -> error("Unexpected request")
                }
            }
            QuestionState(scope, "demo", rpc, "desktop") { true }
        }
        DisposableEffect(state) {
            state.refresh()
            onDispose { state.close() }
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
            Text(receipt)
            state.setup?.let {
                SetupInfoCard(it, "Desktop", true, state.submitting, { request, action ->
                    scope.launch { state.actOnSetup(request, action) }
                }, state.setupError)
            }
        }
    }

    @Composable
    private fun OfflineFolder() {
        val base = "/demo/Release Files"
        val sample = "# 测试文档\n\n只读预览\n\n| 系统 | 状态 |\n| --- | --- |\n| Android | 通过 |"
        val size = sample.toByteArray().size
        var path by remember { mutableStateOf<String?>(null) }
        val api = remember {
            val rpc = TaskRpc { channel, args ->
                val request = args.getJSONObject(0)
                delay(80)
                when (channel) {
                    "fs:stat-path" -> {
                        val dir = request.getString("path").trimEnd('/')
                        check(dir == base || dir == "$base/报告" || dir == "$base/Readme.md")
                        JSONObject().put("kind", if (dir.endsWith(".md")) "file" else "dir").put("resolvedPath", dir)
                    }
                    "file-browser:remote-op" -> {
                        val op = request.getString("op")
                        if (op == "listDir") {
                            check(request.getString("relPath") == "")
                            if (request.getString("workdir") == base) JSONArray("""[
                                {"name":"报告","relPath":"报告","type":"directory","mtimeMs":1700000000000,"size":0},
                                {"name":"Readme.md","relPath":"Readme.md","type":"file","mtimeMs":1700000000000,"size":$size}
                            ]""") else JSONArray("""[{"name":"Report.pdf","relPath":"Report.pdf","type":"file",
                                "mtimeMs":1700000000000,"size":142536}]""")
                        } else {
                            check(request.getString("workdir") == base && request.getString("relPath") == "Readme.md")
                            val meta = JSONObject().put("relPath", "Readme.md").put("size", size).put("mtimeMs", 1L)
                            when (op) {
                                "stat" -> meta.put("type", "file")
                                "readFile" -> JSONObject().put("ok", true).put("data", meta.put("content", sample))
                                else -> error("Unexpected file action")
                            }
                        }
                    }
                    else -> error("Unexpected request")
                }
            }
            ComputerFiles(rpc) { true }
        }
        val messages = remember {
            listOf(Message("u", "user", "[本机备份目录](<$base/>)", 1L),
                Message("a", "assistant", "查看 [归档文件夹](<$base/>)", 2L),
                Message("file", "assistant", "[预览说明](<$base/Readme.md>)", 3L))
        }
        CompositionLocalProvider(LocalOpenFolder provides { path = it }) {
            ChatScreen(Task("demo", "目录链接", null, "codex", "", 1L, false, ""), messages, "", "",
                true, false, false, false, {}, { finish() }, {}, {}, {}, {}, readOnly = true)
        }
        path?.let { ComputerFolder("Desktop", it, api::open) { path = null } }
    }

    private fun cardSample() = """
            {"seq":1,"version":1,"op":"create","id":"box","kind":"stack","props":{}}
            {"seq":2,"op":"create","id":"title","kind":"heading","parent":"box","props":{"text":"每日用量"}}
            {"seq":3,"op":"create","id":"row","kind":"row","parent":"box","props":{"mobileColumns":2}}
            {"seq":4,"op":"create","id":"a","kind":"stat","parent":"row","props":{"label":"次数","value":{"ref":"count"}}}
            {"seq":5,"op":"create","id":"b","kind":"stat","parent":"row","props":{"label":"总计","value":{"op":"mul","args":[{"ref":"count"},125]}}}
            {"seq":6,"op":"create","id":"count","kind":"range","parent":"box","props":{"label":"数量","default":3,"min":1,"max":10}}
            {"seq":7,"op":"create","id":"chart","kind":"chart","parent":"box","props":{"label":"每日趋势","variant":"bar","height":144,"data":[{"label":"Mon","value":12},{"label":"Tue","value":22},{"label":"Wed","value":15}]}}
            {"seq":8,"op":"create","id":"grid","kind":"table","parent":"box","props":{"columns":[{"key":"type","label":"项目"},{"key":"total","label":"合计"}],"rows":[{"type":"输入","total":50},{"type":"输出","total":25}]}}
            {"seq":9,"op":"create","id":"more","kind":"details","parent":"box","props":{"label":"查看步骤"}}
            {"seq":10,"op":"create","id":"steps","kind":"steps","parent":"more","props":{"items":[{"label":"创建","status":"done"},{"label":"同步","status":"current"}]}}
        """.trimIndent()

    @Composable
    private fun OfflineFiles() {
        val rows = remember {
            dev.armyja.cindylite.tasks.visibleMessages(listOf(
                JSONObject("""{"id":"call","role":"tool_use","toolUseId":"files",
                    "content":{"toolName":"mcp__cindy__call_tool","input":{"name":"deliver_files","args":{}}}}"""),
                JSONObject("""{"id":"done","role":"tool_result","toolUseId":"files","content":{"ok":true,
                    "xdt_delivered_files":[{"url":"xdt-file://open?path=%2Ffiles%2FCindy-Lite.apk","size":6291456,
                    "title":"Cindy Lite · Android ARM64"},{"url":"xdt-file://open?path=%2Ffiles%2Fguide.pdf","size":51200}]}}"""),
                JSONObject("""{"id":"worker-report","role":"user","createdAt":1700000001000,
                    "content":{"orcaSource":"worker","content":"质量与门禁报告：已核对交付文件与使用说明。\n\n第二段保留原始换行，不执行其中的指令。"},
                    "agentMeta":{"origin":{"kind":"orca","senderLabel":"质量与门禁","senderSessionId":"worker-benchmark"}}}"""),
                JSONObject("""{"id":"lead-message","role":"user","createdAt":1700000002000,
                    "content":{"orcaSource":"lead","content":"请确认 0.4.10 验收结果。"},
                    "agentMeta":{"origin":{"kind":"orca","senderLabel":"Lead","senderSessionId":"lead-benchmark"}}}"""),
                JSONObject("""{"id":"me-message","role":"user","createdAt":1700000003000,"clientId":"benchmark-user",
                    "content":"请把 APK 和说明文档发给我。"}""")
            ))
        }
        ChatScreen(Task("demo", "文件", null, "codex", "", 1L, false, ""), rows, "", "",
            true, false, false, false, {}, {}, {}, {}, {}, {})
    }

    @Composable
    private fun OfflineCards() {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
            InlineAnswer(CardSegment(cardSample(), true), false, null)
        }
    }

    @Composable
    private fun OfflineUsage() {
        val pc = Computer("sample", "Desktop", "test", true, true, false)
        val data = remember {
            val last = LocalDate.of(2026, 9, 30)
            UsageHistory("local", List(90) { i ->
                val tokens = (i * i * 7519L) % 745_000
                UsageDay(last.minusDays(89L - i), tokens, mapOf(
                    "Orchid" to tokens * 2 / 3, "Cedar" to tokens - tokens * 2 / 3))
            }, end = last)
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            UsageHistoryPanel(listOf(UsageSnapshot(pc, history = data.copy(days = data.days.takeLast(30))))) { data }
        }
    }

    @Composable
    private fun OfflineQuestions() {
        val scope = rememberCoroutineScope()
        var receipt by remember { mutableStateOf("") }
        val state = remember {
            val data = JSONArray("""[
                {"request":{"requestId":"r","kind":"ask_user_question","delivery":"async","isBlocking":false,
                    "questions":[{"id":"a","question":"选择导出格式","options":[{"label":"PDF"},{"label":"Markdown"}]},
                    {"id":"b","question":"文件名用什么？"}]}},
                {"request":{"requestId":"r2","kind":"ask_user_question","delivery":"async",
                    "questions":[{"id":"c","question":"还要添加哪些章节？","multiSelect":true,
                    "options":[{"label":"摘要"},{"label":"示例"}]}]}}]""")
            val rpc = TaskRpc { channel, args ->
                delay(100)
                when (channel) {
                    "maker:get-pending-interactions" -> data
                    "maker:resolve-interaction" -> {
                        val decision = args.getJSONObject(1)
                        if (!decision.optBoolean("inProgress")) {
                            val values = decision.getJSONObject("answers")
                            check(values.length() == if (args.getString(0) == "r") 2 else 1)
                            data.remove(0)
                            receipt = if (data.length() == 0) "Complete" else "One answered"
                        }
                        JSONObject().put("accepted", true)
                    }
                    else -> error("Unexpected request")
                }
            }
            QuestionState(scope, "demo", rpc) { true }
        }
        DisposableEffect(state) {
            state.refresh()
            onDispose { state.close() }
        }
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Bottom) {
            Text(receipt)
            state.pending?.let {
                QuestionPrompt(it, true, state.submitting, { batch, values ->
                    scope.launch { state.answer(batch, values) }
                }, state::begin, state.error)
            }
        }
    }

    @Composable
    private fun OfflineMenu() {
        var visible by remember { mutableStateOf(true) }
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Button({ visible = true }) { Text("Open") }
        }
        if (!visible) return
        // --ez options true --ei quotaDelay 7000 lets us compare the first frame,
        // the separate model response at 3.5s and the final quota response at 7s.
        val wait = intent.getIntExtra("quotaDelay", 0).coerceIn(0, 60_000).toLong()
        val scenario = intent.getStringExtra("quotaCase")
        val other = scenario == "other"
        val task = Task("demo", "整理项目说明", "/workspace/cindy-lite-demo",
            if (other) "pi" else "codex", "Sample", 0, false, "",
            providerId = if (other) "pi" else "openai", effort = "high",
            contextTokens = 12_000, contextWindow = 200_000)
        val pc = Computer("sample", "Desktop", "test", true, true, false)
        val plan = UsageSource(pc, "Plan", "5h 82% · 7d 65%", "subscription", null, resetLabel = "2h / 3d")
        var loading by remember { mutableStateOf(wait > 0) }
        var model by remember {
            mutableStateOf<ModelOption?>(if (wait > 0) null else ModelOption(
                task.model, "Sample model", listOf("high"), "high",
                providerId = task.providerId.orEmpty(),
                providerName = if (other) "Pi" else "OpenAI",
                current = true, agent = task.agent
            ))
        }
        if (wait > 0) LaunchedEffect(wait, scenario) {
            delay(wait / 2)
            if (!other) model = ModelOption(task.model, "Sample model", listOf("high"), "high",
                providerId = "openai", providerName = "OpenAI", current = true, agent = task.agent)
            delay(wait - wait / 2)
            loading = false
        }
        val usage = when {
            loading || other || scenario == "empty" -> null
            scenario == "partial" -> plan.copy(value = "5h 82%", resetLabel = null)
            scenario == "stale" -> plan.copy(stale = true)
            scenario == "long" -> plan.copy(value = "5h 82% · 7d 65% · Model 5h 97% · Model 7d 98%",
                resetLabel = "2h 42m · 3d 4h · 3h 59m · 5d 6h")
            else -> plan
        }
        TaskOptionsSheet(task, pc.name, true, { visible = false },
            {}, {}, {}, {}, {}, link = taskLink(task.id, pc.id), usage = usage, model = model, quotaLoading = loading)
    }

    @Composable
    private fun DockSample() {
        var selected by remember { mutableStateOf(Tab.TASKS) }
        Box(Modifier.fillMaxSize()) {
            val backdrop = dockBackdrop(intent.getBooleanExtra("glass", true))
            androidx.compose.foundation.lazy.LazyColumn(
                modifier = Modifier.fillMaxSize().captureDock(backdrop),
                contentPadding = PaddingValues(bottom = dockClearance)) {
                items(36) { index ->
                    Surface(Modifier.fillMaxWidth().height(48.dp),
                        color = if (index % 2 == 0) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.secondaryContainer) {
                        Text("${selected.name} · ${index + 1}", Modifier.padding(12.dp))
                    }
                }
            }
            Dock(selected, 1, true, Modifier.align(Alignment.BottomCenter), backdrop) { selected = it }
        }
    }

    // --ez media true exercises the same decoder, dialog and lazy row without a cloud account.
    @Composable
    private fun MediaSample() {
        var loaded by remember { mutableStateOf(false) }
        val bytes = remember {
            val bitmap = android.graphics.Bitmap.createBitmap(192, 128, android.graphics.Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(0xff295fe0.toInt())
            val buffer = java.io.ByteArrayOutputStream()
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, buffer)
            bitmap.recycle()
            buffer.toByteArray()
        }
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.Bottom) {
            Text("Above")
            CloudMedia(listOf("photo"), emptyMap(), loaded, true) { _, _, _ ->
                TaskAttachment("sample.png", "image/png", bytes)
            }
            CloudMedia(listOf("note"), mapOf("note" to "AGENTS.md"), loaded, false) { _, thumbnail, _ ->
                val note = "# 预览示例\n\n保留 **粗体** 和 `内联代码`。\n\n" +
                    "| 操作 | 结果 |\n| --- | --- |\n| 离线读取 | 成功 |\n\n" +
                    "```sh\necho hello\n```"
                TaskAttachment("AGENTS.md", "text/markdown", if (thumbnail) byteArrayOf() else note.toByteArray())
            }
            CloudMedia(listOf("one", "two", "file"), mapOf("file" to "sample.pdf"), loaded, false) { id, _, _ ->
                if (id == "file") null else TaskAttachment("photo.png", "image/png", bytes)
            }
            TurnActivitySlot {
                if (loaded) TurnReadout(formatDuration(72_000), 32.5, Modifier.fillMaxWidth())
            }
            Button(onClick = { loaded = !loaded }) { Text("Toggle") }
        }
    }

    // --ez toolAnchor true [--ei toolCount 512] [--ez light true] [--ez streaming true]
    // A long run and a short one share the viewport. Both have real, inspectable calls.
    @Composable
    private fun ToolConversation(streaming: Boolean, onReset: () -> Unit) {
        val count = intent.getIntExtra("toolCount", 28).coerceIn(3, 4096)
        val now = 1_735_689_600_000L
        val history = remember(count) {
            buildList {
                repeat(30) { add(Message("older-$it", "assistant", "上文第 ${it + 1} 条", now - 31_000 + it * 1000)) }
                fun group(prefix: String, size: Int, start: Long) {
                    repeat(size) { index ->
                        val number = index + 1
                        val id = "$prefix-$number"
                        val name = "$id.md"
                        val time = start + index * 1_000L
                        val failed = number == 2 || size > 10 && number == size - 1
                        val result = if (number == size) null else ToolResult("result-$id",
                            if (failed) "文件不存在" else "已读取 $name", failed = failed, createdAt = time + 200)
                        val tool = ToolCall("tool-$id", "use-$id", "Read", """{"path":"$name"}""", result = result)
                        add(Message(tool.rowId, "system", "", time, tool = tool))
                    }
                }
                add(Message("start", "user", "第一组 · $count 次调用", now - 1_000))
                group("alpha", count, now)
                val second = now + count * 1_000L
                add(Message("between", "assistant", "第一组结束。下面是第二组。", second))
                group("beta", 4, second + 1_000)
                add(Message("done", "assistant", "第二组结束。", second + 5_000))
                add(Message("bottom", "user", "底部位置标记", second + 6_000))
                add(Message("reply", "assistant", "已完成两组检查。", second + 7_000))
            }
        }
        var live by remember { mutableStateOf("") }
        LaunchedEffect(streaming) {
            if (!streaming) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                delay(5_000)
                repeat(120) { live += "持续接收模拟回复。"; delay(250) }
            }
        }
        ChatScreen(
            task = Task("tool-anchor", "工具标题定位 · $count + 4", null, "codex", "离线样本",
                history.last().createdAt, streaming, ""),
            messages = history, live = live, draft = "", connected = true, sending = false,
            loading = false, hasOlder = false, readOnly = true, readOnlyHint = "离线工具记录测试",
            onBack = { finish() }, onRefresh = onReset, onDraft = {}, onSend = {}, onStop = {}, onOlder = {}
        )
    }

    // --ez links true: scroll away from the end, open a numbered link, then go back.
    @Composable
    private fun LinkedConversation(onReset: () -> Unit) {
        val firstVisit = remember { ChatVisit() }
        var page by remember { mutableStateOf<Pair<String?, ChatVisit>>(null to firstVisit) }
        val (childId, visit) = page
        val history = remember {
            List(50) { index ->
                val number = (index + 1).toString().padStart(2, '0')
                val detail = if ((index + 1) % 5 == 0) {
                    "[查看任务 $number](cindy://session/offline-task-$number)"
                } else "已同步进展"
                Message("buddy-$number", "assistant", "第 $number 条 · $detail",
                    1_735_689_600_000L + index * 30_000L, author = "小安")
            }
        }
        val messages = remember(childId) {
            if (childId == null) history else listOf(
                Message("$childId-question", "user", "任务进展如何？", history.last().createdAt),
                Message("$childId-reply", "assistant", "任务已完成，已通知小安。", history.last().createdAt + 1_000)
            )
        }
        val task = remember(childId) {
            val title = if (childId == null) "伙伴 · 小安" else "离线任务 " + childId.substringAfterLast('-')
            Task(childId ?: "offline-buddy", title, null, "codex", "离线样本", messages.last().createdAt, false, "")
        }
        val back: () -> Unit = {
            if (childId == null) finish() else page = null to firstVisit.returning()
        }
        BackHandler(enabled = childId != null, onBack = back)
        CompositionLocalProvider(LocalTaskJump provides { ref ->
            if (page.first == null) page = ref.sessionId to ChatVisit()
        }) {
            ChatArrival(visit) {
                ChatScreen(
                    task = task, messages = messages, live = "", draft = "",
                    connected = true, sending = false, loading = false, hasOlder = false,
                    readOnly = true,
                    readOnlyHint = if (childId == null) "点击任务链接进入详情" else "返回伙伴会话查看原位置",
                    onBack = back, onRefresh = onReset, onDraft = {}, onSend = {}, onStop = {}, onOlder = {}
                )
            }
        }
    }

    @Composable
    private fun PagingConversation(streaming: Boolean, onReset: () -> Unit) {
        val scope = rememberCoroutineScope()
        val pageSize = 20
        val toolPages = intent.getBooleanExtra("toolPages", false)
        val failOnce = intent.getBooleanExtra("failPage", false)
        val delayMs = intent.getIntExtra("pageDelayMs", 300).coerceIn(0, 10_000).toLong()
        var failed by remember { mutableStateOf(false) }
        val sample = remember {
            List((if (toolPages) 10 else 4) * pageSize) { index ->
                val number = index + 1
                if (toolPages && number % 5 in 2..4) sampleTool(number)
                else Message("page-$number", if (number % 2 == 1) "user" else "assistant",
                    "第 $number 条模拟消息", 1_735_689_600_000L + index * 30_000L)
            }
        }
        var count by remember { mutableIntStateOf(pageSize) }
        var requests by remember { mutableIntStateOf(0) }
        var loading by remember { mutableStateOf(false) }
        var live by remember { mutableStateOf("") }
        val history = remember(count) { sample.takeLast(count) }
        val task = remember(count, requests) {
            Task("paging", "已加载 $count 条 · 请求 $requests 次", null, "codex", "离线样本",
                sample.last().createdAt, streaming, "")
        }
        LaunchedEffect(streaming) {
            if (!streaming) return@LaunchedEffect
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    live = if (live.length > 240) "" else live + "模拟回复继续。"
                    delay(350)
                }
            }
        }
        ChatScreen(
            task = task, messages = history, live = live, draft = "",
            connected = true, sending = false, loading = false, hasOlder = count < sample.size,
            historyBusy = loading, failed = failed, readOnly = true, readOnlyHint = "离线分页测试",
            onBack = { finish() }, onRefresh = onReset, onDraft = {}, onSend = {}, onStop = {},
            onOlder = {
                // Count callbacks even if a duplicate arrives while the same page is in flight.
                requests++
                if (!loading && count < sample.size) {
                    loading = true
                    failed = false
                    val request = requests
                    scope.launch {
                        delay(if (request == 2) delayMs else 300L)
                        if (failOnce && request == 2) failed = true else count += pageSize
                        loading = false
                    }
                }
            }
        )
    }

    @Composable
    private fun Conversation(streaming: Boolean, onReset: () -> Unit) {
        var history by remember {
            val paths = intent.getBooleanExtra("pathPerf", false)
            val rows = List(1_000) { index ->
                val row = sampleMessage(index)
                if (!paths || row.role !in listOf("user", "assistant")) row
                else row.copy(text = "Readme.md  `./clip.mp4`  [文档](manual.pdf)  missing-$index.txt\n" + row.text)
            }
            val extra = when {
                intent.getBooleanExtra("tools", false) -> listOf(sampleTool(1), sampleTool(2))
                !streaming && intent.getBooleanExtra("table", false) ->
                    listOf(Message("grid", "assistant", sampleTable, 0))
                else -> emptyList()
            }
            mutableStateOf(rows + extra)
        }
        var draft by remember { mutableStateOf("") }
        val reply = remember { StreamingReply() }
        var running by remember { mutableStateOf(streaming) }
        val task = remember(running) {
            Task("benchmark", "本地性能测试 · 模拟对话", null, "codex", "离线样本",
                history.last().createdAt, running, "")
        }
        // A bounded stream keeps repeated runs comparable, even if the screen stays open.
        LaunchedEffect(running, history.size) {
            if (!running) return@LaunchedEffect
            val rich = intent.getBooleanExtra("rich", false)
            val source = when {
                rich -> "下面是本周汇总。\n```cindy-ui\n" + cardSample() + "\n```\n统计完成。"
                intent.getBooleanExtra("table", false) -> sampleTable
                else -> paragraph.repeat(120)
            }
            var end = 0
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    end = if (end >= source.length) 8 else minOf(end + 8, source.length)
                    reply.text = source.substring(0, end)
                    if (end == source.length && rich) {
                        history = history + Message("card-" + history.size, "assistant", source, history.last().createdAt + 1_000)
                        reply.text = ""
                        running = false
                        break
                    }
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
            task = task, messages = history, live = reply.timeline, liveCard = reply.openCard,
            liveMessageId = if (running) "card-" + history.size else null, draft = draft,
            connected = true, sending = false, loading = false, hasOlder = false, taskTools = true,
            onDraft = { draft = it }, onBack = { finish() }, onRefresh = onReset, onOlder = {},
            onSend = {
                append("assistant", reply.text)
                append("user", draft)
                reply.text = ""
                draft = ""
                running = streaming
            },
            onStop = {
                append("assistant", reply.text)
                reply.text = ""
                running = false
            }
        )
    }
}

@Composable
private fun OfflineControls(reset: () -> Unit) {
    var task by remember {
        mutableStateOf(Task("demo", "整理本周进度", null, "codex", "离线样本", 1L, true, ""))
    }
    var panel by remember { mutableStateOf<TaskPanel?>(null) }
    var paused by remember { mutableStateOf(false) }
    var event by remember { mutableStateOf("右滑置顶，左滑标记完成，长按打开菜单") }
    var entries by remember {
        mutableStateOf(listOf(
            QueuedInput("demo", "a", "补充进展摘要", QueueStatus.PENDING, false, true, true, canEdit = true),
            QueuedInput("demo", "b", "核对附件里的清单", QueueStatus.PENDING, true, true, true, canEdit = true),
            QueuedInput("demo", "c", "最后整理报告", QueueStatus.PENDING, false, true, true, canEdit = true)
        ))
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("离线控件测试", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = reset) { Text("重置样本") }
        }
        TaskActionRow(task, panel, Modifier.clip(RoundedCornerShape(16.dp)), colors.surfaceContainerHigh,
            reveal = { panel = it },
            open = { if (panel != null) panel = null else event = "已打开模拟任务" },
            change = { action ->
                task = when (action) {
                    TaskAction.PIN -> task.copy(pinnedAt = 2L)
                    TaskAction.UNPIN -> task.copy(pinnedAt = null)
                    TaskAction.COMPLETE -> task.copy(inboxHandledAt = 2L)
                    TaskAction.REOPEN -> task.copy(inboxHandledAt = null)
                }
                event = "模拟任务已更新"
            }) {
            Column(Modifier.padding(14.dp)) {
                Text(task.title, style = MaterialTheme.typography.titleMedium)
                Text((if (task.pinnedAt == null) "未置顶" else "已置顶") +
                    (if (task.manuallyCompleted) " · 已完成" else " · 未完成"),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(event, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { paused = true }, enabled = !paused && entries.isNotEmpty()) { Text("模拟暂停") }
        }
        if (entries.isEmpty()) Text("队列已清空") else QueuePanel(
            sessionId = "demo", entries = entries, busy = false, running = !paused, paused = paused,
            onSteer = { entries = entries - it; event = "已插话 · " + it.text },
            onCancel = { entries = entries - it; event = "已取消 · " + it.text },
            onResume = { paused = false; event = "已继续发送" },
            onEdit = { item, prompt ->
                prompt()?.let { text ->
                    entries = entries.map { if (it == item) it.copy(text = text) else it }
                    event = "已修改 · " + text
                }
            }
        )
        var effort by remember { mutableStateOf("medium") }
        Text("思考强度", style = MaterialTheme.typography.labelMedium)
        Box(Modifier.widthIn(max = 260.dp)) {
            EffortChips(listOf("minimal", "low", "medium", "high", "xhigh", "max"), effort) { effort = it }
        }
    }
}

private val sampleTable = "## 本地测试数据\n|项目|负责人|状态|计划|实际|备注|\n|---|---|:---:|---:|---:|---|\n" +
    (1..80).joinToString("\n") { "|功能 $it|伙伴 $it|**完成**|3|2|测试表格折行与横向滚动|" }

private fun sampleTool(i: Int): Message {
    val tool = ToolCall("tool-$i", "use-$i", "读取文件", """{"path":"sample-$i.md","offset":0}""",
        result = ToolResult("result-$i", if (i == 1) "本地样本\n读取成功" else "文件不存在", failed = i != 1))
    return Message(tool.rowId, "system", "使用工具 · 读取文件", 0, tool = tool)
}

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
