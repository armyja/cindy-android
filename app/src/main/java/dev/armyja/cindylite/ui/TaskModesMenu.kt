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
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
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
                error = (e as? TaskModes.Failure)?.message ?: tr(R.string.chat_modes_unconfirmed)
            } finally {
                busy = false
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    Text(tr(R.string.chat_modes), Modifier.padding(start = 20.dp, top = 8.dp, bottom = 2.dp),
        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    options.plan?.let { enabled ->
        ModeRow(Icons.Rounded.Checklist, tr(R.string.chat_plan_mode), !busy, {
            update(close = true) {
                service.setPlan(task, !enabled)
                options = options.copy(plan = !enabled)
            }
        }) {
            if (enabled) Icon(Icons.Rounded.Check, tr(R.string.chat_enabled), Modifier.size(19.dp), tint = colors.primary)
        }
    }
    if (options.supportsGoal) {
        ModeRow(Icons.Rounded.TrackChanges, tr(R.string.chat_goal_mode), !busy, {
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
        Text(tr(R.string.chat_plan_switching), Modifier.padding(horizontal = 20.dp),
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
    "active" -> tr(R.string.chat_goal_active)
    "paused" -> tr(R.string.chat_goal_paused)
    "blocked" -> tr(R.string.chat_goal_blocked)
    "complete" -> tr(R.string.chat_done)
    "budgetLimited" -> tr(R.string.chat_goal_budget)
    else -> when (reason) {
        "model service at capacity" -> tr(R.string.chat_goal_busy)
        "network unavailable" -> tr(R.string.chat_goal_network)
        else -> tr(R.string.chat_goal_restricted)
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
    LiteAlertDialog(onDismissRequest = { if (!busy) back() },
        title = { Text(tr(R.string.chat_goal_mode)) },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (goal == null) {
                    OutlinedTextField(objective, { objective = it }, Modifier.fillMaxWidth(), enabled = !busy,
                        minLines = 2, maxLines = 5, label = { Text(tr(R.string.chat_goal)) },
                        placeholder = { Text(tr(R.string.chat_goal_prompt)) })
                    Text(tr(R.string.chat_goal_hint),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Row(Modifier.fillMaxWidth().clickable(enabled = !busy) { advanced = !advanced }
                        .heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(tr(R.string.chat_goal_advanced), Modifier.weight(1f))
                        Icon(if (advanced) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                            if (advanced) tr(R.string.chat_collapse) else tr(R.string.chat_expand))
                    }
                    if (advanced) {
                        val selected = limits ?: TaskModes.Limits()
                        Text(if (limits == null) tr(R.string.chat_goal_defaults) else tr(R.string.chat_goal_custom),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        LimitPicker(tr(R.string.chat_goal_max_turns), selected.maxTurns, listOf(10, 20, 50, 100), busy) {
                            limits = selected.copy(maxTurns = it)
                        }
                        LimitPicker(tr(R.string.chat_goal_token_budget), selected.budgetTokens,
                            listOf(500_000, 1_000_000, 2_000_000, 5_000_000), busy) {
                            limits = selected.copy(budgetTokens = it)
                        }
                        LimitPicker(tr(R.string.chat_goal_stalled), selected.noProgressLimit, listOf(2, 3, 5), busy) {
                            limits = selected.copy(noProgressLimit = it)
                        }
                    }
                } else {
                    Text(goal.label(), color = colors.primary, style = MaterialTheme.typography.labelLarge)
                    Text(goal.objective, style = MaterialTheme.typography.bodyLarge)
                    val turns = goal.turns.toString() + (goal.maxTurns?.let { " / $it" } ?: "")
                    val tokens = goal.tokens.toString() + (goal.budget?.let { " / $it" } ?: "")
                    Text(tr(R.string.chat_goal_progress, turns, tokens), color = colors.onSurfaceVariant)
                    goal.reason?.takeUnless { it == "network unavailable" || it == "model service at capacity" }
                        ?.let { Text(it.take(400), style = MaterialTheme.typography.bodySmall) }
                    if (confirmClear) {
                        Text(tr(R.string.chat_goal_end_warning), color = colors.error)
                        TextButton(onClick = { confirmClear = false }, enabled = !busy) { Text(tr(R.string.chat_goal_keep)) }
                    } else {
                        TextButton(onClick = { confirmClear = true }, enabled = !busy) {
                            Text(tr(R.string.chat_goal_end), color = colors.error)
                        }
                    }
                }
                error?.let { Text(it, color = colors.error, style = MaterialTheme.typography.bodySmall) }
                if (busy) Text(tr(R.string.chat_goal_updating), color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        dismissButton = { TextButton(onClick = back, enabled = !busy) { Text(tr(R.string.chat_back)) } },
        confirmButton = {
            when {
                goal == null -> Button(onClick = { start(objective, limits) }, enabled = !busy && objective.isNotBlank()) {
                    Text(tr(R.string.chat_goal_start))
                }
                confirmClear -> TextButton(onClick = { change(goal, TaskModes.Action.CLEAR) }, enabled = !busy) {
                    Text(tr(R.string.chat_goal_confirm_end), color = colors.error)
                }
                goal.canPause -> Button(onClick = { change(goal, TaskModes.Action.PAUSE) }, enabled = !busy) { Text(tr(R.string.chat_goal_pause)) }
                goal.canResume -> Button(onClick = { change(goal, TaskModes.Action.RESUME) }, enabled = !busy) { Text(tr(R.string.chat_goal_resume)) }
                else -> Unit
            }
        }
    )
}

@Composable
private fun LimitPicker(title: String, selected: Int?, choices: List<Int>, busy: Boolean, choose: (Int?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    fun label(value: Int?) = when {
        value == null -> tr(R.string.chat_goal_unlimited)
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
            LiteDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                for (option in choices + listOf<Int?>(null)) {
                    DropdownMenuItem(text = { Text(label(option)) }, onClick = { open = false; choose(option) },
                        trailingIcon = { if (option == selected) Icon(Icons.Rounded.Check, tr(R.string.chat_selected)) })
                }
            }
        }
    }
}
