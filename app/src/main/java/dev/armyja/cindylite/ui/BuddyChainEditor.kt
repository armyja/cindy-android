package dev.armyja.cindylite.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyModelChoice
import dev.armyja.cindylite.tasks.BuddyModelRoute
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.ModelFavorites
import dev.armyja.cindylite.tasks.ModelOption
import dev.armyja.cindylite.tasks.readBuddyModelChoices
import dev.armyja.cindylite.tasks.modelFavorites
import dev.armyja.cindylite.tasks.withProviderBadges
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import org.json.JSONArray
import org.json.JSONObject

internal const val BUDDY_CHAIN_MAX_ROUTES = 5
internal const val BUDDY_CHAIN_CREATE_MAX_ROUTES = 1
internal const val BUDDY_CHAIN_MAX_JSON_CHARS = 12_000
internal const val BUDDY_CHAIN_CREATE_MAX_JSON_CHARS = 4_000
private val buddyChainHarnesses = setOf("claude", "codex", "pi", "acp")

/** One protocol route plus the original JSON object so unknown fields survive edits. */
internal data class BuddyChainRoute(
    val raw: JSONObject,
    val harness: String,
    val model: String,
    val providerId: String?,
    val effort: String,
    val fastMode: Any?
) {
    val agent: String get() = if (harness == "claude") "claude-code" else harness

    fun matches(choice: BuddyModelChoice): Boolean =
        harness == choice.harness && model == choice.model && providerId == choice.providerId

    fun toModelRoute(): BuddyModelRoute =
        BuddyModelRoute(harness, model, providerId, effort, fastMode == true || fastMode == "ultrafast")
}

private fun parseBuddyChainRoute(raw: JSONObject): BuddyChainRoute? {
    val harness = raw.opt("harness") as? String ?: return null
    if (harness !in buddyChainHarnesses) return null
    val model = raw.opt("model") as? String ?: return null
    if (model.isBlank() || model.length > 256 || model.any(Char::isISOControl)) return null
    if (!raw.has("providerId") || !raw.has("effort") || !raw.has("fastMode")) return null
    val providerId = when (val value = raw.opt("providerId")) {
        null, JSONObject.NULL -> null
        is String -> value.takeIf {
            it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl)
        } ?: return null
        else -> return null
    }
    val effort = when (val value = raw.opt("effort")) {
        is String -> value.takeIf { it.length <= 64 && it.none(Char::isISOControl) } ?: return null
        else -> return null
    }
    val fastMode = when (val value = raw.opt("fastMode")) {
        is Boolean -> value
        is String -> value.takeIf { it == "ultrafast" } ?: return null
        else -> return null
    }
    return BuddyChainRoute(raw, harness, model, providerId, effort, fastMode)
}

/** Parse a protocol chain without dropping shape validation; null means unsupported/invalid. */
internal fun buddyChainRoutes(modelChain: String): List<BuddyChainRoute>? {
    if (modelChain.length > BUDDY_CHAIN_MAX_JSON_CHARS) return null
    val array = try {
        JSONArray(modelChain)
    } catch (_: Exception) {
        return null
    }
    if (array.length() > BUDDY_CHAIN_MAX_ROUTES) return null
    val routes = ArrayList<BuddyChainRoute>(array.length())
    for (index in 0 until array.length()) {
        val raw = array.optJSONObject(index) ?: return null
        routes += parseBuddyChainRoute(raw) ?: return null
    }
    return routes
}

/** Creating accepts exactly one custom route; settings accept one to five routes. */
internal fun validBuddyChain(modelChain: String, creating: Boolean): Boolean {
    val limit = if (creating) BUDDY_CHAIN_CREATE_MAX_JSON_CHARS else BUDDY_CHAIN_MAX_JSON_CHARS
    if (modelChain.length !in 2..limit) return false
    val routes = buddyChainRoutes(modelChain) ?: return false
    val max = if (creating) BUDDY_CHAIN_CREATE_MAX_ROUTES else BUDDY_CHAIN_MAX_ROUTES
    return routes.size in 1..max
}

private fun validBuddyChoiceEffort(choice: BuddyModelChoice, effort: String): Boolean =
    effort in choice.efforts || effort.isEmpty() && choice.efforts.isEmpty()

private fun newBuddyChainRoute(choice: BuddyModelChoice, effort: String): JSONObject = JSONObject()
    .put("harness", choice.harness)
    .put("model", choice.model)
    .put("providerId", choice.providerId)
    .put("effort", effort)
    .put("fastMode", false)

/** Append a route. Existing raw route objects (including unknown fields) stay untouched. */
internal fun appendBuddyChainRoute(
    modelChain: String,
    choice: BuddyModelChoice,
    effort: String,
    creating: Boolean = false
): String? {
    val routes = buddyChainRoutes(modelChain) ?: return null
    val max = if (creating) BUDDY_CHAIN_CREATE_MAX_ROUTES else BUDDY_CHAIN_MAX_ROUTES
    if (routes.size >= max || !validBuddyChoiceEffort(choice, effort)) return null
    val array = JSONArray()
    for (route in routes) array.put(route.raw)
    array.put(newBuddyChainRoute(choice, effort))
    return array.toString()
}

/**
 * Replace one route's known fields while preserving every unknown field already present on
 * that slot. Selecting a different model resets fastMode to false; an effort-only change keeps
 * the slot's original fastMode and extra metadata.
 */
internal fun updateBuddyChainRoute(
    modelChain: String,
    index: Int,
    choice: BuddyModelChoice,
    effort: String
): String? {
    val routes = buddyChainRoutes(modelChain) ?: return null
    val old = routes.getOrNull(index) ?: return null
    if (!validBuddyChoiceEffort(choice, effort)) return null
    val sameRoute = old.matches(choice)
    val updated = JSONObject(old.raw.toString())
        .put("harness", choice.harness)
        .put("model", choice.model)
        .put("providerId", choice.providerId)
        .put("effort", effort)
    if (!sameRoute) updated.put("fastMode", false)
    val array = JSONArray()
    for ((routeIndex, route) in routes.withIndex()) {
        array.put(if (routeIndex == index) updated else route.raw)
    }
    return array.toString()
}

internal fun buddyChainOptionMatches(option: ModelOption, query: String): Boolean {
    val term = query.trim()
    if (term.isEmpty()) return true
    return listOf(
        option.label, option.model, option.providerName, option.providerId,
        option.agent, modelEngine(option.agent)
    ).any { it.contains(term, ignoreCase = true) }
}

internal fun removeBuddyChainRoute(modelChain: String, index: Int): String? {
    val routes = buddyChainRoutes(modelChain) ?: return null
    if (index !in routes.indices) return null
    val array = JSONArray()
    for ((routeIndex, route) in routes.withIndex()) {
        if (routeIndex != index) array.put(route.raw)
    }
    return array.toString()
}

private fun BuddyModelChoice.toBuddyOption(current: Boolean): ModelOption = ModelOption(
    model = model,
    label = label,
    efforts = efforts,
    defaultEffort = defaultEffort,
    providerId = providerId,
    providerName = providerName,
    agent = agent,
    current = current,
    providerIcon = providerIcon
)

/** Preserve both the computer default chain and the last custom draft across mode toggles. */
internal data class BuddyChainToggleState(
    val defaultChain: String? = null,
    val customChain: String? = null
) {
    fun observe(followsDefault: Boolean, modelChain: String): BuddyChainToggleState =
        if (followsDefault) copy(defaultChain = modelChain) else copy(customChain = modelChain)

    fun switchTo(followsDefault: Boolean, currentChain: String): Pair<String, BuddyChainToggleState> =
        if (followsDefault) (defaultChain ?: currentChain) to this
        else (customChain ?: currentChain) to this
}

/**
 * Shared editable model-chain draft for buddy creation and settings. It never saves to the
 * host; callers submit the emitted JSON string only with their own verified panel action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun BuddyChainEditor(
    devices: BuddyDevices,
    pc: Computer,
    target: BuddyModelTarget?,
    followsDefault: Boolean,
    modelChain: String,
    enabled: Boolean,
    onChange: (Boolean, String) -> Unit
) {
    val creating = target == null
    val scopeKey = Triple(pc.id, target?.deviceId, target?.botId)
    val routes = remember(modelChain) { buddyChainRoutes(modelChain) }
    var toggleState by remember(scopeKey) {
        mutableStateOf(BuddyChainToggleState(
            defaultChain = if (followsDefault) modelChain else null,
            customChain = if (!followsDefault) modelChain else null
        ))
    }
    LaunchedEffect(followsDefault, modelChain) {
        toggleState = toggleState.observe(followsDefault, modelChain)
    }
    var choices by remember(scopeKey) { mutableStateOf<List<BuddyModelChoice>?>(null) }
    var loadFailed by remember(scopeKey) { mutableStateOf(false) }
    var attempt by remember(scopeKey) { mutableIntStateOf(0) }
    LaunchedEffect(scopeKey, pc.online, pc.enabled, attempt) {
        choices = null
        loadFailed = false
        if (!pc.online || !pc.enabled) {
            loadFailed = true
            return@LaunchedEffect
        }
        try {
            val loaded = devices.withBuddyDevice(pc, target) { it.readBuddyModelChoices() }
            currentCoroutineContext().ensureActive()
            choices = loaded
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            if (currentCoroutineContext().isActive) loadFailed = true
        }
    }
    val latestEnabled by rememberUpdatedState(enabled)
    val latestOnChange by rememberUpdatedState(onChange)
    val latestModelChain by rememberUpdatedState(modelChain)
    var pickerSlot by remember(scopeKey) { mutableIntStateOf(-1) }
    var pickerQuery by remember(scopeKey) { mutableStateOf("") }
    val offline = !pc.online || !pc.enabled
    val favorites = remember(devices, pc, target, enabled, offline) {
        if (!enabled || offline) null else ModelFavorites { change ->
            devices.withBuddyDevice(pc, target) { it.modelFavorites(change) }
        }
    }
    val colors = MaterialTheme.colorScheme
    val parseFailed = routes == null
    val tooManyForCreate = creating && routes != null && routes.size > BUDDY_CHAIN_CREATE_MAX_ROUTES
    val chainValid = remember(modelChain, creating) { validBuddyChain(modelChain, creating) }
    val editableChain = enabled && !offline && !followsDefault && routes != null && !tooManyForCreate
    fun toggleFollow(next: Boolean) {
        if (!latestEnabled || next == followsDefault) return
        val (nextChain, nextState) = toggleState.switchTo(next, latestModelChain)
        toggleState = nextState
        latestOnChange(next, nextChain)
    }
    fun emitCustom(next: String) {
        toggleState = toggleState.copy(customChain = next)
        latestOnChange(false, next)
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                tr(R.string.buddy_chain_follow_default),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium
            )
            Switch(checked = followsDefault, onCheckedChange = { toggleFollow(it) }, enabled = enabled)
        }
        when {
            parseFailed -> Text(
                tr(R.string.buddy_chain_unsupported),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error
            )
            tooManyForCreate -> Text(
                tr(R.string.buddy_chain_create_single),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error
            )
            routes.isEmpty() && !followsDefault -> Text(
                tr(R.string.buddy_chain_empty),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
            !chainValid && !followsDefault -> Text(
                tr(R.string.buddy_chain_unsupported),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error
            )
        }
        if (choices == null && !loadFailed) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    tr(R.string.buddy_chain_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        } else if (loadFailed) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    tr(R.string.buddy_chain_load_failed),
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.error
                )
                TextButton(onClick = { attempt++ }) { Text(tr(R.string.buddy_chain_retry)) }
            }
        }
        if (routes != null && !tooManyForCreate) {
            for ((index, route) in routes.withIndex()) {
                val choice = choices?.firstOrNull { route.matches(it) }
                ChainRouteRow(
                    index = index,
                    route = route,
                    choice = choice,
                    missing = choices != null && choice == null,
                    canEdit = editableChain,
                    canRemove = !creating,
                    onReplace = { if (editableChain) { pickerSlot = index; pickerQuery = "" } },
                    onRemove = {
                        if (editableChain) {
                            removeBuddyChainRoute(modelChain, index)?.let { emitCustom(it) }
                        }
                    }
                )
            }
        }
        if (!followsDefault && routes != null && !tooManyForCreate) {
            val canAdd = editableChain && routes.size < (if (creating) BUDDY_CHAIN_CREATE_MAX_ROUTES else BUDDY_CHAIN_MAX_ROUTES)
            if (canAdd) {
                OutlinedButton(
                    onClick = { pickerSlot = routes.size; pickerQuery = "" },
                    enabled = editableChain,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                ) {
                    Text(tr(if (routes.isEmpty()) R.string.buddy_chain_add_primary else R.string.buddy_chain_add_backup))
                }
            } else if (enabled && routes.size >= BUDDY_CHAIN_MAX_ROUTES && !creating) {
                Text(
                    tr(R.string.buddy_chain_max),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant
                )
            }
        }
    }
    if (pickerSlot >= 0) {
        val slot = pickerSlot
        val currentRoutes = routes.orEmpty()
        val existing = currentRoutes.getOrNull(slot)
        val allOptions = remember(choices, existing?.raw?.toString()) {
            choices.orEmpty()
                .map { choice -> choice.toBuddyOption(existing != null && existing.matches(choice)) }
                .withProviderBadges()
        }
        val options = remember(allOptions, pickerQuery) {
            allOptions.filter { option -> buddyChainOptionMatches(option, pickerQuery) }
        }
        val pickerError = when {
            loadFailed || offline -> tr(R.string.buddy_chain_load_failed)
            choices == null -> null
            allOptions.isEmpty() -> tr(R.string.buddy_models_no_models)
            else -> null
        }
        val connected = enabled && !offline
        val noMatches = choices != null && allOptions.isNotEmpty() && options.isEmpty()
        LiteModalBottomSheet(
            onDismissRequest = { pickerSlot = -1 },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = MaterialTheme.colorScheme.surface
        ) {
            OutlinedTextField(
                value = pickerQuery,
                onValueChange = { pickerQuery = it },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                enabled = enabled,
                singleLine = true,
                label = { Text(tr(R.string.buddy_chain_search_label)) },
                placeholder = { Text(tr(R.string.buddy_chain_search_placeholder)) }
            )
            if (noMatches && pickerError == null) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        tr(R.string.buddy_chain_no_match),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    TextButton(onClick = { pickerQuery = "" }, enabled = enabled) {
                        Text(tr(R.string.buddy_chain_clear_search))
                    }
                }
            } else {
                UnifiedModelPicker(
                    options = options,
                    initialEffort = existing?.effort,
                    busy = !enabled,
                    favorites = favorites,
                    onConfirm = confirm@{ option, effort ->
                        if (!latestEnabled) return@confirm
                        val choice = choices?.singleOrNull {
                            it.providerId == option.providerId && it.agent == option.agent &&
                                it.model == option.model
                        } ?: return@confirm
                        val current = buddyChainRoutes(latestModelChain) ?: return@confirm
                        val next = when {
                            slot < current.size -> updateBuddyChainRoute(
                                latestModelChain, slot, choice, effort
                            )
                            slot == current.size && slot < (if (creating) BUDDY_CHAIN_CREATE_MAX_ROUTES else BUDDY_CHAIN_MAX_ROUTES) ->
                                appendBuddyChainRoute(latestModelChain, choice, effort, creating)
                            else -> null
                        }
                        if (next != null) {
                            emitCustom(next)
                            pickerSlot = -1
                            pickerQuery = ""
                        }
                    },
                    connected = connected,
                    error = pickerError,
                    retry = { attempt++ },
                    info = tr(R.string.buddy_chain_pick_title),
                    readOnly = !enabled || offline
                )
            }
        }
    }
}

@Composable
private fun ChainRouteRow(
    index: Int,
    route: BuddyChainRoute,
    choice: BuddyModelChoice?,
    missing: Boolean,
    canEdit: Boolean,
    canRemove: Boolean,
    onReplace: () -> Unit,
    onRemove: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val title = choice?.label ?: route.model
    val provider = choice?.providerName ?: route.providerId.orEmpty()
    val engine = modelEngine(choice?.agent ?: route.agent)
    val effort = route.effort.takeIf { it.isNotBlank() }?.let(::effortName).orEmpty()
    val detail = listOf(provider, engine, effort).filter { it.isNotBlank() }.joinToString(" · ")
    val label = if (index == 0) tr(R.string.buddy_chain_primary)
        else tr(R.string.buddy_chain_backup, index)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surfaceContainerLow,
        shape = RoundedCornerShape(12.dp),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.45f))
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant
            )
            Spacer(Modifier.heightIn(min = 2.dp))
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (detail.isNotBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (missing) {
                Text(
                    tr(R.string.buddy_chain_missing),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.error
                )
            }
            if (canEdit) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(
                        onClick = onReplace,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text(tr(R.string.buddy_chain_replace)) }
                    if (canRemove) TextButton(
                        onClick = onRemove,
                        modifier = Modifier.heightIn(min = 48.dp)
                    ) { Text(tr(R.string.buddy_chain_remove), color = colors.error) }
                }
            }
        }
    }
}
