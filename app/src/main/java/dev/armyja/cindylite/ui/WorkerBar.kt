package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Groups
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.LiteModel
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.TeamApi
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerPreview
import dev.armyja.cindylite.tasks.WorkerTarget
import dev.armyja.cindylite.tasks.executionSessionId
import dev.armyja.cindylite.tasks.resolveOrcaSenders
import dev.armyja.cindylite.tasks.visibleWorkerHistory
import dev.armyja.cindylite.tr

internal data class WorkerBarSummary(
    val total: Int,
    val running: Int,
    val errors: Int,
    val remote: Int
)

internal fun workerBarSummary(workers: List<WorkerMember>): WorkerBarSummary = WorkerBarSummary(
    total = workers.size,
    running = workers.count { it.status == "running" },
    errors = workers.count { it.status == "error" },
    remote = workers.count { it.isRemoteMember() }
)

internal fun WorkerMember.isRemoteMember(): Boolean =
    target is WorkerTarget.Remote || target is WorkerTarget.Unavailable || deviceId != null

internal fun workerBarVisible(workers: List<WorkerMember>, visible: Boolean): Boolean = visible

internal enum class BarFit { FULL, COMPACT, STACKED }

internal fun floatingBarsFit(available: Dp, full: Dp, compact: Dp, metrics: Dp): BarFit = when {
    full + metrics + 8.dp <= available -> BarFit.FULL
    compact + metrics + 8.dp <= available -> BarFit.COMPACT
    else -> BarFit.STACKED
}

@Composable
private fun workerLabelStyle() = LocalTextStyle.current.copy(
    fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium
)

private fun compactWorkerLabel(summary: WorkerBarSummary) =
    tr(R.string.worker_bar_compact, summary.running, summary.total)

/** Keep a stable time/rate budget even before the first token. No timer reads in the timeline. */
@Composable
internal fun rememberBarFit(available: Dp, workers: List<WorkerMember>): BarFit {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val workerStyle = workerLabelStyle()
    val rateStyle = turnLabelStyle()
    val summary = workerBarSummary(workers)
    val full = workerBarLabel(summary)
    val compact = compactWorkerLabel(summary)
    val duration = formatDuration(3_599_000L)
    val rate = tr(R.string.chat_token_rate, "99.9")
    return remember(measurer, density, available, workerStyle, rateStyle, full, compact, duration, rate) {
        with(density) {
            // WorkerStrip's icon, arrow, gap and padding. TurnReadout's padding and separator.
            fun workerWidth(label: String) = measurer.measure(label, workerStyle, maxLines = 1).size.width.toDp() + 61.dp
            fun rateWidth(label: String) = measurer.measure(label, rateStyle, maxLines = 1).size.width.toDp()
            val metrics = rateWidth(duration) + rateWidth("·") + rateWidth(rate) + 36.dp
            floatingBarsFit(available, workerWidth(full), workerWidth(compact), metrics)
        }
    }
}

internal fun floatingBarsHeight(
    hasCollab: Boolean,
    hasMetrics: Boolean,
    singleRow: Boolean,
    pillHeight: Dp,
    gap: Dp
): Dp = when {
    !hasCollab && !hasMetrics -> 0.dp
    hasCollab && hasMetrics && !singleRow -> pillHeight * 2 + gap
    else -> pillHeight
}

internal fun workerBarLabel(summary: WorkerBarSummary): String =
    tr(R.string.worker_bar_lead, summary.total, summary.running)

/** Full status for semantics and the member panel; the compact pill stays short. */
internal fun workerBarDescription(summary: WorkerBarSummary): String = buildList {
    add(workerBarLabel(summary))
    if (summary.errors > 0) add(tr(R.string.worker_bar_error_suffix, summary.errors))
    if (summary.remote > 0) add(tr(R.string.worker_bar_remote_suffix, summary.remote))
}.joinToString(" · ")

internal fun workerModelLabel(worker: WorkerMember): String {
    val model = worker.model?.takeIf { it.isNotBlank() }
    val engine = teamEngineName(worker.agent).takeIf { it.isNotBlank() }
    return model ?: engine ?: worker.agent.ifBlank { workerRoleName(worker.role) }
}

internal fun workerDeviceLabel(worker: WorkerMember, localDeviceName: String?): String {
    if (worker.isRemoteMember()) {
        val name = worker.deviceName?.takeIf { it.isNotBlank() }
        return if (name != null) tr(R.string.worker_remote_device, name)
        else tr(R.string.worker_bar_other_device)
    }
    return localDeviceName?.takeIf { it.isNotBlank() } ?: tr(R.string.worker_bar_local_device)
}

/** Compact collaboration pill. It stays available while loading, disconnected or degraded. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkerBar(
    workers: List<WorkerMember>,
    selectedWorkerId: String?,
    enabled: Boolean,
    visible: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    controller: LiteModel? = null,
    onOpen: (WorkerMember) -> Unit
) {
    if (!workerBarVisible(workers, visible)) return
    val colors = MaterialTheme.colorScheme
    val summary = workerBarSummary(workers)
    val label = if (compact) compactWorkerLabel(summary) else workerBarLabel(summary)
    val description = workerBarDescription(summary)
    var sheet by remember { mutableStateOf(false) }
    var sheetBusy by remember { mutableStateOf(false) }
    LaunchedEffect(sheet) { if (!sheet) sheetBusy = false }
    val vm = controller
    val panelTask = vm?.selected
    val panelRpc = vm?.sessionRpc
    WorkerStrip(
        label = label,
        description = description,
        onClick = { sheet = true },
        enabled = true,
        modifier = modifier,
        leadingTint = if (summary.errors > 0) colors.error else colors.onSurfaceVariant
    )
    if (sheet) {
        LiteModalBottomSheet(
            onDismissRequest = { if (!sheetBusy) sheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ) {
            key(panelRpc, panelTask?.id, panelTask?.agent, panelTask?.workingDir, panelTask?.model, vm?.computer?.id) {
                val api = remember(panelRpc, panelTask?.id, vm?.computer?.id) {
                    if (vm != null && panelRpc != null && panelTask != null)
                        TeamApi(panelRpc, vm.computer?.id, vm::readTeamModels, vm::teamFavorites)
                    else null
                }
                TeamPanelContent(
                    api = api,
                    task = panelTask,
                    fallbackWorkers = workers,
                    localDeviceName = vm?.computer?.name,
                    connected = enabled,
                    associated = {
                        vm != null && panelTask != null &&
                            vm.selected?.id == panelTask.id &&
                            vm.selected?.orcaRole == "lead" &&
                            vm.sessionRpc === panelRpc
                    },
                    onOpenWorker = { worker ->
                        sheet = false
                        sheetBusy = false
                        onOpen(worker)
                    },
                    onChanged = {
                        vm?.refreshHistory(quiet = true)
                        val current = vm?.selected
                        if (current?.id == panelTask?.id && current?.orcaRole == "lead")
                            vm.ensureWorkers(current)
                    },
                    onEnded = {
                        sheet = false
                        sheetBusy = false
                    },
                    showManagement = vm != null && panelTask != null,
                    onWritingChange = { sheetBusy = it }
                )
            }
        }
    }
}

@Composable
private fun WorkerStrip(
    label: String,
    description: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    leadingTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    leading: ImageVector = Icons.Rounded.Groups,
    trailing: ImageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight
) {
    val colors = MaterialTheme.colorScheme
    val pillHeight = sessionPillHeight(LocalDensity.current)
    Surface(
        modifier = modifier.height(pillHeight),
        shape = CircleShape,
        color = colors.timelinePill
    ) {
        Box(
            Modifier.fillMaxHeight()
                .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
                .semantics { contentDescription = description }
                .padding(start = 10.dp, end = 8.dp)
        ) {
            Row(
                Modifier.align(Alignment.CenterStart).padding(end = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(leading, null, Modifier.size(17.dp), tint = leadingTint)
                Text(
                    label,
                    style = workerLabelStyle(),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = colors.onSurface
                )
            }
            Icon(
                trailing, null, Modifier.align(Alignment.CenterEnd).size(17.dp),
                tint = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun WorkerPreviewScreen(
    preview: WorkerPreview,
    workers: List<WorkerMember>,
    onBack: () -> Unit,
    onOlder: () -> Unit,
    onRetry: () -> Unit,
    controller: LiteModel? = null
) {
    BackHandler(onBack = onBack)
    val colors = MaterialTheme.colorScheme
    val table = remember(workers, preview.worker.id) {
        workers.ifEmpty { listOf(preview.worker) }
    }
    val messages = remember(preview.messages, preview.failurePreview, preview.issue, preview.suspended,
        preview.loading, table, preview.worker.id, preview.liveId, preview.live.isNotEmpty()) {
        val ownName = workerDisplayName(preview.worker)
        resolveOrcaSenders(preview.visibleWorkerHistory(), table).map { row ->
            when (row.role) {
                "assistant" -> if (row.author.isNullOrBlank()) row.copy(author = ownName) else row
                "lead" -> if (row.author.isNullOrBlank()) row.copy(author = tr(R.string.orca_sender_lead)) else row
                "worker" -> if (row.author.isNullOrBlank()) row.copy(author = tr(R.string.orca_sender_worker)) else row
                else -> row
            }
        }
    }
    val composerFocus = remember(preview.worker.id) { ComposerFocus() }
    CompositionLocalProvider(LocalChatVisit provides null) {
        Column(
            Modifier.fillMaxSize().background(colors.background).composerPane(composerFocus)
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Final)
                            event.changes.forEach { if (!it.isConsumed) it.consume() }
                        }
                    }
                }
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.worker_back_to_lead),
                        Modifier.size(20.dp), tint = colors.primary
                    )
                }
                Text(
                    preview.title.takeIf { it.isNotBlank() } ?: workerDisplayName(preview.worker),
                    Modifier.weight(1f).padding(start = 2.dp, end = 8.dp),
                    fontSize = 15.sp,
                    lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = colors.onSurface
                )
                val status = workerStatusText(preview.worker.status)
                val tint = workerStatusTint(preview.worker.status)
                Row(
                    Modifier.padding(end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Box(Modifier.size(7.dp).background(tint, CircleShape))
                    Text(status, fontSize = 11.sp, lineHeight = 15.sp, color = tint, maxLines = 1)
                }
            }
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
            val issue = preview.issue
            if (issue != null && messages.isEmpty()) {
                Column(
                    Modifier.fillMaxWidth().weight(1f).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(issue, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.heightIn(min = 6.dp))
                    TextButton(onClick = onRetry) { Text(tr(R.string.worker_retry)) }
                }
            } else {
                Timeline(
                    messages = messages,
                    live = preview.live,
                    running = preview.running && preview.connected && !preview.suspended,
                    loading = preview.loading,
                    hasOlder = preview.hasOlder,
                    connected = preview.connected && !preview.suspended && issue == null,
                    onOlder = onOlder,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    entrance = null,
                    controller = null,
                    cursor = preview.cursor,
                    historyBusy = preview.historyBusy,
                    failed = issue != null,
                    room = null,
                    liveCard = null,
                    liveMessageId = preview.liveId,
                    stateKey = preview.leadSessionId + "/" + preview.worker.id,
                    workers = table,
                    workerTimeline = true,
                    olderFailed = preview.cursor != null && preview.cursor == preview.failedBefore,
                    workReader = controller?.historyWorkReader(preview.token),
                    workerToken = preview.token
                )
                if (issue != null) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(issue, Modifier.weight(1f), color = colors.error,
                            style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = onRetry, enabled = preview.connected && !preview.suspended) {
                            Text(tr(R.string.worker_retry))
                        }
                    }
                }
            }
            if (controller != null && issue == null && preview.connected && !preview.suspended) {
                val state = controller.workerQuestions
                val session = preview.target.executionSessionId()
                val host = when (val target = preview.target) {
                    is WorkerTarget.Local -> controller.computer
                    is WorkerTarget.Remote -> controller.computers.singleOrNull { it.id == target.deviceId && it.online }
                    is WorkerTarget.Unavailable -> null
                }
                if (state != null && session != null && host != null && host.enabled) {
                    SessionInteractions(
                        state, session, host.name, controller.connected && !controller.sending,
                        allowSetup = true
                    ) { action -> controller.submitInteraction(state, action) }
                }
            }
            WorkerStrip(
                label = tr(R.string.worker_bar_worker),
                description = tr(R.string.worker_bar_worker) + " · " + if (preview.loading && preview.messages.isEmpty()) {
                    tr(R.string.worker_loading)
                } else {
                    workerStatusText(preview.worker.status)
                },
                onClick = onBack,
                modifier = Modifier.padding(start = 10.dp, top = 4.dp, bottom = 6.dp)
            )
            if (controller != null) Column(Modifier.composerEditor(composerFocus)) { WorkerIntervention(controller, preview) }
        }
    }
}

internal fun workerRoleName(role: String): String = when (role) {
    "developer" -> tr(R.string.worker_role_developer)
    "reviewer" -> tr(R.string.worker_role_reviewer)
    "tester" -> tr(R.string.worker_role_tester)
    else -> role.ifBlank { tr(R.string.worker_role_developer) }
}

internal fun workerDisplayName(worker: WorkerMember): String {
    val base = workerRoleName(worker.role)
    return if (worker.label.isNotBlank() && worker.label != worker.role) "$base #${worker.label}" else base
}

internal fun workerStatusText(status: String): String = when (status) {
    "running" -> tr(R.string.worker_status_running)
    "done" -> tr(R.string.worker_status_done)
    "error" -> tr(R.string.worker_status_error)
    "idle" -> tr(R.string.worker_status_idle)
    else -> tr(R.string.worker_status_unknown)
}

@Composable
internal fun workerStatusTint(status: String): Color = when (status) {
    "running" -> MaterialTheme.colorScheme.primary
    "done" -> MaterialTheme.colorScheme.secondary
    "error" -> MaterialTheme.colorScheme.error
    else -> MaterialTheme.colorScheme.onSurfaceVariant
}
