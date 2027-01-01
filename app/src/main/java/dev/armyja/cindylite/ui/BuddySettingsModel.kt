package dev.armyja.cindylite.ui

import androidx.annotation.StringRes
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.BuddyAction
import dev.armyja.cindylite.tasks.BuddyEntry
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyPage
import dev.armyja.cindylite.tasks.BuddyPageIssue
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tasks.Message
import dev.armyja.cindylite.tr

internal enum class BuddySettingsFeature { PROFILE, MEMORY, MODELS, PERMISSIONS, SKILLS, SEARCH }

internal enum class BuddyResourceKind {
    MAIN, AVATAR, MEMORY_LIST, MEMORY_ENTRY, SKILLS_LIST, SKILL_NEW, SKILL_DETAIL,
    CONNECTIONS_LIST, CONNECTIONS_CATALOG, CONNECTIONS_DETAIL, OTHER
}

internal fun buddySettingsResourceKind(botId: String, resourceId: String): BuddyResourceKind {
    if (resourceId == botId) return BuddyResourceKind.MAIN
    val prefix = "settings:$botId/"
    if (!resourceId.startsWith(prefix)) return BuddyResourceKind.OTHER
    val tail = resourceId.removePrefix(prefix)
    val parts = tail.split('/')
    return when (parts.firstOrNull()) {
        "avatar" -> if (parts.size == 1) BuddyResourceKind.AVATAR else BuddyResourceKind.OTHER
        "memory" -> when (parts.size) {
            1 -> BuddyResourceKind.MEMORY_LIST
            2 -> BuddyResourceKind.MEMORY_ENTRY
            else -> BuddyResourceKind.OTHER
        }
        "skills" -> when {
            parts.size == 1 -> BuddyResourceKind.SKILLS_LIST
            parts.size == 2 && parts[1] == "new" -> BuddyResourceKind.SKILL_NEW
            parts.size == 2 -> BuddyResourceKind.SKILL_DETAIL
            else -> BuddyResourceKind.OTHER
        }
        "connections" -> when (parts.size) {
            1 -> BuddyResourceKind.CONNECTIONS_LIST
            2 -> BuddyResourceKind.CONNECTIONS_CATALOG
            3 -> BuddyResourceKind.CONNECTIONS_DETAIL
            else -> BuddyResourceKind.OTHER
        }
        else -> BuddyResourceKind.OTHER
    }
}

private val memoryEntryPattern = Regex("[a-z0-9_-]{1,80}")
private val skillSectionPattern = Regex("[a-z0-9-]{1,128}")
private val connectionSectionPattern = Regex("skill|mcp|toolset")
private val hashPattern = Regex("[a-f0-9]{64}")

/** Only the current buddy or its declared settings sub-resources may be requested. */
internal fun buddySettingsAllowedResource(botId: String, resourceId: String): Boolean {
    if (botId.isBlank() || resourceId.length > 256) return false
    if (resourceId == botId) return true
    val prefix = "settings:$botId/"
    if (!resourceId.startsWith(prefix)) return false
    val tail = resourceId.removePrefix(prefix)
    if (tail.isEmpty()) return false
    val parts = tail.split('/')
    if (parts.any { it.isEmpty() }) return false
    return when (parts.first()) {
        "avatar" -> parts.size == 1
        "memory" -> parts.size == 1 || (parts.size == 2 && memoryEntryPattern.matches(parts[1]))
        "skills" -> parts.size in 1..2 && (parts.size == 1 || parts[1] == "new" ||
            parts[1] == "_core" || skillSectionPattern.matches(parts[1]))
        "connections" -> parts.size in 1..3 && (parts.size == 1 ||
            connectionSectionPattern.matches(parts[1]) && (parts.size == 2 || hashPattern.matches(parts[2])))
        else -> false
    }
}

internal fun buddySettingsNewSkillResource(botId: String): String = "settings:$botId/skills/new"

internal fun buddySettingsPanel(panels: List<BuddyPanel>, id: String): BuddyPanel? =
    panels.firstOrNull { it.id == id }

internal fun buddySettingsAllowedEntries(botId: String, entries: List<BuddyEntry>): List<BuddyEntry> =
    entries.filter { buddySettingsAllowedResource(botId, it.resourceId) }

internal fun buddySettingsEntry(page: BuddyPage?, panelId: String, botId: String): BuddyEntry? =
    page?.panels?.firstOrNull { it.id == panelId }?.let { buddySettingsAllowedEntries(botId, it.entries).firstOrNull() }

internal fun buddySettingsAvatarAvailable(page: BuddyPage?, botId: String): Boolean =
    buddySettingsEntry(page, "avatar", botId) != null

internal fun buddySettingsMemoryAvailable(page: BuddyPage?, botId: String): Boolean {
    val panels = page?.panels.orEmpty()
    return panels.any { it.id == "memory" || it.id == "memories" } &&
        (panels.any { it.id == "memory" } || buddySettingsEntry(page, "memories", botId) != null)
}

internal fun buddySettingsModelsAvailable(page: BuddyPage?): Boolean =
    page?.panels?.any { it.id == "models" } == true

internal fun buddySettingsPermissionsAvailable(page: BuddyPage?): Boolean =
    page?.panels?.any { it.id == "permissions" } == true

internal fun buddySettingsProfileAvailable(page: BuddyPage?, botId: String): Boolean =
    page?.panels?.any { it.id == "profile" } == true || buddySettingsAvatarAvailable(page, botId)

internal fun buddySettingsSkillsPanels(panels: List<BuddyPanel>): List<BuddyPanel> =
    panels.filter { it.id == "skills" || it.id == "connections" }

internal fun buddySettingsSkillsAvailable(page: BuddyPage?, botId: String): Boolean =
    buddySettingsSkillsPanels(page?.panels.orEmpty()).any {
        buddySettingsAllowedEntries(botId, it.entries).isNotEmpty() || it.text.isNotBlank()
    }

internal fun buddySettingsSkillsEntries(page: BuddyPage?, botId: String): List<BuddyEntry> =
    buddySettingsSkillsPanels(page?.panels.orEmpty())
        .flatMap { buddySettingsAllowedEntries(botId, it.entries) }
        .distinctBy { it.resourceId }

/** Management actions are whatever action blocks the host declares on the main page. */
internal fun buddySettingsActionPanels(panels: List<BuddyPanel>): List<BuddyPanel> =
    panels.filter { it.primitive == "action" && it.action != null }

internal fun buddySettingsSupportedKind(kind: String): Boolean =
    kind in setOf("text", "multiline", "toggle", "select")

internal fun buddySettingsHasUnsupportedFields(action: BuddyAction?): Boolean =
    action?.fields?.any { !buddySettingsSupportedKind(it.kind) } == true

internal fun buddySettingsBaseValue(panel: BuddyPanel, field: BuddyField): Any = when {
    panel.id == "models" && field.id == "followsDefault" -> panel.values[field.id] as? Boolean ?: true
    panel.id == "models" && field.id == "modelChain" ->
        (panel.values[field.id] as? String)?.takeIf { it.isNotEmpty() } ?: "[]"
    field.kind == "toggle" -> panel.values[field.id] as? Boolean ?: false
    else -> (panel.values[field.id] as? String).orEmpty()
}

internal fun buddySettingsEffectiveValue(
    panel: BuddyPanel, field: BuddyField, draft: Map<String, Any>
): Any = draft[field.id] ?: buddySettingsBaseValue(panel, field)

internal fun buddySettingsUpdateDraft(
    panel: BuddyPanel, field: BuddyField, value: Any, draft: Map<String, Any>
): Map<String, Any> {
    val base = buddySettingsBaseValue(panel, field)
    val normalized = when (field.kind) {
        "toggle" -> value as? Boolean ?: false
        else -> value as? String ?: ""
    }
    val next = draft.toMutableMap()
    if (normalized == base) next.remove(field.id) else next[field.id] = normalized
    return next
}

internal fun buddySettingsUpdateModelFields(
    panel: BuddyPanel, followsDefault: Boolean, modelChain: String, draft: Map<String, Any>
): Map<String, Any> {
    val next = draft.toMutableMap()
    val followsField = panel.action?.fields?.firstOrNull { it.id == "followsDefault" }
    val chainField = panel.action?.fields?.firstOrNull { it.id == "modelChain" }
    if (followsField != null) {
        if (followsDefault == buddySettingsBaseValue(panel, followsField)) next.remove("followsDefault")
        else next["followsDefault"] = followsDefault
    }
    if (chainField != null) {
        if (modelChain == buddySettingsBaseValue(panel, chainField)) next.remove("modelChain")
        else next["modelChain"] = modelChain
    }
    return next
}

internal fun buddySettingsModelSelection(panel: BuddyPanel, draft: Map<String, Any>): Pair<Boolean, String> {
    val fields = panel.action?.fields.orEmpty()
    val follows = fields.firstOrNull { it.id == "followsDefault" }?.let {
        buddySettingsEffectiveValue(panel, it, draft) as? Boolean
    } ?: (panel.values["followsDefault"] as? Boolean ?: true)
    val chain = fields.firstOrNull { it.id == "modelChain" }?.let {
        buddySettingsEffectiveValue(panel, it, draft) as? String
    } ?: (panel.values["modelChain"] as? String).orEmpty()
    return follows to chain
}

internal fun buddySettingsDraftDirty(panel: BuddyPanel, draft: Map<String, Any>): Boolean {
    val fields = panel.action?.fields.orEmpty()
    return fields.any { field ->
        draft.containsKey(field.id) && draft[field.id] != buddySettingsBaseValue(panel, field)
    }
}

internal data class BuddySettingsInput(
    val input: Map<String, Any>, val valid: Boolean,
    val unsupported: Boolean = false, val missingRequired: Boolean = false
)

internal fun buddySettingsBuildInput(
    panel: BuddyPanel, action: BuddyAction, draft: Map<String, Any>, buddyName: String
): BuddySettingsInput {
    val unsupported = action.fields.any { !buddySettingsSupportedKind(it.kind) }
    if (unsupported) return BuddySettingsInput(emptyMap(), valid = false, unsupported = true)
    val actionPanel = panel.primitive == "action"
    val dirty = buddySettingsDraftDirty(panel, draft)
    val input = linkedMapOf<String, Any>()
    var missingRequired = false
    for (field in action.fields) {
        if (field.id == "confirmName" && (panel.id == "delete" || action.destructive)) {
            if (buddyName.isBlank()) missingRequired = true else input["confirmName"] = buddyName
            continue
        }
        val value = buddySettingsEffectiveValue(panel, field, draft)
        val normalized: Any = if (field.kind == "toggle") value as? Boolean ?: false
        else value as? String ?: ""
        if (field.required && field.kind != "toggle") {
            if ((normalized as String).trim().isEmpty()) missingRequired = true
        }
        val base = buddySettingsBaseValue(panel, field)
        if (actionPanel || normalized != base) input[field.id] = normalized
    }
    val valid = !missingRequired && (actionPanel || dirty)
    return BuddySettingsInput(input, valid = valid, missingRequired = missingRequired)
}

internal fun buddySettingsIncludesModelChain(panel: BuddyPanel): Boolean {
    val fields = panel.action?.fields.orEmpty()
    return panel.id == "models" && fields.any { it.id == "followsDefault" } && fields.any { it.id == "modelChain" }
}

@StringRes
internal fun buddySettingsErrorRes(code: String?): Int = when (code) {
    "ALREADY_EXISTS" -> R.string.buddy_settings_name_taken
    "PRECONDITION_FAILED" -> R.string.buddy_settings_changed
    "OFFLINE" -> R.string.buddy_settings_offline
    "UNCONFIRMED" -> R.string.buddy_settings_unconfirmed
    "UNSUPPORTED" -> R.string.buddy_settings_unsupported
    "INVALID_PARAMS" -> R.string.buddy_settings_invalid
    "NOT_FOUND" -> R.string.buddy_settings_missing
    else -> R.string.buddy_settings_failed
}

internal fun buddySettingsErrorText(issue: BuddyPageIssue): String =
    tr(buddySettingsErrorRes(issue.code))

internal fun buddySettingsErrorText(error: Throwable): String = when (error) {
    is BuddyPageIssue -> buddySettingsErrorText(error)
    else -> tr(R.string.buddy_settings_failed)
}

internal fun buddySettingsSearchMessages(messages: List<Message>, query: String): List<Message> {
    val term = query.trim()
    if (term.isEmpty()) return emptyList()
    return messages.asReversed().asSequence()
        .filter { it.id.isNotBlank() && it.text.isNotBlank() && it.text.contains(term, ignoreCase = true) }
        .take(80)
        .toList()
}

internal fun buddySettingsMessagePreview(text: String, max: Int = 180): String {
    val flat = text.replace(Regex("\\s+"), " ").trim()
    return if (flat.length <= max) flat else flat.take(max - 1).trimEnd() + "…"
}
