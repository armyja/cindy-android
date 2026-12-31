package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private enum class TeamPage { MEMBERS, ADD, DISPATCH }

@Composable
internal fun TeamMenu(rpc: TaskRpc, task: Task, onChanged: () -> Unit) {
    key(rpc, task.id, task.agent, task.providerId, task.model) {
        TeamEntry(remember { TeamApi(rpc) }, task, onChanged)
    }
}

@Composable
private fun TeamEntry(api: TeamApi, task: Task, onChanged: () -> Unit) {
    val scope = rememberCoroutineScope()
    val changed by rememberUpdatedState(onChanged)
    val colors = MaterialTheme.colorScheme
    var team by remember { mutableStateOf<TeamState?>(null) }
    var page by remember { mutableStateOf<TeamPage?>(null) }
    var target by remember { mutableStateOf<TeamWorker?>(null) }
    var loading by remember { mutableStateOf(true) }
    var writing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var role by remember { mutableStateOf(roleName("developer")) }
    var draft by remember { mutableStateOf("") }
    val busy = loading || writing

    suspend fun load() {
        try {
            val loaded = api.load(task)
            currentCoroutineContext().ensureActive()
            team = loaded
            error = null
            if (loaded == null) page = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = (e as? TeamIssue)?.message ?: "无法读取协同状态，请检查电脑连接"
        } finally {
            loading = false
        }
    }
    LaunchedEffect(Unit) { load() }

    fun refresh() {
        if (loading || writing) return
        loading = true
        notice = null
        scope.launch { load() }
    }
    fun navigate(next: TeamPage?, worker: TeamWorker? = null) {
        if (writing) return
        target = worker
        role = roleName("developer")
        draft = ""
        notice = null
        page = next
    }
    fun submit() {
        val before = team ?: return
        val worker = target
        val sending = page == TeamPage.DISPATCH
        val message = draft.trim()
        val name = builtInRoles.firstOrNull { roleName(it) == role.trim() } ?: role.trim()
        if (loading || writing || error != null) return
        if (sending) {
            if (message.isEmpty() || worker == null || !worker.canDispatch ||
                before.workers.none { it.id == worker.id && it.sessionId == worker.sessionId && it.canDispatch }) return
        } else if (page != TeamPage.ADD || !before.canCreate || name.length !in 1..32) return
        writing = true
        scope.launch {
            try {
                if (sending) {
                    api.dispatch(task, requireNotNull(worker), message)
                } else {
                    team = if (before.enabled) api.create(task, name, message) else api.enable(task, name, message)
                }
                currentCoroutineContext().ensureActive()
                notice = when {
                    sending -> "已派发消息"
                    before.enabled -> "已添加成员"
                    else -> "已开启协同模式"
                }
                draft = ""
                target = null
                page = TeamPage.MEMBERS
                changed()
                if (sending) {
                    loading = true
                    load()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Never replay a write on timeout. Require a fresh team read before another submission.
                error = (e as? TeamIssue)?.message ?: "未收到电脑确认，请先刷新成员列表，避免重复提交"
            } finally {
                writing = false
            }
        }
    }

    val state = team
    if (state == null && error == null) return
    val enabled = state?.enabled == true
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button) {
            navigate(if (enabled || state == null) TeamPage.MEMBERS else TeamPage.ADD)
        }.heightIn(min = 48.dp).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Groups, null, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
        Text("协同模式", Modifier.weight(1f).padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge)
        if (enabled) Text("${state?.workers?.size} 名成员", style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
    }

    val panel = page ?: return
    val overview = panel == TeamPage.MEMBERS
    val composing = panel == TeamPage.DISPATCH
    val back = { navigate(if (!overview && enabled) TeamPage.MEMBERS else null) }
    AlertDialog(
        onDismissRequest = { if (!writing) back() },
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    composing -> "派发消息"
                    overview -> "协同模式"
                    enabled -> "添加成员"
                    else -> "开启协同模式"
                }, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (overview) IconButton(onClick = ::refresh, enabled = !busy) {
                    Icon(Icons.Rounded.Refresh, "刷新成员", Modifier.size(20.dp))
                }
            }
        },
        text = {
            key(panel) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    notice?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = colors.secondary) }
                    error?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = colors.error) }
                    state?.hint?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    when {
                        state == null -> Unit
                        overview -> {
                            val running = state.workers.count { it.status == "running" }
                            Text(if (state.workers.isEmpty()) "暂无成员" else "${state.workers.size} 名成员 · $running 名运行中",
                                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            for (worker in state.workers) {
                                TeamMember(worker, !busy && error == null) { navigate(TeamPage.DISPATCH, worker) }
                            }
                        }
                        else -> {
                            if (composing) {
                                target?.let { Text("发给 " + it.displayName(), color = colors.onSurface,
                                    fontWeight = FontWeight.Medium) }
                            } else {
                                Text("成员将在当前任务的电脑上使用 ${engineName(task.agent)}，采用自动权限（电脑可能记住此偏好）。",
                                    style = MaterialTheme.typography.bodySmall)
                                val roles = (state.roles + builtInRoles).map(::roleName)
                                    .distinct().filter { it.isNotBlank() && it.length <= 32 }
                                Row(Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    for (item in roles) {
                                        FilterChip(selected = role == item, onClick = { role = item }, enabled = !busy,
                                            label = { Text(item) })
                                    }
                                }
                                OutlinedTextField(role, { role = it }, Modifier.fillMaxWidth(),
                                    label = { Text("成员角色") }, singleLine = true, enabled = !busy,
                                    isError = role.trim().length > 32,
                                    supportingText = { Text("可自定义角色，最多 32 个字符") })
                            }
                            OutlinedTextField(draft, { draft = it }, Modifier.fillMaxWidth(), enabled = !busy,
                                minLines = 3, maxLines = 6,
                                label = { Text(if (composing) "消息内容" else "初始任务（可选）") })
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = back, enabled = !writing) {
                Text(if (overview) "关闭" else if (enabled) "返回" else "取消")
            }
        },
        confirmButton = {
            when {
                error != null -> TextButton(onClick = {
                    page = TeamPage.MEMBERS
                    refresh()
                }, enabled = !busy) { Text("刷新状态") }
                overview && state?.canCreate == true -> TextButton(
                    onClick = { navigate(TeamPage.ADD) }, enabled = !busy
                ) {
                    Icon(Icons.Rounded.PersonAdd, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (enabled) "添加成员" else "开启协同")
                }
                !overview -> Button(onClick = ::submit, enabled = !busy && if (composing)
                    draft.isNotBlank() && target?.canDispatch == true
                else state?.canCreate == true && role.trim().length in 1..32) {
                    Text(when {
                        writing -> "提交中…"
                        composing -> "派发"
                        enabled -> "添加成员"
                        else -> "开启并添加"
                    })
                }
            }
        }
    )
}

@Composable
private fun TeamMember(worker: TeamWorker, enabled: Boolean, dispatch: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (label, tint) = when (worker.status) {
        "running" -> "运行中" to colors.secondary
        "done" -> "已完成" to colors.primary
        "error" -> "出错" to colors.error
        "idle" -> "空闲" to colors.onSurfaceVariant
        else -> "状态未知" to colors.onSurfaceVariant
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(7.dp).background(tint, CircleShape))
        Column(Modifier.weight(1f)) {
            Text(worker.displayName(), style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(label, worker.model?.takeIf { it.isNotBlank() } ?: engineName(worker.agent))
                .joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
        }
        if (worker.canDispatch) TextButton(onClick = dispatch, enabled = enabled) { Text("派发") }
    }
}

private fun TeamWorker.displayName() = roleName(role) + if (label.isNotBlank() && label != role) " #$label" else ""

private val builtInRoles = listOf("developer", "reviewer", "tester")

private fun roleName(value: String) = when (value) {
    "developer" -> "开发"
    "reviewer" -> "审查"
    "tester" -> "测试"
    else -> value
}

private fun engineName(value: String) = when (value) {
    "claude-code", "cc" -> "Claude Code"
    "pi" -> "Pi"
    "codex" -> "Codex"
    else -> value
}
