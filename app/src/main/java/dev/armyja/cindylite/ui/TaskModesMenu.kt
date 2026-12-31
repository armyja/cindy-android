package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.TaskModes
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun TaskModesMenu(service: TaskModes, task: Task, onChanged: () -> Unit, dismiss: () -> Unit) {
    key(service, task.id, task.agent, task.providerId, task.model) {
        ModeOptions(service, task, onChanged, dismiss)
    }
}

@Composable
private fun ModeOptions(service: TaskModes, task: Task, onChanged: () -> Unit, dismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var options by remember { mutableStateOf(TaskModes.Options()) }
    var showGoal by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { options = service.load(task) }
    if (options.plan == null && !options.supportsGoal) return

    fun update(close: Boolean, action: suspend () -> Unit) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                action()
                onChanged()
                if (close) dismiss()
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                error = (e as? TaskModes.Failure)?.message ?: "未能确认操作结果，请重新打开面板查看"
            } finally {
                busy = false
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    Text("模式", Modifier.padding(start = 20.dp, top = 8.dp, bottom = 2.dp),
        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    options.plan?.let { enabled ->
        ModeRow(Icons.Rounded.Checklist, "计划模式", !busy, {
            update(close = true) {
                service.setPlan(task, !enabled)
                options = options.copy(plan = !enabled)
            }
        }) {
            if (enabled) Icon(Icons.Rounded.Check, "已开启", Modifier.size(19.dp), tint = colors.primary)
        }
    }
    if (options.supportsGoal) {
        ModeRow(Icons.Rounded.TrackChanges, "目标模式", !busy, {
            error = null
            showGoal = true
        }) {
            options.goal?.let {
                Text(it.label(), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp),
                tint = colors.onSurfaceVariant)
        }
    }
    if (showGoal) {
        GoalPanel(options.goal, busy, error, back = {
            showGoal = false
            error = null
        }, start = { objective, limits ->
            update(close = true) { service.start(task, objective, limits) }
        }, change = { goal, action ->
            update(close = false) {
                val saved = service.change(task, goal, action)
                options = options.copy(goal = saved)
                if (saved == null) showGoal = false
            }
        })
    } else if (busy) {
        Text("正在切换计划模式…", Modifier.padding(horizontal = 20.dp),
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    } else error?.let {
        Text(it, Modifier.padding(horizontal = 20.dp), color = colors.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ModeRow(icon: ImageVector, title: String, enabled: Boolean, open: () -> Unit,
                    trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = open)
        .heightIn(min = 48.dp).padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(21.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(title, Modifier.weight(1f).padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge)
        trailing()
    }
}

private fun TaskModes.Goal.label() = when (status) {
    "active" -> "进行中"
    "paused" -> "已暂停"
    "blocked" -> "待处理"
    "complete" -> "已完成"
    "budgetLimited" -> "已达上限"
    else -> when (reason) {
        "model service at capacity" -> "模型服务繁忙"
        "network unavailable" -> "等待网络恢复"
        else -> "用量受限"
    }
}

@Composable
private fun GoalPanel(
    goal: TaskModes.Goal?, busy: Boolean, error: String?, back: () -> Unit,
    start: (String, TaskModes.Limits?) -> Unit, change: (TaskModes.Goal, TaskModes.Action) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var objective by rememberSaveable { mutableStateOf("") }
    var advanced by rememberSaveable { mutableStateOf(false) }
    var limits by remember { mutableStateOf<TaskModes.Limits?>(null) }
    var confirmClear by remember(goal) { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { if (!busy) back() },
        title = { Text("目标模式") },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (goal == null) {
                    OutlinedTextField(objective, { objective = it }, Modifier.fillMaxWidth(), enabled = !busy,
                        minLines = 2, maxLines = 5, label = { Text("目标") },
                        placeholder = { Text("想让电脑完成什么？") })
                    Text("开始后，电脑会自动继续执行，直到完成、暂停或达到限制。",
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { advanced = !advanced }
                        .heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("高级设置", Modifier.weight(1f))
                        Icon(if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            if (advanced) "收起" else "展开")
                    }
                    if (advanced) {
                        val selected = limits ?: TaskModes.Limits()
                        Text(if (limits == null) "未改动时使用电脑的默认限制。" else "本次将使用以下限制。",
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        LimitPicker("最大轮数", selected.maxTurns, listOf(10, 20, 50, 100), busy) {
                            limits = selected.copy(maxTurns = it)
                        }
                        LimitPicker("Token 预算", selected.budgetTokens,
                            listOf(500_000, 1_000_000, 2_000_000, 5_000_000), busy) {
                            limits = selected.copy(budgetTokens = it)
                        }
                        LimitPicker("无进展上限", selected.noProgressLimit, listOf(2, 3, 5), busy) {
                            limits = selected.copy(noProgressLimit = it)
                        }
                    }
                } else {
                    Text(goal.label(), color = colors.primary, style = MaterialTheme.typography.labelLarge)
                    Text(goal.objective, style = MaterialTheme.typography.bodyLarge)
                    val turns = goal.turns.toString() + (goal.maxTurns?.let { " / $it" } ?: "")
                    val tokens = goal.tokens.toString() + (goal.budget?.let { " / $it" } ?: "")
                    Text("$turns 轮 · $tokens Token", color = colors.onSurfaceVariant)
                    goal.reason?.takeUnless { it == "network unavailable" || it == "model service at capacity" }
                        ?.let { Text(it.take(400), style = MaterialTheme.typography.bodySmall) }
                    if (confirmClear) {
                        Text("终止后将清除这个目标，无法继续。", color = colors.error)
                        TextButton(onClick = { confirmClear = false }, enabled = !busy) { Text("取消终止") }
                    } else {
                        TextButton(onClick = { confirmClear = true }, enabled = !busy) {
                            Text("终止目标", color = colors.error)
                        }
                    }
                }
                error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
                if (busy) Text("正在更新目标…", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        dismissButton = { TextButton(onClick = back, enabled = !busy) { Text("返回") } },
        confirmButton = {
            when {
                goal == null -> Button(onClick = { start(objective, limits) }, enabled = !busy && objective.isNotBlank()) {
                    Text("开始目标")
                }
                confirmClear -> TextButton(onClick = { change(goal, TaskModes.Action.CLEAR) }, enabled = !busy) {
                    Text("确认终止", color = colors.error)
                }
                goal.canPause -> Button(onClick = { change(goal, TaskModes.Action.PAUSE) }, enabled = !busy) { Text("暂停") }
                goal.canResume -> Button(onClick = { change(goal, TaskModes.Action.RESUME) }, enabled = !busy) { Text("继续") }
                else -> Unit
            }
        }
    )
}

@Composable
private fun LimitPicker(title: String, selected: Int?, choices: List<Int>, busy: Boolean, choose: (Int?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun label(value: Int?) = when {
        value == null -> "不限"
        value >= 1_000_000 -> "${value / 1_000_000}M"
        value >= 1_000 -> "${value / 1_000}K"
        else -> value.toString()
    }
    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { open = true }.heightIn(min = 40.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f))
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label(selected), color = MaterialTheme.colorScheme.primary)
                Icon(Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (option in choices + listOf<Int?>(null)) {
                    DropdownMenuItem(text = { Text(label(option)) }, onClick = { open = false; choose(option) },
                        trailingIcon = { if (option == selected) Icon(Icons.Rounded.Check, "已选中") })
                }
            }
        }
    }
}
