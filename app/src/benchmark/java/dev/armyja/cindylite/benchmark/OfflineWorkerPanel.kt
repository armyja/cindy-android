package dev.armyja.cindylite.benchmark

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskRpc
import dev.armyja.cindylite.tasks.TeamApi
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.readTeamModelsForDevice
import dev.armyja.cindylite.ui.LiteModalBottomSheet
import dev.armyja.cindylite.ui.TeamPanelContent
import dev.armyja.cindylite.ui.workerDisplayName
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * --ez workers true --ez panel true. Exercises the real collaboration bottom panel against a
 * purely in-memory TeamApi fake. No device link, account, session or network is used.
 * Create a worker, open a worker's inline ... actions, and navigate back layer by layer.
 */
@Composable
internal fun OfflineWorkerPanel() {
    var run by remember { mutableIntStateOf(0) }
    key(run) { OfflineWorkerPanelContent(onReset = { run++ }) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OfflineWorkerPanelContent(onReset: () -> Unit) {
    val delayMs = LocalActivity.current?.intent?.getIntExtra("panelDelay", 0)?.coerceIn(0, 15_000) ?: 0
    val fixture = remember(delayMs) { WorkerPanelFixture(delayMs) }
    val api = remember(fixture) {
        TeamApi(fixture.rpc, "offline-host") { id -> readTeamModelsForDevice(fixture.rpc, id) }
    }
    val task = remember { fixture.task }
    var open by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var opened by remember { mutableStateOf<WorkerMember?>(null) }
    var lastAction by remember { mutableStateOf("尚未操作") }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    BackHandler(enabled = opened != null && !open) {
        opened = null
        open = true
    }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("协同面板离线样例", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onReset) { Text("重置") }
        }
        Text("全部数据与请求均为内存假 RPC，不连接真实设备或账号。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        Text("状态：$lastAction", style = MaterialTheme.typography.bodyMedium)
        Text("假 RPC 请求 ${fixture.requests} · 写请求 ${fixture.writes}",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        Button(onClick = {
            opened = null
            open = true
        }) { Text("打开协同面板") }
        opened?.let { worker ->
            Spacer(Modifier.height(10.dp))
            Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        opened = null
                        open = true
                    }) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, "返回协同面板", Modifier.size(20.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(workerDisplayName(worker), style = MaterialTheme.typography.titleSmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("已从协同面板打开成员会话（离线假数据）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }

    if (open) {
        LiteModalBottomSheet(
            onDismissRequest = { if (!busy) open = false },
            sheetState = sheetState
        ) {
            TeamPanelContent(
                api = api,
                task = task,
                fallbackWorkers = remember { fixture.fallbackWorkers() },
                localDeviceName = "离线电脑",
                connected = true,
                associated = { fixture.associated },
                onOpenWorker = { worker ->
                    open = false
                    busy = false
                    opened = worker
                    lastAction = "打开成员会话：${workerDisplayName(worker)}"
                },
                onChanged = {
                    lastAction = "协同成员已更新（假 RPC 写 ${fixture.writes}）"
                },
                onEnded = {
                    open = false
                    busy = false
                    lastAction = "协同已结束（离线假数据）"
                },
                onWritingChange = { busy = it }
            )
        }
    }
}

private class WorkerPanelFixture(private val initialDelayMs: Int) {
    private val lock = Any()
    val requests get() = counter("requests")
    val writes get() = counter("writes")
    @Volatile var associated = true
    private val counts = mutableMapOf<String, Int>()
    private fun counter(key: String): Int = synchronized(lock) { counts[key] ?: 0 }
    private fun bump(key: String) = synchronized(lock) { counts[key] = (counts[key] ?: 0) + 1 }

    private fun id(n: Int) = UUID(0L, 2000L + n).toString()
    private val leadId = id(1)
    private val hostId = "offline-host"
    private val nextId = intArrayOf(4)

    val task = Task(
        id = leadId,
        title = "离线协同面板",
        workingDir = "/project",
        agent = "codex",
        model = "codex/gpt-5.5",
        updatedAt = 1_700_000_000_000L,
        running = false,
        preview = "",
        providerId = "provider",
        orcaRole = "lead"
    )

    private val leadRow: JSONObject = JSONObject()
        .put("id", leadId).put("title", "离线协同面板")
        .put("agentKind", "codex").put("workingDir", "/project").put("workspaceKind", "project")
        .put("model", "codex/gpt-5.5").put("providerId", "provider")
        .put("status", "active").put("source", "offline")
        .put("userSendAt", 1_700_000_000_000L)
        .put("orcaRole", "lead")

    @Volatile private var teamEnabled = true
    @Volatile private var hardLimit = 8
    @Volatile private var softLimit = 4
    private val roles = JSONObject()
        .put("roles", JSONArray()
            .put(JSONObject().put("role", "reviewer").put("task", "看一下 Lead 的工作并给出建议。"))
            .put(JSONObject().put("role", "developer"))
            .put(JSONObject().put("role", "tester").put("task", "测试 Lead 目前的成果并报告问题。"))
            .put(JSONObject().put("role", "校对")))

    private fun session(id: String, agent: String, model: String, provider: String, title: String) = JSONObject()
        .put("id", id).put("orcaLeadSessionId", leadId).put("title", title)
        .put("agentKind", agent).put("model", model).put("providerId", provider)

    private fun modelIdentity(agent: String, model: String, provider: String) = JSONObject()
        .put("agentKind", agent).put("model", model).put("providerId", provider)

    private fun member(
        workerId: String, sessionId: String, role: String, label: String, status: String,
        agent: String = "codex", model: String = "codex/gpt-5.5", provider: String = "provider",
        execution: JSONObject? = null
    ): JSONObject = JSONObject()
        .put("id", workerId).put("leadSessionId", leadId).put("sessionId", sessionId)
        .put("role", role).put("label", label).put("status", status)
        .put("session", session(sessionId, agent, model, provider, "Worker · $role"))
        .put("modelIdentity", modelIdentity(agent, model, provider))
        .apply { if (execution != null) put("executionDevice", execution) }

    private val members = mutableListOf(
        member(id(11), id(12), "developer", "developer", "running"),
        member(id(13), id(14), "reviewer", "reviewer", "idle",
            execution = JSONObject().put("deviceId", "other-pc").put("deviceName", "离线远端")
                .put("remoteSessionId", "remote-session-1").put("reachable", false))
    )

    fun fallbackWorkers(): List<WorkerMember> = synchronized(lock) {
        members.map { row ->
            val role = row.optString("role")
            val label = row.optString("label")
            val device = row.optJSONObject("executionDevice")
            WorkerMember(
                id = row.optString("id"), sessionId = row.optString("sessionId"),
                role = role, label = label, status = row.optString("status"),
                agent = row.optJSONObject("modelIdentity")?.optString("agentKind").orEmpty(),
                model = row.optJSONObject("modelIdentity")?.optString("model"),
                title = null,
                deviceId = device?.optString("deviceId"),
                remoteSessionId = device?.optString("remoteSessionId"),
                deviceName = device?.optString("deviceName"),
                target = if (device == null) dev.armyja.cindylite.tasks.WorkerTarget.Local(row.optString("sessionId"))
                else dev.armyja.cindylite.tasks.WorkerTarget.Remote(
                    device.optString("deviceId"), device.optString("remoteSessionId"))
            )
        }
    }

    private fun capabilities() = JSONObject()
        .put("supportsOrcaWorkerPermissionMode", true)
        .put("supportsOrcaWorkerAgentDevice", true)
        .put("supportsOrcaWorkerUpdate", true)
        .put("supportsOrcaWorkerManage", true)
        .put("supportsOrcaWorkerEnd", true)

    private fun providerCatalog() = JSONObject().put("providers", JSONArray().put(
        JSONObject().put("id", "provider").put("name", "离线服务商").put("connected", true)
            .put("agents", JSONArray().put("codex").put("pi"))
            .put("routing", JSONObject().put("codex", JSONObject()).put("pi", JSONObject()))
            .put("models", JSONObject()
                .put("codex", JSONArray().put(JSONObject().put("id", "gpt-5.5")
                    .put("mode", "chat").put("displayName", "Codex 离线模型")
                    .put("efforts", JSONArray().put("low").put("high"))))
                .put("pi", JSONArray().put(JSONObject().put("id", "fast")
                    .put("mode", "chat").put("displayName", "Pi 离线模型"))))
    ))

    val rpc = TaskRpc { channel, args ->
        bump("requests")
        if (initialDelayMs > 0 && requests == 1) kotlinx.coroutines.delay(initialDelayMs.toLong())
        when (channel) {
            "local-db:sessions:get" -> {
                if (args.getString(0) != leadId) throw LinkError("WORKER_NOT_FOUND")
                JSONObject(leadRow.toString())
            }
            "maker:get-capabilities" -> capabilities()
            "maker:plugins:get-state" -> JSONObject().put("effectiveEnabled", teamEnabled)
            "maker:worker-roles:get" -> JSONObject(roles.toString())
            "maker:worker-roles:apply" -> {
                bump("writes")
                val mutation = args.getJSONObject(0)
                val list = roles.getJSONArray("roles")
                val name = mutation.getString("role")
                val index = (0 until list.length()).firstOrNull {
                    list.getJSONObject(it).optString("role") == name
                }
                if (mutation.optString("kind") == "forget") {
                    if (index != null) list.remove(index)
                } else if (index == null) {
                    val entry = JSONObject().put("role", name)
                    if (mutation.has("task")) entry.put("task", mutation.opt("task"))
                    list.put(entry)
                } else {
                    val entry = list.getJSONObject(index)
                    if (mutation.has("task")) entry.put("task", mutation.opt("task")) else entry.remove("task")
                }
                JSONObject().put("ok", true)
            }
            "maker:orca:remote-worker:caps" -> JSONObject()
                .put("version", 1).put("workerBridge", true).put("companionWorker", true)
            "maker:remote-resources:list" -> JSONObject().put("collectionId", "teammates")
                .put("items", JSONArray().put(JSONObject()
                    .put("ref", JSONObject().put("collectionId", "teammates").put("kind", "bot")
                        .put("id", "offline-buddy"))
                    .put("display", JSONObject().put("title", JSONObject().put("fallback", "离线伙伴")))))
            "maker:orca:execution-devices" -> JSONObject().put("devices", JSONArray()
                .put(JSONObject().put("deviceId", "other-pc").put("name", "离线远端")
                    .put("platform", "darwin").put("supported", true).put("supportsAgentDevice", true))
                .put(JSONObject().put("deviceId", "old-pc").put("name", "旧电脑")
                    .put("platform", "win32").put("supported", false)))
            "maker:list-available-agents" -> JSONArray().put("codex").put("pi")
            "maker:list-plugin-engines" -> JSONArray()
            "maker:provider:list" -> providerCatalog()
            "maker:model-favorites:get" -> JSONArray()
            "maker:collaboration-settings:get" -> JSONObject()
                .put("workerHardLimit", hardLimit).put("workerSoftLimit", softLimit)
                .put("workerIdleReleaseMinutes", 30)
            "local-db:orca-workflows:list-workers-by-lead" -> {
                if (args.getString(0) != leadId) throw LinkError("WORKER_NOT_FOUND")
                JSONArray(synchronized(lock) { members.map { JSONObject(it.toString()) } })
            }
            "maker:worker:create", "maker:session:enable-orca" -> {
                bump("writes")
                val enable = channel == "maker:session:enable-orca"
                val body = args.getJSONObject(if (enable) 1 else 0)
                synchronized(lock) {
                    if (!teamEnabled) throw LinkError("PRECONDITION_FAILED")
                    if (members.size >= hardLimit) throw LinkError("WORKER_LIMIT_HARD_EXCEEDED")
                    val n = nextId[0]++
                    val role = body.optString("role", "developer")
                    val label = body.optString("label", "worker-$n")
                    val agent = body.optString(if (enable) "workerAgent" else "agent", "codex")
                    val model = body.optString("model", "codex/gpt-5.5")
                    val provider = body.optString("providerId", "provider")
                    val execution = body.optString("executionDeviceId").takeIf { it.isNotBlank() }?.let { device ->
                        JSONObject().put("deviceId", device).put("deviceName", "离线远端")
                            .put("remoteSessionId", "remote-$n").put("reachable", true)
                    }
                    val row = member("worker-$n", "worker-session-$n", role, label, "idle",
                        agent, model, provider, execution)
                    body.optString("botId").takeIf { it.isNotBlank() }?.let { botId ->
                        row.put("bot", JSONObject().put("id", botId).put("name", "离线伙伴"))
                    }
                    members += row
                    leadRow.put("orcaRole", "lead")
                    teamEnabled = true
                    JSONObject().put("ok", true).put("workerId", "worker-$n")
                        .put("workerSessionId", "worker-session-$n")
                        .put("workerPermissionMode", "auto").put("dispatched", true)
                        .apply { if (enable) put("teamId", "offline-team") }
                }
            }
            "maker:worker:dispatch-ui-assignment" -> {
                bump("writes")
                val lead = args.getString(0)
                val workerSession = args.getString(1)
                val message = args.getString(2).trim()
                if (lead != leadId || message.isEmpty()) throw LinkError("INVALID_PARAMS")
                synchronized(lock) {
                    val row = members.singleOrNull { it.optString("sessionId") == workerSession }
                        ?: throw LinkError("WORKER_NOT_FOUND")
                    row.put("status", "running")
                    JSONObject().put("ok", true).put("workerId", row.optString("id"))
                        .put("workerSessionId", workerSession)
                }
            }
            "maker:worker:update" -> {
                bump("writes")
                val input = args.getJSONObject(0)
                val workerId = input.optString("workerId")
                synchronized(lock) {
                    val row = members.singleOrNull { it.optString("id") == workerId }
                        ?: throw LinkError("WORKER_NOT_FOUND")
                    input.optString("role").takeIf { it.isNotBlank() }?.let { row.put("role", it) }
                    input.optString("label").takeIf { it.isNotBlank() }?.let { row.put("label", it) }
                    JSONObject(row.toString()).put("ok", true)
                }
            }
            "maker:worker:idle" -> {
                bump("writes")
                val input = args.getJSONObject(0)
                val workerId = input.optString("workerId")
                synchronized(lock) {
                    val row = members.singleOrNull { it.optString("id") == workerId }
                        ?: throw LinkError("WORKER_NOT_FOUND")
                    row.put("status", "idle")
                    JSONObject(row.toString()).put("ok", true)
                }
            }
            "maker:worker:archive" -> {
                bump("writes")
                val input = args.getJSONObject(0)
                val workerId = input.optString("workerId")
                synchronized(lock) {
                    val row = members.singleOrNull { it.optString("id") == workerId }
                        ?: throw LinkError("WORKER_NOT_FOUND")
                    members.remove(row)
                    JSONObject().put("ok", true)
                }
            }
            "maker:session:disable-orca" -> {
                bump("writes")
                synchronized(lock) {
                    members.clear()
                    leadRow.remove("orcaRole")
                    teamEnabled = false
                    JSONObject().put("ok", true)
                }
            }
            else -> throw LinkError("UNSUPPORTED_CAPABILITY", "offline panel fake RPC: $channel")
        }
    }
}
