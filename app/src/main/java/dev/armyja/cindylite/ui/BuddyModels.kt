package dev.armyja.cindylite.ui

import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal class BuddyModelControl(val label: String, val providerId: String? = null, val open: () -> Unit)
internal val LocalBuddyModelControl = compositionLocalOf<BuddyModelControl?> { null }

internal fun buddyModelLabel(route: BuddyModelRoute?, followsDefault: Boolean, label: String? = null): String {
    if (followsDefault) return tr(R.string.buddy_models_follows_default)
    if (route == null) return tr(R.string.task_info_model)
    return composerModelLabel(label ?: route.model, route.effort)
}

private fun BuddyModelProfile.summary() = buddyModelLabel(primary, followsDefault,
    primary?.let { route -> choices.firstOrNull { it.matches(route) }?.label })

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BuddyModelSheet(vm: LiteModel, target: BuddyModelTarget,
    onSummary: (String, String?) -> Unit = { _, _ -> }, onDismiss: () -> Unit) {
    val pc = vm.computers.firstOrNull { it.id == target.deviceId && it.online && it.enabled }
    key(vm.account, target.deviceId, target.botId, target.actorId, pc?.id) {
        val scope = rememberCoroutineScope()
        var profile by remember { mutableStateOf<BuddyModelProfile?>(null) }
        var attempt by remember { mutableIntStateOf(0) }
        var saving by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(attempt) {
            profile = null
            error = null
            if (pc == null) {
                error = tr(R.string.buddy_models_offline)
                return@LaunchedEffect
            }
            try {
                val snapshot = vm.withBuddyDevice(pc, target) { it.readBuddyModels(pc, target) }
                currentCoroutineContext().ensureActive()
                profile = snapshot
                onSummary(snapshot.summary(), snapshot.primary?.providerId?.takeUnless { snapshot.followsDefault })
                if (snapshot.choices.isEmpty()) error = tr(R.string.buddy_models_no_models)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = (e as? BuddyModelIssue)?.message ?: tr(R.string.buddy_models_load_failed)
            }
        }
        LiteModalBottomSheet(
            onDismissRequest = { if (!saving) onDismiss() },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true,
                confirmValueChange = { !saving }),
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            val snapshot = profile
            val options = remember(snapshot) { snapshot?.options().orEmpty() }
            val summary = listOfNotNull(
                target.name.takeIf(String::isNotBlank),
                when {
                    snapshot == null -> null
                    snapshot.followsDefault -> tr(R.string.buddy_models_follows_default)
                    options.none { it.current } -> snapshot.primary?.model ?: tr(R.string.buddy_models_unknown)
                    else -> null
                }, snapshot?.readOnlyReason
            ).joinToString(" · ")
            UnifiedModelPicker(options, snapshot?.primary?.effort, saving,
                favorites = if (pc == null || snapshot?.writable != true) null else ModelFavorites { change ->
                    vm.withBuddyDevice(pc, target) { it.modelFavorites(change, includeFast = true) }
                },
                connected = pc != null, info = summary.takeIf(String::isNotBlank), readOnly = snapshot?.writable == false,
                error = error, retry = { attempt++ },
                onConfirm = confirm@{ option, level ->
                    if (pc == null || snapshot == null || saving) return@confirm
                    val choice = snapshot.choices.singleOrNull { it.providerId == option.providerId &&
                        it.agent == option.agent && it.model == option.model &&
                            it.favoriteSource == option.favoriteSource } ?: return@confirm
                    saving = true
                    scope.launch {
                        try {
                            val updated = vm.withBuddyDevice(pc, target) {
                                it.saveBuddyModel(pc, target, snapshot, choice, effort = level)
                            }
                            currentCoroutineContext().ensureActive()
                            onSummary(updated.summary(), updated.primary?.providerId?.takeUnless { updated.followsDefault })
                            onDismiss()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            error = (e as? BuddyModelIssue)?.message ?: tr(R.string.buddy_models_unconfirmed)
                        } finally {
                            saving = false
                        }
                    }
                })
        }
    }
}
