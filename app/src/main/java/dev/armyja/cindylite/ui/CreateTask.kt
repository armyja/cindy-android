package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.explain
import dev.armyja.cindylite.tasks.NewTaskOption
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val FULL = "bypassPermissions"
private val card = RoundedCornerShape(16.dp)
private val colors @Composable get() = MaterialTheme.colorScheme
private val type @Composable get() = MaterialTheme.typography

private fun permissionName(id: String) = tr(when (id) {
    "" -> R.string.create_follow
    FULL -> R.string.create_full
    "auto" -> R.string.create_auto
    "acceptEdits" -> R.string.create_edits
    "plan" -> R.string.create_plan
    else -> R.string.create_ask
})

@Composable
private fun PermissionPicker(options: List<String>, current: String, default: Boolean,
                             dismiss: () -> Unit, accept: (String) -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    if (confirming) {
        LiteAlertDialog(onDismissRequest = dismiss, title = { Text(permissionName(FULL)) },
            text = { Text(tr(if (default) R.string.create_full_default_warning else R.string.create_full_warning)) },
            confirmButton = { TextButton({ accept(FULL) }) {
                Text(tr(R.string.create_full_allow), color = colors.error)
            } },
            dismissButton = { TextButton(dismiss) { Text(tr(R.string.lite_cancel)) } })
        return
    }
    LiteAlertDialog(onDismissRequest = dismiss,
        title = { Text(tr(if (default) R.string.create_default_permission else R.string.create_permission)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEach { mode ->
                    Row(Modifier.fillMaxWidth().selectable(mode == current, role = Role.RadioButton) {
                        if (mode == FULL && current != FULL) confirming = true else accept(mode)
                    }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        RadioButton(mode == current, onClick = null)
                        Text(permissionName(mode), color = if (mode == FULL) colors.error else colors.onSurface)
                    }
                }
            }
        },
        confirmButton = { TextButton(dismiss) { Text(tr(R.string.lite_cancel)) } })
}

@Composable
private fun SettingRow(name: String, value: String, enabled: Boolean, click: () -> Unit,
                       full: Boolean = false, icon: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled, role = Role.Button, onClick = click)
        .heightIn(min = 50.dp).padding(horizontal = 14.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        icon()
        Text(name, Modifier.weight(1f), fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (value.isNotBlank()) Text(value, Modifier.widthIn(max = 148.dp), style = type.bodyMedium,
            maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (full) colors.error else colors.onSurfaceVariant)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun NewTaskPermissionPreference(vm: LiteModel) {
    var mode by remember(vm.account) { mutableStateOf(vm.defaultPermission()) }
    var showing by remember { mutableStateOf(false) }
    Surface(Modifier.padding(vertical = 10.dp), shape = card) {
        SettingRow(tr(R.string.create_default_permission), permissionName(mode), true, { showing = true }, mode == FULL) {
            Icon(Icons.Rounded.Shield, null, Modifier.size(21.dp), tint = colors.onSurfaceVariant)
        }
    }
    if (showing) PermissionPicker(listOf("", "auto", FULL), mode, true, { showing = false }) {
        vm.defaultPermission(it)
        mode = vm.defaultPermission()
        showing = false
    }
}

private fun NewTaskOption.identity() = arrayListOf(model.providerId, model.agent, model.model)

@Composable
fun CreateTask(vm: LiteModel) = key(vm.account, vm.computer?.id) {
    val rpc = vm.sessionRpc.takeIf { vm.connected }
    var dir by rememberSaveable { mutableStateOf("") }
    var text by rememberSaveable { mutableStateOf("") }
    var projectPicker by remember { mutableStateOf(false) }
    var showModel by remember { mutableStateOf(false) }
    var showPermission by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var route by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var effort by rememberSaveable { mutableStateOf("") }
    var permission by rememberSaveable { mutableStateOf("") }
    var options by remember(rpc, retry) { mutableStateOf(emptyList<NewTaskOption>()) }
    var error by remember(rpc, retry) { mutableStateOf<String?>(null) }

    fun pick(option: NewTaskOption) {
        route = option.identity()
        effort = option.model.defaultEffort
        permission = permission.takeIf { it in option.permissions } ?: option.preferredPermission
    }

    LaunchedEffect(rpc, retry) {
        if (rpc == null) return@LaunchedEffect
        try {
            val loaded = vm.creationOptions(rpc)
            currentCoroutineContext().ensureActive()
            if (loaded.isEmpty()) error = tr(R.string.chat_model_empty)
            else if (route == null) pick(loaded.firstOrNull { it.preferred } ?: loaded.first())
            options = loaded
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            error = explain(e)
        }
    }
    val selected = remember(route, options) { options.singleOrNull { it.identity() == route } }
    val model = selected?.model
    val valid = selected != null && permission in selected.permissions &&
        (if (selected.model.efforts.isEmpty()) effort.isEmpty() else effort in selected.model.efforts)
    val enabled = !vm.sending
    Header(tr(R.string.wb_new_task), vm.computer?.name.orEmpty(), vm::back)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), enabled = enabled, minLines = 3, maxLines = 10,
            label = { Text(tr(R.string.wb_task_description)) }, placeholder = { Text(tr(R.string.wb_task_hint)) },
            shape = card)
        val issue = error
        if (issue != null) Issue(issue) { retry++ }
        else Surface(shape = card) {
            Column {
                val label = if (model != null) model.label else tr(when {
                    options.isNotEmpty() -> R.string.chat_model_choose
                    rpc == null -> R.string.create_model
                    else -> R.string.chat_model_loading
                })
                SettingRow(label, model?.let { modelEngine(it.agent) }.orEmpty(),
                    enabled && options.isNotEmpty(), { showModel = true }) {
                    if (model != null) ProviderIcon(model, Modifier.size(28.dp))
                    else Icon(Icons.Rounded.Hub, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
                }
                if (selected != null) {
                    HorizontalDivider(Modifier.padding(start = 48.dp), color = colors.outlineVariant)
                    SettingRow(tr(R.string.create_permission), permissionName(permission), enabled,
                        { showPermission = true }, permission == FULL) {
                        Icon(Icons.Rounded.Shield, null, Modifier.size(22.dp),
                            tint = if (permission == FULL) colors.error else colors.onSurfaceVariant)
                    }
                }
            }
        }
        if (!valid && options.isNotEmpty()) Text(tr(R.string.create_reselect), color = colors.error, style = type.bodySmall)
        if (model != null && model.efforts.isNotEmpty()) {
            Text(tr(R.string.chat_effort), color = colors.onSurfaceVariant, style = type.labelMedium)
            EffortChips(model.efforts, effort) { if (enabled) effort = it }
        }
        OutlinedTextField(dir, { dir = it }, Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
            label = { Text(tr(R.string.wb_working_dir)) },
            placeholder = { Text(tr(R.string.wb_working_dir_hint)) }, shape = card,
            trailingIcon = {
                IconButton(onClick = { projectPicker = true }, enabled = enabled && vm.projects.isNotEmpty()) {
                    Icon(Icons.Rounded.FolderOpen, tr(R.string.wb_recent_projects))
                }
            })
        Button(onClick = {
            if (rpc != null && selected != null) vm.create(rpc, text, dir, selected, effort, permission)
        }, shape = card, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            enabled = text.isNotBlank() && valid && rpc != null && enabled) {
            Text(tr(if (vm.sending) R.string.wb_creating else R.string.wb_start_task))
        }
    }
    if (projectPicker) RecentProjectSheet(vm.projects, dir, { projectPicker = false }) {
        dir = it
        projectPicker = false
    }
    if (showModel && options.isNotEmpty()) CreationModels(options, selected, { showModel = false }) {
        if (selected != it || !valid) pick(it)
        showModel = false
    }
    if (showPermission && selected != null) PermissionPicker(selected.permissions, permission, false,
        { showPermission = false }) {
        permission = it
        showPermission = false
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreationModels(options: List<NewTaskOption>, selected: NewTaskOption?,
                           dismiss: () -> Unit, pick: (NewTaskOption) -> Unit) {
    val providers = remember(options) { options.map { it.model }.distinctBy { it.providerId } }
    var provider by remember(options) { mutableStateOf(selected?.model?.providerId ?: providers.first().providerId) }
    val rows = remember(options, provider) { options.filter { it.model.providerId == provider } }
    LiteModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp).navigationBarsPadding()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(tr(R.string.chat_provider), style = type.labelMedium, color = colors.onSurfaceVariant)
                Text(rows.first().model.providerName, Modifier.weight(1f), style = type.titleSmall, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
            }
            ProviderStrip(providers, provider) { provider = it.providerId }
            HorizontalDivider()
            key(provider) {
                LazyColumn(Modifier.weight(1f, false).heightIn(max = 384.dp)) {
                    items(rows) { option ->
                        Row(Modifier.fillMaxWidth().selectable(option == selected, role = Role.RadioButton) {
                            pick(option)
                        }.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(option.model.label, Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(modelEngine(option.model.agent), color = colors.onSurfaceVariant, style = type.labelSmall)
                            if (option == selected) Icon(Icons.Rounded.Check, tr(R.string.chat_model_selected), tint = colors.primary)
                        }
                    }
                }
            }
        }
    }
}
