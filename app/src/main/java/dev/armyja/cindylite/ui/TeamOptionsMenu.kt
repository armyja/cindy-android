package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal data class TeamChoices(
    val device: TeamDevice? = null,
    val model: TeamModel? = null,
    val buddy: Buddy? = null
) {
    fun valid(state: TeamState) = when {
        buddy != null -> state.canAddBuddy && device == null && model == null
        device != null -> device.supported && model != null
        else -> true
    }
}

private enum class Picker { DEVICE, MODEL, BUDDY }

@Composable
internal fun TeamOptionsMenu(
    api: TeamApi, task: Task, state: TeamState, choices: TeamChoices, enabled: Boolean,
    choose: (TeamChoices) -> Unit
) {
    var picker by remember { mutableStateOf<Picker?>(null) }
    val local = tr(R.string.team_menu_local)
    val defaultModel = tr(R.string.team_menu_default_model, teamEngineName(task.agent))
    val device = choices.device
    val buddy = choices.buddy
    val model = choices.model
    if (state.canAddBuddy || buddy != null) {
        OptionRow(tr(R.string.team_menu_buddy), buddy?.name ?: tr(R.string.team_menu_no_buddy),
            enabled, click = { picker = Picker.BUDDY })
    }
    if (buddy == null) {
        OptionRow(tr(R.string.team_menu_device), device?.name ?: local, enabled, click = { picker = Picker.DEVICE })
        val selection = when {
            model != null -> listOfNotNull(model.providerName, model.label,
                if (model.agent == "acp") null else teamEngineName(model.agent)).joinToString(" · ")
            device != null -> tr(R.string.team_menu_model_required)
            else -> defaultModel
        }
        OptionRow(tr(R.string.team_menu_provider_model), selection, enabled, click = { picker = Picker.MODEL })
    }
    Text(tr(when {
        buddy != null -> R.string.team_menu_buddy_permissions
        device != null -> R.string.team_menu_remote_permissions
        else -> R.string.team_menu_permissions
    }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

    val page = picker ?: return
    key(page, device?.id) {
        var devices by remember { mutableStateOf(emptyList<TeamDevice>()) }
        var models by remember { mutableStateOf(emptyList<TeamModel>()) }
        var buddies by remember { mutableStateOf(emptyList<Buddy>()) }
        var provider by remember { mutableStateOf<String?>(null) }
        var attempt by remember { mutableIntStateOf(0) }
        var loading by remember { mutableStateOf(true) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(attempt) {
            loading = true
            error = null
            try {
                when (page) {
                    Picker.DEVICE -> devices = api.devices(task)
                    Picker.MODEL -> models = api.models(task, device)
                    Picker.BUDDY -> buddies = api.buddies(task)
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                error = (e as? TeamIssue)?.message ?: tr(R.string.team_menu_load_failed)
            } finally {
                loading = false
            }
        }
        fun back() {
            if (provider != null) provider = null else picker = null
        }
        fun select(next: TeamChoices) {
            choose(next)
            picker = null
        }
        val providers = remember(models) { models.distinctBy { it.providerId } }
        val rows = remember(models, provider) { models.filter { it.providerId == provider } }
        LiteAlertDialog(
            onDismissRequest = ::back,
            title = {
                Text(tr(when (page) {
                    Picker.DEVICE -> R.string.team_menu_device
                    Picker.BUDDY -> R.string.team_menu_local_buddies
                    Picker.MODEL -> if (provider == null) R.string.team_menu_provider else R.string.team_menu_model
                }), style = MaterialTheme.typography.titleLarge)
            },
            text = {
                key(provider) {
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                        // Keep a way back to the local defaults even if a remote read fails.
                        when (page) {
                            Picker.DEVICE -> item {
                                OptionRow(local, "", true, device == null) {
                                    select(if (device == null) choices else TeamChoices())
                                }
                            }
                            Picker.BUDDY -> item {
                                OptionRow(tr(R.string.team_menu_no_buddy), "", true, buddy == null) {
                                    select(choices.copy(buddy = null))
                                }
                                Text(tr(R.string.team_menu_buddy_hint), style = MaterialTheme.typography.bodySmall)
                            }
                            Picker.MODEL -> if (device == null && provider == null) item {
                                OptionRow(defaultModel, "", true, model == null) { select(TeamChoices()) }
                            }
                        }
                        when {
                            loading -> item { PickerHint(tr(R.string.team_menu_loading)) }
                            error != null -> item { PickerHint(error.orEmpty()) }
                            page == Picker.BUDDY -> {
                                if (buddies.isEmpty()) item { PickerHint(tr(R.string.team_menu_buddies_empty)) }
                                items(buddies) { candidate ->
                                    OptionRow(candidate.name, candidate.detail, true, buddy?.id == candidate.id,
                                        leading = { BuddyAvatar(candidate.name, candidate.avatar, 28.dp) }) {
                                        select(TeamChoices(buddy = candidate))
                                    }
                                }
                            }
                            page == Picker.DEVICE -> {
                                if (devices.isEmpty()) item { PickerHint(tr(R.string.team_menu_devices_empty)) }
                                items(devices) { candidate ->
                                    val description = if (candidate.supported) candidate.platform.orEmpty()
                                        else tr(R.string.team_menu_device_unsupported)
                                    OptionRow(candidate.name, description, candidate.supported, device?.id == candidate.id) {
                                        if (candidate.id == device?.id && model != null) picker = null
                                        else {
                                            choose(TeamChoices(device = candidate))
                                            picker = Picker.MODEL
                                        }
                                    }
                                }
                            }
                            models.isEmpty() -> item { PickerHint(tr(R.string.team_menu_models_empty)) }
                            provider == null -> items(providers) { source ->
                                val logo = remember(source) { providerIconInfo(source.providerId, source.providerName) }
                                OptionRow(source.providerName, "", true, model?.providerId == source.providerId,
                                    leading = { ProviderIcon(logo, source.providerName, Modifier.size(22.dp)) }) {
                                    provider = source.providerId
                                }
                            }
                            else -> items(rows) { option ->
                                val active = model != null && model.agent == option.agent && model.providerId == option.providerId &&
                                    model.model == option.model
                                val detail = listOfNotNull(
                                    if (option.agent == "acp") null else teamEngineName(option.agent),
                                    option.model.takeIf { it != option.label }).joinToString(" · ")
                                OptionRow(option.label, detail, true, active) {
                                    select(TeamChoices(device = device, model = option))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = ::back) {
                    Text(tr(if (provider == null) R.string.chat_close else R.string.chat_back))
                }
            },
            dismissButton = {
                if (error != null) TextButton(onClick = { attempt++ }) { Text(tr(R.string.chat_retry)) }
            }
        )
    }
}

@Composable
private fun OptionRow(
    title: String, detail: String, enabled: Boolean, checked: Boolean? = null,
    leading: (@Composable () -> Unit)? = null, click: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().semantics { if (checked != null) selected = checked }
        .clickable(enabled = enabled, role = Role.Button, onClick = click)
        .heightIn(min = 46.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        leading?.invoke()
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
            if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis, color = colors.onSurfaceVariant)
        }
        when (checked) {
            null -> Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
                Modifier.size(18.dp), tint = colors.onSurfaceVariant)
            true -> Icon(Icons.Rounded.Check, tr(R.string.team_menu_selected), Modifier.size(18.dp), tint = colors.primary)
            false -> Unit
        }
    }
}

@Composable
private fun PickerHint(text: String) {
    Text(text, Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}
