package dev.armyja.cindylite.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.BuddyAction
import dev.armyja.cindylite.tasks.BuddyEntry
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyModelTarget
import dev.armyja.cindylite.tasks.BuddyPage
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tr

internal class BuddySettingsContext(
    val devices: BuddyDevices,
    val pc: Computer?,
    val target: BuddyModelTarget,
    val botId: String,
    val online: Boolean,
    val busy: Boolean,
    val hasDrafts: Boolean,
    val actorName: String,
    val actorAvatar: String?,
    val hostLabel: String,
    val messages: List<Message>,
    val draftFor: (panelId: String) -> Map<String, Any>,
    val onFieldChange: (BuddyPanel, BuddyField, Any) -> Unit,
    val onModelChange: (BuddyPanel, Boolean, String) -> Unit,
    val formEditable: (BuddyPanel, BuddyAction) -> Boolean,
    val formCanSubmit: (BuddyPanel, BuddyAction) -> Boolean,
    val actionCanApply: (BuddyPanel, BuddyAction) -> Boolean,
    val onSubmitForm: (BuddyPanel, BuddyAction) -> Unit,
    val onRequestAction: (BuddyPanel, BuddyAction) -> Unit,
    val onOpenResource: (String) -> Unit,
    val onOpenFeature: (BuddySettingsFeature) -> Unit,
    val onHomeMoved: () -> Unit
)

internal fun buddySettingsModelChainInvalid(panel: BuddyPanel, draft: Map<String, Any>): Boolean {
    if (!buddySettingsIncludesModelChain(panel)) return false
    val (follows, chain) = buddySettingsModelSelection(panel, draft)
    if (follows) return false
    val trimmed = chain.trim()
    return trimmed.isEmpty() || trimmed == "[]" || !validBuddyChain(trimmed, creating = false)
}

@Composable
internal fun BuddySettingsHomeContent(ctx: BuddySettingsContext, page: BuddyPage?) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        BuddyAvatar(ctx.actorName, ctx.actorAvatar, 52.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(ctx.actorName, style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(ctx.hostLabel, style = MaterialTheme.typography.bodySmall,
                color = if (ctx.online) colors.onSurfaceVariant else colors.error,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
    if (page != null) {
        val hasFeature = buddySettingsProfileAvailable(page, ctx.botId) ||
            buddySettingsMemoryAvailable(page, ctx.botId) ||
            buddySettingsModelsAvailable(page) ||
            buddySettingsPermissionsAvailable(page) ||
            buddySettingsSkillsAvailable(page, ctx.botId)
        val hasActions = buddySettingsActionPanels(page.panels).isNotEmpty()
        if (buddySettingsProfileAvailable(page, ctx.botId)) {
            SettingsGroup {
                SettingsRow(tr(R.string.buddy_settings_profile)) { ctx.onOpenFeature(BuddySettingsFeature.PROFILE) }
            }
        }
        if (buddySettingsMemoryAvailable(page, ctx.botId)) {
            SettingsGroup {
                SettingsRow(tr(R.string.buddy_settings_memory)) { ctx.onOpenFeature(BuddySettingsFeature.MEMORY) }
            }
        }
        if (buddySettingsModelsAvailable(page)) {
            SettingsGroup {
                SettingsRow(tr(R.string.buddy_settings_models)) { ctx.onOpenFeature(BuddySettingsFeature.MODELS) }
            }
        }
        if (buddySettingsPermissionsAvailable(page)) {
            SettingsGroup {
                SettingsRow(tr(R.string.buddy_settings_permissions)) { ctx.onOpenFeature(BuddySettingsFeature.PERMISSIONS) }
            }
        }
        if (buddySettingsSkillsAvailable(page, ctx.botId)) {
            SettingsGroup {
                SettingsRow(tr(R.string.buddy_settings_skills)) { ctx.onOpenFeature(BuddySettingsFeature.SKILLS) }
            }
        }
        if (page.panels.none { it.id == "profile" } && hasFeature) {
            SettingsNote(tr(R.string.buddy_settings_host_upgrade))
        } else if (!hasFeature && !hasActions && page.panels.isNotEmpty()) {
            SettingsNote(tr(R.string.buddy_settings_host_upgrade))
        }
    }
    SettingsGroup {
        SettingsRow(tr(R.string.buddy_settings_search)) { ctx.onOpenFeature(BuddySettingsFeature.SEARCH) }
    }
    // Single separately-replaceable primary-computer row backed by the verified home-switch flow.
    BuddyHomeRow(ctx, hasDrafts = ctx.hasDrafts, onMoved = ctx.onHomeMoved)
    page?.let { loaded ->
        val actions = buddySettingsActionPanels(loaded.panels)
        if (actions.isNotEmpty()) {
            SettingsGroup {
                actions.forEach { panel ->
                    val action = panel.action ?: return@forEach
                    val enabled = ctx.actionCanApply(panel, action) && !action.disabled
                    SettingsRow(
                        action.label.ifBlank { panel.title.ifBlank { tr(R.string.buddy_settings_action) } },
                        destructive = action.destructive,
                        enabled = enabled
                    ) { ctx.onRequestAction(panel, action) }
                }
            }
        }
    }
}

@Composable
internal fun BuddySettingsFeatureContent(ctx: BuddySettingsContext, feature: BuddySettingsFeature, page: BuddyPage?) {
    when (feature) {
        BuddySettingsFeature.PROFILE -> BuddyProfileContent(ctx, page)
        BuddySettingsFeature.MEMORY -> BuddyMemoryContent(ctx, page)
        BuddySettingsFeature.MODELS -> BuddyModelsContent(ctx, page)
        BuddySettingsFeature.PERMISSIONS -> BuddyPermissionsContent(ctx, page)
        BuddySettingsFeature.SKILLS -> BuddySkillsContent(ctx, page)
        BuddySettingsFeature.SEARCH -> BuddySearchContent(ctx)
    }
}

@Composable
private fun BuddyProfileContent(ctx: BuddySettingsContext, page: BuddyPage?) {
    val avatar = buddySettingsEntry(page, "avatar", ctx.botId)
    if (avatar != null) {
        SettingsGroup {
            SettingsEntryRow(
                avatar.title.ifBlank { tr(R.string.buddy_settings_avatar) },
                avatar.subtitle,
                enabled = !ctx.busy
            ) { ctx.onOpenResource(avatar.resourceId) }
        }
    }
    val panel = page?.let { buddySettingsPanel(it.panels, "profile") }
    if (panel == null) {
        SettingsNote(tr(if (avatar != null) R.string.buddy_settings_host_upgrade
        else R.string.buddy_settings_panel_unavailable), error = avatar == null)
        return
    }
    BuddyPanelForm(ctx, panel)
}

@Composable
private fun BuddyMemoryContent(ctx: BuddySettingsContext, page: BuddyPage?) {
    val panel = page?.let { buddySettingsPanel(it.panels, "memory") }
    if (panel != null) {
        BuddyPanelForm(ctx, panel)
        val memoryField = panel.action?.fields?.firstOrNull { it.id == "memory" }
        if (memoryField != null) {
            val enabledValue = buddySettingsEffectiveValue(panel, memoryField, ctx.draftFor(panel.id)) as? Boolean
            if (enabledValue == false) SettingsNote(tr(R.string.buddy_settings_memory_disabled_hint))
        }
    }
    val memoriesPanel = page?.let { buddySettingsPanel(it.panels, "memories") }
    val entries = memoriesPanel?.let { buddySettingsAllowedEntries(ctx.botId, it.entries) }.orEmpty()
    if (entries.isNotEmpty()) {
        SettingsGroup {
            entries.forEach { entry ->
                SettingsEntryRow(
                    entry.title.ifBlank { tr(R.string.buddy_settings_memories) },
                    entry.subtitle,
                    enabled = !ctx.busy
                ) { ctx.onOpenResource(entry.resourceId) }
            }
        }
    } else if (panel != null) {
        SettingsNote(tr(R.string.buddy_settings_memory_list_unavailable))
    } else {
        SettingsNote(tr(R.string.buddy_settings_panel_unavailable), error = true)
    }
}

@Composable
private fun BuddyModelsContent(ctx: BuddySettingsContext, page: BuddyPage?) {
    val panel = page?.let { buddySettingsPanel(it.panels, "models") }
    if (panel == null) {
        SettingsNote(tr(R.string.buddy_settings_panel_unavailable), error = true)
        return
    }
    if (panel.action != null && !buddySettingsIncludesModelChain(panel)) {
        if (panel.text.isNotBlank()) BuddyMarkdown(panel.text)
        SettingsNote(tr(R.string.buddy_settings_panel_unavailable))
        return
    }
    BuddyPanelForm(ctx, panel)
}

@Composable
private fun BuddyPermissionsContent(ctx: BuddySettingsContext, page: BuddyPage?) {
    val panel = page?.let { buddySettingsPanel(it.panels, "permissions") }
    if (panel == null) {
        SettingsNote(tr(R.string.buddy_settings_panel_unavailable), error = true)
        return
    }
    BuddyPanelForm(ctx, panel)
}

@Composable
private fun BuddySkillsContent(ctx: BuddySettingsContext, page: BuddyPage?) {
    val entries = buddySettingsSkillsEntries(page, ctx.botId)
    if (entries.isNotEmpty()) {
        SettingsGroup {
            entries.forEach { entry ->
                SettingsEntryRow(
                    entry.title.ifBlank { tr(R.string.buddy_settings_untitled) },
                    entry.subtitle,
                    enabled = !ctx.busy
                ) { ctx.onOpenResource(entry.resourceId) }
            }
        }
        return
    }
    val panels = buddySettingsSkillsPanels(page?.panels.orEmpty())
    val text = panels.map { it.text }.filter { it.isNotBlank() }.joinToString("\n\n")
    if (text.isNotBlank()) BuddyMarkdown(text)
    else SettingsNote(tr(R.string.buddy_settings_panel_unavailable), error = true)
}

@Composable
private fun BuddySearchContent(ctx: BuddySettingsContext) {
    var query by rememberSaveable { mutableStateOf("") }
    val colors = MaterialTheme.colorScheme
    Text(tr(R.string.buddy_settings_search_scope, ctx.messages.size),
        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    OutlinedTextField(
        value = query,
        onValueChange = { query = it },
        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        singleLine = true,
        label = { Text(tr(R.string.buddy_settings_search)) },
        placeholder = { Text(tr(R.string.buddy_settings_search_hint), maxLines = 2, overflow = TextOverflow.Ellipsis) },
        trailingIcon = if (query.isNotEmpty()) ({
            IconButton(onClick = { query = "" }) {
                Icon(Icons.Rounded.Close, tr(R.string.buddy_settings_search_clear), Modifier.size(18.dp))
            }
        }) else null
    )
    val term = query.trim()
    when {
        ctx.messages.isEmpty() -> SettingsNote(tr(R.string.buddy_settings_search_empty_messages))
        term.isEmpty() -> SettingsNote(tr(R.string.buddy_settings_search_hint))
        else -> {
            val results = remember(ctx.messages, term) { buddySettingsSearchMessages(ctx.messages, term) }
            if (results.isEmpty()) SettingsNote(tr(R.string.buddy_settings_search_empty))
            else SettingsGroup {
                results.forEachIndexed { index, row ->
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 14.dp),
                        color = colors.outlineVariant.copy(alpha = 0.5f))
                    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        row.author?.takeIf { it.isNotBlank() }?.let {
                            Text(it, style = MaterialTheme.typography.labelMedium, color = colors.primary,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Text(buddySettingsMessagePreview(row.text), style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun BuddyPanelForm(ctx: BuddySettingsContext, panel: BuddyPanel) {
    val action = panel.action
    val colors = MaterialTheme.colorScheme
    val draft = ctx.draftFor(panel.id)
    if (action == null) {
        val text = panel.text
        if (text.isNotBlank()) BuddyMarkdown(text) else SettingsNote(tr(R.string.buddy_settings_panel_unavailable))
        return
    }
    if (panel.id in setOf("capability", "project", "follow-up", "automation") && panel.text.isNotBlank()) {
        BuddyMarkdown(panel.text)
        Spacer(Modifier.height(4.dp))
    }
    val editable = ctx.formEditable(panel, action)
    val unsupported = buddySettingsHasUnsupportedFields(action)
    val modelFields = buddySettingsIncludesModelChain(panel)
    val fields = if (modelFields) action.fields.filter { it.id != "followsDefault" && it.id != "modelChain" }
        else action.fields
    if (modelFields) {
        val (followsDefault, modelChain) = buddySettingsModelSelection(panel, draft)
        val pc = ctx.pc
        if (pc != null && ctx.online) {
            BuddyChainEditor(
                devices = ctx.devices,
                pc = pc,
                target = ctx.target,
                followsDefault = followsDefault,
                modelChain = modelChain,
                enabled = editable,
                onChange = { follows, chain -> ctx.onModelChange(panel, follows, chain) }
            )
        } else {
            SettingsNote(tr(R.string.buddy_settings_offline), error = true)
        }
        if (ctx.online && buddySettingsModelChainInvalid(panel, draft)) {
            SettingsNote(tr(R.string.buddy_settings_chain_invalid), error = true)
        }
    }
    if (fields.isNotEmpty()) {
        BuddyDynamicFields(panel, fields, draft, enabled = editable) { field, value ->
            ctx.onFieldChange(panel, field, value)
        }
    }
    val input = buddySettingsBuildInput(panel, action, draft, ctx.actorName)
    if (unsupported || input.unsupported) {
        SettingsNote(tr(R.string.buddy_settings_form_unsupported), error = true)
    } else if (input.missingRequired) {
        SettingsNote(tr(R.string.buddy_settings_required), error = true)
    }
    val canSave = ctx.formCanSubmit(panel, action) && !unsupported && !input.unsupported &&
        input.valid && !buddySettingsModelChainInvalid(panel, draft)
    Button(
        onClick = { ctx.onSubmitForm(panel, action) },
        enabled = canSave,
        modifier = Modifier.fillMaxWidth().padding(top = 10.dp)
    ) {
        if (ctx.busy) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(8.dp))
            Text(tr(R.string.buddy_settings_saving))
        } else {
            Text(tr(R.string.buddy_settings_save))
        }
    }
}

@Composable
internal fun BuddySettingsResourceContent(
    ctx: BuddySettingsContext,
    resourceId: String,
    page: BuddyPage,
    query: String,
    onQuery: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val kind = buddySettingsResourceKind(ctx.botId, resourceId)
    val searchPanel = page.panels.firstOrNull { it.primitive == "search" }
    if (searchPanel != null) {
        OutlinedTextField(
            value = query,
            onValueChange = onQuery,
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            singleLine = true,
            enabled = ctx.online && !ctx.busy,
            label = { Text(searchPanel?.placeholder?.takeIf { it.isNotBlank() }
                ?: tr(R.string.buddy_settings_search_placeholder)) },
            leadingIcon = { Icon(Icons.Rounded.Search, null, Modifier.size(18.dp)) },
            trailingIcon = if (query.isNotEmpty()) ({
                IconButton(onClick = { onQuery("") }) {
                    Icon(Icons.Rounded.Close, tr(R.string.buddy_settings_search_clear), Modifier.size(18.dp))
                }
            }) else null
        )
    }
    when (kind) {
        BuddyResourceKind.MEMORY_LIST -> {
            val groups = page.panels.filter {
                it.primitive == "list" && buddySettingsAllowedEntries(ctx.botId, it.entries).isNotEmpty()
            }
            if (groups.isEmpty()) {
                SettingsNote(tr(if (query.isNotBlank()) R.string.buddy_settings_no_results
                    else R.string.buddy_settings_no_memories))
            } else {
                for (group in groups) {
                    val entries = buddySettingsAllowedEntries(ctx.botId, group.entries)
                    if (entries.isEmpty()) continue
                    Text(
                        (group.title.ifBlank { tr(R.string.buddy_settings_memories) }) + "  ${entries.size}",
                        Modifier.padding(top = 8.dp, bottom = 2.dp),
                        style = MaterialTheme.typography.labelMedium,
                        color = colors.onSurfaceVariant
                    )
                    SettingsGroup {
                        entries.forEach { entry ->
                            SettingsEntryRow(
                                entry.title.ifBlank { tr(R.string.buddy_settings_untitled) },
                                entry.subtitle,
                                enabled = !ctx.busy
                            ) { ctx.onOpenResource(entry.resourceId) }
                        }
                    }
                }
            }
        }
        BuddyResourceKind.SKILLS_LIST -> {
            val panelNames = page.panels.filter { it.primitive == "list" }
            var rendered = false
            for (panel in panelNames) {
                val entries = buddySettingsAllowedEntries(ctx.botId, panel.entries)
                if (entries.isEmpty()) continue
                rendered = true
                if (panel.title.isNotBlank()) {
                    Text(panel.title, Modifier.padding(top = 8.dp, bottom = 2.dp),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                SettingsGroup {
                    entries.forEach { entry ->
                        SettingsEntryRow(
                            entry.title.ifBlank { tr(R.string.buddy_settings_untitled) },
                            entry.subtitle,
                            enabled = !ctx.busy
                        ) { ctx.onOpenResource(entry.resourceId) }
                    }
                }
            }
            if (!rendered) SettingsNote(tr(R.string.buddy_settings_skills_empty))
            SettingsGroup {
                SettingsRow(
                    tr(R.string.buddy_settings_new_skill),
                    enabled = ctx.online && !ctx.busy
                ) { ctx.onOpenResource(buddySettingsNewSkillResource(ctx.botId)) }
            }
        }
        else -> {
            var rendered = false
            for (panel in page.panels) {
                when (panel.primitive) {
                    "search" -> Unit
                    "list" -> {
                        val entries = buddySettingsAllowedEntries(ctx.botId, panel.entries)
                        if (entries.isNotEmpty()) {
                            rendered = true
                            if (panel.title.isNotBlank()) {
                                Text(panel.title, Modifier.padding(top = 8.dp, bottom = 2.dp),
                                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            }
                            SettingsGroup {
                                entries.forEach { entry ->
                                    SettingsEntryRow(
                                        entry.title.ifBlank { tr(R.string.buddy_settings_untitled) },
                                        entry.subtitle,
                                        enabled = !ctx.busy
                                    ) { ctx.onOpenResource(entry.resourceId) }
                                }
                            }
                        } else if (panel.text.isNotBlank()) {
                            rendered = true
                            BuddyMarkdown(panel.text, Modifier.padding(vertical = 6.dp))
                        }
                    }
                    "action" -> {
                        val action = panel.action
                        if (action != null) {
                            rendered = true
                            SettingsGroup(Modifier.padding(top = 6.dp)) {
                                val enabled = ctx.actionCanApply(panel, action) && !action.disabled
                                SettingsRow(
                                    action.label.ifBlank { panel.title.ifBlank { tr(R.string.buddy_settings_action) } },
                                    destructive = action.destructive,
                                    enabled = enabled
                                ) { ctx.onRequestAction(panel, action) }
                            }
                        } else if (panel.text.isNotBlank()) {
                            rendered = true
                            BuddyMarkdown(panel.text, Modifier.padding(vertical = 6.dp))
                        }
                    }
                    else -> {
                        if (panel.action != null) {
                            rendered = true
                            BuddyPanelForm(ctx, panel)
                        } else if (panel.text.isNotBlank()) {
                            rendered = true
                            if (panel.title.isNotBlank()) {
                                Text(panel.title, Modifier.padding(top = 8.dp, bottom = 2.dp),
                                    style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            }
                            BuddyMarkdown(panel.text, Modifier.padding(vertical = 6.dp))
                        }
                    }
                }
            }
            if (!rendered) SettingsNote(tr(R.string.buddy_settings_panel_unavailable))
        }
    }
}

@Composable
internal fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow
    ) {
        Column(content = content)
    }
}

@Composable
internal fun SettingsRow(
    label: String,
    enabled: Boolean = true,
    destructive: Boolean = false,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val tint = when {
        !enabled -> colors.onSurfaceVariant
        destructive -> colors.error
        else -> colors.onSurface
    }
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
            color = if (enabled) tint else colors.onSurfaceVariant,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (!destructive) {
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp),
                tint = colors.onSurfaceVariant.copy(alpha = if (enabled) 1f else 0.45f))
        }
    }
}

@Composable
private fun SettingsEntryRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp),
            tint = colors.onSurfaceVariant)
    }
}

@Composable
internal fun SettingsNote(text: String, error: Boolean = false) {
    Text(
        text,
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
        style = MaterialTheme.typography.bodySmall,
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    )
}
