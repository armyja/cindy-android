package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyBusyChoice
import dev.armyja.cindylite.tasks.BuddyDestination
import dev.armyja.cindylite.tasks.BuddyHomeUnsupported
import dev.armyja.cindylite.tasks.BuddyMoveResult
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@Composable
internal fun BuddyHomeRow(ctx: BuddySettingsContext, hasDrafts: Boolean, onMoved: () -> Unit) {
    val pc = ctx.pc
    val canSwitch = ctx.online && pc != null && ctx.target.actorId != null
    var open by remember(ctx.target.actorId, ctx.target.deviceId) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceContainerLow) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp)
                .then(if (canSwitch) Modifier.clickable(enabled = !ctx.busy, role = Role.Button) { open = true } else Modifier)
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(tr(R.string.buddy_settings_primary_computer), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.weight(1f, fill = true))
            Text(ctx.hostLabel, Modifier.weight(2.5f, fill = false), style = MaterialTheme.typography.bodySmall,
                color = if (ctx.online) colors.onSurfaceVariant else colors.error,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (canSwitch) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
        }
    }
    if (open && pc != null) {
        BuddyHomeDialog(ctx, pc, blocked = hasDrafts,
            onClose = { open = false }, onMoved = onMoved)
    }
}

private enum class HomeStep { LOAD, CHOOSE, FAILED, CONFIRM, MOVE, BUSY, STOP, CHECK, UNKNOWN, REJECTED, CHANGED, OLD }

internal fun displayHomeName(entry: BuddyDestination, options: List<BuddyDestination>): String =
    if (options.any { it.id != entry.id && it.name == entry.name }) entry.name + " · " + entry.id else entry.name

@Composable
private fun BuddyHomeDialog(
    ctx: BuddySettingsContext, pc: Computer, blocked: Boolean, onClose: () -> Unit, onMoved: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(HomeStep.LOAD) }
    var items by remember { mutableStateOf(emptyList<BuddyDestination>()) }
    var chosen by remember { mutableStateOf<BuddyDestination?>(null) }
    val pending = step == HomeStep.MOVE || step == HomeStep.CHECK
    val locked = blocked && chosen == null
    LaunchedEffect(step, locked) {
        if (step != HomeStep.LOAD || locked) return@LaunchedEffect
        try {
            items = ctx.devices.buddyDestinations(pc, ctx.target)
            step = HomeStep.CHOOSE
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            step = if (e is BuddyHomeUnsupported) HomeStep.OLD else HomeStep.FAILED
        }
    }
    fun proceed(choice: BuddyBusyChoice? = null) {
        val dest = chosen ?: return
        val verify = step == HomeStep.UNKNOWN
        val required = when (choice) {
            null -> if (verify) HomeStep.UNKNOWN else HomeStep.CONFIRM
            BuddyBusyChoice.WAIT -> HomeStep.BUSY
            BuddyBusyChoice.STOP -> HomeStep.STOP
        }
        if (step != required || blocked || ctx.busy) return
        step = if (verify) HomeStep.CHECK else HomeStep.MOVE
        scope.launch {
            val result = try {
                ctx.devices.switchBuddyHome(pc, ctx.target, dest, choice, verify)
            } catch (e: CancellationException) {
                throw e
            } catch (_: BuddyHomeUnsupported) {
                BuddyMoveResult.UNSUPPORTED
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                BuddyMoveResult.UNKNOWN
            }
            currentCoroutineContext().ensureActive()
            step = when (result) {
                BuddyMoveResult.MOVED -> { onClose(); onMoved(); return@launch }
                BuddyMoveResult.BUSY -> HomeStep.BUSY
                BuddyMoveResult.UNKNOWN -> HomeStep.UNKNOWN
                BuddyMoveResult.CHANGED -> HomeStep.CHANGED
                BuddyMoveResult.UNSUPPORTED -> HomeStep.OLD
                BuddyMoveResult.REJECTED -> HomeStep.REJECTED
            }
        }
    }
    val label = chosen?.let { displayHomeName(it, items) }.orEmpty()
    LiteAlertDialog(
        onDismissRequest = { if (!pending) onClose() },
        title = { Text(tr(R.string.buddy_settings_primary_computer)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (locked) Text(tr(R.string.buddy_home_drafts)) else when (step) {
                    HomeStep.CHOOSE -> {
                        Text(ctx.hostLabel, style = MaterialTheme.typography.bodySmall)
                        if (items.isEmpty()) Text(tr(R.string.buddy_home_no_hosts))
                        items.forEach { entry ->
                            TextButton(
                                onClick = { chosen = entry; step = HomeStep.CONFIRM },
                                modifier = Modifier.fillMaxWidth(), enabled = entry.online
                            ) {
                                val name = displayHomeName(entry, items)
                                Text(if (entry.online) name else tr(R.string.buddy_settings_host_offline, name),
                                    Modifier.fillMaxWidth())
                            }
                        }
                    }
                    HomeStep.CONFIRM -> {
                        Text(tr(R.string.buddy_home_confirm, ctx.actorName, ctx.hostLabel, label))
                        if (chosen?.outdated == true) Text(tr(R.string.buddy_home_older))
                        if (chosen?.projectNotice == true) Text(tr(R.string.buddy_home_project))
                    }
                    HomeStep.LOAD, HomeStep.MOVE, HomeStep.CHECK -> {
                        if (step == HomeStep.MOVE) Text(tr(R.string.buddy_home_moving, label))
                        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    }
                    HomeStep.BUSY -> {
                        Text(tr(R.string.buddy_home_busy))
                        TextButton(onClick = { step = HomeStep.STOP }) {
                            Text(tr(R.string.buddy_home_stop), color = MaterialTheme.colorScheme.error)
                        }
                    }
                    HomeStep.STOP -> Text(tr(R.string.buddy_home_interrupt, label))
                    HomeStep.CHANGED -> Text(tr(R.string.buddy_home_changed))
                    HomeStep.OLD -> Text(tr(R.string.buddy_home_unsupported))
                    HomeStep.FAILED -> Text(tr(R.string.buddy_home_failed))
                    HomeStep.REJECTED -> Text(tr(R.string.buddy_home_rejected))
                    HomeStep.UNKNOWN -> Text(tr(R.string.buddy_home_unknown, label))
                }
            }
        },
        confirmButton = {
            if (!locked) when (step) {
                HomeStep.CONFIRM -> TextButton({ proceed() }) { Text(tr(R.string.buddy_home_switch)) }
                HomeStep.STOP -> TextButton({ proceed(BuddyBusyChoice.STOP) }) {
                    Text(tr(R.string.buddy_home_stop), color = MaterialTheme.colorScheme.error)
                }
                HomeStep.BUSY -> TextButton({ proceed(BuddyBusyChoice.WAIT) }) { Text(tr(R.string.buddy_home_wait)) }
                HomeStep.UNKNOWN -> TextButton({ proceed() }) { Text(tr(R.string.buddy_home_verify)) }
                HomeStep.FAILED -> TextButton({ step = HomeStep.LOAD }) { Text(tr(R.string.buddy_create_retry)) }
                else -> Unit
            }
        },
        dismissButton = {
            if (!pending) TextButton(onClose) { Text(tr(R.string.lite_close)) }
        }
    )
}
