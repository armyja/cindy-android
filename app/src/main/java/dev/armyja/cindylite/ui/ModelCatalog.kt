package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.*

internal fun BuddyModelProfile.options() = choices.map { entry ->
    ModelOption(entry.model, entry.label, entry.efforts, entry.defaultEffort, providerId = entry.providerId,
        providerName = entry.providerName, agent = entry.agent, providerIcon = entry.providerIcon,
        current = !followsDefault && primary?.let(entry::matches) == true)
}.withProviderBadges()

internal fun List<TeamModel>.options(current: TeamModel?) = map { entry ->
    ModelOption(entry.model, entry.label, entry.efforts, entry.defaultEffort, providerId = entry.providerId,
        providerName = entry.providerName, agent = entry.agent, providerIcon = entry.providerIcon,
        current = current != null && current.deviceId == entry.deviceId && current.matches(entry))
}.withProviderBadges()

private fun TeamModel.matches(other: TeamModel) =
    providerId == other.providerId && model == other.model && agent == other.agent

internal fun List<TeamModel>.resolveWorkerModel(option: ModelOption, effort: String): TeamModel? =
    singleOrNull { it.agent == option.agent && it.providerId == option.providerId && it.model == option.model }
        ?.takeIf { effort in it.efforts || it.efforts.isEmpty() && effort.isEmpty() }
        ?.copy(effort = effort.ifEmpty { null })

internal data class PickerLine(
    val option: ModelOption, val effort: String, val favorite: SavedModel?, val selected: Boolean
) {
    val key: String get() = favorite?.let { "star:" + it.uid } ?: "row:" + modelPickerOptionKey(option)
    fun isCurrent(initial: String?) = option.current && effort == option.level(initial)
    val isPending: Boolean get() = option.pending && effort == option.level(option.pendingEffort)
}

internal fun ModelOption.level(preferred: String?): String =
    preferred?.takeIf { it in efforts } ?: defaultEffort.takeIf { it in efforts } ?: efforts.firstOrNull().orEmpty()

internal fun List<ModelOption>.harnessesFor(option: ModelOption): List<ModelOption> =
    filter { it.model == option.model && it.providerId == option.providerId && it.unavailable == null }
        .distinctBy { it.agent }

/** Keep exact catalog objects. Session writes validate the picked object by identity.
 * A favorite with a retired level cannot silently select another level or harness. */
internal fun pickerLines(
    options: List<ModelOption>, saved: List<SavedModel>, picked: ModelOption?, level: String, initialLevel: String?
): List<PickerLine> {
    val byIdentity = options.mapNotNull { entry -> entry.favoriteConfig("")?.let { it to entry } }.toMap()
    val favorites = saved.distinctBy { it.config }.mapNotNull { item ->
        val config = item.config
        val option = byIdentity[config.copy(effort = null)] ?: return@mapNotNull null
        if (config.effort != null && config.effort !in option.efforts) return@mapNotNull null
        val value = option.level(config.effort)
        PickerLine(option, value, item, picked === option && level == value)
    }.distinctBy { modelPickerOptionKey(it.option) to it.effort }
    val starred = favorites.mapTo(HashSet()) { it.option.providerId to it.option.model }
    val matched = favorites.any { it.selected }
    val others = options.groupBy { it.providerId to it.model }.mapNotNull { (id, variants) ->
        val selection = picked?.takeIf { pick -> variants.any { it === pick } }
        if (id in starred && (selection == null || matched)) return@mapNotNull null
        val available = variants.filter { it.unavailable == null }
        val option = selection ?: modelPickerInitialChoice(available) ?: available.firstOrNull()
            ?: modelPickerInitialChoice(variants) ?: variants.first()
        val effort = when {
            selection != null -> level
            option.pending -> option.level(option.pendingEffort)
            option.current -> option.level(initialLevel)
            else -> option.level(null)
        }
        PickerLine(option, effort, null, selection != null)
    }
    return favorites + others
}
