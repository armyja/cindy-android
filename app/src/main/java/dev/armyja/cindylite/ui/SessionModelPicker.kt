package dev.armyja.cindylite.ui

import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.StarOutline
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.FavoriteChange
import dev.armyja.cindylite.tasks.FavoriteFast
import dev.armyja.cindylite.tasks.FavoriteSource
import dev.armyja.cindylite.tasks.ModelFavorites
import dev.armyja.cindylite.tasks.ModelIssue
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.SavedModel
import dev.armyja.cindylite.tasks.Task
import dev.armyja.cindylite.tasks.favoriteConfig
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.security.MessageDigest

internal const val MODEL_PICKER_SHEET_FRACTION = 0.56f
private const val MODEL_PICKER_MIN_SHEET_DP = 320f
private const val MODEL_PICKER_TOP_RESERVED_DP = 64f
private const val MODEL_PICKER_TOP_CLEARANCE_DP = 12f
private const val MODEL_PICKER_HANDLE_DP = 48f
private const val MODEL_PICKER_PROVIDER_HEIGHT_DP = 48f
private const val MODEL_PICKER_FOOTER_PADDING_DP = 12f
internal const val MODEL_PICKER_MIN_SCROLL_DP = 72f

/** Keep unused vertical drag and fling inside the picker. The sheet's own
 * handle is a sibling, so it remains available for deliberate dismissal. */
internal object ModelPickerScrollBoundary : NestedScrollConnection {
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
        Offset(0f, available.y)

    override suspend fun onPostFling(consumed: Velocity, available: Velocity) =
        Velocity(0f, available.y)
}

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

internal fun modelPickerInitialEffort(taskEffort: String?, choice: ModelOption?): String {
    val level = if (choice?.pending == true) choice.pendingEffort else taskEffort
    return choice?.level(level).orEmpty()
}

internal fun modelPickerProviders(options: List<ModelOption>): List<ModelOption> {
    val previous = modelPickerInitialChoice(options)
    return options.distinctBy { it.providerId }.sortedByDescending { it.providerId == previous?.providerId }
}

internal fun modelPickerAfterProvider(options: List<ModelOption>, providerId: String?, taskEffort: String?): ModelPickerPicked {
    val active = options.firstOrNull { it.current }
    val previous = modelPickerInitialChoice(options)
    val choice = previous?.takeIf { it.providerId == providerId } ?: active?.takeIf { it.providerId == providerId }
    return ModelPickerPicked(choice, modelPickerInitialEffort(taskEffort, choice))
}

internal fun modelPickerAfterSelect(option: ModelOption, currentEffort: String, taskEffort: String?): ModelPickerPicked {
    val preferred = when {
        option.pending -> option.pendingEffort
        option.current -> taskEffort
        else -> currentEffort
    }
    return ModelPickerPicked(option, option.level(preferred))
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
    if (effort != current.level(effort)) return false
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

internal fun redactedWireSegment(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return buildString(32) {
        for (i in 0 until 16) append(((digest[i].toInt() and 0xff) + 0x100).toString(16).substring(1))
    }
}

private fun redactedProviderKey(providerId: String): String =
    if (providerId.startsWith("agent-device-favorite:") || providerId.startsWith("provider-share-favorite:")) {
        "h:${redactedWireSegment(providerId)}"
    } else "${providerId.length}:$providerId"

internal fun modelPickerOptionKey(option: ModelOption): String {
    val src = when (val source = option.favoriteSource) {
        null -> "0"
        else -> source.wireId?.let { "1:${redactedWireSegment(it)}" } ?: "!"
    }
    val fast = option.favoriteFast?.name.orEmpty()
    return "${option.agent}/$src/$fast/${redactedProviderKey(option.providerId)}${option.model}"
}

private data class SpeedGroupKey(
    val source: FavoriteSource?, val providerId: String, val model: String, val agent: String, val effort: String
)

internal fun speedGroupKey(line: PickerLine): Any = SpeedGroupKey(
    line.option.favoriteSource, line.option.providerId, line.option.model, line.option.agent, line.effort
)

internal enum class FavoriteStarState { LOADING, FAILED, READ_ONLY, UNSUPPORTED, READY }

internal fun favoriteStarState(
    hasFavorites: Boolean,
    connected: Boolean,
    readOnly: Boolean,
    loading: Boolean,
    failed: Boolean,
    supported: Boolean
): FavoriteStarState = when {
    readOnly || !connected -> FavoriteStarState.READ_ONLY
    !hasFavorites -> FavoriteStarState.UNSUPPORTED
    loading -> FavoriteStarState.LOADING
    failed -> FavoriteStarState.FAILED
    !supported -> FavoriteStarState.UNSUPPORTED
    else -> FavoriteStarState.READY
}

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

internal fun modelPickerRowHint(
    line: PickerLine,
    baseSource: String?,
    showStandardSpeed: Boolean
): String? {
    val parts = buildList {
        baseSource?.takeIf { it.isNotBlank() }?.let(::add)
        if (line.fast != null || showStandardSpeed) add(modelFavoriteFastLabel(line.fast))
    }
    return parts.takeIf { it.isNotEmpty() }?.joinToString(" · ")
}

internal fun modelPickerRowNotice(
    line: PickerLine,
    unsupportedRowReason: String?
): String? = when {
    line.speedMismatch -> tr(R.string.model_favorite_mismatch)
    unsupportedRowReason != null -> unsupportedRowReason
    else -> null
}

private fun favoriteButtonLabel(line: PickerLine, state: FavoriteStarState): String {
    val option = line.option
    val remove = line.favorite != null
    return when (state) {
        FavoriteStarState.LOADING -> tr(R.string.model_favorite_loading)
        FavoriteStarState.FAILED -> tr(R.string.model_favorites_read_failed)
        FavoriteStarState.READ_ONLY -> tr(R.string.model_favorite_read_only)
        FavoriteStarState.UNSUPPORTED -> if (option.favoriteSource != null && option.favoriteSource.wireId == null) {
            tr(R.string.model_favorite_source_missing)
        } else tr(R.string.model_favorite_unsupported)
        FavoriteStarState.READY -> if (line.fast != null) {
            tr(if (remove) R.string.model_favorite_remove_speed else R.string.model_favorite_add_speed,
                option.label, modelEngine(option.agent), effortName(line.effort), modelFavoriteFastLabel(line.fast))
        } else {
            tr(if (remove) R.string.model_favorite_remove else R.string.model_favorite_add,
                option.label, modelEngine(option.agent), effortName(line.effort))
        }
    }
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
    favorites: ModelFavorites? = null,
    errorText: (Throwable) -> String = { error ->
        (error as? ModelIssue)?.message ?: tr(R.string.chat_model_incompatible)
    }
) {
    var options by remember { mutableStateOf(emptyList<ModelOption>()) }
    var error by remember { mutableStateOf<String?>(null) }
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
            if (loaded.isEmpty()) error = tr(R.string.chat_model_empty)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            error = errorText(e)
        }
    }

    UnifiedModelPicker(options, task.effort, busy, favorites, onConfirm, modifier,
        task = task, connected = connected, error = error, retry = { attempt++ })
}

@Composable
internal fun UnifiedModelPicker(
    options: List<ModelOption>,
    initialEffort: String?,
    busy: Boolean,
    favorites: ModelFavorites?,
    onConfirm: (ModelOption, String) -> Unit,
    modifier: Modifier = Modifier,
    task: Task? = null,
    connected: Boolean = true,
    error: String? = null,
    retry: () -> Unit = {},
    info: String? = null,
    readOnly: Boolean = false,
    resetLabel: String? = null,
    onReset: (() -> Unit)? = null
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

    val previous = remember(options) { modelPickerInitialChoice(options) }
    val providers = remember(options) { modelPickerProviders(options) }
    var provider by remember(options) { mutableStateOf<String?>(null) }
    var choice by remember(options, initialEffort) { mutableStateOf(previous) }
    var effort by remember(options, initialEffort) { mutableStateOf(modelPickerInitialEffort(initialEffort, previous)) }
    val scope = rememberCoroutineScope()
    val source by rememberUpdatedState(favorites)
    var saved by remember { mutableStateOf<List<SavedModel>?>(null) }
    var favoriteError by remember { mutableStateOf<String?>(null) }
    var savingStar by remember { mutableStateOf(false) }
    var loadingStars by remember { mutableStateOf(false) }
    var syncToken by remember { mutableIntStateOf(0) }
    val colors = MaterialTheme.colorScheme
    val loading = options.isEmpty() && error == null
    val hasFavorites = favorites != null
    val canSyncFavorites = hasFavorites && connected && !readOnly
    val listState = key(provider) { rememberLazyListState() }
    DisposableEffect(Unit) {
        onDispose { syncToken++ }
    }
    suspend fun sync(change: FavoriteChange?) {
        val token = ++syncToken
        try {
            favoriteError = null
            if (change == null) loadingStars = true
            val reply = source?.request(change)
            if (token != syncToken) return
            saved = reply
            // A keyed lazy list otherwise keeps the former first model in place
            // and hides newly loaded favorites just above the viewport.
            if (change != null && change.remove == null ||
                !listState.canScrollBackward && !listState.isScrollInProgress) {
                listState.requestScrollToItem(0)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            if (token != syncToken) return
            // A lost write receipt requires a fresh snapshot, never a second mutation.
            saved = null
            favoriteError = tr(if (change == null) R.string.model_favorites_read_failed else R.string.model_favorites_unconfirmed)
        } finally {
            if (token == syncToken) {
                savingStar = false
                loadingStars = false
            }
        }
    }
    // Key only on stable capability/task identity, never on an unstable SAM lambda instance.
    LaunchedEffect(canSyncFavorites, task?.id) {
        syncToken++
        saved = null
        favoriteError = null
        savingStar = false
        loadingStars = false
        if (canSyncFavorites) sync(null)
    }

    val visible = remember(options, provider) { options.filter { provider == null || it.providerId == provider } }
    val sources = remember(visible) { modelPickerSourceLabels(visible) }
    val current = choice
    val engines = remember(visible, current) { if (current == null) emptyList() else visible.harnessesFor(current) }
    val lines = remember(visible, saved, current, effort, initialEffort) {
        pickerLines(visible, saved.orEmpty(), current, effort, initialEffort)
    }
    val multiSpeedGroups = remember(lines) {
        lines.groupBy(::speedGroupKey)
            .filterValues { group -> group.map { it.fast }.distinct().size > 1 }.keys
    }
    val showHarnesses = engines.size > 1 || current?.unavailable != null && engines.isNotEmpty()
    val changed = modelPickerCanConfirm(current, provider ?: current?.providerId, previous, initialEffort,
        previous?.takeIf { it.pending }, effort, connected, busy || savingStar || readOnly)
    val action = modelPickerActionState(current, provider ?: current?.providerId, visible, task?.agent ?: current?.agent.orEmpty(),
        task?.providerId ?: current?.providerId, task?.running == true, previous?.pending == true)
    val enabled = !busy && connected && !readOnly && !savingStar && error == null
    val pickerStarState = favoriteStarState(
        hasFavorites = hasFavorites, connected = connected, readOnly = readOnly,
        loading = loadingStars || (canSyncFavorites && saved == null && favoriteError == null),
        failed = favoriteError != null, supported = true
    )
    fun pick(value: ModelPickerPicked) {
        choice = value.choice
        effort = value.effort
    }
    fun filter(id: String?) {
        if (provider == id) return
        provider = id
        if (id != null && choice?.providerId != id) pick(modelPickerAfterProvider(options, id, initialEffort))
    }

    @Composable fun Controls() {
        if (current != null && (showHarnesses || current.efforts.isNotEmpty())) {
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = .55f))
            if (showHarnesses) {
                Text(tr(R.string.model_picker_harness), style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    engines.forEach { option ->
                        FilterChip(current === option, {
                            if (current !== option) pick(modelPickerAfterSelect(option, effort, initialEffort))
                        }, { Text(modelEngine(option.agent)) }, enabled = enabled)
                    }
                }
            }
            if (current.efforts.isNotEmpty()) {
                Text(tr(R.string.chat_effort), Modifier.padding(top = 4.dp),
                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                EffortChips(current.efforts, effort, enabled = enabled && current.unavailable == null) { effort = it }
            }
        }
    }

    // Let the list and the effort controls handle their own gestures first.
    // A swipe starting on a margin, provider chip or button scrolls the same list.
    Column(modifier.fillMaxWidth().height(viewport.contentHeightDp.dp)
        .nestedScroll(ModelPickerScrollBoundary)
        .scrollable(listState, Orientation.Vertical, reverseDirection = true)
        .padding(horizontal = 16.dp)) {
        LazyRow(Modifier.fillMaxWidth().height(providerHeight), horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (providers.size > 1) item {
                ModelProviderTile(null, provider == null, !busy) { filter(null) }
            }
            items(providers, key = { it.providerId }) { entry ->
                ModelProviderTile(entry, entry.providerId == provider || providers.size == 1, !busy) {
                    filter(entry.providerId)
                }
            }
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f), state = listState, contentPadding = PaddingValues(bottom = 4.dp)) {
            if (onReset != null && resetLabel != null) item {
                TextButton(onClick = onReset, enabled = !busy && !savingStar) { Text(resetLabel) }
            }
            if (info != null) item {
                Text(info, Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
            when {
                error != null -> item {
                    Text(error, Modifier.fillMaxWidth().padding(vertical = 18.dp), color = colors.error,
                        style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
                loading -> item {
                    Text(tr(R.string.chat_model_loading), Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                }
                else -> {
                    when (pickerStarState) {
                        FavoriteStarState.FAILED -> item {
                            TextButton(
                                onClick = {
                                    if (!savingStar && !loadingStars && canSyncFavorites) {
                                        loadingStars = true
                                        scope.launch { sync(null) }
                                    }
                                },
                                enabled = !busy && !savingStar && !loadingStars && canSyncFavorites
                            ) {
                                Text(favoriteError.orEmpty(), style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        FavoriteStarState.READ_ONLY -> item {
                            Text(tr(R.string.model_favorite_read_only), Modifier.padding(vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        }
                        FavoriteStarState.UNSUPPORTED -> item {
                            Text(tr(R.string.model_favorite_unsupported), Modifier.padding(vertical = 2.dp),
                                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
                        }
                        // Keep list geometry stationary while favorites load; each row shows a fixed-slot indicator.
                        FavoriteStarState.LOADING, FavoriteStarState.READY -> Unit
                    }
                    items(lines, key = { it.key }) { line ->
                        val option = line.option
                        val favorite = line.favorite
                        val config = remember(option, line.effort) { option.favoriteConfig(line.effort) }
                        val rowSupported = favorite != null || config != null
                        val starState = favoriteStarState(
                            hasFavorites = hasFavorites, connected = connected, readOnly = readOnly,
                            loading = pickerStarState == FavoriteStarState.LOADING,
                            failed = pickerStarState == FavoriteStarState.FAILED,
                            supported = rowSupported
                        )
                        val rowUnsupportedReason = if (pickerStarState == FavoriteStarState.READY &&
                            starState == FavoriteStarState.UNSUPPORTED
                        ) favoriteButtonLabel(line, starState) else null
                        val showStdSpeed = speedGroupKey(line) in multiSpeedGroups
                        val baseSource = sources[line.optionKey] ?: option.providerName
                        val sourceHint = modelPickerRowHint(line, baseSource, showStdSpeed)
                        val rowNotice = modelPickerRowNotice(line, rowUnsupportedReason)
                        val starEnabled = starState == FavoriteStarState.READY && !busy && !savingStar &&
                            (favorite != null || config != null)
                        val starLabel = favoriteButtonLabel(line, starState)
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                ModelPickerRow(line, initialEffort, sourceHint, enabled && line.selectable, rowNotice) {
                                    if (line.selectable && !line.selected) pick(ModelPickerPicked(option, line.effort))
                                }
                            }
                            if (starState == FavoriteStarState.LOADING) {
                                Box(
                                    Modifier.size(48.dp).semantics { contentDescription = starLabel },
                                    contentAlignment = Alignment.Center
                                ) {
                                    CircularProgressIndicator(
                                        Modifier.size(16.dp),
                                        strokeWidth = 1.75.dp,
                                        color = colors.onSurfaceVariant.copy(alpha = 0.6f)
                                    )
                                }
                            } else {
                                IconButton(
                                    modifier = Modifier.size(48.dp),
                                    enabled = starEnabled,
                                    onClick = {
                                        val target = favorite?.config ?: config ?: return@IconButton
                                        if (!savingStar && starEnabled) {
                                            savingStar = true
                                            scope.launch {
                                                sync(FavoriteChange(target, favorite))
                                            }
                                        }
                                    }
                                ) {
                                    Icon(
                                        if (favorite != null) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                                        starLabel,
                                        Modifier.size(21.dp),
                                        tint = when {
                                            favorite != null && starEnabled -> colors.primary
                                            starEnabled -> colors.onSurfaceVariant
                                            else -> colors.onSurfaceVariant.copy(alpha = 0.38f)
                                        }
                                    )
                                }
                            }
                        }
                        if (spaceForEffort < 108f && line.selected) Controls()
                    }
                }
            }
        }
        if (spaceForEffort >= 108f && error == null && current != null) {
            key(current.providerId, current.model, current.agent) {
                Column(Modifier.fillMaxWidth().heightIn(max = spaceForEffort.dp).verticalScroll(rememberScrollState())) {
                    Controls()
                }
            }
        }
        Box(Modifier.fillMaxWidth().padding(vertical = 6.dp).height(footerHeight), contentAlignment = Alignment.Center) {
            Button(onClick = {
                if (error != null) retry()
                else if (changed && current != null) onConfirm(current, effort)
            }, enabled = if (error != null) connected && !busy && !savingStar else changed,
                modifier = Modifier.fillMaxWidth().height(footerHeight),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp)) {
                Text(when {
                    error != null -> tr(R.string.model_picker_retry)
                    loading -> tr(R.string.model_picker_loading)
                    readOnly -> tr(R.string.model_picker_unavailable)
                    else -> action.text()
                }, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
