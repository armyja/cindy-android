package dev.armyja.cindylite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyAction
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.BuddyPage
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tasks.BuddyReceipt
import dev.armyja.cindylite.tasks.applyBuddyPanel
import dev.armyja.cindylite.tasks.readBuddyPage
import dev.armyja.cindylite.tr
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

internal data class BuddySettingsHost(
    val devices: BuddyDevices,
    val state: Conversations,
    val target: BuddyModelTarget,
    val onChanged: () -> Unit,
    val onDeleted: () -> Unit
)

internal val LocalBuddySettingsHost = compositionLocalOf<BuddySettingsHost?> { null }

internal fun buddySettingsCurrentActor(state: Conversations, fallback: CompanionActor): CompanionActor =
    state.currentActors.firstOrNull {
        it.id == fallback.id && it.homeDeviceId == fallback.homeDeviceId && it.externalId == fallback.externalId
    } ?: fallback

internal fun buddySettingsHostLabel(computers: List<Computer>, deviceId: String): String {
    val pc = computers.firstOrNull { it.id == deviceId }
    val name = pc?.name?.trim()?.takeIf { it.isNotEmpty() } ?: tr(R.string.buddy_settings_unknown_host)
    return when {
        pc == null -> tr(R.string.buddy_settings_host_unknown)
        pc.online && pc.enabled -> tr(R.string.buddy_settings_host_online, name)
        else -> tr(R.string.buddy_settings_host_offline, name)
    }
}

@Composable
internal fun BuddyRoomHeader(state: Conversations, back: () -> Unit) {
    val room = state.target ?: return
    val actor = room.actor
    val host = LocalBuddySettingsHost.current
    val current = actor?.let { buddySettingsCurrentActor(state, it) }
    val name = current?.name?.takeIf { it.isNotBlank() } ?: room.name
    val avatar = current?.avatar ?: actor?.avatar
    val pc = host?.devices?.computers?.firstOrNull { it.id == host.target.deviceId }
    val online = pc?.online == true && pc?.enabled == true
    val subtitle = host?.let { buddySettingsHostLabel(it.devices.computers, it.target.deviceId) }
    var settings by remember(room.key, host?.target?.botId, host?.target?.deviceId) { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(start = 6.dp, end = 4.dp).heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        IconButton(back) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.wb_back), Modifier.size(21.dp))
        }
        Box(Modifier.size(32.dp)) {
            BuddyAvatar(name, avatar, 32.dp)
            if (host != null) {
                Box(
                    Modifier.align(Alignment.BottomEnd).size(10.dp)
                        .background(if (online) colors.primary else colors.outlineVariant, CircleShape)
                        .border(1.5.dp, colors.surface, CircleShape)
                        .semantics {
                            contentDescription = if (online) tr(R.string.buddy_settings_presence_online)
                            else tr(R.string.buddy_settings_presence_offline)
                        }
                )
            }
        }
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f).padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!subtitle.isNullOrBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = if (online) colors.onSurfaceVariant else colors.error,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (host != null) {
            IconButton({ settings = true }) {
                Icon(Icons.Rounded.Settings, tr(R.string.buddy_settings_open), Modifier.size(21.dp),
                    tint = colors.onSurfaceVariant)
            }
        }
    }
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.55f))
    if (settings && host != null) {
        BuddySettingsSheet(
            host = host,
            onDismiss = { settings = false },
            onDeleted = {
                settings = false
                host.onDeleted()
            }
        )
    }
}

private data class BuddyRoute(
    val resourceId: String,
    val feature: BuddySettingsFeature? = null,
    val query: String = "",
    val title: String = ""
)

private data class PendingConfirm(
    val routeKey: String,
    val page: BuddyPage,
    val panel: BuddyPanel,
    val action: BuddyAction
)

private fun buddyDraftKey(resourceId: String, panelId: String): String = "$resourceId#$panelId"

private fun pruneBuddyDrafts(
    drafts: Map<String, Map<String, Any>>, resourceId: String, page: BuddyPage
): Map<String, Map<String, Any>> {
    var result = drafts
    for (panel in page.panels) {
        val key = buddyDraftKey(resourceId, panel.id)
        val draft = result[key] ?: continue
        val action = panel.action
        if (action == null) {
            result = result - key
            continue
        }
        val cleaned = draft.filter { (id, value) ->
            action.fields.any { it.id == id && buddySettingsBaseValue(panel, it) != value }
        }
        result = if (cleaned.isEmpty()) result - key else result + (key to cleaned)
    }
    return result
}

private fun featureTitle(feature: BuddySettingsFeature): String = tr(when (feature) {
    BuddySettingsFeature.PROFILE -> R.string.buddy_settings_profile
    BuddySettingsFeature.MEMORY -> R.string.buddy_settings_memory
    BuddySettingsFeature.MODELS -> R.string.buddy_settings_models
    BuddySettingsFeature.PERMISSIONS -> R.string.buddy_settings_permissions
    BuddySettingsFeature.SKILLS -> R.string.buddy_settings_skills
    BuddySettingsFeature.SEARCH -> R.string.buddy_settings_search
})

private fun resourceTitleFallback(kind: BuddyResourceKind): String = tr(when (kind) {
    BuddyResourceKind.AVATAR -> R.string.buddy_settings_avatar
    BuddyResourceKind.MEMORY_LIST, BuddyResourceKind.MEMORY_ENTRY -> R.string.buddy_settings_memories
    BuddyResourceKind.SKILL_NEW -> R.string.buddy_settings_new_skill
    BuddyResourceKind.SKILLS_LIST, BuddyResourceKind.SKILL_DETAIL -> R.string.buddy_settings_personal_skills
    BuddyResourceKind.CONNECTIONS_LIST, BuddyResourceKind.CONNECTIONS_CATALOG,
    BuddyResourceKind.CONNECTIONS_DETAIL -> R.string.buddy_settings_connections
    else -> R.string.buddy_settings_title
})

private fun findEntryTitle(page: BuddyPage?, resourceId: String): String? =
    page?.panels?.asSequence()
        ?.flatMap { it.entries.asSequence() }
        ?.firstOrNull { it.resourceId == resourceId }
        ?.title?.takeIf { it.isNotBlank() }

@Composable
internal fun BuddySettingsSheet(host: BuddySettingsHost, onDismiss: () -> Unit, onDeleted: () -> Unit) {
    key(host.target.botId, host.target.deviceId) {
        BuddySettingsSheetBody(host, onDismiss, onDeleted)
    }
}

@Composable
private fun BuddySettingsSheetBody(host: BuddySettingsHost, onDismiss: () -> Unit, onDeleted: () -> Unit) {
    val devices = host.devices
    val state = host.state
    val target = host.target
    val botId = target.botId
    val pc = devices.computers.firstOrNull { it.id == target.deviceId }
    val online = pc != null && pc.online && pc.enabled
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    var stack by remember { mutableStateOf(listOf(BuddyRoute(botId))) }
    val route = stack.last()
    val routeKey = route.resourceId
    val mainRoute = route.resourceId == botId
    val subKey = if (mainRoute) null else route.resourceId + "\u0000" + route.query

    var mainPage by remember { mutableStateOf<BuddyPage?>(null) }
    var mainLoading by remember { mutableStateOf(true) }
    var mainError by remember { mutableStateOf<String?>(null) }
    var mainVersion by remember { mutableIntStateOf(0) }
    var mainStale by remember { mutableStateOf(false) }
    var subPage by remember { mutableStateOf<BuddyPage?>(null) }
    var subLoadedKey by remember { mutableStateOf<String?>(null) }
    var subLoading by remember { mutableStateOf(false) }
    var subError by remember { mutableStateOf<String?>(null) }
    var subVersion by remember { mutableIntStateOf(0) }
    var drafts by remember { mutableStateOf<Map<String, Map<String, Any>>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var writeErrors by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var blockedRoutes by remember { mutableStateOf<Set<String>>(emptySet()) }
    var notice by remember { mutableStateOf<String?>(null) }
    var pendingConfirm by remember { mutableStateOf<PendingConfirm?>(null) }
    var askDiscard by remember { mutableStateOf(false) }

    val actorName = target.name.ifBlank { tr(R.string.lite_buddy) }
    val hostLabel = buddySettingsHostLabel(devices.computers, target.deviceId)
    val buddyName = mainPage?.panels?.firstOrNull { it.id == "profile" }?.values?.get("name")
        ?.let { it as? String }?.takeIf { it.isNotBlank() } ?: actorName

    LaunchedEffect(botId, target.deviceId, target.botId, target.actorId, pc?.id, pc?.online, pc?.enabled, mainVersion) {
        mainLoading = true
        mainError = null
        if (pc == null || !online) {
            mainError = tr(R.string.buddy_settings_offline)
            mainLoading = false
            return@LaunchedEffect
        }
        try {
            val loaded = devices.withBuddyDevice(pc, target) { rpc -> rpc.readBuddyPage(botId) }
            currentCoroutineContext().ensureActive()
            mainPage = loaded
            mainStale = false
            writeErrors = writeErrors - botId
            blockedRoutes = blockedRoutes - botId
            drafts = pruneBuddyDrafts(drafts, botId, loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            mainError = buddySettingsErrorText(e)
        } finally {
            mainLoading = false
        }
    }

    LaunchedEffect(route.resourceId, route.feature, mainStale) {
        if (mainStale && route.resourceId == botId) {
            mainStale = false
            mainVersion++
        }
    }

    LaunchedEffect(subKey, pc?.id, pc?.online, pc?.enabled, subVersion) {
        val resourceId = subKey?.let { route.resourceId } ?: return@LaunchedEffect
        subLoading = true
        subError = null
        if (!buddySettingsAllowedResource(botId, resourceId)) {
            subError = tr(R.string.buddy_settings_resource_missing)
            subLoading = false
            return@LaunchedEffect
        }
        if (pc == null || !online) {
            subError = tr(R.string.buddy_settings_offline)
            subLoading = false
            return@LaunchedEffect
        }
        if (route.query.isNotBlank()) delay(300)
        try {
            val loaded = devices.withBuddyDevice(pc, target) { rpc ->
                rpc.readBuddyPage(botId, resourceId, route.query.takeIf { it.isNotBlank() })
            }
            currentCoroutineContext().ensureActive()
            subPage = loaded
            subLoadedKey = subKey
            writeErrors = writeErrors - resourceId
            blockedRoutes = blockedRoutes - resourceId
            drafts = pruneBuddyDrafts(drafts, resourceId, loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            subError = buddySettingsErrorText(e)
        } finally {
            subLoading = false
        }
    }

    val currentMain = mainPage
    val currentSub = if (!mainRoute && subPage != null &&
        subLoadedKey?.substringBefore('\u0000') == route.resourceId) subPage else null
    val currentPage = if (mainRoute) currentMain else currentSub
    // A confirmation is only valid for the exact response that issued its action.
    // Reconnection can replace that response while the dialog is still visible.
    val pendingCurrent = pendingConfirm?.let {
        it.routeKey == routeKey && it.page === currentPage && it.action === it.panel.action
    } ?: true
    LaunchedEffect(pendingCurrent) {
        if (!pendingCurrent) pendingConfirm = null
    }
    val currentWriteError = writeErrors[routeKey]

    fun draftAt(resourceKey: String, panelId: String): Map<String, Any> =
        drafts[buddyDraftKey(resourceKey, panelId)].orEmpty()

    fun updateDraftAt(resourceKey: String, panel: BuddyPanel, field: BuddyField, value: Any) {
        val key = buddyDraftKey(resourceKey, panel.id)
        val next = buddySettingsUpdateDraft(panel, field, value, drafts[key].orEmpty())
        drafts = if (next.isEmpty()) drafts - key else drafts + (key to next)
    }

    fun updateModelAt(resourceKey: String, panel: BuddyPanel, followsDefault: Boolean, modelChain: String) {
        val key = buddyDraftKey(resourceKey, panel.id)
        val next = buddySettingsUpdateModelFields(panel, followsDefault, modelChain, drafts[key].orEmpty())
        drafts = if (next.isEmpty()) drafts - key else drafts + (key to next)
    }

    fun inputAt(resourceKey: String, panel: BuddyPanel, action: BuddyAction) =
        buddySettingsBuildInput(panel, action, draftAt(resourceKey, panel.id), buddyName)

    fun editableAt(resourceKey: String, panel: BuddyPanel, action: BuddyAction): Boolean {
        if (!online || busy || state.sending || action.disabled) return false
        if (resourceKey == botId && mainLoading) return false
        if (resourceKey != botId && subLoading) return false
        val error = if (resourceKey == botId) mainError else subError
        return error == null
    }

    fun canSubmitAt(resourceKey: String, panel: BuddyPanel, action: BuddyAction): Boolean {
        if (!editableAt(resourceKey, panel, action)) return false
        if (resourceKey in blockedRoutes || writeErrors[resourceKey] != null) return false
        val input = inputAt(resourceKey, panel, action)
        if (input.unsupported || !input.valid) return false
        return !buddySettingsModelChainInvalid(panel, draftAt(resourceKey, panel.id))
    }

    fun needsConfirmation(panel: BuddyPanel, action: BuddyAction): Boolean =
        panel.primitive == "action" || action.destructive || action.confirmation != null

    fun requestDismiss() {
        if (busy) return
        if (pendingConfirm != null) {
            pendingConfirm = null
            return
        }
        if (drafts.values.any { it.isNotEmpty() }) askDiscard = true else onDismiss()
    }

    fun popRoute() {
        if (busy || pendingConfirm != null || stack.size <= 1) return
        notice = null
        subError = null
        stack = stack.dropLast(1)
    }

    fun pushResource(resourceId: String, title: String = "") {
        if (busy || pendingConfirm != null) return
        if (!buddySettingsAllowedResource(botId, resourceId)) return
        notice = null
        subError = null
        subLoading = true
        pendingConfirm = null
        stack = stack + BuddyRoute(resourceId, title = title)
    }

    fun openFeature(feature: BuddySettingsFeature) {
        if (busy || pendingConfirm != null) return
        notice = null
        pendingConfirm = null
        stack = stack + BuddyRoute(botId, feature = feature)
    }

    fun applyNow(pending: PendingConfirm, input: Map<String, Any>) {
        if (busy) return
        val currentPc = devices.computers.firstOrNull { it.id == target.deviceId }
        if (currentPc == null || !currentPc.online || !currentPc.enabled) {
            writeErrors = writeErrors + (pending.routeKey to tr(R.string.buddy_settings_offline))
            blockedRoutes = blockedRoutes + pending.routeKey
            return
        }
        busy = true
        notice = null
        pendingConfirm = null
        val key = pending.routeKey
        val page = pending.page
        val panel = pending.panel
        val action = pending.action
        scope.launch {
            try {
                val receipt: BuddyReceipt = devices.withBuddyDevice(currentPc, target) { rpc ->
                    rpc.applyBuddyPanel(botId, page, panel, input)
                }
                currentCoroutineContext().ensureActive()
                drafts = drafts - buddyDraftKey(key, panel.id)
                writeErrors = writeErrors - key
                blockedRoutes = blockedRoutes - key
                val kind = buddySettingsResourceKind(botId, key)
                val isMain = key == botId
                val deleting = isMain && panel.id == "delete"
                if (!deleting) {
                    notice = receipt.notice?.takeIf { it.isNotBlank() }
                        ?: tr(if (panel.id == "remove" || action.destructive) R.string.buddy_settings_done
                        else R.string.buddy_settings_saved)
                    if (kind == BuddyResourceKind.AVATAR ||
                        (isMain && (panel.id == "profile" || panel.id == "models" || panel.primitive == "action")))
                        host.onChanged()
                }
                when {
                    deleting -> {
                        busy = false
                        onDeleted()
                    }
                    panel.id == "remove" && stack.size > 1 -> {
                        mainStale = true
                        stack = stack.dropLast(1)
                    }
                    kind == BuddyResourceKind.SKILL_NEW && stack.size > 1 -> {
                        mainStale = true
                        stack = stack.dropLast(1)
                    }
                    isMain -> {
                        mainLoading = true
                        mainVersion++
                    }
                    else -> {
                        mainStale = true
                        subLoading = true
                        subVersion++
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                writeErrors = writeErrors + (key to buddySettingsErrorText(e))
                blockedRoutes = blockedRoutes + key
                pendingConfirm = null
            } finally {
                busy = false
            }
        }
    }

    fun requestApply(resourceKey: String, page: BuddyPage, panel: BuddyPanel, action: BuddyAction) {
        if (busy || pendingConfirm != null) return
        if (page !== currentPage || panel.action !== action || !canSubmitAt(resourceKey, panel, action)) return
        val pending = PendingConfirm(resourceKey, page, panel, action)
        if (needsConfirmation(panel, action)) {
            pendingConfirm = pending
        } else {
            applyNow(pending, inputAt(resourceKey, panel, action).input)
        }
    }

    val context = BuddySettingsContext(
        devices = devices,
        pc = pc,
        target = target,
        botId = botId,
        online = online,
        busy = busy,
        hasDrafts = drafts.values.any { it.isNotEmpty() } || state.hasTransientDraft || state.sending,
        actorName = buddyName,
        actorAvatar = target.avatar,
        hostLabel = hostLabel,
        messages = state.messages,
        draftFor = { panelId -> draftAt(routeKey, panelId) },
        onFieldChange = { panel, field, value -> updateDraftAt(routeKey, panel, field, value) },
        onModelChange = { panel, follows, chain -> updateModelAt(routeKey, panel, follows, chain) },
        formEditable = { panel, action -> editableAt(routeKey, panel, action) },
        formCanSubmit = { panel, action -> canSubmitAt(routeKey, panel, action) },
        actionCanApply = { panel, action -> canSubmitAt(routeKey, panel, action) },
        onSubmitForm = { panel, action -> currentPage?.let { requestApply(routeKey, it, panel, action) } },
        onRequestAction = { panel, action -> currentPage?.let { requestApply(routeKey, it, panel, action) } },
        onOpenResource = { resourceId ->
            val title = findEntryTitle(currentPage, resourceId)
                ?: if (resourceId == buddySettingsNewSkillResource(botId)) tr(R.string.buddy_settings_new_skill) else ""
            pushResource(resourceId, title)
        },
        onOpenFeature = { feature -> openFeature(feature) },
        onHomeMoved = { onDismiss() }
    )

    val title = when {
        mainRoute && route.feature == null -> tr(R.string.buddy_settings_title)
        mainRoute && route.feature != null -> featureTitle(route.feature)
        else -> currentSub?.title?.takeIf { it.isNotBlank() }
            ?: route.title.takeIf { it.isNotBlank() }
            ?: resourceTitleFallback(buddySettingsResourceKind(botId, route.resourceId))
    }

    BuddyFormSheet(onBack = {
        if (stack.size > 1 && pendingConfirm == null) popRoute() else requestDismiss()
    }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (stack.size > 1) {
                    IconButton(onClick = { popRoute() }, enabled = !busy && pendingConfirm == null) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, tr(R.string.buddy_settings_back), Modifier.size(20.dp))
                    }
                } else {
                    Spacer(Modifier.width(8.dp))
                }
                Text(
                    title,
                    Modifier.weight(1f),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                IconButton(onClick = { requestDismiss() }, enabled = !busy && pendingConfirm == null) {
                    Icon(Icons.Rounded.Close, tr(R.string.buddy_settings_close), Modifier.size(20.dp))
                }
            }
            val scroll = key(route.resourceId, route.feature) { rememberScrollState() }
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(scroll).padding(bottom = 16.dp)) {
                notice?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.secondary
                    )
                }
                if (mainRoute && route.feature == BuddySettingsFeature.SEARCH) {
                    // Searching loaded messages must still work when the desktop is offline.
                    BuddySettingsFeatureContent(context, route.feature, currentMain)
                } else if (mainRoute) {
                    if (mainLoading && currentMain == null && route.feature == null) {
                        LoadingRow()
                    }
                    mainError?.let { BuddySettingsErrorBanner(it, enabled = !busy) { pendingConfirm = null; mainVersion++ } }
                    if (mainError == null && currentWriteError != null) {
                        BuddySettingsErrorBanner(currentWriteError, enabled = !busy) {
                            pendingConfirm = null
                            mainLoading = true
                            mainVersion++
                        }
                    }
                    if (mainRoute && route.feature == null) {
                        BuddySettingsHomeContent(context, currentMain)
                    } else if (route.feature != null) {
                        if (currentMain != null) {
                            BuddySettingsFeatureContent(context, route.feature, currentMain)
                        } else if (mainLoading) {
                            LoadingRow()
                        } else if (mainError == null) {
                            SettingsNote(tr(R.string.buddy_settings_panel_unavailable), error = true)
                        }
                    }
                } else {
                    if (currentSub == null && subError == null && currentWriteError == null) LoadingRow()
                    if (subError != null) {
                        BuddySettingsErrorBanner(subError.orEmpty(), enabled = !busy) {
                            pendingConfirm = null
                            subVersion++
                        }
                    } else if (currentWriteError != null) {
                        BuddySettingsErrorBanner(currentWriteError, enabled = !busy) {
                            pendingConfirm = null
                            subVersion++
                        }
                    }
                    if (currentSub != null) {
                        BuddySettingsResourceContent(
                            ctx = context,
                            resourceId = route.resourceId,
                            page = currentSub,
                            query = route.query,
                            onQuery = { query ->
                                if (!busy && pendingConfirm == null) {
                                    notice = null
                                    subError = null
                                    subLoading = true
                                    stack = stack.dropLast(1) + route.copy(query = query)
                                }
                            }
                        )
                    }
                }
            }
        }
    }

    pendingConfirm?.let { pending ->
        // Options on a confirmation belong to the dialog, not the editable page.
        // Cancelling a delete must never leave a hidden dirty draft or reuse a choice.
        var options by remember(pending) { mutableStateOf(emptyMap<String, Any>()) }
        fun currentDraft() = if (pending.panel.primitive == "action") options
            else draftAt(pending.routeKey, pending.panel.id)
        val draft = currentDraft()
        val action = pending.action
        val input = buddySettingsBuildInput(pending.panel, action, draft, buddyName)
        val modelInvalid = buddySettingsModelChainInvalid(pending.panel, draft)
        val loadError = if (pending.routeKey == botId) mainError else subError
        val canEdit = !busy && online && !state.sending
        val loading = if (pending.routeKey == botId) mainLoading else subLoading
        val canConfirm = pendingCurrent && canEdit && !loading && !action.disabled && loadError == null &&
            pending.routeKey !in blockedRoutes && writeErrors[pending.routeKey] == null &&
            !input.unsupported && input.valid && !modelInvalid
        val confirmation = action.confirmation
        val dialogTitle = confirmation?.title?.takeIf { it.isNotBlank() }
            ?: if (pending.panel.id == "delete") tr(R.string.buddy_settings_delete_confirm)
            else action.label.ifBlank { tr(R.string.buddy_settings_confirm_action) }
        val dialogBody = confirmation?.body?.takeIf { it.isNotBlank() }
            ?: if (pending.panel.id == "delete") tr(R.string.buddy_settings_delete_confirm_body, buddyName)
            else tr(R.string.buddy_settings_confirm_action_body, buddyName)
        val fields = if (pending.panel.primitive == "action") action.fields else emptyList()
        LiteAlertDialog(
            onDismissRequest = { if (!busy) pendingConfirm = null },
            title = { Text(dialogTitle, style = MaterialTheme.typography.titleLarge, maxLines = 3,
                overflow = TextOverflow.Ellipsis) },
            text = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr(R.string.buddy_settings_confirm_target, buddyName),
                        style = MaterialTheme.typography.labelLarge,
                        color = colors.onSurfaceVariant
                    )
                    Text(dialogBody, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                    if (fields.isNotEmpty()) {
                        BuddyDynamicFields(pending.panel, fields, draft, enabled = canEdit) { field, value ->
                            options = buddySettingsUpdateDraft(pending.panel, field, value, options)
                        }
                    }
                    if (input.unsupported) SettingsNote(tr(R.string.buddy_settings_form_unsupported), error = true)
                    else if (input.missingRequired) SettingsNote(tr(R.string.buddy_settings_required), error = true)
                    if (modelInvalid) SettingsNote(tr(R.string.buddy_settings_chain_invalid), error = true)
                }
            },
            dismissButton = {
                TextButton(onClick = { if (!busy) pendingConfirm = null }, enabled = !busy) {
                    Text(tr(R.string.buddy_settings_cancel))
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        if (!busy) {
                            val fresh = buddySettingsBuildInput(pending.panel, action, currentDraft(), buddyName)
                            val pageError = if (pending.routeKey == botId) mainError else subError
                            val loading = if (pending.routeKey == botId) mainLoading else subLoading
                            val allowed = pendingCurrent && online && !state.sending && !loading && !action.disabled && pageError == null &&
                                pending.routeKey !in blockedRoutes && writeErrors[pending.routeKey] == null &&
                                !fresh.unsupported && fresh.valid &&
                                !buddySettingsModelChainInvalid(pending.panel, currentDraft())
                            if (allowed) {
                                pendingConfirm = null
                                applyNow(pending, fresh.input)
                            }
                        }
                    },
                    enabled = canConfirm
                ) {
                    Text(
                        confirmation?.confirmLabel?.takeIf { it.isNotBlank() }
                            ?: action.label.ifBlank { tr(R.string.buddy_settings_confirm) },
                        color = if (action.destructive) colors.error else colors.primary
                    )
                }
            }
        )
    }

    if (askDiscard) {
        LiteAlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text(tr(R.string.buddy_settings_discard_title)) },
            text = { Text(tr(R.string.buddy_settings_discard_body)) },
            dismissButton = {
                TextButton(onClick = { askDiscard = false }, enabled = !busy) {
                    Text(tr(R.string.buddy_settings_cancel))
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    if (!busy) {
                        askDiscard = false
                        onDismiss()
                    }
                }, enabled = !busy) {
                    Text(tr(R.string.buddy_settings_discard_confirm), color = colors.error)
                }
            }
        )
    }
}

@Composable
private fun LoadingRow() {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 18.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        Spacer(Modifier.width(8.dp))
        Text(tr(R.string.buddy_settings_loading), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun BuddySettingsErrorBanner(text: String, enabled: Boolean, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text,
            Modifier.padding(horizontal = 4.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        TextButton(onClick = onRetry, enabled = enabled) {
            Text(tr(R.string.buddy_settings_reload))
        }
    }
}
