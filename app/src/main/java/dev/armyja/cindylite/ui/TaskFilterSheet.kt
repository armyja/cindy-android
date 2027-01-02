package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.trCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate

@Composable
internal fun TaskFilterButton(active: Boolean, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val openLabel = tr(R.string.tf_button_open)
    val activeState = if (active) tr(R.string.tf_button_active) else null
    IconButton(
        onClick = onOpen,
        modifier = Modifier.semantics { if (activeState != null) stateDescription = activeState }
    ) {
        Box(
            Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (active) colors.primaryContainer else colors.background.copy(alpha = 0f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Rounded.Tune,
                contentDescription = openLabel,
                modifier = Modifier.size(21.dp),
                tint = if (active) colors.primary else colors.onSurface
            )
            if (active) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 4.dp, end = 4.dp)
                        .size(7.dp)
                        .background(colors.primary, CircleShape)
                )
            }
        }
    }
}

@Composable
internal fun AppliedTaskFilter(
    filter: TaskFilter,
    name: String?,
    edit: () -> Unit,
    clear: () -> Unit
) {
    if (!taskFilterSummaryVisible(filter, name)) return
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val summary = remember(filter, today) { formatTaskFilterSummary(filter, today) }
    val hasName = !name.isNullOrBlank()
    val title = name?.trim()?.takeIf { it.isNotEmpty() } ?: tr(R.string.tf_temporary_filter)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = colors.primaryContainer.copy(alpha = 0.45f),
        border = BorderStroke(1.dp, colors.primary.copy(alpha = 0.16f))
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(onClickLabel = tr(R.string.tf_edit_filter_cd), onClick = edit)
                .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                if (hasName) Icons.Rounded.Bookmark else Icons.Rounded.Tune,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
                tint = colors.primary
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (summary.isNotEmpty()) {
                    Text(
                        summary,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            TextButton(
                onClick = clear,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                modifier = Modifier.heightIn(min = 40.dp)
            ) {
                Text(tr(R.string.tf_clear), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskFilterSheet(
    initial: TaskFilter,
    activeName: String?,
    projects: List<String>,
    views: List<TaskView>?,
    onApply: (TaskFilter, String?) -> Unit,
    onSave: suspend (TaskView) -> TaskViewWriteResult,
    onDelete: suspend (String) -> TaskViewWriteResult,
    onDismiss: () -> Unit,
    loadingViews: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    var draftState by remember { mutableStateOf(TaskFilterDraftState.from(initial, activeName)) }
    var viewsExpanded by remember { mutableStateOf(false) }
    var showProjectPicker by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<TaskView?>(null) }
    var dateTarget by remember { mutableStateOf<DateField?>(null) }
    var dateError by remember {
        mutableStateOf(
            validateTaskFilterDates(
                draftState.dateMode, draftState.customDaysInput,
                draftState.filter.start, draftState.filter.end
            )
        )
    }
    var actionError by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var submitted by remember { mutableStateOf(false) }
    val busy = saving || deleting || submitted

    val draft = draftState.filter
    val mergedProjects = remember(projects, draft.projects) {
        mergeTaskProjectOptions(projects, draft.projects)
    }
    val projectByPath = remember(mergedProjects) { mergedProjects.associateBy { it.path } }
    val viewControls = remember(views, loadingViews, draft) {
        taskViewControlsState(views, loadingViews, draft)
    }

    val density = LocalDensity.current
    val maxSheetHeight = with(density) { (LocalWindowInfo.current.containerSize.height.toDp() * 0.84f) }
        .coerceAtLeast(240.dp)
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = { !saving && !deleting }
    )

    fun validateDraftDates(): Boolean {
        val error = validateTaskFilterDates(
            draftState.dateMode, draftState.customDaysInput, draft.start, draft.end
        )
        dateError = error
        return error == null
    }

    fun applyDraft() {
        if (busy || !validateDraftDates()) return
        val resolved = draftState.resolveForApply() ?: return
        submitted = true
        onApply(resolved.first, resolved.second)
        onDismiss()
    }

    fun openSaveDialog() {
        if (busy || !viewControls.canSave || !validateDraftDates()) return
        actionError = null
        showSaveDialog = true
    }

    LiteModalBottomSheet(
        onDismissRequest = { if (!saving && !deleting) onDismiss() },
        sheetState = sheetState,
        containerColor = colors.surface
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = maxSheetHeight).imePadding()) {
            FilterSheetHeader(
                resetEnabled = !busy && (draft.isActive() || draftState.selectedViewName != null ||
                    draftState.dateMode != TaskFilterDateMode.ANY || dateError != null),
                onReset = {
                    draftState = draftState.reset()
                    dateError = null
                    actionError = null
                }
            )
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .fillMaxWidth()
                    .nestedScroll(ModelPickerScrollBoundary)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SavedViewsSection(
                    views = views,
                    showUnavailable = viewControls.showUnavailableNotice,
                    selectedViewName = draftState.selectedViewName,
                    expanded = viewsExpanded,
                    enabled = !busy,
                    canDelete = viewControls.canDelete && !busy,
                    onToggleExpand = { viewsExpanded = !viewsExpanded },
                    onSelectTemporary = {
                        draftState = draftState.clearViewSelection()
                        viewsExpanded = false
                    },
                    onSelectView = { view ->
                        draftState = draftState.selectView(view)
                        dateError = validateTaskFilterDates(
                            draftState.dateMode, draftState.customDaysInput,
                            draftState.filter.start, draftState.filter.end
                        )
                        actionError = null
                        viewsExpanded = false
                    },
                    onRequestDelete = { pendingDelete = it }
                )
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                StatusFilterSection(
                    statuses = draft.statuses,
                    pinnedOnly = draft.pinnedOnly,
                    enabled = !busy,
                    onToggleStatus = { status ->
                        draftState = draftState.edit { current ->
                            val next = if (status in current.statuses) current.statuses - status
                            else current.statuses + status
                            current.copy(statuses = next)
                        }
                    },
                    onTogglePinned = { draftState = draftState.edit { it.copy(pinnedOnly = !it.pinnedOnly) } }
                )
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                ProjectsFilterSection(
                    selectedPaths = draft.projects,
                    projectByPath = projectByPath,
                    canOpenPicker = mergedProjects.isNotEmpty(),
                    enabled = !busy,
                    onOpenPicker = { showProjectPicker = true },
                    onRemoveProject = { path ->
                        draftState = draftState.edit { it.copy(projects = it.projects - path) }
                    }
                )
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                TimeFilterSection(
                    dateMode = draftState.dateMode,
                    customDaysInput = draftState.customDaysInput,
                    start = draft.start,
                    end = draft.end,
                    dateError = dateError,
                    enabled = !busy,
                    onSelectMode = { mode ->
                        draftState = draftState.selectDateMode(mode)
                        dateError = null
                    },
                    onCustomDaysChange = { input ->
                        draftState = draftState.updateCustomDays(input)
                        dateError = validateTaskFilterDates(
                            draftState.dateMode, draftState.customDaysInput,
                            draftState.filter.start, draftState.filter.end
                        )
                    },
                    onPickDate = { dateTarget = it }
                )
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
                SortFilterSection(
                    sort = draft.sort,
                    enabled = !busy,
                    onSelectSort = { sort -> draftState = draftState.edit { it.copy(sort = sort) } }
                )
                Spacer(Modifier.height(4.dp))
            }
            val footerHint = actionError
                ?: viewControls.incompatibility?.message()
                ?: if (viewControls.limitReached) trCount(R.plurals.tf_view_limit_hint, SavedTaskViewsCodec.MAX_VIEWS)
                else null
            FilterSheetFooter(
                hint = footerHint,
                isError = actionError != null,
                saveEnabled = !busy && viewControls.canSave,
                applyEnabled = !busy,
                onSave = ::openSaveDialog,
                onApply = ::applyDraft
            )
        }
    }

    if (showProjectPicker) {
        ProjectMultiSelectSheet(
            options = mergedProjects,
            selected = draft.projects,
            onToggle = { path ->
                draftState = draftState.edit { current ->
                    val next = if (path in current.projects) current.projects - path
                    else current.projects + path
                    current.copy(projects = next)
                }
            },
            onClear = { draftState = draftState.edit { it.copy(projects = emptySet()) } },
            onDismiss = { showProjectPicker = false }
        )
    }

    dateTarget?.let { field ->
        TaskDatePickerDialog(
            title = tr(if (field == DateField.START) R.string.tf_date_start else R.string.tf_date_end),
            initial = if (field == DateField.START) draft.start else draft.end,
            onConfirm = { picked ->
                draftState = draftState.edit { current ->
                    if (field == DateField.START) current.copy(days = null, start = picked)
                    else current.copy(days = null, end = picked)
                }.copy(dateMode = TaskFilterDateMode.CUSTOM_RANGE)
                val updated = draftState.filter
                val start = updated.start
                val end = updated.end
                dateError = if (start != null && end != null && end.isBefore(start)) {
                    TaskFilterDateError.REVERSED_RANGE
                } else null
                dateTarget = null
            },
            onDismiss = { dateTarget = null }
        )
    }

    if (showSaveDialog) {
        SaveTaskViewDialog(
            existing = views,
            saving = saving,
            onSave = { name ->
                val resolved = draftState.resolveForApply() ?: return@SaveTaskViewDialog tr(R.string.tf_save_failed)
                saving = true
                val result = try {
                    onSave(TaskView(name, resolved.first))
                } catch (cancelled: CancellationException) {
                    saving = false
                    throw cancelled
                } catch (_: Exception) {
                    TaskViewWriteResult.FAILED
                }
                saving = false
                when (result) {
                    TaskViewWriteResult.SAVED -> {
                        showSaveDialog = false
                        submitted = true
                        onApply(resolved.first, name)
                        onDismiss()
                        null
                    }
                    TaskViewWriteResult.INACTIVE -> {
                        showSaveDialog = false
                        null
                    }
                    TaskViewWriteResult.CONFLICT -> tr(R.string.tf_views_changed)
                    TaskViewWriteResult.UNAVAILABLE -> tr(R.string.tf_views_unavailable)
                    TaskViewWriteResult.FAILED -> tr(R.string.tf_save_failed)
                }
            },
            onDismiss = { if (!saving) showSaveDialog = false }
        )
    }

    pendingDelete?.let { target ->
        DeleteTaskViewDialog(
            viewName = target.name,
            deleting = deleting,
            onConfirm = {
                if (deleting || !viewControls.canDelete) return@DeleteTaskViewDialog
                deleting = true
                actionError = null
                scope.launch {
                    val result = try {
                        onDelete(target.name)
                    } catch (cancelled: CancellationException) {
                        deleting = false
                        throw cancelled
                    } catch (_: Exception) {
                        TaskViewWriteResult.FAILED
                    }
                    deleting = false
                    pendingDelete = null
                    when (result) {
                        TaskViewWriteResult.SAVED -> draftState = draftState.afterDeleteView(target.name)
                        TaskViewWriteResult.INACTIVE -> Unit
                        TaskViewWriteResult.CONFLICT -> actionError = tr(R.string.tf_views_changed)
                        TaskViewWriteResult.UNAVAILABLE -> actionError = tr(R.string.tf_views_unavailable)
                        TaskViewWriteResult.FAILED -> actionError = tr(R.string.tf_delete_failed)
                    }
                }
            },
            onDismiss = { if (!deleting) pendingDelete = null }
        )
    }
}

private enum class DateField { START, END }

@Composable
private fun FilterSheetHeader(resetEnabled: Boolean, onReset: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            tr(R.string.tf_title),
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        TextButton(
            enabled = resetEnabled,
            onClick = onReset,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
            modifier = Modifier.heightIn(min = 40.dp)
        ) {
            Text(tr(R.string.tf_reset))
        }
    }
}

@Composable
private fun FilterSection(
    title: String,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            if (trailing != null) trailing()
        }
        content()
    }
}

@Composable
private fun SavedViewsSection(
    views: List<TaskView>?,
    showUnavailable: Boolean,
    selectedViewName: String?,
    expanded: Boolean,
    enabled: Boolean,
    canDelete: Boolean,
    onToggleExpand: () -> Unit,
    onSelectTemporary: () -> Unit,
    onSelectView: (TaskView) -> Unit,
    onRequestDelete: (TaskView) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    FilterSection(
        title = tr(R.string.tf_views_section),
        trailing = if (views != null) ({
            Text(
                tr(R.string.tf_view_count, views.size, SavedTaskViewsCodec.MAX_VIEWS),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }) else null
    ) {
        if (showUnavailable) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = colors.surfaceContainerLow
            ) {
                Text(
                    tr(R.string.tf_views_unavailable),
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
            return@FilterSection
        }
        val canExpand = views != null
        Surface(
            onClick = { if (canExpand) onToggleExpand() },
            enabled = enabled && canExpand,
            shape = RoundedCornerShape(10.dp),
            color = colors.surfaceContainerLow,
            border = BorderStroke(1.dp, colors.outlineVariant)
        ) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 42.dp).padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    if (selectedViewName != null) Icons.Rounded.Bookmark else Icons.Rounded.BookmarkBorder,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (selectedViewName != null) colors.primary else colors.onSurfaceVariant
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    selectedViewName ?: tr(R.string.tf_temporary_filter),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (canExpand) {
                    Icon(
                        if (expanded) Icons.Rounded.KeyboardArrowUp else Icons.Rounded.KeyboardArrowDown,
                        contentDescription = tr(if (expanded) R.string.wb_collapse else R.string.wb_expand),
                        modifier = Modifier.size(20.dp),
                        tint = colors.onSurfaceVariant
                    )
                }
            }
        }
        if (expanded && views != null) {
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = colors.surfaceContainerLow,
                border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.7f))
            ) {
                Column(Modifier.fillMaxWidth()) {
                    SavedViewOptionRow(
                        label = tr(R.string.tf_temporary_filter),
                        selected = selectedViewName == null,
                        enabled = enabled,
                        onSelect = onSelectTemporary,
                        onDelete = null
                    )
                    if (views.isEmpty()) {
                        Text(
                            tr(R.string.tf_views_empty),
                            Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant
                        )
                    } else {
                        for (view in views) {
                            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                            SavedViewOptionRow(
                                label = view.name,
                                selected = selectedViewName == view.name,
                                enabled = enabled,
                                onSelect = { onSelectView(view) },
                                onDelete = if (canDelete) ({ onRequestDelete(view) }) else null
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusFilterSection(
    statuses: Set<Group>,
    pinnedOnly: Boolean,
    enabled: Boolean,
    onToggleStatus: (Group) -> Unit,
    onTogglePinned: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    FilterSection(
        title = tr(R.string.tf_status_section),
        trailing = if (statuses.isEmpty()) ({
            Text(
                tr(R.string.tf_status_default_hint),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
        }) else null
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            for (status in filterableStatuses) {
                CompactFilterChip(
                    label = status.label,
                    selected = status in statuses,
                    enabled = enabled,
                    onClick = { onToggleStatus(status) }
                )
            }
        }
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = enabled, role = Role.Switch, onClick = onTogglePinned)
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                tr(R.string.tf_pinned_only),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurface
            )
            Switch(
                checked = pinnedOnly,
                enabled = enabled,
                onCheckedChange = null,
                modifier = Modifier.clearAndSetSemantics { }
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProjectsFilterSection(
    selectedPaths: Set<String>,
    projectByPath: Map<String, TaskProjectOption>,
    canOpenPicker: Boolean,
    enabled: Boolean,
    onOpenPicker: () -> Unit,
    onRemoveProject: (String) -> Unit
) {
    FilterSection(
        title = tr(R.string.tf_projects_section),
        trailing = {
            TextButton(
                enabled = enabled && canOpenPicker,
                onClick = onOpenPicker,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                modifier = Modifier.heightIn(min = 36.dp)
            ) {
                Text(tr(R.string.tf_select_projects), style = MaterialTheme.typography.labelLarge)
                Icon(Icons.Rounded.ChevronRight, null, Modifier.size(16.dp))
            }
        }
    ) {
        if (selectedPaths.isEmpty()) {
            Text(
                tr(R.string.wb_all_projects),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                for (path in selectedPaths) {
                    val option = projectByPath[path] ?: continue
                    InputChip(
                        selected = true,
                        enabled = enabled,
                        onClick = { onRemoveProject(option.path) },
                        label = {
                            Text(
                                if (option.inCurrentList) option.displayLabel
                                else "${option.displayLabel} · ${tr(R.string.tf_project_missing)}",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        },
                        trailingIcon = {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = tr(R.string.tf_remove_project_cd, option.displayLabel),
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        modifier = Modifier.heightIn(min = 34.dp)
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TimeFilterSection(
    dateMode: TaskFilterDateMode,
    customDaysInput: String,
    start: LocalDate?,
    end: LocalDate?,
    dateError: TaskFilterDateError?,
    enabled: Boolean,
    onSelectMode: (TaskFilterDateMode) -> Unit,
    onCustomDaysChange: (String) -> Unit,
    onPickDate: (DateField) -> Unit
) {
    val fontScale = LocalDensity.current.fontScale
    FilterSection(title = tr(R.string.tf_time_section)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            val options = listOf(
                TaskFilterDateMode.ANY to tr(R.string.tf_time_any),
                TaskFilterDateMode.PRESET_1 to tr(R.string.wb_today),
                TaskFilterDateMode.PRESET_7 to tr(R.string.wb_week),
                TaskFilterDateMode.PRESET_30 to trCount(R.plurals.tf_days_summary, 30),
                TaskFilterDateMode.PRESET_90 to trCount(R.plurals.tf_days_summary, 90),
                TaskFilterDateMode.CUSTOM_DAYS to tr(R.string.tf_time_custom_days),
                TaskFilterDateMode.CUSTOM_RANGE to tr(R.string.tf_time_custom_range)
            )
            for ((mode, label) in options) {
                CompactFilterChip(
                    label = label,
                    selected = dateMode == mode,
                    enabled = enabled,
                    onClick = { onSelectMode(mode) }
                )
            }
        }
        if (dateMode == TaskFilterDateMode.CUSTOM_DAYS) {
            OutlinedTextField(
                value = customDaysInput,
                onValueChange = onCustomDaysChange,
                enabled = enabled,
                singleLine = true,
                label = { Text(tr(R.string.tf_days_label)) },
                isError = dateError == TaskFilterDateError.INVALID_DAYS,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth()
            )
        } else if (dateMode == TaskFilterDateMode.CUSTOM_RANGE) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val stacked = maxWidth < 300.dp || fontScale > 1.3f
                if (stacked) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        DateFieldButton(tr(R.string.tf_date_start), start, enabled, Modifier.fillMaxWidth()) {
                            onPickDate(DateField.START)
                        }
                        DateFieldButton(tr(R.string.tf_date_end), end, enabled, Modifier.fillMaxWidth()) {
                            onPickDate(DateField.END)
                        }
                    }
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DateFieldButton(tr(R.string.tf_date_start), start, enabled, Modifier.weight(1f)) {
                            onPickDate(DateField.START)
                        }
                        DateFieldButton(tr(R.string.tf_date_end), end, enabled, Modifier.weight(1f)) {
                            onPickDate(DateField.END)
                        }
                    }
                }
            }
        }
        dateError?.let {
            Text(it.message(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SortFilterSection(
    sort: BoardSort,
    enabled: Boolean,
    onSelectSort: (BoardSort) -> Unit
) {
    FilterSection(title = tr(R.string.tf_sort_section)) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            CompactFilterChip(
                label = tr(R.string.tf_sort_newest),
                selected = sort == BoardSort.UPDATED_DESC,
                enabled = enabled,
                onClick = { onSelectSort(BoardSort.UPDATED_DESC) }
            )
            CompactFilterChip(
                label = tr(R.string.tf_sort_oldest),
                selected = sort == BoardSort.UPDATED_ASC,
                enabled = enabled,
                onClick = { onSelectSort(BoardSort.UPDATED_ASC) }
            )
        }
    }
}

@Composable
private fun FilterSheetFooter(
    hint: String?,
    isError: Boolean,
    saveEnabled: Boolean,
    applyEnabled: Boolean,
    onSave: () -> Unit,
    onApply: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val fontScale = LocalDensity.current.fontScale
    HorizontalDivider(color = colors.outlineVariant)
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (hint != null) {
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = if (isError) colors.error else colors.onSurfaceVariant
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val stacked = maxWidth < 300.dp || fontScale > 1.35f
            if (stacked) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onApply, enabled = applyEnabled, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
                        Text(tr(R.string.tf_apply), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = onSave, enabled = saveEnabled, modifier = Modifier.fillMaxWidth().heightIn(min = 44.dp)) {
                        Text(tr(R.string.tf_save_view), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onSave, enabled = saveEnabled, modifier = Modifier.heightIn(min = 44.dp)) {
                        Text(tr(R.string.tf_save_view), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Button(onClick = onApply, enabled = applyEnabled, modifier = Modifier.weight(1f).heightIn(min = 44.dp)) {
                        Text(tr(R.string.tf_apply), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactFilterChip(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = if (selected) ({ Icon(Icons.Rounded.Check, null, Modifier.size(16.dp)) }) else null,
        modifier = Modifier.heightIn(min = 34.dp)
    )
}

@Composable
private fun SavedViewOptionRow(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onSelect: () -> Unit,
    onDelete: (() -> Unit)?
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .clickable(enabled = enabled, onClick = onSelect)
            .semantics { this.selected = selected; role = Role.Button }
            .padding(start = 12.dp, end = if (onDelete != null) 4.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            if (selected) Icons.Rounded.Check else Icons.Rounded.BookmarkBorder,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = if (selected) colors.primary else colors.onSurfaceVariant
        )
        Spacer(Modifier.width(8.dp))
        Text(
            label,
            Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) colors.primary else colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        if (onDelete != null) {
            IconButton(onClick = onDelete, enabled = enabled, modifier = Modifier.size(38.dp)) {
                Icon(
                    Icons.Rounded.DeleteOutline,
                    contentDescription = tr(R.string.tf_delete_view_cd, label),
                    modifier = Modifier.size(18.dp),
                    tint = colors.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DateFieldButton(
    label: String,
    date: LocalDate?,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val valueText = date?.let { formatFilterDate(it, includeYear = true) } ?: tr(R.string.tf_date_pick)
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = modifier.heightIn(min = 44.dp)
    ) {
        Icon(
            Icons.Rounded.CalendarToday,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
            tint = if (date != null) colors.primary else colors.onSurfaceVariant
        )
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                valueText,
                fontSize = 13.sp,
                color = if (date != null) colors.onSurface else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectMultiSelectSheet(
    options: List<TaskProjectOption>,
    selected: Set<String>,
    onToggle: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var query by remember { mutableStateOf("") }
    val term = query.trim()
    val filtered = remember(options, term) {
        if (term.isEmpty()) options
        else options.filter {
            it.baseName.contains(term, ignoreCase = true) ||
                it.displayLabel.contains(term, ignoreCase = true) ||
                it.path.contains(term, ignoreCase = true)
        }
    }
    val maxHeight = with(LocalDensity.current) { (LocalWindowInfo.current.containerSize.height.toDp() * 0.78f) }
        .coerceAtLeast(240.dp)

    LiteModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = colors.surface
    ) {
        Column(Modifier.fillMaxWidth().heightIn(max = maxHeight).imePadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    tr(R.string.tf_projects_section),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                if (selected.isNotEmpty()) {
                    TextButton(onClick = onClear, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                        Text(tr(R.string.tf_project_clear_selected))
                    }
                }
                TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                    Text(tr(R.string.tf_done))
                }
            }
            if (options.size > 6) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    placeholder = { Text(tr(R.string.tf_project_search_hint)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
                    trailingIcon = if (query.isNotEmpty()) ({
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Rounded.Close, tr(R.string.search_clear), Modifier.size(18.dp))
                        }
                    }) else null,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp)
                )
            }
            if (filtered.isEmpty()) {
                Text(
                    tr(R.string.tf_projects_empty),
                    Modifier.padding(horizontal = 20.dp, vertical = 24.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant
                )
            } else {
                LazyColumn(
                    Modifier.weight(1f, fill = false).fillMaxWidth().nestedScroll(ModelPickerScrollBoundary),
                    contentPadding = PaddingValues(bottom = 16.dp)
                ) {
                    items(filtered, key = { it.path }) { option ->
                        val checked = option.path in selected
                        val subtitle = buildString {
                            if (option.parentPath.isNotBlank()) append(option.parentPath)
                            if (!option.inCurrentList) {
                                if (isNotEmpty()) append(" · ")
                                append(tr(R.string.tf_project_missing))
                            }
                        }
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable(role = Role.Checkbox) { onToggle(option.path) }
                                .heightIn(min = 48.dp)
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                if (option.path.isEmpty()) Icons.Rounded.Forum else Icons.Rounded.FolderOpen,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                                tint = if (checked) colors.primary else colors.onSurfaceVariant
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    option.baseName,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.onSurface
                                )
                                if (subtitle.isNotEmpty()) {
                                    Text(
                                        subtitle,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        maxLines = 2,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                            Checkbox(
                                checked = checked,
                                onCheckedChange = null,
                                modifier = Modifier.clearAndSetSemantics { }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskDatePickerDialog(
    title: String,
    initial: LocalDate?,
    onConfirm: (LocalDate) -> Unit,
    onDismiss: () -> Unit
) {
    val state = rememberDatePickerState(initialSelectedDateMillis = initial?.toPickerUtcMillis())
    LiteDialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 24.dp).widthIn(max = 420.dp).fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh
        ) {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    title,
                    Modifier.padding(start = 20.dp, top = 16.dp, end = 20.dp),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold
                )
                DatePicker(state = state, title = null, showModeToggle = true)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) { Text(tr(R.string.wb_cancel)) }
                    Spacer(Modifier.width(8.dp))
                    TextButton(
                        enabled = state.selectedDateMillis != null,
                        onClick = { state.selectedDateMillis?.let { onConfirm(pickerUtcMillisToLocalDate(it)) } }
                    ) {
                        Text(tr(R.string.tf_confirm))
                    }
                }
            }
        }
    }
}

@Composable
private fun SaveTaskViewDialog(
    existing: List<TaskView>?,
    saving: Boolean,
    onSave: suspend (String) -> String?,
    onDismiss: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val colors = MaterialTheme.colorScheme
    LiteAlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = colors.surface,
        title = { Text(tr(R.string.tf_save_view_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it; error = null },
                enabled = !saving,
                singleLine = true,
                label = { Text(tr(R.string.tf_view_name_label)) },
                isError = error != null,
                supportingText = error?.let { msg -> { Text(msg, color = colors.error) } },
                modifier = Modifier.fillMaxWidth()
            )
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) { Text(tr(R.string.wb_cancel)) }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = {
                    if (saving) return@TextButton
                    val validation = validateTaskViewName(name, existing)
                    if (validation != null) {
                        error = validation.message()
                        return@TextButton
                    }
                    val trimmed = name.trim()
                    error = null
                    scope.launch {
                        val failure = onSave(trimmed)
                        if (failure != null) error = failure
                    }
                }
            ) {
                Text(tr(R.string.tf_save_confirm))
            }
        }
    )
}

@Composable
private fun DeleteTaskViewDialog(
    viewName: String,
    deleting: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    LiteAlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        containerColor = MaterialTheme.colorScheme.surface,
        title = { Text(tr(R.string.tf_delete_view_title)) },
        text = { Text(tr(R.string.tf_delete_view_message, viewName)) },
        dismissButton = {
            TextButton(enabled = !deleting, onClick = onDismiss) { Text(tr(R.string.wb_cancel)) }
        },
        confirmButton = {
            TextButton(enabled = !deleting, onClick = onConfirm) {
                Text(tr(R.string.tf_delete_confirm), color = MaterialTheme.colorScheme.error)
            }
        }
    )
}
