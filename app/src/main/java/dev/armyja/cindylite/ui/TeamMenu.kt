package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

private enum class TeamPage { MEMBERS, ADD, DISPATCH }

@Composable
internal fun TeamMenu(
    rpc: TaskRpc, task: Task, computerId: String? = null,
    remoteModels: (suspend (String) -> List<TeamModel>)? = null, onChanged: () -> Unit
) {
    key(rpc, task.id, task.agent, task.providerId, task.model, computerId) {
        TeamEntry(remember { TeamApi(rpc, computerId, remoteModels) }, task, onChanged)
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
    var role by remember { mutableStateOf("developer") }
    var editingRole by remember { mutableStateOf<String?>(null) }
    var choices by remember { mutableStateOf(TeamChoices()) }
    var draft by remember { mutableStateOf("") }
    var drafted by remember { mutableStateOf(false) }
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
            error = (e as? TeamIssue)?.message ?: tr(R.string.chat_team_load_error)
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
        role = "developer"
        editingRole = null
        choices = TeamChoices()
        drafted = false
        draft = if (next == TeamPage.ADD) team?.roleTasks?.get(role).orEmpty() else ""
        notice = null
        page = next
    }
    fun selectRole(next: String) {
        val defaults = team?.roleTasks.orEmpty()
        if (!drafted) draft = defaults[next.trim()].orEmpty()
        role = next
        notice = null
    }
    fun updateRole(name: String, assignment: String?) {
        if (loading || writing || team?.rolesEditable != true) return
        writing = true
        notice = null
        scope.launch {
            try {
                val updated = if (assignment == null) api.removeRole(task, name)
                    else api.saveRole(task, name, assignment)
                currentCoroutineContext().ensureActive()
                team = updated
                role = if (assignment == null) "developer" else name
                if (!drafted) draft = updated.roleTasks[role].orEmpty()
                notice = tr(if (assignment == null) R.string.team_menu_removed else R.string.team_menu_saved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = (e as? TeamIssue)?.message ?: tr(R.string.team_menu_update_failed)
            } finally {
                editingRole = null
                writing = false
            }
        }
    }
    fun submit() {
        val before = team ?: return
        val worker = target
        val sending = page == TeamPage.DISPATCH
        val message = draft.trim()
        val name = role.trim()
        val options = choices
        if (loading || writing || error != null) return
        if (sending) {
            if (message.isEmpty() || worker == null || !worker.canDispatch ||
                before.workers.none { it.id == worker.id && it.sessionId == worker.sessionId && it.canDispatch }) return
        } else if (page != TeamPage.ADD || !before.canCreate || !validTeamRole(name) || !options.valid(before)) return
        writing = true
        scope.launch {
            try {
                if (sending) {
                    api.dispatch(task, requireNotNull(worker), message)
                } else {
                    team = if (before.enabled) api.create(task, name, message, options.device, options.model, options.buddy)
                        else api.enable(task, name, message, options.device, options.model, options.buddy)
                }
                currentCoroutineContext().ensureActive()
                notice = when {
                    sending -> tr(R.string.chat_team_sent)
                    before.enabled -> tr(R.string.chat_team_added)
                    else -> tr(R.string.chat_team_started)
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
                error = (e as? TeamIssue)?.message ?: tr(R.string.chat_team_unconfirmed)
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
            navigate(if (enabled || state?.canCreate != true) TeamPage.MEMBERS else TeamPage.ADD)
        }.heightIn(min = 48.dp).padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(Icons.Rounded.Groups, null, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
        Text(tr(R.string.chat_team), Modifier.weight(1f).padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge)
        if (enabled) Text(tr(R.string.chat_team_count, state?.workers?.size ?: 0), style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
    }

    val panel = page ?: return
    val overview = panel == TeamPage.MEMBERS
    val composing = panel == TeamPage.DISPATCH
    val back = { navigate(if (!overview && enabled) TeamPage.MEMBERS else null) }
    LiteAlertDialog(
        onDismissRequest = { if (!writing) back() },
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    composing -> tr(R.string.chat_team_dispatch)
                    overview -> tr(R.string.chat_team)
                    enabled -> tr(R.string.chat_team_add)
                    else -> tr(R.string.chat_team_enable)
                }, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                if (overview) IconButton(onClick = ::refresh, enabled = !busy) {
                    Icon(Icons.Rounded.Refresh, tr(R.string.chat_team_refresh), Modifier.size(20.dp))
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
                            Text(if (state.workers.isEmpty()) tr(R.string.chat_team_empty) else tr(R.string.chat_team_summary, state.workers.size, running),
                                style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            for (worker in state.workers) {
                                TeamMember(worker, !busy && error == null) { navigate(TeamPage.DISPATCH, worker) }
                            }
                        }
                        else -> {
                            if (composing) {
                                target?.let { Text(tr(R.string.chat_team_to, it.displayName()), color = colors.onSurface,
                                    fontWeight = FontWeight.Medium) }
                            } else {
                                val canEdit = !busy && error == null
                                TeamOptionsMenu(api, task, state, choices, canEdit && state.canCreate) { choices = it }
                                RolePicker(state, role, canEdit, ::selectRole) {
                                    editingRole = role.trim()
                                }
                            }
                            OutlinedTextField(draft, { draft = it; drafted = it.isNotBlank() }, Modifier.fillMaxWidth(), enabled = !busy,
                                minLines = 2, maxLines = 6,
                                label = { Text(if (composing) tr(R.string.chat_team_message) else tr(R.string.chat_team_task)) })
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = back, enabled = !writing) {
                Text(if (overview) tr(R.string.chat_close) else if (enabled) tr(R.string.chat_back) else tr(R.string.chat_cancel))
            }
        },
        confirmButton = {
            when {
                error != null -> TextButton(onClick = {
                    page = TeamPage.MEMBERS
                    refresh()
                }, enabled = !busy) { Text(tr(R.string.chat_team_refresh_status)) }
                overview && state?.canCreate == true -> TextButton(
                    onClick = { navigate(TeamPage.ADD) }, enabled = !busy
                ) {
                    Icon(Icons.Rounded.PersonAdd, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(if (enabled) tr(R.string.chat_team_add) else tr(R.string.chat_team_start))
                }
                !overview -> Button(onClick = ::submit, enabled = !busy && if (composing)
                    draft.isNotBlank() && target?.canDispatch == true
                else state?.canCreate == true && validTeamRole(role.trim()) && choices.valid(state)) {
                    Text(when {
                        writing -> tr(R.string.chat_team_submitting)
                        composing -> tr(R.string.chat_team_send)
                        enabled -> tr(R.string.chat_team_add)
                        else -> tr(R.string.chat_team_enable_add)
                    })
                }
            }
        }
    )
    editingRole?.let { name ->
        if (state != null) RoleSettings(state, name, writing, { editingRole = null }) { assignment ->
            updateRole(name, assignment)
        }
    }
}

@Composable
private fun TeamMember(worker: TeamWorker, enabled: Boolean, dispatch: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val (label, tint) = when (worker.status) {
        "running" -> tr(R.string.chat_team_running) to colors.secondary
        "done" -> tr(R.string.chat_done) to colors.primary
        "error" -> tr(R.string.chat_team_error) to colors.error
        "idle" -> tr(R.string.chat_team_idle) to colors.onSurfaceVariant
        else -> tr(R.string.chat_team_unknown) to colors.onSurfaceVariant
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(7.dp).background(tint, CircleShape))
        Column(Modifier.weight(1f)) {
            Text(worker.displayName(), style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(label, worker.buddyId?.let { tr(R.string.team_menu_buddy_badge) }, worker.deviceName,
                worker.model?.takeIf { it.isNotBlank() } ?: teamEngineName(worker.agent))
                .joinToString(" · "), style = MaterialTheme.typography.bodySmall, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
        }
        if (worker.canDispatch) TextButton(onClick = dispatch, enabled = enabled) { Text(tr(R.string.chat_team_send)) }
    }
}

private fun TeamWorker.displayName() = roleName(role) + if (label.isNotBlank() && label != role) " #$label" else ""

private fun roleName(value: String) = when (value) {
    "developer" -> tr(R.string.chat_team_developer)
    "reviewer" -> tr(R.string.chat_team_reviewer)
    "tester" -> tr(R.string.chat_team_tester)
    else -> value
}

internal fun teamEngineName(value: String) = when (value) {
    "claude-code", "cc" -> "Claude Code"
    "pi" -> "Pi"
    "codex" -> "Codex"
    else -> value
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RolePicker(
    state: TeamState, role: String, enabled: Boolean, choose: (String) -> Unit, settings: () -> Unit
) {
    val name = role.trim()
    val custom = state.roles.filterNot { it in builtInRoles }
    val suggestions = listOf(tr(R.string.team_menu_architect), tr(R.string.team_menu_product),
        tr(R.string.team_menu_designer)).filterNot { it in custom }
    @Composable
    fun choices(title: String, values: List<String>) {
        if (values.isEmpty()) return
        Column {
            Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (value in values) {
                    FilterChip(selected = value == name, onClick = { choose(value) }, enabled = enabled,
                        label = { Text(roleName(value), maxLines = 1, overflow = TextOverflow.Ellipsis) })
                }
            }
        }
    }
    choices(tr(R.string.team_menu_builtin), builtInRoles)
    choices(tr(R.string.team_menu_custom), custom)
    choices(tr(R.string.team_menu_suggestions), suggestions)
    val valid = validTeamRole(name)
    OutlinedTextField(roleName(role), { input ->
        val builtin = builtInRoles.firstOrNull { roleName(it) == input }
        choose(if (input in custom) input else builtin ?: input)
    }, Modifier.fillMaxWidth(), label = { Text(tr(R.string.chat_team_role)) },
        singleLine = true, enabled = enabled, isError = !valid && role.isNotEmpty(),
        trailingIcon = if (state.rolesEditable) ({
            TextButton(onClick = settings, enabled = enabled && valid) {
                Text(tr(if (name in state.roles || name in builtInRoles) R.string.team_menu_settings
                    else R.string.team_menu_save_role))
            }
        }) else null)
    if (!valid) Text(tr(R.string.chat_team_role_hint), style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun RoleSettings(
    state: TeamState, name: String, writing: Boolean, dismiss: () -> Unit, submit: (String?) -> Unit
) {
    var assignment by remember(name) { mutableStateOf(state.roleTasks[name].orEmpty()) }
    var removing by remember(name) { mutableStateOf(false) }
    val valid = assignment.length <= 2000 && '\u0000' !in assignment
    fun back() {
        if (writing) return
        if (removing) removing = false else dismiss()
    }
    LiteAlertDialog(
        onDismissRequest = ::back,
        title = {
            Text(tr(if (removing) R.string.team_menu_remove_role else R.string.team_menu_role_settings,
                roleName(name)), style = MaterialTheme.typography.titleLarge)
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (removing) {
                    Text(tr(R.string.team_menu_remove_hint))
                } else {
                    Text(tr(R.string.team_menu_role_hint), style = MaterialTheme.typography.bodySmall)
                    OutlinedTextField(assignment, { assignment = it }, Modifier.fillMaxWidth(),
                        label = { Text(tr(R.string.team_menu_assignment)) },
                        minLines = 3, maxLines = 6, enabled = !writing, isError = !valid,
                        supportingText = { Text(tr(R.string.team_menu_length, assignment.length)) })
                    if (name in state.roles && name !in builtInRoles) {
                        TextButton(onClick = { removing = true }, enabled = !writing) {
                            Text(tr(R.string.team_menu_remove), color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = ::back, enabled = !writing) { Text(tr(R.string.chat_cancel)) }
        },
        confirmButton = {
            TextButton(onClick = { submit(if (removing) null else assignment) },
                enabled = !writing && (valid || removing)) {
                Text(tr(when {
                    writing -> R.string.chat_team_submitting
                    removing -> R.string.team_menu_confirm_remove
                    else -> R.string.team_menu_save
                }))
            }
        }
    )
}
