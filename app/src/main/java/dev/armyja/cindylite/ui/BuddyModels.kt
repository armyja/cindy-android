package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.tasks.BuddyModelChoice
import dev.armyja.cindylite.tasks.BuddyModelIssue
import dev.armyja.cindylite.tasks.BuddyModelProfile
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.readBuddyModels
import dev.armyja.cindylite.tasks.saveBuddyModel
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Only cloud companion conversations provide this entry; groups never do. */
internal val LocalBuddyModelOpen = staticCompositionLocalOf<((CompanionActor) -> Unit)?> { null }

private sealed interface BuddyModelLoad {
    data object Loading : BuddyModelLoad
    data class Failed(val message: String) : BuddyModelLoad
    data class Ready(val profile: BuddyModelProfile) : BuddyModelLoad
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BuddyModelSheet(vm: LiteModel, target: BuddyModelTarget, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val targetKey = listOf(target.deviceId, target.botId, target.actorId.orEmpty())
    var load by remember(targetKey) { mutableStateOf<BuddyModelLoad>(BuddyModelLoad.Loading) }
    var attempt by remember(targetKey) { mutableIntStateOf(0) }
    var selected by remember(targetKey) { mutableStateOf<String?>(null) }
    var saving by remember(targetKey) { mutableStateOf(false) }
    var message by remember(targetKey) { mutableStateOf<String?>(null) }
    var saveError by remember(targetKey) { mutableStateOf<String?>(null) }
    val pc = vm.computers.firstOrNull {
        it.id == target.deviceId && it.online && it.enabled
    }
    LaunchedEffect(targetKey, attempt, pc?.id) {
        load = BuddyModelLoad.Loading
        message = null
        saveError = null
        selected = null
        if (pc == null) {
            load = BuddyModelLoad.Failed(tr(R.string.buddy_models_offline))
            return@LaunchedEffect
        }
        try {
            val profile = vm.withBuddyDevice(pc, target) { rpc -> rpc.readBuddyModels(pc, target) }
            load = BuddyModelLoad.Ready(profile)
            selected = if (profile.followsDefault) null else profile.primary?.let { route ->
                profile.choices.firstOrNull { it.matches(route) }?.key
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            load = BuddyModelLoad.Failed(
                (e as? BuddyModelIssue)?.message ?: tr(R.string.buddy_models_load_failed)
            )
        }
    }
    LiteModalBottomSheet(
        onDismissRequest = { if (!saving) onDismiss() },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface
    ) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 20.dp)) {
            Row(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(tr(R.string.buddy_models_title),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    if (target.name.isNotBlank()) Text(target.name, style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { if (!saving) onDismiss() }, enabled = !saving) {
                    Icon(Icons.Rounded.Close, tr(R.string.buddy_models_close), Modifier.size(20.dp))
                }
            }
            when (val current = load) {
                BuddyModelLoad.Loading -> Row(Modifier.fillMaxWidth().padding(vertical = 28.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text(tr(R.string.buddy_models_loading), style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant)
                }
                is BuddyModelLoad.Failed -> Column(Modifier.fillMaxWidth().padding(vertical = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(current.message, style = MaterialTheme.typography.bodyMedium, color = colors.error)
                    TextButton(onClick = { attempt++ }) { Text(tr(R.string.buddy_models_retry)) }
                }
                is BuddyModelLoad.Ready -> {
                    val profile = current.profile
                    val currentChoice = profile.primary?.let { route ->
                        profile.choices.firstOrNull { it.matches(route) }
                    }
                    val selectedChoice = profile.choices.firstOrNull { it.key == selected }
                    val currentKey = if (profile.followsDefault) null else currentChoice?.key
                    val canSave = profile.writable && selectedChoice != null &&
                        (profile.followsDefault || selectedChoice.key != currentKey) && !saving
                    val startSave: () -> Unit = {
                        selectedChoice?.let { choice ->
                            val device = pc
                            if (canSave && device != null) {
                                saving = true
                                saveError = null
                                message = null
                                scope.launch {
                                    try {
                                        val updated = vm.withBuddyDevice(device, target) { rpc ->
                                            rpc.saveBuddyModel(device, target, profile, choice, followsDefault = false)
                                        }
                                        load = BuddyModelLoad.Ready(updated)
                                        selected = updated.primary?.let { route ->
                                            updated.choices.firstOrNull { it.matches(route) }?.key
                                        }
                                        message = tr(R.string.buddy_models_saved)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        saveError = (e as? BuddyModelIssue)?.message
                                            ?: tr(R.string.buddy_models_unconfirmed)
                                    } finally {
                                        saving = false
                                    }
                                }
                            }
                        }
                    }
                    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 520.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        item(key = "current") {
                            Surface(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                shape = RoundedCornerShape(14.dp), color = colors.surfaceContainerHigh) {
                                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    if (currentChoice != null) {
                                        ProviderIcon(currentChoice.providerIcon, currentChoice.providerName,
                                            Modifier.size(28.dp))
                                    } else {
                                        Icon(Icons.Rounded.Memory, null, Modifier.size(24.dp),
                                            tint = colors.onSurfaceVariant)
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(tr(R.string.buddy_models_current),
                                            style = MaterialTheme.typography.labelMedium,
                                            color = colors.onSurfaceVariant)
                                        val title = when {
                                            profile.followsDefault -> tr(R.string.buddy_models_follows_default)
                                            profile.primary != null -> currentChoice?.label ?: profile.primary.model
                                            else -> tr(R.string.buddy_models_unknown)
                                        }
                                        Text(title, style = MaterialTheme.typography.titleSmall,
                                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                                        val route = profile.primary?.takeUnless { profile.followsDefault }
                                        if (route != null) {
                                            val provider = currentChoice?.providerName ?: route.providerId.orEmpty()
                                            val engine = when (route.harness) {
                                                "claude" -> "Claude Code"
                                                "codex" -> "Codex"
                                                "pi" -> "Pi"
                                                "acp" -> tr(R.string.chat_plugin)
                                                else -> route.harness
                                            }
                                            val detail = if (provider.isNotBlank())
                                                tr(R.string.buddy_models_details, provider, engine) else engine
                                            Text(detail, style = MaterialTheme.typography.bodySmall,
                                                color = colors.onSurfaceVariant, maxLines = 2,
                                                overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                }
                            }
                        }
                        profile.readOnlyReason?.let { reason ->
                            item(key = "readonly") {
                                Text(reason, Modifier.padding(horizontal = 4.dp, vertical = 6.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant)
                            }
                        }
                        val plugin = profile.choices.filter { it.plugin }
                        val builtin = profile.choices.filterNot { it.plugin }
                        if (profile.choices.isEmpty()) {
                            item(key = "empty") {
                                Text(tr(R.string.buddy_models_no_models),
                                    Modifier.padding(horizontal = 4.dp, vertical = 10.dp),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant)
                            }
                        } else {
                            if (plugin.isNotEmpty()) {
                                item(key = "plugin-header") { BuddyModelSection(tr(R.string.buddy_models_plugins)) }
                                items(plugin, key = { "plugin:${it.key}" }) { choice ->
                                    BuddyModelChoiceRow(choice, selectedChoice?.key == choice.key,
                                        profile.writable && !saving) {
                                        selected = choice.key
                                        message = null
                                        saveError = null
                                    }
                                }
                            }
                            if (builtin.isNotEmpty()) {
                                item(key = "builtin-header") { BuddyModelSection(tr(R.string.buddy_models_builtin)) }
                                items(builtin, key = { "builtin:${it.key}" }) { choice ->
                                    BuddyModelChoiceRow(choice, selectedChoice?.key == choice.key,
                                        profile.writable && !saving) {
                                        selected = choice.key
                                        message = null
                                        saveError = null
                                    }
                                }
                            }
                        }
                        if (profile.writable) {
                            item(key = "save") {
                                Button(onClick = startSave, enabled = canSave,
                                    modifier = Modifier.fillMaxWidth().padding(top = 10.dp)) {
                                    if (saving) {
                                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp,
                                            color = LocalContentColor.current)
                                        Spacer(Modifier.width(8.dp))
                                        Text(tr(R.string.buddy_models_saving))
                                    } else Text(tr(R.string.buddy_models_save))
                                }
                            }
                        }
                        (saveError ?: message)?.let { text ->
                            item(key = "status") {
                                Text(text, Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (saveError != null) colors.error else colors.primary)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BuddyModelSection(label: String) {
    Text(label, Modifier.padding(start = 4.dp, top = 10.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun BuddyModelChoiceRow(
    choice: BuddyModelChoice, selected: Boolean, enabled: Boolean, onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick)
        .heightIn(min = 52.dp).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        ProviderIcon(choice.providerIcon, choice.providerName, Modifier.size(26.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(choice.label, style = MaterialTheme.typography.titleSmall,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            val engine = if (choice.plugin) tr(R.string.chat_plugin) else modelEngine(choice.agent)
            Text(tr(R.string.buddy_models_details, choice.providerName, engine),
                style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        RadioButton(selected = selected, onClick = null, enabled = enabled)
    }
}
