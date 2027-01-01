package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.PauseCircle
import androidx.compose.material.icons.rounded.PersonAdd
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.StopCircle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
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

internal fun teamWorkerFormValid(state: TeamState?, role: String, choices: TeamChoices): Boolean =
    state != null && state.canCreate && validTeamRole(role.trim()) && choices.valid(state)

internal fun teamRoleDefaultTask(state: TeamState?, role: String): String =
    state?.roleTasks?.get(role.trim()).orEmpty()

internal suspend fun submitTeamWorker(
    api: TeamApi, task: Task, before: TeamState, role: String, draft: String, choices: TeamChoices
): TeamState = if (before.enabled) {
    api.create(task, role.trim(), draft.trim(), choices.device, choices.model, choices.buddy)
} else {
    api.enable(task, role.trim(), draft.trim(), choices.device, choices.model, choices.buddy)
}

internal fun teamPanelWritesAllowed(state: TeamState?, associated: Boolean, connected: Boolean): Boolean =
    state != null && associated && connected && state.enabled && state.canEndTeam

internal fun teamPanelCanCreate(state: TeamState?, associated: Boolean, connected: Boolean): Boolean =
    teamPanelWritesAllowed(state, associated, connected) && state?.canCreate == true

internal fun teamPanelCanUpdate(state: TeamState?, associated: Boolean, connected: Boolean): Boolean =
    teamPanelWritesAllowed(state, associated, connected) && state?.canUpdateWorker == true

internal fun teamPanelCanDispatch(
    state: TeamState?, worker: TeamWorker, associated: Boolean, connected: Boolean
): Boolean = teamPanelWritesAllowed(state, associated, connected) && worker.canDispatch && worker.reachable

internal fun teamPanelCanIdle(
    state: TeamState?, worker: TeamWorker, associated: Boolean, connected: Boolean
): Boolean = teamPanelCanDispatch(state, worker, associated, connected) && worker.status != "idle"

internal fun teamPanelCanArchive(state: TeamState?, associated: Boolean, connected: Boolean): Boolean =
    teamPanelWritesAllowed(state, associated, connected)

internal fun teamPanelCanEnd(state: TeamState?, associated: Boolean, connected: Boolean): Boolean =
    teamPanelWritesAllowed(state, associated, connected)

private val teamLabelPattern = Regex("[A-Za-z0-9_-]{1,32}")

internal data class TeamEditResult(
    val role: String, val label: String, val changed: Boolean, val valid: Boolean
)

internal fun teamEditResult(worker: TeamWorker, roleInput: String, labelInput: String): TeamEditResult {
    val role = roleInput.trim()
    val labelText = labelInput.trim()
    val roleValid = validTeamRole(role)
    val labelValid = labelText.isEmpty() || teamLabelPattern.matches(labelText)
    val baseRole = worker.role.trim()
    val baseLabel = worker.label.trim().lowercase()
    val label = if (labelText.isEmpty()) baseLabel else labelText.lowercase()
    val changed = role != baseRole || label != baseLabel
    return TeamEditResult(role, label, changed, roleValid && labelValid && changed)
}

@Composable
internal fun TeamMenu(
    rpc: TaskRpc, task: Task, computerId: String? = null,
    remoteModels: (suspend (String) -> List<TeamModel>)? = null,
    remoteFavorites: (suspend (String, FavoriteChange?) -> List<SavedModel>)? = null, onChanged: () -> Unit
) {
    key(rpc, task.id, task.agent, task.providerId, task.model, computerId) {
        TeamEntry(remember { TeamApi(rpc, computerId, remoteModels, remoteFavorites) }, task, onChanged)
    }
}

@Composable
private fun TeamEntry(
    api: TeamApi, task: Task, onChanged: () -> Unit,
    initialOpen: Boolean = false, onClosed: (() -> Unit)? = null
) {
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
    LaunchedEffect(Unit) {
        load()
        if (initialOpen && page == null) {
            val loaded = team
            when {
                loaded != null -> page = if (loaded.enabled || !loaded.canCreate) TeamPage.MEMBERS else TeamPage.ADD
                error != null -> page = TeamPage.MEMBERS
                else -> onClosed?.invoke()
            }
        }
    }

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
        draft = if (next == TeamPage.ADD) teamRoleDefaultTask(team, role) else ""
        notice = null
        page = next
        if (next == null) onClosed?.invoke()
    }
    fun selectRole(next: String) {
        if (!drafted) draft = teamRoleDefaultTask(team, next)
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
                if (!drafted) draft = teamRoleDefaultTask(updated, role)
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
        } else if (page != TeamPage.ADD || !teamWorkerFormValid(before, name, options)) return
        writing = true
        scope.launch {
            try {
                if (sending) {
                    api.dispatch(task, requireNotNull(worker), message)
                } else {
                    team = submitTeamWorker(api, task, before, name, message, options)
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
    if (!initialOpen) Row(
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
                                OutlinedTextField(draft, { draft = it; drafted = it.isNotBlank() }, Modifier.fillMaxWidth(), enabled = !busy,
                                    minLines = 2, maxLines = 6, label = { Text(tr(R.string.chat_team_message)) })
                            } else {
                                val canEdit = !busy && error == null
                                WorkerFormFields(
                                    api = api, task = task, state = state, role = role,
                                    onRole = ::selectRole, choices = choices, onChoices = { choices = it },
                                    draft = draft, onDraft = { draft = it; drafted = it.isNotBlank() },
                                    draftLabel = R.string.chat_team_task,
                                    enabled = canEdit,
                                    canSelect = canEdit,
                                    onEditRole = { editingRole = it }
                                )
                            }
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
                else state != null && teamWorkerFormValid(state, role, choices)) {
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

/** Shared by the composer "+" flow and the collaboration panel so creation rules stay identical. */
@Composable
private fun WorkerFormFields(
    api: TeamApi, task: Task, state: TeamState,
    role: String, onRole: (String) -> Unit,
    choices: TeamChoices, onChoices: (TeamChoices) -> Unit,
    draft: String, onDraft: (String) -> Unit, draftLabel: Int,
    enabled: Boolean, canSelect: Boolean, onEditRole: (String) -> Unit
) {
    TeamOptionsMenu(api, task, state, choices, canSelect) { onChoices(it) }
    RolePicker(state, role, canSelect, onRole, { onEditRole(role.trim()) }, allowSettings = enabled)
    OutlinedTextField(draft, onDraft, Modifier.fillMaxWidth(), enabled = enabled,
        minLines = 2, maxLines = 6, label = { Text(tr(draftLabel)) })
}

@Composable
private fun TeamMember(worker: TeamWorker, enabled: Boolean, dispatch: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val label = teamWorkerStatusLabel(worker.status)
    val tint = teamWorkerStatusTint(worker.status)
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

private fun teamWorkerStatusLabel(status: String): String = when (status) {
    "running" -> tr(R.string.chat_team_running)
    "done" -> tr(R.string.chat_done)
    "error" -> tr(R.string.chat_team_error)
    "idle" -> tr(R.string.chat_team_idle)
    else -> tr(R.string.chat_team_unknown)
}

@Composable
private fun teamWorkerStatusTint(status: String): androidx.compose.ui.graphics.Color = when (status) {
    "running" -> MaterialTheme.colorScheme.primary
    "done" -> MaterialTheme.colorScheme.secondary
    "error" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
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
    state: TeamState, role: String, enabled: Boolean, choose: (String) -> Unit, settings: () -> Unit,
    allowSettings: Boolean = true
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
        trailingIcon = if (state.rolesEditable && allowSettings) ({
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

private enum class TeamPanelPage { LIST, DETAIL, CREATE, DISPATCH, EDIT }

/** Size the sheet from the members known at open. The parent constrains short windows
 * and content scrolls inside the sheet, even if a refreshed roster grows or shrinks. */
internal fun teamRosterHeightDp(initialCount: Int, fontScale: Float, management: Boolean): Float {
    val rows = initialCount.coerceIn(1, 6)
    val scale = fontScale.coerceIn(1f, 1.6f)
    val headerAndSummary = 16f + 48f * scale
    val row = 12f + 44f * scale
    val actions = if (management) 17f + 2 * maxOf(52f, 24f * scale) else 0f
    return headerAndSummary + rows * row + actions + 18f
}

private sealed interface TeamConfirm {
    data class Archive(val worker: TeamWorker) : TeamConfirm
    data class Idle(val worker: TeamWorker) : TeamConfirm
    data object EndTeam : TeamConfirm
}

private fun WorkerMember.toPanelWorker() = TeamWorker(
    id = id, sessionId = sessionId, role = role, label = label, status = status,
    model = model, agent = agent, canDispatch = false, deviceName = deviceName,
    deviceId = deviceId, remoteSession = remoteSessionId,
    remoteAgent = target !is WorkerTarget.Local,
    modelReported = !model.isNullOrBlank(),
    reachable = target !is WorkerTarget.Unavailable
)

private fun TeamWorker.isRemote() = deviceId != null || remoteAgent
private fun TeamWorker.isUnreachable() = !reachable
private fun TeamWorker.modelText(): String =
    model?.trim()?.takeIf { it.isNotEmpty() } ?: teamEngineName(agent).takeIf { it.isNotBlank() } ?: agent

private fun TeamWorker.toWorkerMember(current: List<WorkerMember>): WorkerMember {
    current.singleOrNull { it.id == id && it.sessionId == sessionId }?.let { return it }
    val target = when {
        deviceId != null && remoteSession == null -> WorkerTarget.Unavailable(R.string.worker_unavailable_remote_session)
        deviceId != null && remoteSession != null -> WorkerTarget.Remote(deviceId, remoteSession)
        remoteAgent -> WorkerTarget.Unavailable(R.string.worker_unavailable_remote_device)
        else -> WorkerTarget.Local(sessionId)
    }
    return WorkerMember(id, sessionId, role, label, status, agent, model, null,
        deviceId, remoteSession, deviceName, target)
}

@Composable
internal fun TeamPanelContent(
    api: TeamApi?,
    task: Task?,
    fallbackWorkers: List<WorkerMember>,
    localDeviceName: String?,
    connected: Boolean,
    associated: () -> Boolean,
    onOpenWorker: (WorkerMember) -> Unit,
    onChanged: () -> Unit,
    onEnded: () -> Unit,
    showManagement: Boolean = true,
    onWritingChange: (Boolean) -> Unit = {}
) {
    key(api, task?.id, task?.agent, task?.workingDir, task?.model) {
        val scope = rememberCoroutineScope()
        val changed by rememberUpdatedState(onChanged)
        val colors = MaterialTheme.colorScheme
        val fallback = remember(fallbackWorkers) { fallbackWorkers.map { it.toPanelWorker() } }
        val openingCount = remember { fallback.size }
        var team by remember { mutableStateOf<TeamState?>(null) }
        var loading by remember { mutableStateOf(api != null && task != null) }
        var loadError by remember { mutableStateOf<String?>(null) }
        var actionError by remember { mutableStateOf<String?>(null) }
        var notice by remember { mutableStateOf<String?>(null) }
        var writing by remember { mutableStateOf(false) }
        var page by remember { mutableStateOf(TeamPanelPage.LIST) }
        var selectedId by remember { mutableStateOf<String?>(null) }
        var confirm by remember { mutableStateOf<TeamConfirm?>(null) }

        var createRole by remember { mutableStateOf("developer") }
        var createDrafted by remember { mutableStateOf(false) }
        var createDraft by remember { mutableStateOf("") }
        var createChoices by remember { mutableStateOf(TeamChoices()) }
        var createEditingRole by remember { mutableStateOf<String?>(null) }

        var dispatchWorkerId by remember { mutableStateOf<String?>(null) }
        var dispatchDraft by remember { mutableStateOf("") }

        var editWorkerId by remember { mutableStateOf<String?>(null) }
        var editRole by remember { mutableStateOf("") }
        var editLabel by remember { mutableStateOf("") }

        val associatedNow = associated()
        val loadedTeam = team
        val activeWorkers = when {
            loadedTeam == null -> fallback
            loadedTeam.workers.isNotEmpty() -> loadedTeam.workers
            !loadedTeam.enabled && fallback.isNotEmpty() -> fallback
            else -> emptyList()
        }
        val selectedWorker = selectedId?.let { id -> activeWorkers.singleOrNull { it.id == id } }
        val errorBlocking = actionError != null || loadError != null

        DisposableEffect(Unit) { onDispose { onWritingChange(false) } }
        fun setWriting(value: Boolean) {
            writing = value
            onWritingChange(value)
        }

        suspend fun loadTeam(initial: Boolean) {
            val currentApi = api
            val currentTask = task
            if (currentApi == null || currentTask == null) {
                loading = false
                return
            }
            loading = true
            if (initial) loadError = null
            try {
                val loaded = currentApi.load(currentTask)
                currentCoroutineContext().ensureActive()
                if (!associated()) {
                    loadError = tr(R.string.team_panel_stale)
                    return
                }
                if (loaded == null) {
                    loadError = tr(R.string.team_panel_unsupported)
                    return
                }
                team = loaded
                loadError = null
                actionError = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (associated()) loadError = (e as? TeamIssue)?.message ?: tr(R.string.chat_team_load_error)
            } finally {
                loading = false
            }
        }

        LaunchedEffect(api, task?.id, task?.agent, task?.workingDir) {
            if (api != null && task != null) loadTeam(true) else loading = false
        }

        fun reload() {
            if (api == null || task == null || loading || writing) return
            notice = null
            scope.launch { loadTeam(false) }
        }

        fun launchWrite(
            fallbackError: Int,
            before: () -> Boolean,
            block: suspend () -> TeamState?,
            after: (TeamState?) -> Unit
        ) {
            val currentApi = api
            val currentTask = task
            if (currentApi == null || currentTask == null || writing || !associated() || !connected) return
            if (actionError != null || loadError != null || !before()) return
            setWriting(true)
            actionError = null
            notice = null
            scope.launch {
                try {
                    if (!associated()) throw TeamIssue(tr(R.string.team_panel_stale))
                    val updated = block()
                    currentCoroutineContext().ensureActive()
                    if (!associated()) return@launch
                    if (updated != null) team = updated
                    after(updated)
                    changed()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (associated()) actionError = (e as? TeamIssue)?.message ?: tr(fallbackError)
                } finally {
                    setWriting(false)
                }
            }
        }

        fun navigate(next: TeamPanelPage, worker: TeamWorker? = null) {
            if (writing) return
            notice = null
            when (next) {
                TeamPanelPage.DETAIL, TeamPanelPage.EDIT, TeamPanelPage.DISPATCH -> {
                    val target = worker ?: selectedWorker ?: return
                    selectedId = target.id
                    when (next) {
                        TeamPanelPage.DISPATCH -> if (dispatchWorkerId != target.id) {
                            dispatchWorkerId = target.id
                            dispatchDraft = ""
                        }
                        TeamPanelPage.EDIT -> if (editWorkerId != target.id) {
                            editWorkerId = target.id
                            editRole = target.role
                            editLabel = target.label
                        }
                        else -> Unit
                    }
                }
                TeamPanelPage.CREATE, TeamPanelPage.LIST -> Unit
            }
            page = next
        }

        fun back() {
            if (writing) return
            notice = null
            when (page) {
                TeamPanelPage.DETAIL, TeamPanelPage.CREATE -> {
                    page = TeamPanelPage.LIST
                    selectedId = null
                }
                TeamPanelPage.DISPATCH, TeamPanelPage.EDIT -> page = TeamPanelPage.DETAIL
                TeamPanelPage.LIST -> Unit
            }
        }

        BackHandler(enabled = confirm == null && (writing || page != TeamPanelPage.LIST)) {
            if (!writing && page != TeamPanelPage.LIST) back()
        }

        fun openWorker(worker: TeamWorker) {
            val member = worker.toWorkerMember(fallbackWorkers)
            onOpenWorker(member)
        }

        fun submitCreate() {
            val currentApi = api
            val currentTask = task
            val before = team
            if (currentApi == null || currentTask == null || before == null) return
            launchWrite(
                fallbackError = R.string.chat_team_unconfirmed,
                before = {
                    teamPanelCanCreate(before, associated(), connected) &&
                        teamWorkerFormValid(before, createRole, createChoices)
                },
                block = {
                    val created = submitTeamWorker(currentApi, currentTask, before, createRole, createDraft, createChoices)
                    try {
                        val fresh = currentApi.load(currentTask)
                        currentCoroutineContext().ensureActive()
                        if (fresh != null && associated()) fresh else created
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        created
                    }
                }
            ) { updated ->
                team = updated
                notice = tr(R.string.team_panel_created)
                createDraft = ""
                createDrafted = false
                createRole = "developer"
                createChoices = TeamChoices()
                createEditingRole = null
                page = TeamPanelPage.LIST
                selectedId = null
            }
        }

        fun submitDispatch(worker: TeamWorker) {
            val currentApi = api
            val currentTask = task
            val before = team
            val message = dispatchDraft.trim()
            if (currentApi == null || currentTask == null || before == null || message.isEmpty()) return
            launchWrite(
                fallbackError = R.string.team_panel_error_dispatch,
                before = {
                    teamPanelCanDispatch(before, worker, associated(), connected) &&
                        before.workers.any {
                            it.id == worker.id && it.sessionId == worker.sessionId &&
                                it.canDispatch && it.reachable
                        }
                },
                block = {
                    currentApi.dispatch(currentTask, worker, message)
                    // Never treat a failed post-dispatch read as a failed dispatch.
                    try {
                        val fresh = currentApi.load(currentTask)
                        currentCoroutineContext().ensureActive()
                        if (fresh != null && associated()) team = fresh
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The confirmed dispatch remains successful; keep the last known list.
                    }
                    null
                }
            ) {
                notice = tr(R.string.chat_team_sent)
                dispatchDraft = ""
                dispatchWorkerId = null
                page = TeamPanelPage.LIST
                selectedId = null
            }
        }

        fun submitEdit(worker: TeamWorker) {
            val currentApi = api
            val currentTask = task
            val before = team
            val result = teamEditResult(worker, editRole, editLabel)
            if (currentApi == null || currentTask == null || before == null) return
            launchWrite(
                fallbackError = R.string.team_panel_error_update,
                before = {
                    teamPanelCanUpdate(before, associated(), connected) &&
                        before.workers.any { it.id == worker.id && it.sessionId == worker.sessionId } &&
                        result.valid
                },
                block = { currentApi.updateWorker(currentTask, worker, result.role, result.label) }
            ) { updated ->
                team = updated
                notice = tr(R.string.team_panel_edit_saved)
                editWorkerId = null
                page = TeamPanelPage.LIST
                selectedId = null
            }
        }

        fun runIdle(worker: TeamWorker) {
            val currentApi = api
            val currentTask = task
            val before = team
            if (currentApi == null || currentTask == null || before == null) return
            launchWrite(
                fallbackError = R.string.team_panel_error_idle,
                before = { teamPanelCanIdle(before, worker, associated(), connected) },
                block = { currentApi.idleWorker(currentTask, worker) }
            ) { updated ->
                team = updated
                notice = tr(R.string.team_panel_idle_done)
                page = TeamPanelPage.LIST
                selectedId = null
            }
        }

        fun runArchive(worker: TeamWorker) {
            val currentApi = api
            val currentTask = task
            val before = team
            if (currentApi == null || currentTask == null || before == null) return
            launchWrite(
                fallbackError = R.string.team_panel_error_archive,
                before = {
                    teamPanelCanArchive(before, associated(), connected) &&
                        before.workers.any { it.id == worker.id && it.sessionId == worker.sessionId }
                },
                block = { currentApi.archiveWorker(currentTask, worker) }
            ) { updated ->
                team = updated
                notice = tr(R.string.team_panel_archived)
                page = TeamPanelPage.LIST
                selectedId = null
            }
        }

        fun runEndTeam() {
            val currentApi = api
            val currentTask = task
            val before = team
            if (currentApi == null || currentTask == null || before == null) return
            launchWrite(
                fallbackError = R.string.team_panel_error_end,
                before = { teamPanelCanEnd(before, associated(), connected) },
                block = {
                    currentApi.endTeam(currentTask)
                    null
                }
            ) {
                team = null
                page = TeamPanelPage.LIST
                selectedId = null
                onEnded()
            }
        }

        LaunchedEffect(activeWorkers, page, loading) {
            if (page != TeamPanelPage.LIST && page != TeamPanelPage.CREATE &&
                selectedId != null && selectedWorker == null && !loading) {
                page = TeamPanelPage.LIST
                selectedId = null
            }
        }

        val writesBase = !writing && !errorBlocking && teamPanelWritesAllowed(team, associatedNow, connected)
        val createAllowed = writesBase && teamPanelCanCreate(team, associatedNow, connected)
        val endAllowed = writesBase && teamPanelCanEnd(team, associatedNow, connected)
        val title = when (page) {
            TeamPanelPage.LIST -> tr(R.string.team_panel_title)
            TeamPanelPage.DETAIL -> selectedWorker?.displayName() ?: tr(R.string.team_panel_title)
            TeamPanelPage.CREATE -> tr(R.string.team_panel_create_worker)
            TeamPanelPage.DISPATCH -> tr(R.string.team_panel_dispatch_title)
            TeamPanelPage.EDIT -> tr(R.string.team_panel_edit_title)
        }

        val rosterSize = if (page == TeamPanelPage.LIST) {
            Modifier.height(teamRosterHeightDp(openingCount, LocalDensity.current.fontScale, showManagement).dp)
        } else Modifier
        val loadingState = if (loading) tr(R.string.team_panel_loading) else null
        val pageScroll = key(page) { rememberScrollState() }
        Column(
            Modifier.fillMaxWidth().then(rosterSize).verticalScroll(pageScroll)
                .padding(start = 16.dp, end = 16.dp, bottom = 18.dp)
        ) {
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                if (page != TeamPanelPage.LIST) {
                    IconButton(onClick = ::back, enabled = !writing) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.team_panel_back), Modifier.size(20.dp))
                    }
                } else {
                    Spacer(Modifier.width(8.dp))
                }
                Text(title, Modifier.weight(1f).semantics {
                    if (loadingState != null) stateDescription = loadingState
                }, style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!connected) FeedbackText(tr(R.string.team_panel_disconnected), colors.onSurfaceVariant)
            if (!showManagement) {
                FeedbackText(tr(R.string.team_panel_preview_only), colors.onSurfaceVariant)
            } else if (api != null && task != null && associatedNow.not() && !loading) {
                FeedbackText(tr(R.string.team_panel_stale), colors.error)
            } else if (showManagement && (api == null || task == null) && connected) {
                FeedbackText(tr(R.string.team_panel_unavailable), colors.onSurfaceVariant)
            }
            if (loadError != null && !loading) {
                PanelError(loadError.orEmpty(), showRetry = !writing && api != null && task != null, onRetry = ::reload)
            }
            if (actionError != null) {
                PanelError(actionError.orEmpty(), showRetry = !writing && !loading && api != null && task != null,
                    onRetry = ::reload)
            }
            notice?.let { FeedbackText(it, colors.secondary, Modifier.padding(vertical = 4.dp)) }
            team?.hint?.takeIf { it.isNotBlank() }?.let { FeedbackText(it, colors.onSurfaceVariant) }
            if (team != null && team?.enabled == false) {
                FeedbackText(tr(R.string.team_panel_unavailable), colors.onSurfaceVariant)
            } else if (team != null && team?.canEndTeam == false) {
                FeedbackText(tr(R.string.team_panel_unavailable), colors.onSurfaceVariant)
            }

            when (page) {
                TeamPanelPage.LIST -> {
                    val running = activeWorkers.count { it.status == "running" }
                    if (activeWorkers.isNotEmpty()) {
                        Text(tr(R.string.team_panel_summary, activeWorkers.size, running),
                            Modifier.padding(top = 8.dp, bottom = 4.dp),
                            style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    } else {
                        Box(Modifier.heightIn(min = 84.dp), contentAlignment = Alignment.CenterStart) {
                            if (!loading) Text(tr(R.string.team_panel_no_workers),
                                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    }
                    for (worker in activeWorkers) {
                        PanelWorkerRow(
                            worker = worker,
                            localDeviceName = localDeviceName,
                            busy = writing,
                            onOpen = { if (!writing) openWorker(worker) },
                            onManage = { navigate(TeamPanelPage.DETAIL, worker) }
                        )
                    }
                    if (showManagement) {
                        HorizontalDivider(Modifier.padding(vertical = 8.dp), color = colors.outlineVariant)
                        val listed = team
                        PanelActionRow(
                            icon = Icons.Rounded.PersonAdd,
                            label = tr(R.string.team_panel_create_worker),
                            enabled = createAllowed,
                            detail = when {
                                listed != null && !listed.canCreate -> listed.hint?.takeIf { it.isNotBlank() }
                                    ?: tr(R.string.team_panel_hard_limit)
                                listed?.softLimitReached == true -> tr(R.string.team_panel_soft_limit)
                                listed == null && !loading -> tr(R.string.team_panel_unavailable)
                                else -> null
                            }
                        ) { navigate(TeamPanelPage.CREATE) }
                        PanelActionRow(
                            icon = Icons.Rounded.StopCircle,
                            label = tr(R.string.team_panel_end_team),
                            enabled = endAllowed,
                            destructive = true
                        ) { confirm = TeamConfirm.EndTeam }
                    }
                }
                TeamPanelPage.DETAIL -> {
                    val worker = selectedWorker
                    if (worker != null) {
                        val unreachable = worker.isUnreachable()
                        val status = if (unreachable) tr(R.string.team_panel_unreachable) else teamWorkerStatusLabel(worker.status)
                        val tint = if (unreachable || worker.status == "error") colors.error else colors.onSurfaceVariant
                        val device = if (worker.isRemote()) worker.deviceName?.takeIf { it.isNotBlank() }
                            ?: tr(R.string.team_panel_other_computer)
                        else localDeviceName?.takeIf { it.isNotBlank() } ?: tr(R.string.team_panel_lead_computer)
                        Surface(
                            Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 6.dp),
                            shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
                            color = colors.surfaceContainerLow
                        ) {
                            Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Box(Modifier.size(8.dp).background(
                                    if (unreachable) colors.onSurfaceVariant else teamWorkerStatusTint(worker.status),
                                    CircleShape
                                ))
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(device, style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(worker.modelText(), style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    if (worker.buddyId != null) {
                                        Text(tr(R.string.team_menu_buddy_badge), style = MaterialTheme.typography.labelSmall,
                                            color = colors.secondary)
                                    }
                                }
                                Text(status, style = MaterialTheme.typography.labelMedium, color = tint, maxLines = 1)
                            }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                        PanelActionRow(
                            icon = Icons.Rounded.Forum,
                            label = tr(R.string.team_panel_detail_open),
                            enabled = !writing
                        ) { if (!writing) openWorker(worker) }
                        val dispatchEnabled = writesBase && teamPanelCanDispatch(team, worker, associatedNow, connected)
                        PanelActionRow(
                            icon = Icons.AutoMirrored.Rounded.Send,
                            label = tr(R.string.team_panel_detail_dispatch),
                            enabled = dispatchEnabled
                        ) { navigate(TeamPanelPage.DISPATCH, worker) }
                        if (team?.canUpdateWorker == true) {
                            PanelActionRow(
                                icon = Icons.Rounded.Edit,
                                label = tr(R.string.team_panel_detail_edit),
                                enabled = writesBase && teamPanelCanUpdate(team, associatedNow, connected)
                            ) { navigate(TeamPanelPage.EDIT, worker) }
                        }
                        if (worker.status != "idle") {
                            val idleEnabled = writesBase && teamPanelCanIdle(team, worker, associatedNow, connected)
                            PanelActionRow(
                                icon = Icons.Rounded.PauseCircle,
                                label = tr(R.string.team_panel_detail_idle),
                                enabled = idleEnabled
                            ) {
                                if (worker.status == "running") confirm = TeamConfirm.Idle(worker)
                                else runIdle(worker)
                            }
                        }
                        HorizontalDivider(Modifier.padding(vertical = 4.dp), color = colors.outlineVariant)
                        PanelActionRow(
                            icon = Icons.Rounded.Archive,
                            label = tr(R.string.team_panel_detail_archive),
                            enabled = writesBase && teamPanelCanArchive(team, associatedNow, connected),
                            destructive = true
                        ) { confirm = TeamConfirm.Archive(worker) }
                        if (unreachable) {
                            FeedbackText(tr(R.string.team_panel_unreachable_hint), colors.onSurfaceVariant)
                        }
                    }
                }
                TeamPanelPage.CREATE -> {
                    val state = team
                    if (state != null) {
                        val formEnabled = !writing && !errorBlocking && createAllowed
                        WorkerFormFields(
                            api = api!!, task = task!!, state = state, role = createRole,
                            onRole = {
                                if (!createDrafted) createDraft = teamRoleDefaultTask(state, it)
                                createRole = it
                            },
                            choices = createChoices, onChoices = { createChoices = it },
                            draft = createDraft, onDraft = { createDraft = it; createDrafted = it.isNotBlank() },
                            draftLabel = R.string.chat_team_task,
                            enabled = formEnabled,
                            canSelect = formEnabled,
                            onEditRole = { createEditingRole = it }
                        )
                        Button(
                            onClick = ::submitCreate,
                            enabled = formEnabled && teamWorkerFormValid(state, createRole, createChoices),
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        ) {
                            Text(if (writing) tr(R.string.chat_team_submitting) else tr(R.string.team_panel_create_submit))
                        }
                    }
                }
                TeamPanelPage.DISPATCH -> {
                    val worker = selectedWorker
                    if (worker != null) {
                        Text(tr(R.string.chat_team_to, worker.displayName()),
                            Modifier.padding(vertical = 6.dp),
                            style = MaterialTheme.typography.titleSmall)
                        val enabled = !writing && !errorBlocking &&
                            teamPanelCanDispatch(team, worker, associatedNow, connected)
                        OutlinedTextField(
                            dispatchDraft, { dispatchDraft = it }, Modifier.fillMaxWidth(), enabled = enabled,
                            minLines = 2, maxLines = 6,
                            label = { Text(tr(R.string.team_panel_dispatch_label)) },
                            placeholder = { Text(tr(R.string.team_panel_dispatch_placeholder)) },
                            supportingText = { Text(tr(R.string.team_panel_dispatch_hint)) }
                        )
                        if (!worker.reachable) FeedbackText(tr(R.string.team_panel_unreachable_hint), colors.onSurfaceVariant)
                        Button(
                            onClick = { submitDispatch(worker) },
                            enabled = enabled && dispatchDraft.isNotBlank(),
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        ) {
                            Text(if (writing) tr(R.string.chat_team_submitting) else tr(R.string.team_panel_dispatch_submit))
                        }
                    }
                }
                TeamPanelPage.EDIT -> {
                    val worker = selectedWorker
                    val state = team
                    if (worker != null && state != null) {
                        val result = teamEditResult(worker, editRole, editLabel)
                        val enabled = !writing && !errorBlocking &&
                            teamPanelCanUpdate(state, associatedNow, connected) && result.valid
                        val labelInput = editLabel.trim()
                        val labelInvalid = labelInput.isNotEmpty() && !teamLabelPattern.matches(labelInput)
                        val roleInvalid = editRole.trim().isNotEmpty() && !validTeamRole(editRole.trim())
                        RolePicker(
                            state = state, role = editRole,
                            enabled = !writing && !errorBlocking && teamPanelCanUpdate(state, associatedNow, connected),
                            choose = { editRole = it }, settings = {}, allowSettings = false
                        )
                        if (roleInvalid) FeedbackText(tr(R.string.team_panel_edit_role_invalid), colors.error)
                        OutlinedTextField(
                            editLabel, { editLabel = it }, Modifier.fillMaxWidth(), enabled = !writing && !errorBlocking &&
                                teamPanelCanUpdate(state, associatedNow, connected),
                            singleLine = true,
                            label = { Text(tr(R.string.team_panel_edit_label)) },
                            placeholder = { Text(tr(R.string.team_panel_edit_placeholder)) },
                            isError = labelInvalid || (!result.changed && !roleInvalid),
                            supportingText = { Text(tr(if (labelInvalid) R.string.team_panel_edit_label_invalid
                                else if (!result.changed && !roleInvalid) R.string.team_panel_edit_no_change
                                else R.string.team_panel_edit_hint)) }
                        )
                        Button(
                            onClick = { submitEdit(worker) },
                            enabled = enabled,
                            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                        ) {
                            Text(if (writing) tr(R.string.chat_team_submitting) else tr(R.string.team_panel_edit_submit))
                        }
                    }
                }
            }
            createEditingRole?.let { name ->
                val state = team
                if (state != null) {
                    RoleSettings(state, name, writing, { createEditingRole = null }) { assignment ->
                        val currentApi = api
                        val currentTask = task
                        if (currentApi != null && currentTask != null && team != null) {
                            launchWrite(
                                fallbackError = R.string.team_menu_update_failed,
                                before = { teamPanelWritesAllowed(team, associated(), connected) && team?.rolesEditable == true },
                                block = {
                                    if (assignment == null) currentApi.removeRole(currentTask, name)
                                    else currentApi.saveRole(currentTask, name, assignment)
                                }
                            ) { updated ->
                                team = updated
                                createRole = if (assignment == null) "developer" else name
                                if (!createDrafted) createDraft = teamRoleDefaultTask(updated, createRole)
                                notice = tr(if (assignment == null) R.string.team_menu_removed else R.string.team_menu_saved)
                            }
                        }
                        createEditingRole = null
                    }
                }
            }
        }

        confirm?.let { operation ->
            val dismiss = { if (!writing) confirm = null }
            when (operation) {
                is TeamConfirm.Archive -> {
                    val worker = operation.worker
                    val remote = worker.isRemote()
                    val device = worker.deviceName?.takeIf { it.isNotBlank() }
                        ?: tr(R.string.team_panel_other_computer)
                    LiteAlertDialog(
                        onDismissRequest = dismiss,
                        title = { Text(tr(R.string.team_panel_archive_title, worker.displayName())) },
                        text = {
                            Text(if (remote) tr(R.string.team_panel_archive_remote_desc, device)
                            else tr(R.string.team_panel_archive_desc))
                        },
                        dismissButton = { TextButton(onClick = dismiss, enabled = !writing) {
                            Text(tr(R.string.team_panel_cancel))
                        } },
                        confirmButton = { TextButton(
                            onClick = {
                                if (!writing) {
                                    confirm = null
                                    runArchive(worker)
                                }
                            },
                            enabled = !writing && writesBase && teamPanelCanArchive(team, associatedNow, connected)
                        ) { Text(tr(R.string.team_panel_archive_confirm), color = colors.error) } }
                    )
                }
                is TeamConfirm.Idle -> {
                    val worker = operation.worker
                    LiteAlertDialog(
                        onDismissRequest = dismiss,
                        title = { Text(tr(R.string.team_panel_idle_title, worker.displayName())) },
                        text = { Text(tr(R.string.team_panel_idle_desc)) },
                        dismissButton = { TextButton(onClick = dismiss, enabled = !writing) {
                            Text(tr(R.string.team_panel_cancel))
                        } },
                        confirmButton = { TextButton(
                            onClick = {
                                if (!writing) {
                                    confirm = null
                                    runIdle(worker)
                                }
                            },
                            enabled = !writing && writesBase && teamPanelCanIdle(team, worker, associatedNow, connected)
                        ) { Text(tr(R.string.team_panel_idle_confirm)) } }
                    )
                }
                TeamConfirm.EndTeam -> {
                    LiteAlertDialog(
                        onDismissRequest = dismiss,
                        title = { Text(tr(R.string.team_panel_end_title)) },
                        text = { Text(tr(R.string.team_panel_end_desc)) },
                        dismissButton = { TextButton(onClick = dismiss, enabled = !writing) {
                            Text(tr(R.string.team_panel_cancel))
                        } },
                        confirmButton = { TextButton(
                            onClick = {
                                if (!writing) {
                                    confirm = null
                                    runEndTeam()
                                }
                            },
                            enabled = !writing && writesBase && teamPanelCanEnd(team, associatedNow, connected)
                        ) { Text(tr(R.string.team_panel_end_confirm), color = colors.error) } }
                    )
                }
            }
        }
    }
}

@Composable
private fun FeedbackText(text: String, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(vertical = 2.dp), style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun PanelError(text: String, showRetry: Boolean, onRetry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
        if (showRetry) TextButton(onClick = onRetry) { Text(tr(R.string.team_panel_retry)) }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelWorkerRow(
    worker: TeamWorker,
    localDeviceName: String?,
    busy: Boolean,
    onOpen: () -> Unit,
    onManage: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val unreachable = worker.isUnreachable()
    val tint = when {
        unreachable -> colors.onSurfaceVariant
        else -> teamWorkerStatusTint(worker.status)
    }
    val device = if (worker.isRemote()) worker.deviceName?.takeIf { it.isNotBlank() }
        ?: tr(R.string.team_panel_other_computer)
    else localDeviceName?.takeIf { it.isNotBlank() } ?: tr(R.string.team_panel_lead_computer)
    val detail = listOfNotNull(device, if (unreachable) tr(R.string.team_panel_unreachable) else worker.modelText())
        .joinToString(" · ")
    val showStatus = !unreachable && worker.status != "idle"
    Row(
        Modifier.fillMaxWidth()
            .combinedClickable(enabled = !busy, role = Role.Button, onClick = onOpen, onLongClick = onManage)
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(Modifier.size(8.dp).background(tint, CircleShape))
        Column(Modifier.weight(1f).padding(vertical = 6.dp)) {
            Text(worker.displayName(), style = MaterialTheme.typography.titleSmall,
                color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (showStatus) {
            Text(teamWorkerStatusLabel(worker.status), style = MaterialTheme.typography.labelSmall,
                color = if (worker.status == "error") colors.error else colors.onSurfaceVariant, maxLines = 1)
        }
        IconButton(onClick = onManage, enabled = !busy, modifier = Modifier.size(40.dp)) {
            Icon(
                Icons.Rounded.MoreHoriz,
                tr(R.string.team_panel_manage_worker, worker.displayName()),
                Modifier.size(20.dp), tint = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PanelActionRow(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    destructive: Boolean = false,
    detail: String? = null,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tint = if (!enabled) colors.onSurfaceVariant.copy(alpha = 0.55f)
    else if (destructive) colors.error else colors.onSurface
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .heightIn(min = 52.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(icon, null, Modifier.size(21.dp), tint = tint)
            Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) (if (destructive) colors.error else colors.onSurface) else colors.onSurfaceVariant)
            if (!destructive) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp),
                tint = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.45f))
        }
        if (!detail.isNullOrBlank()) {
            Text(detail, Modifier.padding(start = 33.dp, end = 4.dp, bottom = 4.dp),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
    }
}
