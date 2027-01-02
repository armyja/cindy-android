package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Automation
import dev.armyja.cindylite.tasks.AutomationApi
import dev.armyja.cindylite.tasks.AutomationConfig
import dev.armyja.cindylite.tasks.AutomationDetail
import dev.armyja.cindylite.tasks.AutomationRun
import dev.armyja.cindylite.tasks.AutomationStatus
import dev.armyja.cindylite.tasks.RunStatus
import dev.armyja.cindylite.tasks.TriggerResult
import dev.armyja.cindylite.tasks.TaskReference
import dev.armyja.cindylite.tasks.canTriggerAutomation
import kotlinx.coroutines.launch
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount
import dev.armyja.cindylite.uiLanguageTag
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val colors @Composable get() = MaterialTheme.colorScheme
private val type @Composable get() = MaterialTheme.typography

@Composable
internal fun Automations(vm: LiteModel, back: () -> Unit) {
    BackHandler(onBack = back)
    key(vm.account, vm.encrypted) {
        var selected by remember { mutableStateOf(vm.computer?.id.takeUnless { vm.allDevices }) }
        var active by remember { mutableStateOf(false) }
        var revision by remember { mutableIntStateOf(0) }
        val refresh: () -> Unit = {
            vm.refreshComputers()
            revision++
        }
        LifecycleStartEffect(vm) {
            refresh()
            active = true
            onStopOrDispose { active = false }
        }
        val online = vm.computers.filter { it.enabled && it.online }.distinctBy { it.id }
        val targets = online.filter { selected == null || it.id == selected }
        val time = automationTime()
        Column(Modifier.fillMaxSize()) {
            Header(tr(R.string.automation_title), tr(R.string.automation_hint), back) {
                IconButton(onClick = refresh, enabled = active && !vm.devicesLoading) {
                    Icon(Icons.Rounded.Refresh, tr(R.string.wb_refresh))
                }
            }
            when {
                !active || vm.devicesLoading -> Notice(R.string.automation_loading)
                vm.devicesIssue != null -> Issue(vm.devicesIssue.orEmpty(), refresh)
                else -> {
                    AutomationScope(online, selected, vm.computers.firstOrNull { it.id == selected }?.name) {
                        selected = it
                    }
                    if (targets.isEmpty()) {
                        Notice(if (selected == null) R.string.automation_offline else R.string.automation_unavailable)
                    } else key(revision, selected, targets) {
                        AutomationList(vm, targets, time, refresh)
                    }
                }
            }
        }
    }
}

@Composable
private fun AutomationScope(online: List<Computer>, selected: String?, selectedName: String?, select: (String?) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val all = tr(R.string.automation_all)
    Box(Modifier.padding(horizontal = 12.dp)) {
        Surface(onClick = { open = true }, shape = RoundedCornerShape(16.dp),
            color = colors.surfaceContainer, modifier = Modifier.fillMaxWidth()) {
            Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Computer, null, Modifier.size(18.dp), colors.onSurfaceVariant)
                Text(if (selected == null) all else selectedName ?: tr(R.string.automation_missing),
                    Modifier.weight(1f), style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Icon(Icons.Rounded.KeyboardArrowDown, null)
            }
        }
        LiteDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for (pc in listOf<Computer?>(null) + online) {
                DropdownMenuItem(text = {
                    Text(pc?.name ?: all, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }, trailingIcon = {
                    if (selected == pc?.id) Icon(Icons.Rounded.Check, null, tint = colors.primary)
                }, onClick = {
                    open = false
                    select(pc?.id)
                })
            }
        }
    }
}

@Composable
private fun automationTime(): DateTimeFormatter {
    val language = uiLanguageTag()
    val zone = ZoneId.systemDefault()
    return remember(language, zone) {
        DateTimeFormatter.ofPattern(tr(R.string.automation_date), Locale.forLanguageTag(language)).withZone(zone)
    }
}

private suspend fun <T : Any> LiteModel.readOn(
    pc: Computer, link: LiteModel.AutomationLink? = null, load: suspend (AutomationApi) -> T
): T? {
    val value = try {
        withTimeoutOrNull(20_000L) {
            readAutomations(pc, link) { rpc -> withContext(Dispatchers.Default) { load(AutomationApi(rpc)) } }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    currentCoroutineContext().ensureActive()
    return value
}

@Composable
private fun AutomationList(vm: LiteModel, targets: List<Computer>, time: DateTimeFormatter, refresh: () -> Unit) {
    // One temporary relay at a time. Never reuse a schedule ID across desktop connections.
    val results = remember { mutableStateMapOf<String, List<Automation>?>() }
    var history by remember { mutableStateOf<Pair<Computer, Automation>?>(null) }
    LaunchedEffect(Unit) {
        for (pc in targets) results[pc.id] = vm.readOn(pc) { it.list() }
    }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(top = 6.dp, bottom = 16.dp)) {
        for (pc in targets) {
            val list = results[pc.id]
            if (targets.size > 1) item {
                Text(pc.name, Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
                    style = type.labelLarge, color = colors.onSurfaceVariant)
            }
            when {
                !results.containsKey(pc.id) -> item { Notice(R.string.automation_loading) }
                list == null -> item { Issue(tr(R.string.automation_error), refresh) }
                list.isEmpty() -> item { Notice(R.string.automation_empty) }
                else -> items(list, key = { "${pc.id.length}:${pc.id}${it.id}" }) { entry ->
                    AutomationRow(entry, time) { history = pc to entry }
                }
            }
        }
    }
    history?.let { (pc, schedule) ->
        key(pc.id, schedule.id) {
            AutomationPanel(vm, pc, schedule.id, schedule.name, time, null) { changed ->
                history = null
                if (changed) refresh()
            }
        }
    }
}

@Composable
private fun Notice(message: Int) {
    Text(tr(message), Modifier.padding(horizontal = 18.dp, vertical = 14.dp),
        style = type.bodySmall, color = colors.onSurfaceVariant)
}

private fun DateTimeFormatter.at(ms: Long): String = format(Instant.ofEpochMilli(ms))

@Composable
private fun AutomationRow(entry: Automation, time: DateTimeFormatter, open: () -> Unit) {
    Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        shape = RoundedCornerShape(14.dp)) {
        Row(Modifier.clickable(role = Role.Button, onClickLabel = tr(R.string.automation_open), onClick = open)
            .padding(horizontal = 14.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(entry.name ?: tr(R.string.automation_untitled), Modifier.weight(1f),
                        style = type.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    val (label, tint) = when (entry.status) {
                        AutomationStatus.ACTIVE -> R.string.automation_active to colors.secondary
                        AutomationStatus.PAUSED -> R.string.automation_paused to colors.tertiary
                        AutomationStatus.EXPIRED -> R.string.automation_expired to colors.onSurfaceVariant
                        AutomationStatus.UNKNOWN -> R.string.automation_unknown to colors.onSurfaceVariant
                    }
                    Text(tr(label), color = tint, style = type.labelMedium)
                }
                if (entry.status == AutomationStatus.ACTIVE) {
                    val next = when {
                        entry.webhook -> tr(R.string.automation_webhook)
                        entry.manual -> tr(R.string.automation_manual)
                        entry.nextAt != null -> tr(R.string.automation_next, time.at(entry.nextAt))
                        else -> tr(R.string.automation_unscheduled)
                    }
                    Text(next, style = type.bodySmall, color = colors.onSurfaceVariant)
                }
                entry.lastAt?.let {
                    Text(tr(R.string.automation_last, time.at(it)), style = type.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
                Modifier.padding(start = 4.dp).size(17.dp), colors.onSurfaceVariant)
        }
    }
}

@Composable
internal fun TaskAutomationDetail(vm: LiteModel, link: LiteModel.AutomationLink, close: () -> Unit) {
    val id = link.origin.id ?: return
    key(link) {
        AutomationPanel(vm, link.host, id, link.origin.name, automationTime(), link) { close() }
    }
}

@Composable
private fun AutomationPanel(
    vm: LiteModel, pc: Computer, id: String, label: String?, time: DateTimeFormatter,
    link: LiteModel.AutomationLink?, close: (Boolean) -> Unit
) {
    val open: ((String) -> Unit)? = if (link != null && !vm.sending && !vm.verifyingLink && vm.connected) {
        { session ->
            if (link.visit === vm.visit && vm.computer?.id == pc.id) {
                close(false)
                vm.jump(TaskReference(session, pc.id))
            }
        }
    } else null
    AutomationDetailSheet(pc.name, label, time,
        read = { limit -> vm.readOn(pc, link) { it.detail(id, limit) } },
        submit = { vm.runAutomation(pc, it, link) },
        configuration = { vm.readOn(pc, link) { it.configuration(id) } },
        openSession = open, close = close)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AutomationDetailSheet(
    deviceName: String, label: String?, time: DateTimeFormatter = automationTime(),
    read: suspend (Int) -> AutomationDetail?, submit: suspend (Automation) -> TriggerResult,
    configuration: (suspend () -> AutomationConfig?)? = null,
    openSession: ((String) -> Unit)? = null, close: (Boolean) -> Unit
) {
    var limit by remember { mutableIntStateOf(AutomationApi.INITIAL) }
    var retry by remember { mutableIntStateOf(0) }
    var snapshot by remember { mutableStateOf<AutomationDetail?>(null) }
    val schedule = snapshot?.schedule
    val rows = snapshot?.history.orEmpty()
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var confirming by remember { mutableStateOf(false) }
    var dispatching by remember { mutableStateOf(false) }
    var outcome by remember { mutableStateOf<TriggerResult?>(null) }
    val actions = rememberCoroutineScope()
    fun canSubmit() = !dispatching && outcome == null && !loading && !failed &&
        schedule != null && canTriggerAutomation(schedule.status, snapshot?.history)
    // Keep this one-shot action out of LaunchedEffect. A rotation or remote error must
    // never repeat a run. Require the user to check history before triggering again.
    if (confirming && schedule != null) LiteAlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text(tr(R.string.automation_run_confirm)) },
        text = { Text(tr(R.string.automation_run_explain, deviceName,
            schedule.name ?: tr(R.string.automation_untitled))) },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text(tr(R.string.chat_cancel)) } },
        confirmButton = { Button(enabled = canSubmit(), onClick = {
            if (!confirming || !canSubmit()) return@Button
            confirming = false
            dispatching = true
            actions.launch {
                outcome = try {
                    withTimeoutOrNull(30_000) { submit(schedule) } ?: TriggerResult.UNCONFIRMED
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    TriggerResult.UNCONFIRMED
                }
                dispatching = false
                retry++
            }
        }) { Text(tr(R.string.automation_run_now)) } })
    LaunchedEffect(limit, retry) {
        loading = true
        failed = false
        val value = read(limit)
        if (value != null) snapshot = value
        failed = value == null || value.schedule != null && value.history == null
        loading = false
    }
    val dismiss = { if (!dispatching) close(outcome != null) }
    LiteModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true, confirmValueChange = { !dispatching || it != SheetValue.Hidden })) {
        // Keep the sheet and actions still while the computer fills in the details.
        Column(Modifier.fillMaxWidth().fillMaxHeight(.84f)) {
            Header(schedule?.name ?: label ?: tr(R.string.automation_title), deviceName, dismiss) {
                IconButton(onClick = { loading = true; retry++ }, enabled = !loading && !dispatching && !confirming) {
                    Icon(Icons.Rounded.Refresh, tr(R.string.wb_refresh))
                }
            }
            LazyColumn(Modifier.fillMaxWidth().weight(1f), contentPadding = PaddingValues(bottom = 20.dp)) {
                item {
                    if (schedule != null) AutomationSummary(schedule, time, configuration)
                    Button(enabled = canSubmit() && !confirming, onClick = { if (canSubmit()) confirming = true },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp)) {
                        Icon(Icons.Rounded.PlayArrow, null, Modifier.size(19.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(tr(if (dispatching) R.string.automation_dispatching else R.string.automation_run_now))
                    }
                    outcome?.let {
                        Notice(when (it) {
                            TriggerResult.SUBMITTED -> R.string.automation_submitted
                            TriggerResult.REJECTED -> R.string.automation_rejected
                            TriggerResult.STALE -> R.string.automation_stale
                            TriggerResult.UNCONFIRMED -> R.string.automation_uncertain
                        })
                    }
                    Text(tr(R.string.automation_history), Modifier.padding(start = 18.dp, top = 14.dp, bottom = 6.dp),
                        style = type.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                items(rows, key = { it.id }) { run ->
                    RunRow(run, time, openSession?.takeUnless { dispatching || confirming || failed || loading })
                }
                item {
                    when {
                        loading -> Notice(R.string.automation_loading)
                        failed -> Issue(tr(if (schedule == null) R.string.automation_error
                            else R.string.automation_history_error)) { loading = true; retry++ }
                        schedule == null -> Notice(R.string.automation_missing_source)
                        rows.isEmpty() -> Notice(R.string.automation_no_runs)
                        rows.size == AutomationApi.MAX -> Text(trCount(R.plurals.automation_limit, AutomationApi.MAX),
                            Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                            color = colors.onSurfaceVariant, style = type.bodySmall)
                        rows.size == limit -> TextButton(
                            onClick = { loading = true; limit = AutomationApi.nextLimit(limit) },
                            enabled = !dispatching && !confirming, modifier = Modifier.fillMaxWidth(),
                        ) { Text(tr(R.string.automation_more)) }
                    }
                }
            }
        }
    }
}

internal fun cadenceLabel(cadence: String?): String? {
    val fields = cadence?.split(' ') ?: return null
    if (fields.size != 5 || fields[2] != "*" || fields[3] != "*") return cadence
    val minutes = fields[0].toIntOrNull()?.takeIf { it in 0..59 } ?: return cadence
    val hours = fields[1].toIntOrNull()?.takeIf { it in 0..23 } ?: return cadence
    val at = java.time.LocalTime.of(hours, minutes).toString()
    return when (fields.last()) {
        "*" -> tr(R.string.automation_daily, at)
        "1-5" -> tr(R.string.automation_weekdays, at)
        else -> cadence
    }
}

@Composable
private fun AutomationSummary(schedule: Automation, time: DateTimeFormatter,
                              configuration: (suspend () -> AutomationConfig?)?) {
    val state = when (schedule.status) {
        AutomationStatus.ACTIVE -> R.string.automation_active
        AutomationStatus.PAUSED -> R.string.automation_paused
        AutomationStatus.EXPIRED -> R.string.automation_expired
        AutomationStatus.UNKNOWN -> R.string.automation_unknown
    }
    val mode = when {
        schedule.webhook -> tr(R.string.automation_webhook)
        schedule.manual -> tr(R.string.automation_manual)
        else -> listOfNotNull(cadenceLabel(schedule.cadence), schedule.zone).joinToString(" · ").ifBlank { null }
    }
    Column(Modifier.padding(horizontal = 18.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        var expanded by remember(schedule.id) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(listOfNotNull(tr(state), mode, schedule.model).joinToString(" · "), Modifier.weight(1f),
                style = type.labelLarge, color = colors.primary, maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (configuration != null) TextButton(onClick = { expanded = !expanded }) {
                Text(tr(if (expanded) R.string.wb_collapse else R.string.automation_config))
            }
        }
        if (expanded && configuration != null) {
            var loaded by remember(schedule.id, schedule.updatedAt) { mutableStateOf(false) }
            var config by remember(schedule.id, schedule.updatedAt) { mutableStateOf<AutomationConfig?>(null) }
            LaunchedEffect(schedule.id, schedule.updatedAt) {
                config = configuration()
                loaded = true
            }
            val data = config
            val text = when {
                !loaded -> tr(R.string.automation_loading)
                data == null -> tr(R.string.automation_error)
                else -> listOfNotNull(data.model?.takeUnless { it == schedule.model }, data.prompt)
                    .joinToString("\n").ifBlank { tr(R.string.automation_empty_config) }
            }
            Text(text, Modifier.fillMaxWidth().background(colors.surfaceContainer, RoundedCornerShape(10.dp))
                .padding(12.dp), style = type.bodyMedium)
        }
        schedule.nextAt?.let { Text(tr(R.string.automation_next, time.at(it)), style = type.bodyMedium) }
        schedule.lastAt?.let { Text(tr(R.string.automation_last, time.at(it)), style = type.bodySmall,
            color = colors.onSurfaceVariant) }
    }
}

@Composable
private fun RunRow(run: AutomationRun, time: DateTimeFormatter, openSession: ((String) -> Unit)?) {
    val (label, tint) = when (run.status) {
        RunStatus.RUNNING -> R.string.automation_running to colors.primary
        RunStatus.SUCCESS -> R.string.automation_success to colors.secondary
        RunStatus.FAILED -> R.string.automation_failed to colors.error
        RunStatus.ABORTED -> R.string.automation_aborted to colors.tertiary
        RunStatus.INTERRUPTED -> R.string.automation_interrupted to colors.tertiary
        RunStatus.SKIPPED -> R.string.automation_skipped to colors.onSurfaceVariant
        RunStatus.UNKNOWN -> R.string.automation_unknown to colors.onSurfaceVariant
    }
    val session = run.sessionId
    val action = if (session != null && openSession != null) Modifier.clickable(
        role = Role.Button, onClickLabel = tr(R.string.automation_open_task)
    ) { openSession(session) } else Modifier
    Row(Modifier.fillMaxWidth().then(action).heightIn(min = 52.dp).padding(horizontal = 18.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(7.dp).background(tint, CircleShape))
        Column(Modifier.weight(1f)) {
            Text(run.firedAt?.let { time.at(it) } ?: tr(R.string.automation_unknown_time), style = type.bodyMedium)
            run.finishedAt?.let { end ->
                val elapsed = run.firedAt?.takeIf { it <= end }?.let { formatDuration(end - it) }
                Text(listOfNotNull(tr(R.string.automation_finished, time.at(end)), elapsed).joinToString(" · "),
                    color = colors.onSurfaceVariant, style = type.bodySmall)
            }
        }
        Text(tr(label), color = tint, style = type.labelMedium)
        if (session != null && openSession != null) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight,
            null, Modifier.size(17.dp), tint = colors.onSurfaceVariant)
    }
}
