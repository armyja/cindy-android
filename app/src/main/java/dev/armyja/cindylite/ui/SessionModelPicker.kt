package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.ModelIssue
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val MODEL_PICKER_SHEET_FRACTION = 0.56f
private const val MODEL_PICKER_MIN_SHEET_DP = 320f
private const val MODEL_PICKER_TOP_RESERVED_DP = 64f
private const val MODEL_PICKER_TOP_CLEARANCE_DP = 12f
private const val MODEL_PICKER_HANDLE_DP = 48f
private const val MODEL_PICKER_PROVIDER_HEIGHT_DP = 48f
private const val MODEL_PICKER_FOOTER_PADDING_DP = 12f
internal const val MODEL_PICKER_MIN_SCROLL_DP = 72f

internal data class ModelPickerViewport(val contentHeightDp: Float, val sheetHeightDp: Float)

internal fun modelPickerFooterHeightDp(fontScale: Float): Float =
    maxOf(48f, 17f * fontScale.coerceAtLeast(0.5f) + 12f)

internal fun modelPickerChromeHeightDp(fontScale: Float): Float =
    MODEL_PICKER_PROVIDER_HEIGHT_DP + MODEL_PICKER_FOOTER_PADDING_DP + modelPickerFooterHeightDp(fontScale)

/** Stable sheet viewport: ~56% of the window, bounded so the top remains visible on short screens. */
internal fun modelPickerViewport(
    windowHeightDp: Float,
    safeTopDp: Float,
    safeBottomDp: Float,
    fontScale: Float
): ModelPickerViewport {
    val screen = windowHeightDp.takeIf { it.isFinite() && it > 0f } ?: 800f
    val safeTop = safeTopDp.takeIf { it.isFinite() && it > 0f } ?: 0f
    val safeBottom = safeBottomDp.takeIf { it.isFinite() && it > 0f } ?: 0f
    val topReserve = maxOf(safeTop + MODEL_PICKER_TOP_CLEARANCE_DP,
        minOf(MODEL_PICKER_TOP_RESERVED_DP, screen * 0.15f))
    val maxSheet = (screen - topReserve).coerceAtLeast(1f)
    val decoration = MODEL_PICKER_HANDLE_DP + safeBottom
    val minimum = decoration + modelPickerChromeHeightDp(fontScale) + MODEL_PICKER_MIN_SCROLL_DP
    val sheet = maxOf(screen * MODEL_PICKER_SHEET_FRACTION, MODEL_PICKER_MIN_SHEET_DP, minimum)
        .coerceAtMost(maxSheet)
    return ModelPickerViewport((sheet - decoration).coerceAtLeast(1f), sheet)
}

internal data class ModelPickerPicked(val choice: ModelOption?, val effort: String)

internal fun modelPickerInitialChoice(options: List<ModelOption>): ModelOption? =
    options.firstOrNull { it.pending } ?: options.firstOrNull { it.current }

private fun ModelOption.supportedEffort(preferred: String?): String =
    preferred?.takeIf { it in efforts } ?: defaultEffort.takeIf { it in efforts } ?: efforts.firstOrNull().orEmpty()

internal fun modelPickerInitialEffort(taskEffort: String?, choice: ModelOption?): String {
    val level = if (choice?.pending == true) choice.pendingEffort else taskEffort
    return choice?.supportedEffort(level).orEmpty()
}

internal fun modelPickerProviders(options: List<ModelOption>): List<ModelOption> {
    val previous = modelPickerInitialChoice(options)
    return options.distinctBy { it.providerId }.sortedByDescending { it.providerId == previous?.providerId }
}

internal fun modelPickerAfterProvider(options: List<ModelOption>, providerId: String?, task: Task): ModelPickerPicked {
    val active = options.firstOrNull { it.current }
    val previous = modelPickerInitialChoice(options)
    val choice = previous?.takeIf { it.providerId == providerId } ?: active?.takeIf { it.providerId == providerId }
    return ModelPickerPicked(choice, modelPickerInitialEffort(task.effort, choice))
}

internal fun modelPickerAfterSelect(option: ModelOption, currentEffort: String, task: Task): ModelPickerPicked {
    val preferred = when {
        option.pending -> option.pendingEffort
        option.current -> task.effort
        else -> currentEffort
    }
    return ModelPickerPicked(option, option.supportedEffort(preferred))
}

internal fun modelPickerCanConfirm(
    current: ModelOption?,
    provider: String?,
    previous: ModelOption?,
    taskEffort: String?,
    pending: ModelOption?,
    effort: String,
    connected: Boolean,
    busy: Boolean
): Boolean {
    if (!connected || busy || current == null || current.unavailable != null || current.providerId != provider) return false
    if (effort != current.supportedEffort(effort)) return false
    val previousEffort = modelPickerInitialEffort(taskEffort, pending ?: previous)
    return current != previous || effort != previousEffort
}

internal enum class ModelPickerAction { UNAVAILABLE, CHOOSE, PLUGIN, SWITCH, SUBMIT, APPLY }

internal data class ModelPickerActionState(val action: ModelPickerAction, val targetAgent: String? = null)

internal fun modelPickerActionState(
    current: ModelOption?,
    provider: String?,
    visible: List<ModelOption>,
    taskAgent: String,
    taskProviderId: String?,
    running: Boolean,
    hasPending: Boolean
): ModelPickerActionState {
    if (visible.none { it.unavailable == null }) return ModelPickerActionState(ModelPickerAction.UNAVAILABLE)
    if (current == null || current.providerId != provider) return ModelPickerActionState(ModelPickerAction.CHOOSE)
    if (current.agent.isNotBlank() && current.agent != taskAgent) {
        return if (current.agent == "acp") ModelPickerActionState(ModelPickerAction.PLUGIN)
        else ModelPickerActionState(ModelPickerAction.SWITCH, current.agent)
    }
    if (current.agent == "acp" && current.providerId != taskProviderId)
        return ModelPickerActionState(ModelPickerAction.PLUGIN)
    return ModelPickerActionState(if (running || hasPending) ModelPickerAction.SUBMIT else ModelPickerAction.APPLY)
}

internal fun modelPickerOptionKey(option: ModelOption): String =
    "${option.agent}/${option.providerId.length}:${option.providerId}${option.model}"

/** Compact provider/engine hint only when duplicate model names would otherwise be ambiguous. */
internal fun modelPickerSourceLabels(options: List<ModelOption>): Map<String, String> {
    val result = mutableMapOf<String, String>()
    for ((_, group) in options.groupBy { it.label }) {
        if (group.size <= 1) continue
        val providers = group.map { it.providerName }.distinct()
        val agents = group.map { it.agent }.distinct()
        for (option in group) {
            val parts = buildList {
                if (providers.size > 1) option.providerName.takeIf { it.isNotBlank() }?.let(::add)
                if (agents.size > 1 && option.agent.isNotBlank()) add(modelEngine(option.agent))
            }
            if (parts.isNotEmpty()) result[modelPickerOptionKey(option)] = parts.joinToString(" · ")
        }
    }
    return result
}

private fun ModelPickerActionState.text(): String = when (action) {
    ModelPickerAction.UNAVAILABLE -> tr(R.string.model_picker_unavailable)
    ModelPickerAction.CHOOSE -> tr(R.string.model_picker_choose)
    ModelPickerAction.PLUGIN -> tr(R.string.model_picker_plugin)
    ModelPickerAction.SWITCH -> tr(R.string.model_picker_switch, modelEngine(targetAgent.orEmpty()))
    ModelPickerAction.SUBMIT -> tr(R.string.model_picker_submit)
    ModelPickerAction.APPLY -> tr(R.string.model_picker_apply)
}

@Composable
internal fun SessionModelPicker(
    task: Task,
    connected: Boolean,
    busy: Boolean,
    load: suspend () -> List<ModelOption>,
    onConfirm: (ModelOption, String) -> Unit,
    modifier: Modifier = Modifier,
    errorText: (Throwable) -> String = { error ->
        (error as? ModelIssue)?.message ?: tr(R.string.chat_model_incompatible)
    }
) {
    val density = LocalDensity.current
    val window = LocalWindowInfo.current
    val insets = WindowInsets.safeDrawing
    val windowHeightDp = with(density) { window.containerSize.height.toDp().value }
    val safeTopDp = with(density) { insets.getTop(density).toDp().value }
    val safeBottomDp = with(density) { insets.getBottom(density).toDp().value }
    val viewport = remember(windowHeightDp, safeTopDp, safeBottomDp, density.fontScale) {
        modelPickerViewport(windowHeightDp, safeTopDp, safeBottomDp, density.fontScale)
    }
    val providerHeight = MODEL_PICKER_PROVIDER_HEIGHT_DP.dp
    val footerHeight = modelPickerFooterHeightDp(density.fontScale).dp
    val spaceForEffort = viewport.contentHeightDp - modelPickerChromeHeightDp(density.fontScale) -
        MODEL_PICKER_MIN_SCROLL_DP

    var options by remember { mutableStateOf(emptyList<ModelOption>()) }
    var error by remember { mutableStateOf<String?>(null) }
    var choice by remember { mutableStateOf<ModelOption?>(null) }
    var effort by remember { mutableStateOf("") }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt, connected) {
        error = null
        if (!connected) {
            error = tr(R.string.chat_model_reconnect)
            return@LaunchedEffect
        }
        try {
            val loaded = load()
            currentCoroutineContext().ensureActive()
            options = loaded
            val selected = modelPickerInitialChoice(loaded)
            choice = selected
            effort = modelPickerInitialEffort(task.effort, selected)
            if (loaded.isEmpty()) error = tr(R.string.chat_model_empty)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            error = errorText(e)
        }
    }

    val active = options.firstOrNull { it.current }
    val pending = options.firstOrNull { it.pending }
    val previous = pending ?: active
    val providers = remember(options) { modelPickerProviders(options) }
    var provider by remember(options) {
        mutableStateOf(previous?.providerId ?: providers.firstOrNull()?.providerId)
    }
    val visible = remember(options, provider, task.agent) {
        options.filter { it.providerId == provider }
            .sortedByDescending { it.agent == (previous?.agent ?: task.agent) }
    }
    val sourceLabels = remember(options) { modelPickerSourceLabels(options) }
    val listState = key(provider) { rememberLazyListState() }
    val colors = MaterialTheme.colorScheme
    val current = choice
    val changed = modelPickerCanConfirm(
        current = current, provider = provider, previous = previous, taskEffort = task.effort,
        pending = pending, effort = effort, connected = connected, busy = busy
    )
    val action = modelPickerActionState(
        current = current, provider = provider, visible = visible,
        taskAgent = task.agent, taskProviderId = task.providerId,
        running = task.running, hasPending = pending != null
    )
    val loading = error == null && options.isEmpty()
    val footerText = when {
        error != null -> tr(R.string.model_picker_retry)
        loading -> tr(R.string.model_picker_loading)
        else -> action.text()
    }
    val footerEnabled = when {
        error != null -> connected && !busy
        loading -> false
        else -> changed
    }

    Column(modifier.fillMaxWidth().height(viewport.contentHeightDp.dp).padding(horizontal = 16.dp)) {
        Box(
            Modifier.fillMaxWidth().padding(top = 4.dp).height((providerHeight - 4.dp).coerceAtLeast(0.dp)),
            contentAlignment = Alignment.CenterStart
        ) {
            if (providers.isNotEmpty()) {
                LazyRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(providers, key = { it.providerId }) { source ->
                        ModelProviderTile(
                            option = source,
                            selected = source.providerId == provider,
                            enabled = !busy,
                            onClick = {
                                if (provider != source.providerId) {
                                    provider = source.providerId
                                    val picked = modelPickerAfterProvider(options, provider, task)
                                    choice = picked.choice
                                    effort = picked.effort
                                }
                            }
                        )
                    }
                }
            }
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            state = listState,
            contentPadding = PaddingValues(bottom = 4.dp)
        ) {
            when {
                error != null -> item(key = "message:error") {
                    Text(
                        error.orEmpty(),
                        Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        color = colors.error,
                        style = MaterialTheme.typography.bodyMedium,
                        textAlign = TextAlign.Center
                    )
                }
                loading -> item(key = "message:loading") {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(tr(R.string.chat_model_loading), style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant)
                    }
                }
                options.isNotEmpty() -> {
                    items(visible, key = { modelPickerOptionKey(it) }) { option ->
                        val key = modelPickerOptionKey(option)
                        val source = sourceLabels[key]
                        val engine = if (source == null && option.agent != task.agent)
                            modelEngine(option.agent) else null
                        ModelPickerRow(
                            option = option,
                            selected = current == option,
                            source = source,
                            engine = engine,
                            enabled = !busy && option.unavailable == null,
                            onClick = {
                                if (choice != option) {
                                    val picked = modelPickerAfterSelect(option, effort, task)
                                    choice = picked.choice
                                    effort = picked.effort
                                }
                            }
                        )
                        // A compact landscape window can scroll the controls with the selected row.
                        if (spaceForEffort < 52f && option == current && option.efforts.isNotEmpty()) {
                            EffortChips(option.efforts, effort, enabled = !busy && connected && option.unavailable == null) {
                                effort = it
                            }
                        }
                    }
                }
            }
        }
        // Keep the controls reachable without having to scroll past every available model.
        if (spaceForEffort >= 52f && error == null && current != null && current.efforts.isNotEmpty()) {
            Column(Modifier.fillMaxWidth().heightIn(max = spaceForEffort.dp)) {
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
                if (spaceForEffort >= 48f + 30f * density.fontScale) {
                    Text(tr(R.string.chat_effort), Modifier.padding(top = 4.dp),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                EffortChips(current.efforts, effort, enabled = !busy && connected && current.unavailable == null) {
                    effort = it
                }
            }
        }
        Box(
            Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 6.dp).height(footerHeight),
            contentAlignment = Alignment.Center
        ) {
            Button(
                onClick = {
                    if (error != null) attempt++
                    else current?.let { onConfirm(it, effort) }
                },
                enabled = footerEnabled,
                modifier = Modifier.fillMaxWidth().height(footerHeight),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)
            ) {
                Text(footerText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun ModelProviderTile(
    option: ModelOption,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(44.dp)
            .clip(CircleShape)
            .background(if (selected) colors.primaryContainer else colors.surfaceContainerLow)
            .then(if (selected) Modifier.border(1.dp, colors.primary, CircleShape) else Modifier)
            .semantics { contentDescription = option.providerName }
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        ProviderIcon(option, Modifier.size(24.dp))
    }
}

@Composable
private fun ModelPickerRow(
    option: ModelOption,
    selected: Boolean,
    source: String?,
    engine: String?,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val description = buildList {
        add(option.label)
        source?.takeIf { it.isNotBlank() }?.let(::add)
        engine?.takeIf { it.isNotBlank() }?.let(::add)
        if (option.current) add(tr(R.string.model_picker_current))
        if (option.pending) add(tr(R.string.model_picker_pending))
        option.unavailable?.takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString(", ")
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = description }
            .heightIn(min = 48.dp)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    option.label,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.bodyLarge,
                    color = if (option.unavailable == null) colors.onSurface else colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (option.current) ModelPickerBadge(tr(R.string.model_picker_current), colors.secondary)
                if (option.pending) ModelPickerBadge(tr(R.string.model_picker_pending), colors.primary)
            }
            val hint = listOfNotNull(source, engine).filter { it.isNotBlank() }.distinct().joinToString(" · ")
            if (hint.isNotEmpty()) {
                Text(hint, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            option.unavailable?.takeIf { it.isNotBlank() }?.let { reason ->
                Text(reason, style = MaterialTheme.typography.bodySmall, color = colors.error,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (selected) {
            Icon(Icons.Rounded.Check, null, Modifier.size(20.dp), tint = colors.primary)
        }
    }
}

@Composable
private fun ModelPickerBadge(text: String, color: androidx.compose.ui.graphics.Color) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.background(colors.surfaceContainerHigh, CircleShape).padding(horizontal = 5.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            color = color,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
            maxLines = 1
        )
    }
}
