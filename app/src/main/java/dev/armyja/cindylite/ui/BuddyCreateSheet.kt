package dev.armyja.cindylite.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.ConversationTarget
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyPage
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tasks.BuddyReceipt
import dev.armyja.cindylite.tasks.WorkspaceApi
import dev.armyja.cindylite.tasks.applyBuddyPanel
import dev.armyja.cindylite.tasks.readBuddyPage
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal class LinkedBuddyCreateGateway(private val devices: BuddyDevices) : BuddyCreateGateway {
    override suspend fun discover(candidates: List<Computer>): List<Computer> =
        probeBuddyHosts(candidates) { pc ->
            devices.withBuddyDevice(pc, null) { rpc ->
                val raw = rpc.invoke("maker:remote-resources:manifest", buddyCreateManifestArgs(uiLanguageTag()))
                supportsBuddyCreateManifest(raw)
            }
        }

    override suspend fun load(pc: Computer): BuddyCreateLoaded =
        devices.withBuddyDevice(pc, null) { rpc ->
            withContext(Dispatchers.Default) {
                val page = rpc.readBuddyPage("create")
                val names = WorkspaceApi(rpc).buddies().map { it.name }
                BuddyCreateLoaded(page, names)
            }
        }

    override suspend fun apply(
        pc: Computer, page: BuddyPage, panel: BuddyPanel, input: Map<String, Any>
    ): BuddyReceipt = devices.withBuddyDevice(pc, null) { rpc ->
        rpc.applyBuddyPanel("create", page, panel, input)
    }
}

private fun createProblemText(problem: BuddyCreateProblem): String = tr(when (problem) {
    BuddyCreateProblem.NO_HOST -> R.string.buddy_create_no_host
    BuddyCreateProblem.LOAD_FAILED -> R.string.buddy_create_load_failed
    BuddyCreateProblem.UNSUPPORTED -> R.string.buddy_create_unsupported
    BuddyCreateProblem.OFFLINE -> R.string.buddy_create_offline
    BuddyCreateProblem.NAME_REQUIRED -> R.string.buddy_create_name_required
    BuddyCreateProblem.NAME_TOO_LONG -> R.string.buddy_create_name_too_long
    BuddyCreateProblem.NAME_TAKEN -> R.string.buddy_create_name_taken
    BuddyCreateProblem.AVATAR_REQUIRED -> R.string.buddy_create_avatar_required
    BuddyCreateProblem.AVATAR_INVALID -> R.string.buddy_create_avatar_invalid
    BuddyCreateProblem.MODEL_MISSING -> R.string.buddy_create_model_missing
    BuddyCreateProblem.FIELD_REQUIRED -> R.string.buddy_create_field_required
    BuddyCreateProblem.INVALID_PARAMS -> R.string.buddy_create_invalid
    BuddyCreateProblem.CHANGED -> R.string.buddy_create_changed
    BuddyCreateProblem.UNCONFIRMED -> R.string.buddy_create_unconfirmed
})

@Composable
internal fun BuddySectionHeader(
    title: String,
    count: Int,
    collapsed: Boolean,
    animate: Boolean,
    onCreate: () -> Unit,
    toggle: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val angle = animateFloatAsState(
        if (collapsed) -90f else 0f,
        if (animate) spring(dampingRatio = .92f, stiffness = 730f) else snap(),
        label = "Buddy section"
    )
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                .clickable(
                    role = Role.Button,
                    onClickLabel = if (collapsed) tr(R.string.wb_expand) else tr(R.string.wb_collapse),
                    onClick = toggle
                )
                .padding(horizontal = 4.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                title,
                Modifier.semantics { heading() },
                fontWeight = FontWeight.SemiBold,
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant
            )
            Text(
                count.toString(),
                Modifier.padding(start = 7.dp)
                    .background(colors.primary.copy(alpha = .14f), CircleShape)
                    .padding(horizontal = 7.dp, vertical = 1.dp),
                style = MaterialTheme.typography.labelSmall,
                color = colors.primary
            )
            Spacer(Modifier.weight(1f))
            Icon(
                Icons.Rounded.KeyboardArrowDown,
                if (collapsed) tr(R.string.wb_expand) else tr(R.string.wb_collapse),
                Modifier.size(18.dp).graphicsLayer { rotationZ = angle.value },
                tint = colors.onSurfaceVariant
            )
        }
        IconButton(onClick = onCreate, modifier = Modifier.size(48.dp)) {
            Icon(
                Icons.Rounded.Add,
                tr(R.string.buddy_create_entry),
                Modifier.size(20.dp),
                tint = colors.primary
            )
        }
    }
}

@Composable
internal fun BuddyCreateSheet(
    vm: LiteModel,
    candidates: List<Computer>,
    onClose: () -> Unit
) {
    val devices = remember(vm, vm.account) { LinkedBuddyDevices(vm) }
    BuddyCreateSheet(devices, candidates, onClose) { navigateId, host ->
        openCreatedBuddy(vm, navigateId, host)
    }
}

private suspend fun openCreatedBuddy(vm: LiteModel, navigateId: String, host: Computer): Boolean {
    vm.conversations.refreshRoster()
    vm.refreshPeople()
    val match = withTimeoutOrNull(3_500L) {
        snapshotFlow {
            // Subscribe to the cloud actor state as well as the host-filtered view.
            vm.conversations.actors
            findCreatedBuddyMatch(
                navigateId,
                host.id,
                vm.conversations.currentActors,
                vm.buddyLists
            )
        }.filterNotNull().first()
    }
    if (match == null) return false
    var opened = false
    vm.fromRoster {
        when (match) {
            is BuddyCreatedMatch.Cloud -> {
                vm.openRoom(ConversationTarget(actor = match.actor))
                opened = vm.page == dev.armyja.cindylite.Page.ROOM &&
                    vm.conversations.target?.actor?.id == match.actor.id
            }
            is BuddyCreatedMatch.Local -> {
                val session = match.buddy.sessionId
                if (!session.isNullOrBlank() &&
                    (vm.allDevices || vm.computer?.id == match.computer.id)
                ) {
                    vm.openBoardTask(match.computer, null, session)
                    opened = if (vm.allDevices) {
                        vm.readingBuddy && vm.selected?.id == session
                    } else {
                        true
                    }
                }
            }
        }
    }
    return opened
}

@Composable
internal fun BuddyCreateSheet(
    devices: BuddyDevices,
    candidates: List<Computer>,
    onClose: () -> Unit,
    openCreated: suspend (String, Computer) -> Boolean
) {
    val controller = remember(devices) {
        BuddyCreateController(LinkedBuddyCreateGateway(devices), chainValidator = ::validBuddyChain)
    }
    val state = controller.state
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var discardAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var devicePicker by remember { mutableStateOf(false) }
    var selectField by remember { mutableStateOf<BuddyField?>(null) }
    var openAttempt by remember(state.success?.navigateId) { mutableIntStateOf(0) }
    val problem = controller.validationProblem()
    val shownProblem = state.issue ?: problem
    val editable = !state.busy && !state.loading && !state.discovering && !state.frozen && state.success == null
    val dirty = controller.isDirty()

    LaunchedEffect(controller) { controller.start(candidates) }

    LaunchedEffect(controller, state.selectedHost?.id, state.form != null) {
        val host = state.selectedHost ?: return@LaunchedEffect
        if (state.form == null || state.values.avatar.isNotBlank() || state.portraitChanged) return@LaunchedEffect
        val generated = try {
            randomBuddyPortrait()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@LaunchedEffect
        controller.setInitialPortrait(host.id, generated)
    }

    LaunchedEffect(controller, state.success?.navigateId, openAttempt) {
        val success = state.success ?: return@LaunchedEffect
        val host = state.selectedHost ?: return@LaunchedEffect
        controller.markOpening()
        val opened = openCreated(success.navigateId, host)
        if (opened) {
            controller.closeSuccess()
            onClose()
        } else {
            controller.markOpenFailed()
        }
    }

    fun requestClose() {
        if (state.busy) return
        val pending = state.success != null
        if (pending || !dirty) {
            onClose()
        } else {
            discardAction = { onClose() }
        }
    }

    BuddyFormSheet(onBack = ::requestClose) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 4.dp, bottom = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tr(R.string.buddy_create_title),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                IconButton(onClick = { requestClose() }, enabled = !state.busy) {
                    Icon(Icons.Rounded.Close, tr(R.string.buddy_create_close))
                }
            }
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val success = state.success
                if (state.discovering || (state.loading && state.form == null)) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text(tr(R.string.buddy_create_loading), style = MaterialTheme.typography.bodyMedium)
                    }
                } else if (success != null) {
                    Surface(
                        Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surfaceContainerHigh
                    ) {
                        Column(
                            Modifier.fillMaxWidth().padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                tr(R.string.buddy_create_success),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium
                            )
                            success.notice?.let {
                                Text(it, style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant)
                            }
                            if (state.openFailed) {
                                Text(
                                    tr(R.string.buddy_create_open_failed),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.error
                                )
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onClose, enabled = !state.opening) {
                            Text(tr(R.string.buddy_create_close))
                        }
                        Spacer(Modifier.weight(1f))
                        Button(
                            onClick = {
                                controller.clearOpenFailed()
                                openAttempt++
                            },
                            enabled = !state.opening
                        ) {
                            if (state.opening) {
                                CircularProgressIndicator(
                                    Modifier.size(16.dp),
                                    color = LocalContentColor.current,
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.size(8.dp))
                            }
                            Text(tr(R.string.buddy_create_open))
                        }
                    }
                } else if (state.form == null) {
                    Text(
                        createProblemText(state.issue ?: BuddyCreateProblem.NO_HOST),
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onClose) { Text(tr(R.string.buddy_create_cancel)) }
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            onClick = {
                                scope.launch {
                                    if (state.selectedHost != null) controller.reload()
                                    else controller.start(candidates)
                                }
                            },
                            enabled = !state.discovering && !state.loading
                        ) { Text(tr(R.string.buddy_create_retry)) }
                    }
                } else {
                    val form = state.form!!
                    val host = state.selectedHost!!
                    if (state.compatibleHosts.size > 1) {
                        Surface(shape = RoundedCornerShape(12.dp), color = colors.surfaceContainerHigh) {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .clickable(
                                        enabled = editable,
                                        role = Role.Button
                                    ) { devicePicker = true }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(Icons.Rounded.Computer, null, Modifier.size(21.dp),
                                    tint = colors.onSurfaceVariant)
                                Text(
                                    tr(R.string.buddy_create_device),
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    host.name.ifBlank { host.id },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Icon(Icons.Rounded.KeyboardArrowDown, null, Modifier.size(18.dp),
                                    tint = colors.onSurfaceVariant)
                            }
                        }
                    }
                    OutlinedTextField(
                        value = state.values.name,
                        onValueChange = controller::updateName,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = editable,
                        label = { Text(tr(R.string.buddy_create_name)) },
                        placeholder = { Text(tr(R.string.buddy_create_name_placeholder)) },
                        singleLine = form.nameField.kind == "text",
                        maxLines = if (form.nameField.kind == "text") 1 else 4,
                        isError = shownProblem == BuddyCreateProblem.NAME_REQUIRED ||
                            shownProblem == BuddyCreateProblem.NAME_TOO_LONG ||
                            shownProblem == BuddyCreateProblem.NAME_TAKEN,
                        shape = RoundedCornerShape(12.dp)
                    )
                    Text(
                        tr(R.string.buddy_create_avatar),
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium
                    )
                    BuddyPortraitField(
                        value = state.values.avatar,
                        enabled = editable,
                        onChange = controller::updateAvatar
                    )
                    for (field in form.extraFields) {
                        when (field.kind) {
                            "toggle" -> Row(
                                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .toggleable(
                                        value = state.values.extraToggle[field.id]
                                            ?: (form.panel.values[field.id] as? Boolean) ?: false,
                                        enabled = editable,
                                        role = Role.Switch
                                    ) { value ->
                                        controller.updateExtraToggle(field.id, value)
                                    },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(field.label, Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodyLarge)
                                Switch(
                                    checked = state.values.extraToggle[field.id]
                                        ?: (form.panel.values[field.id] as? Boolean) ?: false,
                                    onCheckedChange = null,
                                    enabled = editable
                                )
                            }
                            "select" -> {
                                val current = state.values.extraText[field.id]
                                    ?: (form.panel.values[field.id] as? String) ?: ""
                                val label = field.options[current] ?: current.ifBlank {
                                    tr(R.string.buddy_create_select_placeholder)
                                }
                                OutlinedButton(
                                    onClick = { selectField = field },
                                    enabled = editable,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("${field.label}: $label", maxLines = 2,
                                        overflow = TextOverflow.Ellipsis)
                                }
                            }
                            else -> OutlinedTextField(
                                value = state.values.extraText[field.id]
                                    ?: (form.panel.values[field.id] as? String) ?: "",
                                onValueChange = { controller.updateExtraText(field.id, it) },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = editable,
                                label = { Text(field.label) },
                                singleLine = field.kind == "text",
                                maxLines = if (field.kind == "text") 1 else 4,
                                shape = RoundedCornerShape(12.dp)
                            )
                        }
                    }
                    if (form.panel.creationModelChain != null) {
                        Text(
                            tr(R.string.buddy_create_models),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium
                        )
                        BuddyChainEditor(
                            devices = devices,
                            pc = host,
                            target = null,
                            followsDefault = state.values.followsDefault,
                            modelChain = state.values.modelChain,
                            enabled = editable,
                            onChange = controller::updateModelChain
                        )
                    }
                    if (shownProblem != null) {
                        Text(
                            createProblemText(shownProblem),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.error
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { requestClose() }, enabled = !state.busy) {
                            Text(tr(R.string.buddy_create_cancel))
                        }
                        Spacer(Modifier.weight(1f))
                        val retry = state.pending != null
                        Button(
                            onClick = { scope.launch { controller.submit() } },
                            enabled = !state.busy && !state.loading && !state.discovering &&
                                (if (retry) true else problem == null)
                        ) {
                            if (state.busy) {
                                CircularProgressIndicator(
                                    Modifier.size(16.dp),
                                    color = LocalContentColor.current,
                                    strokeWidth = 2.dp
                                )
                                Spacer(Modifier.size(8.dp))
                                Text(tr(R.string.buddy_create_creating))
                            } else {
                                Text(
                                    tr(when {
                                        retry && state.frozen -> R.string.buddy_create_retry_confirm
                                        retry -> R.string.buddy_create_retry
                                        else -> R.string.buddy_create_create
                                    })
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (devicePicker) {
        val hosts = state.compatibleHosts
        LiteAlertDialog(
            onDismissRequest = { devicePicker = false },
            title = { Text(tr(R.string.buddy_create_select_device)) },
            text = {
                Column {
                    for (pc in hosts) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(role = Role.Button) {
                                    devicePicker = false
                                    if (pc.id == state.selectedHost?.id) return@clickable
                                    val switch: () -> Unit = {
                                        scope.launch { controller.switchDevice(pc, discard = true) }
                                    }
                                    if (controller.isDirty()) discardAction = switch else switch()
                                },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = pc.id == state.selectedHost?.id,
                                onClick = null
                            )
                            Text(
                                pc.name.ifBlank { pc.id },
                                Modifier.padding(start = 10.dp).weight(1f),
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { devicePicker = false }) {
                    Text(tr(R.string.buddy_create_cancel))
                }
            }
        )
    }

    selectField?.let { field ->
        LiteAlertDialog(
            onDismissRequest = { selectField = null },
            title = { Text(field.label) },
            text = {
                Column {
                    for ((value, label) in field.options) {
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                .clickable(role = Role.Button) {
                                    controller.updateExtraText(field.id, value)
                                    selectField = null
                                },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val current = state.values.extraText[field.id]
                                ?: (state.form?.panel?.values?.get(field.id) as? String) ?: ""
                            RadioButton(selected = current == value, onClick = null)
                            Text(label, Modifier.padding(start = 10.dp).weight(1f),
                                style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { selectField = null }) {
                    Text(tr(R.string.buddy_create_cancel))
                }
            }
        )
    }

    discardAction?.let { action ->
        LiteAlertDialog(
            onDismissRequest = { discardAction = null },
            title = { Text(tr(R.string.buddy_create_unsaved_title)) },
            text = { Text(tr(R.string.buddy_create_unsaved_body)) },
            dismissButton = {
                TextButton(onClick = { discardAction = null }) {
                    Text(tr(R.string.buddy_create_keep_editing))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val run = action
                    discardAction = null
                    run()
                }) {
                    Text(tr(R.string.buddy_create_discard),
                        color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }
}
