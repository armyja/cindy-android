package dev.armyja.cindylite.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.material.icons.rounded.Check
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tasks.HistoryWork
import dev.armyja.cindylite.tasks.WorkReader
import dev.armyja.cindylite.tasks.removeAssistantImageMarkup
import kotlinx.coroutines.flow.StateFlow
import dev.armyja.cindylite.tasks.CardSegment
import dev.armyja.cindylite.tasks.cardSegments
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.ToolCall
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.UsageSource
import dev.armyja.cindylite.tasks.TaskMenuAction
import dev.armyja.cindylite.tasks.WorkerDispatch
import dev.armyja.cindylite.tasks.WorkerMember
import dev.armyja.cindylite.tasks.WorkerPreview
import dev.armyja.cindylite.tasks.taskLink
import dev.armyja.cindylite.tasks.workerDispatches
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.flow.first

internal class SendEntrance(val key: String) {
    val progress = Animatable(0f)
}

private class ToolAnchor(val key: String, val offset: Int)

/** Reserve the activity pill for the whole running turn, even before its start time arrives. */
internal fun floatingMetricsVisible(
    floatingAllowed: Boolean,
    hasRateSlot: Boolean,
    hasController: Boolean,
    running: Boolean,
    needsInput: Boolean
): Boolean = floatingAllowed &&
    (hasRateSlot || (hasController && running && !needsInput))

/** In a reversed list info.offset is the card bottom; visibility uses the card top. */
internal fun cardTopVisible(
    itemOffset: Int,
    itemSize: Int,
    viewportStartOffset: Int,
    viewportEndOffset: Int
): Boolean {
    val top = itemOffset + itemSize
    return top in viewportStartOffset..viewportEndOffset
}

internal data class CardScrollAnchor(val index: Int, val offset: Int)

/**
 * Anchor a report/dispatch toggle to the stable item above it in the reversed list in the same
 * state update (no post-layout frame compensation). Collapsing from a scrolled position where
 * the header is off-screen brings the collapsed card itself into view instead of jumping away.
 */
internal fun cardScrollAnchor(
    infoIndex: Int,
    infoOffset: Int,
    infoSize: Int,
    totalItems: Int,
    expanded: Boolean,
    topVisible: Boolean
): CardScrollAnchor {
    val total = totalItems.coerceAtLeast(1)
    val index = infoIndex.coerceIn(0, total - 1)
    if (expanded || topVisible) {
        val neighbor = (index + 1).coerceAtMost(total - 1)
        return CardScrollAnchor(neighbor, -(infoOffset + infoSize))
    }
    return CardScrollAnchor(index, 0)
}

@Composable
fun ChatScreen(
    task: Task,
    messages: List<Message>,
    live: String,
    draft: String,
    connected: Boolean,
    sending: Boolean,
    loading: Boolean,
    hasOlder: Boolean,
    onDraft: (String) -> Unit,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onOlder: () -> Unit,
    onSend: () -> Unit,
    onStop: () -> Unit,
    deviceName: String = "",
    readOnly: Boolean = false,
    readOnlyHint: String = tr(R.string.chat_readonly),
    taskController: dev.armyja.cindylite.LiteModel? = null,
    taskTools: Boolean = taskController != null,
    group: dev.armyja.cindylite.Conversations? = null,
    historyCursor: String? = taskController?.historyCursor ?: messages.firstOrNull()?.id,
    historyBusy: Boolean = taskController?.historyBusy ?: loading,
    failed: Boolean = taskController?.issue != null,
    liveCard: StateFlow<String?>? = taskController?.reply?.openCard,
    liveMessageId: String? = taskController?.liveId,
    workers: List<WorkerMember>? = null,
    workerPreview: WorkerPreview? = null,
    onOpenWorker: ((WorkerMember) -> Unit)? = null,
    onCloseWorker: (() -> Unit)? = null,
    onOlderWorker: (() -> Unit)? = null,
    onRetryWorker: (() -> Unit)? = null,
    rateSlot: (@Composable (Modifier) -> Unit)? = null
) {
    val shownPreview = (workerPreview ?: taskController?.workerPreview)?.takeIf { it.leadSessionId == task.id }
    val shownWorkers = workers ?: taskController?.leadWorkers.orEmpty()
    val covered = shownPreview != null
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(covered) { if (covered) focusManager.clearFocus() }
    val parentCovered = LocalConversationCovered.current
    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize().then(
                if (covered) Modifier
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Final)
                                event.changes.forEach { if (!it.isConsumed) it.consume() }
                            }
                        }
                    }
                    .clearAndSetSemantics {} else Modifier
            )
        ) {
        CompositionLocalProvider(LocalConversationCovered provides (parentCovered || covered)) {
    key(task.id) {
    val openWorker: ((WorkerMember) -> Unit)? = onOpenWorker ?: taskController?.let { vm -> { item: WorkerMember -> vm.openWorker(item) } }
    val topicOnly = group?.target?.group?.topicMode == true && group.thread == null &&
        group.editing == null && !group.composingTopic
    val floatingAllowed = !readOnly && !topicOnly
    val showCollab = floatingAllowed && openWorker != null && task.orcaRole == "lead"
    val showMetrics = floatingMetricsVisible(
        floatingAllowed = floatingAllowed,
        hasRateSlot = rateSlot != null,
        hasController = taskController != null,
        running = task.running,
        needsInput = task.needsInput
    )
    LaunchedEffect(task.id, task.orcaRole, connected) {
        if (task.orcaRole == "lead") taskController?.ensureWorkers(task)
    }
    var confirmStop by remember(task.running, readOnly) { mutableStateOf(false) }
    val motion = LocalMotion.current
    var sends by remember { mutableIntStateOf(0) }
    // onSend appends the optimistic message synchronously. Only a local tap can
    // arm an entrance, so history refresh, recycling and confirmation never replay it.
    var entrance by remember(sends) {
        val outgoing = messages.lastOrNull()?.takeIf {
            motion && sends > 0 && it.role == "user" && it.id.startsWith("pending/")
        }
        mutableStateOf(outgoing?.let { SendEntrance(it.id + "/0") })
    }
    LaunchedEffect(entrance, motion) {
        val active = entrance ?: return@LaunchedEffect
        if (motion) active.progress.animateTo(1f, spring(
            dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 510f
        ))
        entrance = null
    }
    val composerFocus = remember { ComposerFocus() }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).composerPane(composerFocus)) {
        val titleRpc = taskController?.sessionRpc?.takeIf { connected && !readOnly && taskTools }
        var renaming by remember(task.id, titleRpc) { mutableStateOf(false) }
        val controller = taskController?.takeIf { taskTools && !it.readingBuddy && !it.verifyingLink }
        var details by remember(task.id, controller?.computer?.id) { mutableStateOf(false) }
        val indexRpc = controller?.sessionRpc?.takeIf { connected && !covered }
        var indexOpen by remember(task.id, indexRpc, controller?.visit, task.clearedAt) { mutableStateOf(false) }
        if (indexOpen && indexRpc != null) {
            HistoryIndexSheet(task, indexRpc, messages, { indexOpen = false }) { clientId ->
                indexOpen = false
                controller.focusHistoryTurn(task.id, indexRpc, clientId)
            }
        }
        val rename: (() -> Unit)? = if (titleRpc == null) null else ({ renaming = true })
        if (group != null) RoomHeader(group, onBack, onRefresh)
        else ChatHeader(task, deviceName, onBack, { details = true }, rename)
        if (details) {
            key(task.id, controller?.sessionRpc, task.providerId, task.agent, task.model, task.archived) {
                var usage by remember(connected) { mutableStateOf<UsageSource?>(null) }
                var quotaLoading by remember(connected) { mutableStateOf(connected && controller != null && !task.archived) }
                var model by remember { mutableStateOf<ModelOption?>(null) }
                if (controller != null && connected && !task.archived) {
                    LaunchedEffect(Unit) {
                        try { usage = controller.menuUsage(task) } catch (_: Exception) { ensureActive() }
                        quotaLoading = false
                    }
                    LaunchedEffect(Unit) {
                        try { model = controller.models().firstOrNull { it.current } }
                        catch (_: Exception) { ensureActive() }
                    }
                }
                val active = controller?.takeUnless { task.archived }
                TaskOptionsSheet(task, deviceName, connected, { details = false },
                    onHistory = if (indexRpc != null) ({ indexOpen = true }) else null,
                    onRename = rename,
                    onPin = active?.let { { it.pinFromMenu(task) } },
                    onArchive = controller?.let { vm -> {
                        vm.menuAction(task, if (task.archived) TaskMenuAction.RESTORE else TaskMenuAction.ARCHIVE)
                    } },
                    onDelete = controller?.let { { it.menuAction(task, TaskMenuAction.DELETE) } },
                    archived = task.archived, link = controller?.computer?.id?.let { taskLink(task.id, it) },
                    usage = usage, model = model, busy = sending, quotaLoading = quotaLoading)
            }
        }
        if (renaming && titleRpc != null) {
            TaskTitleDialog(task, titleRpc, { title ->
                taskController.titleSaved(titleRpc, task.id, title)
            }, { renaming = false })
        }
        val queue = taskController?.queueState?.snapshot?.takeIf { it.sessionId == task.id && !readOnly }
        val outgoing = taskController?.sendingInput?.takeIf { it.sessionId == task.id && !readOnly }
        val entries = remember(queue, outgoing) {
            val pending = queue?.entries.orEmpty()
            if (outgoing != null && pending.none { it.clientId == outgoing.clientId }) pending + outgoing else pending
        }
        val timeline = remember(messages, entries) {
            if (entries.isEmpty()) messages else {
                // Match persisted and temporary rows by their real message clientId so an
                // optimistic Worker/Lead copy never appears beside its queued entry.
                val ids = entries.mapNotNullTo(hashSetOf()) { entry ->
                    entry.clientId.takeIf { it.isNotBlank() }
                }
                messages.filterNot { message ->
                    message.clientId.isNotBlank() && message.clientId in ids
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val density = LocalDensity.current
            val pillHeight = sessionPillHeight(density)
            val available = (maxWidth - 24.dp).coerceAtLeast(0.dp)
            val fit = if (showCollab && showMetrics) rememberBarFit(available, shownWorkers) else BarFit.FULL
            val singleRow = fit != BarFit.STACKED
            val barHeight = floatingBarsHeight(showCollab, showMetrics, singleRow, pillHeight, 6.dp)
            val reserved = if (barHeight > 0.dp) barHeight + 12.dp else 0.dp
            Timeline(
                remember(timeline, shownWorkers) {
                    dev.armyja.cindylite.tasks.resolveOrcaSenders(timeline, shownWorkers)
                }, live, connected && task.running && !task.needsInput, loading, hasOlder, connected, onOlder,
                Modifier.fillMaxSize(), if (motion) entrance else null, taskController,
                historyCursor, historyBusy, failed, group, liveCard, liveMessageId, task.id, shownWorkers,
                bottomInset = reserved, replyWidth = available
            )
            if (showCollab || showMetrics) {
                Box(
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    val collaboration: @Composable () -> Unit = {
                        WorkerBar(
                            workers = shownWorkers,
                            selectedWorkerId = (workerPreview ?: taskController?.workerPreview)?.worker?.id,
                            enabled = connected && taskController?.verifyingLink != true,
                            visible = task.orcaRole == "lead",
                            compact = fit == BarFit.COMPACT,
                            controller = taskController
                        ) { openWorker?.invoke(it) }
                    }
                    if (singleRow) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = when {
                                showCollab && showMetrics -> Arrangement.SpaceBetween
                                showMetrics -> Arrangement.End
                                else -> Arrangement.Start
                            },
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (showCollab) collaboration()
                            if (showMetrics) Box(
                                Modifier.padding(start = if (showCollab) 8.dp else 0.dp),
                                contentAlignment = Alignment.CenterEnd
                            ) {
                                SessionRateSlot(rateSlot, task, taskController, connected)
                            }
                        }
                    } else {
                        Column(
                            Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            collaboration()
                            Box(
                                Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.CenterEnd
                            ) {
                                SessionRateSlot(rateSlot, task, taskController, connected)
                            }
                        }
                    }
                }
            }
        }
        if (!readOnly && group?.target?.group?.topicMode == true && group.thread == null &&
            group.editing == null && !group.composingTopic) {
            TextButton(group::startTopic, Modifier.fillMaxWidth(), enabled = connected && !sending) {
                Text(tr(R.string.group_panel_new))
            }
        } else if (readOnly) {
            Text(
                readOnlyHint,
                Modifier.align(Alignment.CenterHorizontally).padding(vertical = 6.dp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            if (taskController != null) {
                taskController.questions?.let { state ->
                    SessionInteractions(
                        state, task.id, deviceName, connected && !sending && !task.archived,
                        allowSetup = controller != null, visible = !covered
                    ) { action -> taskController.submitInteraction(state, action) }
                }
                QueuePanel(task.id, entries, !connected || sending, taskController::steer,
                    taskController::cancelQueued, queue?.running ?: task.running, queue?.paused == true,
                    taskController::resumeQueue, taskController::editQueued,
                    shownWorkers, taskController::toggleQueueHold, taskController::moveQueueFirst)
            }
            val submit = {
                onSend()
                if (motion) sends++
                Unit
            }
            Column(Modifier.composerEditor(composerFocus)) {
                if (taskTools) TaskComposer(taskController, task, draft, connected, sending, onDraft,
                    submit, { confirmStop = true })
                else if (group?.target?.actor != null && group.editing == null) BuddyComposer(group, connected, sending, submit)
                else Composer(draft, connected, sending, task.running, onDraft, submit, group) { confirmStop = true }
            }
        }
    }
    if (confirmStop) {
        LiteAlertDialog(
            onDismissRequest = { confirmStop = false },
            title = { Text(tr(R.string.chat_stop_title)) },
            text = { Text(tr(R.string.chat_stop_description)) },
            dismissButton = { TextButton(onClick = { confirmStop = false }) { Text(tr(R.string.chat_cancel)) } },
            confirmButton = {
                TextButton(onClick = { confirmStop = false; onStop() }, enabled = connected) {
                    Text(tr(R.string.chat_stop), color = MaterialTheme.colorScheme.error)
                }
            }
        )
    }
    }
        }
        }
        if (shownPreview != null) {
            WorkerPreviewScreen(
                preview = shownPreview,
                workers = shownWorkers,
                onBack = onCloseWorker ?: { taskController?.closeWorkerPreview(); Unit },
                onOlder = onOlderWorker ?: { taskController?.refreshWorker(older = true); Unit },
                onRetry = onRetryWorker ?: { taskController?.retryWorker(); Unit },
                controller = taskController
            )
        }
    }
}

@Composable
private fun SessionRateSlot(
    rateSlot: (@Composable (Modifier) -> Unit)?,
    task: Task,
    taskController: dev.armyja.cindylite.LiteModel?,
    connected: Boolean
) {
    if (rateSlot != null) rateSlot(Modifier)
    else if (taskController != null) TurnActivity(task, taskController, connected)
}

@Composable
private fun ChatHeader(
    task: Task, deviceName: String, onBack: () -> Unit, onDetails: () -> Unit, rename: (() -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.chat_back_to_tasks)) }
        Column(Modifier.weight(1f).padding(vertical = 3.dp)) {
            val edit = rememberUpdatedState(rename)
            val titleTarget = if (rename == null) Modifier else Modifier.fillMaxWidth()
                .semantics { onClick(tr(R.string.chat_edit_title)) { edit.value?.invoke(); true } }
                .pointerInput(task.id) { detectTapGestures(onDoubleTap = { edit.value?.invoke() }) }
            Text(task.title, modifier = titleTarget, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (deviceName.isNotBlank()) HeaderPill(deviceName, Modifier, true)
        }
        IconButton(onClick = onDetails) {
            Icon(Icons.Rounded.MoreHoriz, tr(R.string.chat_details_refresh), Modifier.size(22.dp))
        }
    }
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
}

@Composable
private fun HeaderPill(value: String, modifier: Modifier, device: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(modifier.background(colors.surfaceContainerHigh, CircleShape)
        .padding(horizontal = 5.dp, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
        if (device) {
            Icon(Icons.Rounded.Computer, null, Modifier.size(12.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(3.dp))
        }
        Text(value, color = colors.onSurfaceVariant, fontSize = 11.sp, lineHeight = 15.sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun Timeline(
    messages: List<Message>, live: String, running: Boolean, loading: Boolean, hasOlder: Boolean,
    connected: Boolean, onOlder: () -> Unit, modifier: Modifier, entrance: SendEntrance?,
    controller: dev.armyja.cindylite.LiteModel?, cursor: String?, historyBusy: Boolean, failed: Boolean,
    room: dev.armyja.cindylite.Conversations?, liveCard: StateFlow<String?>?, liveMessageId: String?,
    stateKey: String = "", workers: List<WorkerMember> = emptyList(), bottomInset: Dp = 0.dp,
    replyWidth: Dp = 0.dp, workerTimeline: Boolean = false,
    olderFailed: Boolean = controller?.olderReadFailed == true,
    workReader: WorkReader? = controller?.historyWorkReader(),
    workerToken: Long? = null
) {
    val reading = LocalChatVisit.current?.reading
    var expanded by remember(stateKey) { mutableStateOf(reading?.expanded.orEmpty()) }
    var reportOverrides by remember(stateKey) { mutableStateOf<Map<String, Boolean>>(emptyMap()) }
    var reportReveal by remember(stateKey) { mutableStateOf<String?>(null) }
    var automation by remember(controller?.visit, controller?.account, controller?.encrypted, stateKey) {
        mutableStateOf<dev.armyja.cindylite.LiteModel.AutomationLink?>(null)
    }
    val openAutomation: ((Part) -> Unit)? =
        if (controller != null && room == null && !controller.readingBuddy) {
            { row -> row.automation?.let { automation = controller.automationLink(row.key.substringBeforeLast('/'), it) } }
        } else null
    if (controller != null) automation?.let { link ->
        TaskAutomationDetail(controller, link) { automation = null }
    }
    val locales = LocalConfiguration.current.locales
    val projection = remember(stateKey, locales, workerTimeline) { TimelineHistory(workerTimeline) }
    val anchorId = controller?.targetMessage
    val searchQuery = controller?.searchQuery
    val target = remember(messages, anchorId, searchQuery) {
        messages.linkedMessage(anchorId, search = searchQuery != null)
    }
    val columns = if (replyWidth <= 0.dp) 0 else with(LocalDensity.current) {
        (replyWidth / 15.sp.toDp() * 2).toInt().coerceIn(20, 240)
    }
    val groupChat = room?.target?.group != null
    val slices = remember(messages, expanded, projection, workers, columns, target?.id, groupChat, room) {
        projection.project(messages, expanded, workers, if (groupChat) 0 else columns,
            target?.id, chatColumns = if (room != null) columns else 0)
    }
    val groupLines = if (groupChat) room?.groupLines else null
    val projected = if (groupLines == null) slices else remember(slices, groupLines) {
        slices.withGroupLines(groupLines)
    }
    val history = key(stateKey, controller?.visit, controller?.sessionRpc, controller?.selected?.clearedAt,
        workerToken, connected, locales) { expandedWorkRows(projected, expanded) }
    // Keep an active transfer alive when its row scrolls off screen.
    val transfers = if (controller != null && remember(history) { history.any { it.delivery != null } }) {
        key(controller.visit) { rememberFileTransfers(controller) }
    } else null
    // Restore before the first layout. Scrolling after the screen is visible flashes the latest message.
    val restored = remember(reading) { reading?.restore(history.size) { history[it].key } }
    val state = rememberLazyListState(restored?.first ?: 0, restored?.second ?: 0)
    val taskPaths = if (!workerTimeline && room == null) LocalTaskPaths.current else null
    val threshold = with(LocalDensity.current) { 64.dp.roundToPx() }
    val nearEnd by remember(state, threshold) {
        derivedStateOf { state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset <= threshold }
    }
    val atEnd by remember(state) {
        derivedStateOf { state.firstVisibleItemIndex == 0 && state.firstVisibleItemScrollOffset == 0 }
    }
    val scrolling = state.isScrollInProgress
    var follow by remember { mutableStateOf(restored == null) }
    var pinned by remember { mutableStateOf<ToolAnchor?>(null) }
    DisposableEffect(state, reading) {
        onDispose {
            if (reading != null) {
                val first = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex }
                reading.save(first?.key as? String, state.firstVisibleItemScrollOffset, follow && nearEnd, expanded)
            }
        }
    }
    // The open end is item 0. Native layout keeps it pinned as a reply grows and the IME
    // changes the viewport. Stable keys hold the reader's place when older rows arrive.
    LaunchedEffect(state) {
        var wasScrolling = false
        snapshotFlow { state.isScrollInProgress to atEnd }.collect { (moving, bottom) ->
            if (moving) pinned = null
            if (moving || wasScrolling) follow = bottom
            wasScrolling = moving
        }
    }
    var detailId by remember { mutableStateOf<String?>(null) }
    var selection by remember { mutableStateOf<Pair<MessageSelection, Revision?>?>(null) }
    val showSelection = remember { { value: MessageSelection, action: Revision? -> selection = value to action } }
    selection?.let { (snapshot, action) ->
        val close = { selection = null }
        if (action == null) FullMessageSelection(snapshot, close)
        else if (controller != null && room == null && !controller.readingBuddy && snapshot.rowId != null) {
            MessageRevisionActions(controller, snapshot, hasOlder, action, close)
        }
    }
    if (detailId != null) {
        val entry = history.firstOrNull { it.key == detailId }
        val call = entry?.tool
        if (call != null) {
            // Resolve the current range at the tap. Unchanged rows survive live work revisions.
            val work = entry.workGroup?.let { group -> history.firstOrNull { it.key == group }?.work }
            val read: (suspend (ToolCall) -> ToolCall)? = when {
                work != null && workReader != null -> { current -> workReader.details(work, current) }
                controller != null && entry.workGroup == null -> controller::toolDetails
                else -> null
            }
            ToolDetailSheet(call, read, connected) { detailId = null }
        } else LaunchedEffect(Unit) { detailId = null }
    }
    val chunks = remember { StreamChunks() }
    val cardCache = remember { CardLayoutCache() }
    val segments = remember(live) { cardSegments(live) }
    val liveCopy = rememberUpdatedState(remember(live, locales) {
        if (segments.isEmpty()) live else segments.copyText()
    })
    // When the host supplies a persistent message id, the same lazy item can survive
    // the switch from streaming to history. Never share a slot with an existing row.
    val persistId = remember(messages, liveMessageId, segments.isEmpty()) {
        liveMessageId?.takeIf { id ->
            segments.isNotEmpty() && id.isNotBlank() && messages.none { it.id == id }
        }
    }
    val stream = remember(live, locales, persistId) {
        if (segments.isEmpty()) chunks.update(live)
        else buildList<Part> {
            richParts(Message(persistId ?: "stream", "assistant", live, 0), segments, streaming = true)
        }.asReversed()
    }
    // A delta inside the open chunk must not invalidate every lazy item and its key.
    // Keep metadata stable and observe the changing text only in the newest item.
    val layoutRows = if (segments.isEmpty()) chunks.layoutRows else stream
    // DisposableEffect reads the previous frame; replace it only after applying changes.
    SideEffect { chunks.presented = if (segments.isEmpty()) stream else emptyList() }
    val prose = proseMotion(stateKey, live.isEmpty(), running && connected && !loading &&
        segments.isEmpty() && (scrolling || follow && atEnd) && selection == null && detailId == null,
        scrolling)
    val newest by rememberUpdatedState(stream.firstOrNull())
    val waiting = !workerTimeline && controller == null && running && stream.isEmpty() && !loading
    val rpc = controller?.sessionRpc
    var context by remember(rpc, controller?.visit, stateKey) { mutableStateOf<Pair<String, String?>?>(null) }
    val filling = room == null && fillingFirstViewport(stateKey, state, history.isNotEmpty(), hasOlder,
        !connected || failed || olderFailed || live.isNotEmpty() || anchorId != null || entrance != null)
    if (!filling && connected && !loading && !failed && anchorId == null && context == null && detailId == null &&
        live.isEmpty() && history.isNotEmpty() && nearEnd) {
        VisibleMessage(state, "history/" + history.first().key, messages.lastOrNull()?.id, controller, room)
    }
    context?.let { (id, keyword) ->
        val task = controller?.selected
        if (task != null && task.id == stateKey && rpc != null) {
            SearchContextSheet(rpc, task.id, id, keyword) { context = null }
        }
    }
    LaunchedEffect(anchorId, searchQuery, messages, loading, connected, rpc, controller?.verifyingLink) {
        if (anchorId != null && !loading && connected && !controller.verifyingLink) {
            val row = target
            reportReveal = workerReportRevealId(row, searchQuery)
            val index = when {
                row == null -> -1
                searchQuery != null -> history.matchingPart(row.id, searchQuery)
                else -> history.indexOfFirst { it.key == row.id + "/0" }
            }
            if (index >= 0) {
                history[index].fold?.let { expanded = expanded + it.key }
                pinned = null
                follow = false
                context = null
                // In reverse layout item 0 is the last message. Anchor the preceding
                // neighbor at the top so a tall message opens at its beginning.
                val height = state.layoutInfo.viewportEndOffset
                val position = index + stream.size + if (waiting) 1 else 0
                if (height > 0) state.requestScrollToItem(position + 1, -height)
                else state.requestScrollToItem(position)
            } else if (rpc != null && controller.selected?.id == stateKey && !controller.readingBuddy) {
                // Fetch only the addressed excerpt. Keep the main list and its older-page cursor intact.
                context = anchorId to searchQuery
            } else controller.notices.trySend(tr(R.string.chat_message_unloaded))
            controller.consumeTarget()
        }
    }
    // In a reversed list the summary moves to a different index on every disclosure.
    // Resolve the new index *before* layout, using the tapped row's actual pixel offset.
    // Until the reader scrolls, growth at the reply end must not push an open run up.
    pinned?.let { anchor ->
        val row = remember(history, anchor) { history.indexOfFirst { it.key == anchor.key } }
        val leading = stream.size + if (waiting) 1 else 0
        DisposableEffect(anchor, history, stream, waiting) {
            if (row >= 0 && !state.isScrollInProgress) {
                state.requestScrollToItem(leading + row, -anchor.offset)
            }
            if (row < 0 || anchor.key !in expanded) pinned = null
            onDispose { }
        }
    }
    fun toggleCardExpanded(rowKey: String, id: String, expanded: Boolean) {
        val layout = state.layoutInfo
        val info = layout.visibleItemsInfo.firstOrNull {
            it.key == "history/" + rowKey
        }
        if (info != null) {
            follow = false
            val anchor = cardScrollAnchor(
                infoIndex = info.index,
                infoOffset = info.offset,
                infoSize = info.size,
                totalItems = layout.totalItemsCount,
                expanded = expanded,
                topVisible = cardTopVisible(
                    itemOffset = info.offset,
                    itemSize = info.size,
                    viewportStartOffset = layout.viewportStartOffset,
                    viewportEndOffset = layout.viewportEndOffset
                )
            )
            state.requestScrollToItem(anchor.index, anchor.offset)
        }
        reportOverrides = setWorkerReportExpanded(reportOverrides, id, expanded)
    }
    fun toggleReply(part: Part) {
        val fold = part.fold ?: return
        val layout = state.layoutInfo
        val header = layout.visibleItemsInfo.firstOrNull { it.key == "history/" + fold.id + "/0" }
        val hit = layout.visibleItemsInfo.firstOrNull { it.key == "history/" + part.key } ?: return
        val firstIndex = header?.index ?: (hit.index + part.key.substringAfterLast('/').toInt())
        val top = header?.let { it.offset + it.size } ?: layout.viewportEndOffset
        follow = false
        pinned = null
        state.requestScrollToItem(fold.neighborIndex(firstIndex), -minOf(top, layout.viewportEndOffset))
        expanded = if (fold.open) expanded - fold.key else expanded + fold.key
    }
    // Each successful page advances the database cursor, even for a page of hidden tools.
    // One read per cursor. No layout barrier between pages, no automatic retry on failure.
    if (hasOlder && connected && !LocalConversationCovered.current && LocalLifecycleOwner.current.lifecycle.currentStateAsState().value
            .isAtLeast(Lifecycle.State.STARTED)) {
        val blocked by rememberUpdatedState(historyBusy || loading || failed || olderFailed || room?.sending == true)
        val contentCount by rememberUpdatedState(history.size + layoutRows.size + if (waiting) 1 else 0)
        val loadPage by rememberUpdatedState(onOlder)
        LaunchedEffect(state, stateKey, cursor) {
            snapshotFlow {
                if (blocked) return@snapshotFlow false
                val layout = state.layoutInfo
                val visible = layout.visibleItemsInfo
                val oldest = visible.lastOrNull() ?: return@snapshotFlow false
                val newest = visible.first()
                needsOlderPage(contentCount, oldest.index, visible.size,
                    oldest.offset + oldest.size - newest.offset,
                    layout.viewportEndOffset - layout.viewportStartOffset,
                    state.isScrollInProgress && state.lastScrolledForward,
                    state.canScrollBackward, state.canScrollForward)
            }.first { it }
            loadPage()
        }
    }
    // Stable keys already keep the history in place. A reader just inside a long
    // live row needs its *top* anchored instead of the reversed list's bottom.
    // Pin the preceding neighbor before measure, never interrupt a drag or fling.
    if (!follow && !scrolling && !atEnd && pinned == null && anchorId == null && context == null &&
        detailId == null && segments.isEmpty()) {
        DisposableEffect(state, live, history.firstOrNull()?.key, waiting) {
            val item = state.layoutInfo.visibleItemsInfo.firstOrNull { it.index == state.firstVisibleItemIndex }
            if (item != null && !state.isScrollInProgress) {
                val anchor = streamReadingAnchor(item.key, item.offset + item.size, chunks.presented,
                    stream, history, waiting)
                if (anchor != null) state.requestScrollToItem(anchor.index, anchor.offset)
            }
            onDispose { }
        }
    }
    DisposableEffect(history.firstOrNull()?.key, stream.size, waiting) {
        if (follow && anchorId == null && context == null && pinned == null && detailId == null && !state.isScrollInProgress) {
            state.requestScrollToItem(0)
        }
        onDispose { }
    }
    fun partAt(index: Int) = if (index < layoutRows.size) layoutRows[index] else history[index - layoutRows.size]
    fun itemKey(index: Int): String {
        val row = partAt(index)
        return if (index < layoutRows.size && (persistId == null || row.card == null)) "live/" + row.key
        else "history/" + row.key
    }
    val rowCount = layoutRows.size + history.size
    val tailKeys = remember(layoutRows, history, waiting, persistId, hasOlder) {
        buildList {
            if (waiting) add("waiting")
            for (index in 0 until minOf(TAIL_ROWS, rowCount)) add(itemKey(index))
            if (rowCount < TAIL_ROWS && !hasOlder) add("anchor/end")
        }
    }
    val hasContent = rowCount > 0 || stream.isNotEmpty() || hasOlder || waiting
    val reveal = rememberTimelineReveal(stateKey, hasContent && !filling, loading || filling, failed)
    val grow = !filling && reveal == null && LocalContinuousMotion.current && !LocalConversationCovered.current &&
        follow && atEnd && !scrolling && connected && !loading && !failed &&
        anchorId == null && context == null && pinned == null && selection == null && detailId == null
    val arrivals = rememberArrivals(state, tailKeys, grow)
    val inset by animateDpAsState(bottomInset, if (grow) spring(
        dampingRatio = Spring.DampingRatioNoBouncy, stiffness = 2916f
    ) else snap(), label = "Activity bar space")
    Box(modifier) {
        val fade = when {
            // Alpha alone leaves premeasured tool rows and links tappable.
            filling -> Modifier.graphicsLayer { alpha = 0f }.clearAndSetSemantics { }.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
                }
            }
            reveal != null -> Modifier.graphicsLayer { alpha = reveal.value }
            else -> Modifier
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().then(fade),
            userScrollEnabled = !filling,
            state = state,
            contentPadding = PaddingValues(start = 12.dp, top = 4.dp, end = 12.dp, bottom = 4.dp + inset),
            reverseLayout = true,
            verticalArrangement = Arrangement.Top
        ) {
            if (waiting) item(key = "waiting") {
                Row(Modifier.revealArrival(grow, "waiting", arrivals["waiting"]).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (LocalMotion.current) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(tr(R.string.chat_running), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            items(
                count = rowCount,
                key = { itemKey(it) },
                contentType = { index -> partAt(index).let { if (it.card != null) "card" else it.role } }
            ) { index ->
                val streaming = index < layoutRows.size
                val row = if (streaming && index == 0) newest ?: partAt(index) else partAt(index)
                val id = itemKey(index)
                Column(Modifier.revealArrival(grow && index < TAIL_ROWS, id, arrivals[id])) {
                    val marks = row.marks
                    if (row.delivery != null) {
                        DeliveredFileCard(row.key, row.pictureOwner, row.delivery, transfers,
                            connected && controller?.verifyingLink != true, controller)
                    } else if (row.role == "videos") {
                        MessageFiles(row.pictureOwner, row.attachments, controller, false)
                    } else if (row.taskPictures.isNotEmpty()) {
                        if (controller != null) key(controller.visit, controller.sessionRpc) {
                            CloudMedia(row.taskPictures, emptyMap(), connected && !controller.verifyingLink, false,
                                taskGallery = true, sizeOf = { row.pictureSizes[it] ?: controller.taskPictureSize(it) }) { url, thumbnail, _ ->
                                controller.taskPicture(row.pictureOwner, url, thumbnail)
                            }
                        }
                    } else if (row.role == "more" && row.loadWork != null) {
                        WorkPageSlot(row.loadWork, workReader, connected)
                    } else if (marks != null || row.work != null && row.tool == null) {
                        val open = row.key in expanded
                        val active = running && (row.work?.streaming ?: (row.atTail && layoutRows.isEmpty()))
                        ToolSummary(row.createdAt, row.workEnd, active, open, marks, row.work?.count) {
                            val header = state.layoutInfo.visibleItemsInfo.firstOrNull { info -> info.key == "history/" + row.key }
                            follow = false
                            pinned = header?.let { info ->
                                ToolAnchor(if (open && marks != null && row.work == null) marks.closedKey else row.key, info.offset)
                            }
                            expanded = if (open) expanded - row.key else expanded + row.key
                        }
                    } else if (row.tool != null) {
                        ToolEntry(row.tool, running && row.atTail && row.tool.result == null && layoutRows.isEmpty()) {
                            detailId = row.key
                        }
                    } else if (row.dispatch != null) {
                        WorkerDispatchPart(row, row.dispatch!!, reportOverrides, searchQuery,
                            { id, expanded -> toggleCardExpanded(row.key, id, expanded) },
                            showSelection, controller)
                    } else {
                        val pathRow = if (taskPaths != null && !streaming &&
                            (row.role == "user" || row.role == "assistant") && row.card == null &&
                            row.text.any { it == '.' || it == '/' || it == '\\' || it == '~' }) {
                            remember(taskPaths, state, id) { PathRow(taskPaths, state, id) }
                        } else null
                        MessagePart(row, if (streaming) liveCopy else null, showSelection, cardCache,
                            if (!streaming && row.key == entrance?.key) entrance else null,
                            if (streaming && (persistId == null || row.card == null)) null else controller,
                            if (streaming && room?.target?.actor == null) null else room, if (streaming) liveCard else null,
                            reportOverrides, searchQuery, reportReveal, ::toggleReply, openAutomation,
                            prose = if (streaming && index == 0) prose else null, pathRow = pathRow) { id, expanded ->
                            toggleCardExpanded(row.key, id, expanded)
                        }
                    }
                    if (row.role != "more" && row.loadWork != null) WorkPageSlot(row.loadWork, workReader, connected)
                }
            }
            if (hasOlder) item(key = "older") {
                if ((failed || olderFailed) && connected && !historyBusy) {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        TextButton(onClick = onOlder) { Text(tr(R.string.chat_retry_older)) }
                    }
                } else {
                    Spacer(Modifier.height(1.dp))
                }
            }
            // Stable small neighbor for the oldest card, including paging/search/streaming indices.
            item(key = "anchor/end") { Spacer(Modifier.height(1.dp)) }
        }
        if (!hasContent && !loading && !running && connected && !failed && controller?.issue == null) {
            Text(tr(R.string.chat_no_messages), Modifier.align(Alignment.Center).then(fade),
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (reveal != null) TimelinePlaceholder(reveal, bottomInset, filling || loading && !failed && !hasContent)
        if (!nearEnd || !follow && !atEnd) {
            SmallFloatingActionButton(
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp + bottomInset),
                elevation = FloatingActionButtonDefaults.elevation(
                    defaultElevation = 0.dp, pressedElevation = 0.dp,
                    focusedElevation = 0.dp, hoveredElevation = 0.dp
                ),
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = MaterialTheme.colorScheme.onSurface,
                shape = CircleShape,
                onClick = {
                    pinned = null
                    follow = true
                    state.requestScrollToItem(0)
                }
            ) {
                Icon(Icons.Rounded.ArrowDownward, tr(R.string.chat_jump_latest), Modifier.size(20.dp))
            }
        }
    }
}

internal data class Part(
    val key: String, val role: String, val createdAt: Long,
    val text: String, val fullText: String, val first: Boolean, val last: Boolean,
    val startsInCode: Boolean, val offset: Int, val author: String? = null, val tool: ToolCall? = null,
    val workEnd: Long? = null, val atTail: Boolean = false,
    val client: String = "", val cloudImages: List<String> = emptyList(), val marks: ToolMarks? = null,
    val mediaLabels: Map<String, String> = emptyMap(), val card: CardSegment? = null,
    val cardMessage: String = "", val cardIndex: Int = -1,
    val pictureOwner: String = "", val taskPictures: List<String> = emptyList(),
    val delivery: dev.armyja.cindylite.tasks.DeliveredFile? = null,
    val reportParts: List<Part> = emptyList(),
    val automation: dev.armyja.cindylite.tasks.AutomationOrigin? = null,
    val dispatch: WorkerDispatch? = null, val fold: ReplyFold? = null,
    val pictureSizes: Map<String, dev.armyja.cindylite.tasks.PictureSize> = emptyMap(),
    val ownTaskInput: Boolean = false,
    val sessionOrigin: dev.armyja.cindylite.tasks.SessionOrigin? = null,
    val work: HistoryWork? = null, val loadWork: WorkPages? = null, val workGroup: String? = null,
    val attachments: List<dev.armyja.cindylite.tasks.MessageAttachment> = emptyList(),
    val groupLine: dev.armyja.cindylite.im.ChatLine? = null
)

// The timeline is reversed. Prefer the earliest chunk containing the literal
// query and fall back to the first chunk for fuzzy or structured matches.
internal fun List<Part>.matchingPart(rowId: String, query: String): Int {
    val first = indexOfFirst { it.key == rowId + "/0" }
    if (first < 0 || query.isEmpty()) return first
    for (i in first downTo 0) {
        if (this[i].key.substringBeforeLast('/') != rowId) break
        if (this[i].text.contains(query, ignoreCase = true)) return i
    }
    return first
}

private fun Message.isTool() = tool != null

internal fun historyParts(
    messages: List<Message>, expanded: Set<String>, slices: List<List<Part>>,
    workers: List<WorkerMember> = emptyList(), replyColumns: Int = 0, revealId: String? = null,
    chatColumns: Int = 0, followedByUser: Boolean = false
): List<Part> = buildList<Part> {
    val boundary = when {
        replyColumns <= 0 -> -1
        followedByUser -> messages.size
        else -> lastReplyBoundary(messages)
    }
    // Prefer the answer over its tool copy, within this turn only. Keep media visible
    // when the work log is closed and give each gallery its own stable lazy-list key.
    val images = timelinePictures(messages)
    fun gallery(row: Message) {
        images[row.id]?.let { urls ->
            add(Part("media/" + row.id + "/images", "pictures", row.createdAt, "", "", true, true,
                false, 0, pictureOwner = row.id, taskPictures = urls, pictureSizes = row.pictureSizes))
        }
        if (row.tool != null && row.attachments.isNotEmpty()) {
            add(Part("media/" + row.id + "/videos", "videos", row.createdAt, "", "", true, true,
                false, 0, pictureOwner = row.id, attachments = row.attachments))
        }
        row.deliveredFiles.forEachIndexed { index, file ->
            add(Part("delivery/${row.id}/$index/file", "file", row.createdAt, "", "", true, true,
                false, 0, pictureOwner = row.id, delivery = file))
        }
    }
    var next = 0
    while (next < messages.size) {
        val start = next
        val row = messages[next++]
        if (row.work != null) {
            val work = row.work
            add(Part("work/" + work.firstId, "tools", work.start, "", "", true, true, false, 0,
                workEnd = work.end.takeIf { it > 0L }, work = work))
            gallery(row)
            continue
        }
        if (row.isTool()) {
            while (next < messages.size && messages[next].isTool()) next++
        }
        if (!row.isTool()) {
            val rowParts = slices[start]
            val fold = when {
                row.role == "user" -> ownReplyFold(row, rowParts, replyColumns, chatColumns, expanded, revealId)
                start < boundary -> historicalReply(row, rowParts, replyColumns, expanded, revealId)
                else -> null
            }
            if (fold != null) {
                if (fold.open) rowParts.forEach { add(it.copy(fold = fold)) }
                else add(rowParts.first().copy(last = true, fold = fold))
            } else if ((isCollapsibleReportRole(row.role) || row.automation != null || row.sessionOrigin != null) &&
                rowParts.isNotEmpty()) {
                // One logical report owns every split fragment so collapse can never leak later pieces.
                val first = rowParts.first()
                val full = first.fullText.ifEmpty { row.text }
                add(first.copy(
                    role = if (row.automation != null) "automation" else row.role,
                    automation = row.automation,
                    sessionOrigin = row.sessionOrigin,
                    text = full,
                    fullText = full,
                    first = true,
                    last = true,
                    author = first.author ?: row.author ?: if (row.role == "lead") {
                        tr(R.string.orca_sender_lead)
                    } else null,
                    reportParts = rowParts
                ))
            } else addAll(rowParts)
            gallery(row)
        } else {
            // A page can extend a tool run at either end. Preserve an open run's anchor.
            val key = if (expanded.isEmpty()) null else (start until next)
                .firstNotNullOfOrNull { i -> "tools/${messages[i].id}".takeIf { it in expanded } }
            val tail = !followedByUser && next == messages.size
            val end = (start until next).mapNotNull { messages[it].tool?.result?.createdAt }
                .maxOrNull()?.takeIf { it >= messages[next - 1].createdAt }
                ?: messages.getOrNull(next)?.takeIf { it.role == "assistant" }?.createdAt
                ?: messages[next - 1].createdAt.takeIf { it > row.createdAt }
            val marks = ToolMarks(messages, start, next)
            // Build in reading order. The entire history is reversed once for LazyColumn.
            add(Part(key ?: marks.closedKey, "tools", row.createdAt, "", "", true, true,
                false, 0, workEnd = end, atTail = tail, marks = marks))
            if (key != null) for (i in start until next) {
                val item = messages[i]
                add(Part(item.id + "/0", "tool", item.createdAt, "", "", true, true,
                    false, 0, tool = item.tool, atTail = tail))
            }
            // Dispatch cards stay visible whether the tool run is collapsed or expanded.
            for (i in start until next) {
                val item = messages[i]
                val call = item.tool ?: continue
                val dispatches = call.workerDispatches(workers)
                for ((index, dispatch) in dispatches.withIndex()) {
                    val body = dispatch.body.orEmpty()
                    add(Part(
                        key = "dispatch/" + item.id + "/" + index + "/0",
                        role = "dispatch",
                        createdAt = item.createdAt,
                        text = body,
                        fullText = body,
                        first = true,
                        last = true,
                        startsInCode = false,
                        offset = 0,
                        dispatch = dispatch
                    ))
                }
            }
            for (i in start until next) gallery(messages[i])
        }
    }
}.asReversed()

internal fun timelinePictures(rows: List<Message>): Map<String, List<String>> {
    if (rows.none { it.taskImages.isNotEmpty() }) return emptyMap()
    val byRow = mutableMapOf<String, List<String>>()
    val inAnswer = hashSetOf<String>()
    val emitted = hashSetOf<String>()
    var start = 0
    while (start < rows.size) {
        var end = start + 1
        while (end < rows.size && rows[end].role != "user") end++
        inAnswer.clear()
        emitted.clear()
        for (i in start until end) {
            val row = rows[i]
            if (row.role == "assistant" && row.taskImages.isNotEmpty()) {
                byRow[row.id] = row.taskImages
                inAnswer.addAll(row.taskImages)
            }
        }
        for (i in start until end) {
            val row = rows[i]
            if ((row.tool != null || row.work != null) && row.taskImages.isNotEmpty()) {
                val remaining = row.taskImages.filter { it !in inAnswer && emitted.add(it) }
                if (remaining.isNotEmpty()) byRow[row.id] = remaining
            }
        }
        start = end
    }
    return byRow
}

@Composable
private fun ToolSummary(start: Long, end: Long?, active: Boolean, open: Boolean, marks: ToolMarks?,
                        count: Int?, toggle: () -> Unit) {
    val label = when {
        active && start > 0 -> tr(R.string.chat_working_time, durationLabel(start, monotonic = false).value)
        active -> tr(R.string.chat_working)
        start > 0 && end != null && end >= start -> tr(R.string.chat_worked_time, formatDuration(end - start))
        else -> tr(R.string.chat_work_log)
    }
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    val angle by animateFloatAsState(if (open) 90f else 0f,
        if (LocalMotion.current) tween(140) else snap(), label = "Tool history")
    Row(Modifier.fillMaxWidth().clickable(interactionSource = null, indication = null,
        onClickLabel = if (open) tr(R.string.chat_collapse_tools) else tr(R.string.chat_expand_tools),
        onClick = toggle).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.Rounded.Terminal, null, Modifier.size(16.dp), tint = color)
        Spacer(Modifier.width(8.dp))
        Text(label, color = color, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.width(4.dp))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null,
            Modifier.size(17.dp).graphicsLayer { rotationZ = angle }, tint = color)
        ToolMarksBar(marks, active, Modifier.weight(1f).padding(start = 6.dp), count ?: marks?.size ?: 0)
    }
}

// The finished parts are immutable. On append, only split the open tail again.
// A correction, a hidden card, or a truncated window can replace the prefix.
internal class StreamChunks {
    var presented: List<Part> = emptyList()
    var layoutRows: List<Part> = emptyList()
        private set
    private var source = ""
    private var parts = emptyList<Part>()

    fun update(text: String): List<Part> {
        val tail = parts.lastOrNull()?.takeIf { text.startsWith(source) }
        parts = buildList {
            if (tail != null) addAll(parts.subList(0, parts.lastIndex))
            if (text.isNotEmpty()) {
                splitMessage(Message("stream", "assistant", text, 0), text,
                    maxChars = LIVE_CHUNK_SIZE, resume = tail, streaming = true)
            }
        }
        source = text
        val rows = parts.asReversed()
        if (tail == null || rows.size != layoutRows.size || rows.firstOrNull()?.key != layoutRows.firstOrNull()?.key)
            layoutRows = rows
        return rows
    }
}

private const val LIVE_CHUNK_SIZE = 768

internal fun MutableList<Part>.addParts(message: Message, compactAssistantChunks: Boolean = false) {
    if (message.role !in visibleRoles) return
    val body = if (message.taskImages.isEmpty()) message.text else
        removeAssistantImageMarkup(message.text, message.taskImages).trim().let {
            if (it == tr(R.string.lite_image) || it == tr(R.string.lite_attachment)) "" else it
        }
    val segments = if (message.role == "assistant") cardSegments(body) else emptyList()
    val limit = if (compactAssistantChunks && message.role == "assistant") LIVE_CHUNK_SIZE else 1536
    if (segments.isEmpty()) splitMessage(message, body, maxChars = limit)
    else richParts(message, segments, streaming = false, limit = limit)
}

private fun List<CardSegment>.copyText() =
    joinToString("") { if (it.card) tr(R.string.lite_interactive) + "\n" else it.text }.trim()

private fun MutableList<Part>.richParts(message: Message, segments: List<CardSegment>, streaming: Boolean, limit: Int = LIVE_CHUNK_SIZE) {
    val parts = buildList<Part> {
        var ordinal = 0
        segments.forEach { segment ->
            if (segment.card) {
                add(Part("", message.role, message.createdAt, "", "", false, false, false, 0,
                    author = message.author, card = segment, cardMessage = message.id, cardIndex = ordinal++))
            } else if (segment.text.isNotBlank()) {
                splitMessage(message, segment.text.trimEnd(), maxChars = limit)
            }
        }
    }
    val full = if (streaming) "" else segments.copyText()
    for ((index, part) in parts.withIndex()) {
        add(part.copy(key = message.id + "/" + index, first = index == 0, last = index == parts.lastIndex,
            fullText = full, cloudImages = if (index == 0) message.imageIds else emptyList(),
            mediaLabels = message.mediaLabels, pictureSizes = message.pictureSizes))
    }
}

internal fun MutableList<Part>.splitMessage(
    message: Message, text: String, maxChars: Int, resume: Part? = null, streaming: Boolean = false
) {
    var start = resume?.offset ?: 0
    if (start == 0 && text.isBlank()) {
        if (message.imageIds.isNotEmpty() || message.sessionOrigin != null || message.attachments.isNotEmpty()) {
            add(Part(message.id + "/0", message.role, message.createdAt, "", "", true, true, false, 0,
                author = message.author, cloudImages = message.imageIds, mediaLabels = message.mediaLabels,
                client = message.clientId, attachments = message.attachments,
                pictureSizes = message.pictureSizes, ownTaskInput = message.canFork,
                sessionOrigin = message.sessionOrigin))
        }
        return
    }
    var index = if (resume == null) 0 else size
    var insideCode = resume?.startsInCode ?: false
    while (start < text.length) {
        var end = minOf(start + maxChars, text.length)
        if (end < text.length) {
            val lineEnd = (end downTo start + maxChars / 2).firstOrNull { text[it] == '\n' }
            if (lineEnd != null) end = lineEnd
            else {
                val wordEnd = (end downTo end - 64).firstOrNull { text[it - 1] == ' ' }
                if (wordEnd != null) end = wordEnd
                if (text[end].isLowSurrogate()) end--
            }
        }
        if (!insideCode && message.role == "assistant" && end < text.length) {
            val boundary = tableBoundary(text, start, end)
            if (boundary > start) end = boundary
        }
        if (!insideCode && end - start <= maxChars) end = inlineBoundary(text, start, end)
        if (!insideCode && end < text.length && !text[end].isWhitespace()) {
            end = webLinkBoundary(text, start, end)
        }
        val next = if (end < text.length && text[end] == '\n') end + 1 else end
        val fragment = text.substring(start, end)
        add(Part(message.id + "/" + index++, message.role, message.createdAt,
            fragment, if (!streaming) text else "",
            start == 0, next == text.length, insideCode, start, message.author, message.tool,
            client = message.clientId, cloudImages = message.imageIds, mediaLabels = message.mediaLabels,
            attachments = if (start == 0) message.attachments else emptyList(),
            pictureSizes = message.pictureSizes, ownTaskInput = message.canFork,
            sessionOrigin = message.sessionOrigin))
        if (next < text.length && fragment.contains(fence)) {
            for (line in fragment.lineSequence()) if (line.isFence()) insideCode = !insideCode
        }
        start = next
    }
}

private val visibleRoles = setOf("user", "assistant", "system", "error", "worker", "lead", "session")
private const val fence = "```"
private fun String.isFence(): Boolean = trimStart().startsWith(fence)

private val timeFormat = DateTimeFormatter.ofPattern("HH:mm")

@Composable
private fun MessageMedia(part: Part, room: dev.armyja.cindylite.Conversations, user: Boolean) {
    key(room.target?.key) {
        CloudMedia(part.cloudImages, part.mediaLabels, room.ready, user, sizeOf = {
            part.pictureSizes[it] ?: room.previewSize(it)
        }, cached = room::cachedThumbnail, load = room::preview)
    }
}

@Composable
internal fun MessagePart(part: Part, liveCopy: State<String>?, showSelection: (MessageSelection, Revision?) -> Unit,
                        cardCache: CardLayoutCache, entrance: SendEntrance? = null,
                        controller: dev.armyja.cindylite.LiteModel? = null,
                        room: dev.armyja.cindylite.Conversations? = null,
                        liveCard: StateFlow<String?>? = null,
                        reportOverrides: Map<String, Boolean> = emptyMap(),
                        reportSearchQuery: String? = null,
                        reportRevealId: String? = null,
                        onReplyToggle: ((Part) -> Unit)? = null,
                        openAutomation: ((Part) -> Unit)? = null,
                        prose: ProseMotion? = null,
                        pathRow: PathRow? = null,
                        onReportExpanded: ((String, Boolean) -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val user = part.role == "user"
    val error = part.role == "error"
    if ((isCollapsibleReportRole(part.role) || part.automation != null || part.sessionOrigin != null) &&
        part.reportParts.isNotEmpty()) {
        val reportId = part.key.substringBeforeLast('/')
        Column {
            WorkerReportPart(part, reportOverrides, reportSearchQuery, reportRevealId == reportId,
                onReportExpanded ?: { _, _ -> }, showSelection, controller, openAutomation)
            if (room != null && part.cloudImages.isNotEmpty()) MessageMedia(part, room, user = false)
        }
        return
    }
    if (part.role == "system") {
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Terminal, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(part.text, color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        return
    }

    val label = when {
        user -> tr(R.string.chat_me)
        error -> tr(R.string.chat_failed)
        liveCopy != null -> room?.target?.actor?.name ?: tr(R.string.chat_replying)
        part.sessionOrigin != null -> part.sessionOrigin.letterLabel()
        part.author != null -> part.author
        part.role == "lead" -> tr(R.string.orca_sender_lead)
        part.role == "worker" -> tr(R.string.orca_sender_worker)
        else -> "Cindy"
    }
    val context = LocalContext.current
    val groupLine = part.groupLine
    val actions = if (room != null && groupLine != null) groupActionsWithConfirmation(room, groupLine) else emptyMap()
    val menu = if (groupLine != null) remember(groupLine.roomId, groupLine.id) { GroupMenu() } else null
    fun snapshot() = MessageSelection(liveCopy?.value ?: part.fullText,
        rowId = if (user && part.client.isNotBlank()) part.key.substringBeforeLast('/') else null,
        clientId = part.client, whole = part.first && part.last && liveCopy == null && part.fold?.open != false)
    @Composable
    fun Bubble() {
        Column(
            Modifier.fillMaxWidth().padding(bottom = if (part.last) 5.dp else 0.dp)
                .workerCardTapToggle(part.fold != null && !user, part.fold) { onReplyToggle?.invoke(part) }
                .groupPress(menu)
                .semantics {
                    if (menu != null || part.fullText.isBlank() && liveCopy == null) return@semantics
                    onLongClick(tr(R.string.selection_open)) { showSelection(snapshot(), null); true }
                    customActions = listOf(CustomAccessibilityAction(tr(R.string.chat_copy)) {
                        copyMessage(context, liveCopy?.value ?: part.fullText)
                    })
                },
            horizontalAlignment = if (user) Alignment.End else Alignment.Start
        ) {
            if (groupLine != null && menu != null && room != null) {
                Box(Modifier.align(Alignment.Start)) {
                    GroupMenuOverlay(room, groupLine, menu, actions, if (part.fullText.isBlank()) null
                        else ({ showSelection(snapshot(), null) }))
                }
            }
            if (part.first) {
                @Composable
                fun FoldButton() {
                    val fold = part.fold ?: return
                    Text(tr(if (fold.open) R.string.worker_report_collapse else R.string.worker_report_expand),
                        Modifier.clickable { onReplyToggle?.invoke(part) }.padding(horizontal = 10.dp, vertical = 3.dp),
                        color = colors.primary, fontSize = 12.sp, lineHeight = 16.sp)
                }
                // Leave room for fallback glyphs above the 16sp label line. A live
                // CJK label can otherwise push the reply below its Latin author.
                val authorLine = if (part.role == "assistant") {
                    Modifier.heightIn(min = with(LocalDensity.current) { 18.sp.toDp() })
                } else Modifier
                Row(authorLine, verticalAlignment = Alignment.CenterVertically) {
                    if (user) FoldButton()
                    if (groupLine != null && room != null) {
                        MemberAvatar(groupLine.author.ifBlank { label }, room.senderAvatar(groupLine), 21.dp)
                        Spacer(Modifier.width(5.dp))
                    }
                    Text(label, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 16.sp,
                        color = when {
                            error -> colors.error
                            user -> colors.onSurfaceVariant
                            else -> colors.primary
                        })
                    if (groupLine != null && groupLine.revision > 1) {
                        Text(tr(R.string.group_edited), Modifier.padding(start = 6.dp),
                            style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                    }
                    if (part.createdAt > 0) {
                        val stamp = remember(part.createdAt) {
                            Instant.ofEpochMilli(part.createdAt).atZone(ZoneId.systemDefault()).format(timeFormat)
                        }
                        Spacer(Modifier.width(6.dp))
                        Text(stamp, fontSize = 11.sp, lineHeight = 16.sp, fontFamily = FontFamily.Monospace,
                            color = colors.onSurfaceVariant)
                    }
                    if (liveCopy == null && part.hasOwnMenu(room?.target?.actor != null, room == null && controller != null)) {
                        OwnMessageMenu(part, room, controller, ::snapshot, showSelection)
                    }
                    if (!user) FoldButton()
                    if (groupLine != null && menu != null) GroupActionMenu(groupLine, actions, menu::open)
                }
                groupLine?.quote?.let {
                    GroupQuote(it.author, it.excerpt, deleted = room != null && it.messageId in room.removedQuotes)
                }
            }
            if (part.first && (part.cloudImages.isNotEmpty() || part.attachments.isNotEmpty() || user && part.client.isNotBlank())) {
                val local = if (user) controller?.sentPictures(part.client).orEmpty() else emptyList()
                if (local.isNotEmpty()) {
                    Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (file in local) if (file.isImagePreview()) AttachmentPreview(file)
                    }
                }
                if (part.attachments.isNotEmpty()) {
                    MessageFiles(part.key.substringBeforeLast('/'), part.attachments, controller,
                        local.any { it.isImagePreview() })
                }
                if (room != null && part.cloudImages.isNotEmpty()) MessageMedia(part, room, user)
            }
            if (part.text.isBlank() && (part.cloudImages.isNotEmpty() || part.attachments.isNotEmpty())) return@Column
            if (part.card != null) {
                InlineAnswer(part.card, liveCopy != null, controller?.takeUnless { it.readingBuddy || room != null },
                    part.cardMessage, part.cardIndex, cardCache, liveCard)
                return@Column
            }
            val content: @Composable () -> Unit = {
                val bodyStyle = MaterialTheme.typography.bodyLarge.copy(
                    fontSize = 15.sp, lineHeight = 21.sp, letterSpacing = 0.sp
                )
                if (user) {
                    val top = if (part.first) 13.dp else 0.dp
                    val bottom = if (part.last) 13.dp else 0.dp
                    val glide = if (part.first && entrance != null) Modifier.graphicsLayer {
                        val remaining = 1f - entrance.progress.value
                        transformOrigin = TransformOrigin(1f, 1f)
                        translationY = 10.dp.toPx() * remaining
                        scaleX = 1f - 0.03f * remaining
                        scaleY = scaleX
                    } else Modifier
                    Box(Modifier.fillMaxWidth(0.9f), contentAlignment = Alignment.CenterEnd) {
                        val body = userBody(part.text, part.startsInCode)
                        InlineLinkTargets(body) {
                            MessageText(
                                body,
                                Modifier.then(if (part.first && part.last) Modifier else Modifier.fillMaxWidth())
                                    .then(glide)
                                    .workerCardTapToggle(part.fold != null, part.fold) { onReplyToggle?.invoke(part) }
                                    .background(colors.surfaceContainerHigh, RoundedCornerShape(top, top, bottom, bottom))
                                    .padding(horizontal = 10.dp)
                                    .padding(top = if (part.first) 5.dp else 0.dp, bottom = if (part.last) 5.dp else 0.dp),
                                maxLines = if (part.fold?.open == false) 3 else Int.MAX_VALUE,
                                overflow = if (part.fold?.open == false) TextOverflow.Ellipsis else TextOverflow.Clip,
                                style = bodyStyle,
                                color = colors.onSurface
                            )
                        }
                    }
                } else if (part.fold?.open == false) {
                    ReplyPreview(part.text)
                } else {
                    MarkdownBody(part.text, part.startsInCode, error, prose)
                }
            }
            if (groupLine != null && room != null) GroupMessageBody(room, groupLine, part.text, content)
            else if (pathRow == null) SelectableMessage(controller, ::snapshot, showSelection, content = content)
            else CompositionLocalProvider(LocalPathRow provides pathRow) {
                SelectableMessage(controller, ::snapshot, showSelection, content = content)
            }
        }
    }
    if (part.last && groupLine != null && menu != null && room != null) {
        // Keep both pieces in a single placeable in the reverse-layout timeline.
        Column {
            Bubble()
            GroupReactionRow(room, groupLine, menu)
        }
    } else Bubble()
}

@Composable
private fun Composer(
    draft: String, connected: Boolean, sending: Boolean, running: Boolean,
    onDraft: (String) -> Unit, onSend: () -> Unit, group: dev.armyja.cindylite.Conversations?, onStop: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var focused by remember { mutableStateOf(false) }
    val motion = LocalMotion.current
    val editing = group?.editing
    val canSend = connected && (draft.isNotBlank() || group?.image != null) && !sending &&
        (editing == null || draft.trim() != editing.editText.trim())
    val focus = remember { FocusRequester() }
    val editor = rememberGroupEditor(group, draft)
    val inGroup = group?.target?.group != null
    if (group != null) {
        GroupComposerContext(group)
        if (editing == null) GroupPreview(group)
        LaunchedEffect(group.replyingTo?.id, editing?.id) {
            if (group.replyingTo != null || editing != null) focus.requestFocus()
        }
        val query = if (focused && group.canMention) editor.query(group.members) else null
        BackHandler(query != null, editor::dismiss)
        if (query != null) GroupMemberSuggestions(group, query.query, editor::dismiss) { member ->
            editor.choose(group, member)
            focus.requestFocus()
        }
    }
    val border by animateColorAsState(
        if (focused) colors.primary.copy(alpha = 0.72f) else colors.outlineVariant,
        if (motion) tween(160) else snap(), label = "Composer border"
    )
    val scale by animateFloatAsState(if (canSend || sending) 1f else 0.92f,
        if (motion) tween(150) else snap(), label = "Send button")
    val inputStyle = MaterialTheme.typography.bodyLarge.copy(
        fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp, color = colors.onSurface
    )
    val resizeSpec = rememberComposerResizeSpec(
        lineHeight = inputStyle.lineHeight,
        verticalPadding = 20.dp,
        minimumRowHeight = 48.dp
    )
    var resizeReset by remember { mutableIntStateOf(0) }
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        color = colors.surfaceContainerHigh,
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(1.dp, border)
    ) {
        ResizableComposerInput(
            spec = resizeSpec,
            draft = draft,
            sending = sending,
            resetTick = resizeReset,
            modifier = Modifier.fillMaxWidth()
        ) { field ->
            Row(Modifier.fillMaxWidth().padding(start = if (inGroup && editing == null) 2.dp else 14.dp, end = 1.dp),
                verticalAlignment = Alignment.Bottom) {
                if (group != null && editing == null) GroupMediaPicker(group)
                BasicTextField(
                    value = editor.value,
                    readOnly = sending && inGroup,
                    onValueChange = { editor.change(it, group, onDraft) },
                    visualTransformation = editor.transformation(colors.primary),
                    modifier = Modifier.weight(1f).then(field.modifier).focusRequester(focus).onFocusChanged { focused = it.isFocused },
                    maxLines = field.maxLines,
                    textStyle = inputStyle,
                    cursorBrush = SolidColor(colors.primary),
                    decorationBox = { input ->
                        Box(Modifier.padding(vertical = 10.dp), contentAlignment = Alignment.CenterStart) {
                            if (draft.isEmpty()) {
                                Text(if (running) tr(R.string.chat_follow_up) else tr(R.string.chat_prompt),
                                    style = inputStyle, color = colors.onSurfaceVariant)
                            }
                            input()
                        }
                    }
                )
                if (running) {
                    IconButton(onClick = onStop, enabled = connected && !sending) {
                        Icon(Icons.Rounded.Stop, tr(R.string.chat_stop), tint = colors.error)
                    }
                }
                FilledIconButton(onClick = {
                    resizeReset++
                    onSend()
                }, enabled = canSend,
                    modifier = Modifier.graphicsLayer { scaleX = scale; scaleY = scale },
                    colors = sendButtonColors()) {
                    if (sending && motion) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    else if (sending) Icon(Icons.Rounded.MoreHoriz, tr(R.string.chat_sending))
                    else if (editing != null) Icon(Icons.Rounded.Check, tr(R.string.group_save))
                    else Icon(Icons.Rounded.ArrowUpward, tr(R.string.chat_send))
                }
            }
        }
    }
}
