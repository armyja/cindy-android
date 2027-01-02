package dev.armyja.cindylite.ui

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.tr

internal fun List<BuddyModelChoice>.toBuddyModelOptions(
    activeRoute: BuddyModelRoute?
): List<ModelOption> = map { entry ->
    val current = activeRoute != null && entry.matches(activeRoute)
    ModelOption(entry.model, entry.label, entry.efforts, entry.defaultEffort, providerId = entry.providerId,
        providerName = entry.providerName, agent = entry.agent, providerIcon = entry.providerIcon,
        current = current, favoriteSource = entry.favoriteSource,
        favoriteFast = if (current) activeRoute?.fast else entry.favoriteFast)
}.withProviderBadges()

internal fun BuddyModelProfile.options() =
    choices.toBuddyModelOptions(if (followsDefault) null else primary)

internal fun List<TeamModel>.options(current: TeamModel?) = map { entry ->
    ModelOption(entry.model, entry.label, entry.efforts, entry.defaultEffort, providerId = entry.providerId,
        providerName = entry.providerName, agent = entry.agent, providerIcon = entry.providerIcon,
        current = current != null && current.deviceId == entry.deviceId && current.matches(entry),
        favoriteSource = entry.favoriteSource, favoriteFast = entry.favoriteFast)
}.withProviderBadges()

private fun TeamModel.matches(other: TeamModel) =
    providerId == other.providerId && model == other.model && agent == other.agent &&
        favoriteSource == other.favoriteSource

internal fun List<TeamModel>.resolveWorkerModel(option: ModelOption, effort: String): TeamModel? =
    singleOrNull {
        it.agent == option.agent && it.providerId == option.providerId && it.model == option.model &&
            it.favoriteSource == option.favoriteSource && it.favoriteFast == option.favoriteFast
    }
        ?.takeIf { effort in it.efforts || it.efforts.isEmpty() && effort.isEmpty() }
        ?.copy(effort = effort.ifEmpty { null })

internal fun modelFavoriteFastLabel(fast: FavoriteFast?): String = when (fast) {
    null -> tr(R.string.model_favorite_speed_standard)
    FavoriteFast.FAST -> tr(R.string.model_favorite_speed_fast)
    FavoriteFast.ULTRAFAST -> tr(R.string.model_favorite_speed_ultrafast)
}

internal data class PickerLine(
    val option: ModelOption,
    val effort: String,
    val favorite: SavedModel?,
    val selected: Boolean,
    val fast: FavoriteFast? = favorite?.config?.fast ?: option.favoriteFast,
    val speedMismatch: Boolean = false,
    private val keyOverride: String? = null
) {
    val selectable: Boolean get() = option.unavailable == null && !speedMismatch
    val optionKey = modelPickerOptionKey(option)
    val key = keyOverride ?: favorite?.let { "star:" + redactedWireSegment(it.uid) } ?: "row:$optionKey"
    fun isCurrent(initial: String?) = !speedMismatch && option.current && effort == option.level(initial)
    val isPending: Boolean get() = !speedMismatch && option.pending && effort == option.level(option.pendingEffort)
}

internal fun ModelOption.level(preferred: String?): String =
    preferred?.takeIf { it in efforts } ?: defaultEffort.takeIf { it in efforts } ?: efforts.firstOrNull().orEmpty()

internal fun List<ModelOption>.harnessesFor(option: ModelOption): List<ModelOption> =
    filter {
        it.model == option.model && it.providerId == option.providerId &&
            it.favoriteSource == option.favoriteSource && it.favoriteFast == option.favoriteFast &&
            it.unavailable == null
    }.distinctBy { it.agent }

private data class FavoriteIdentity(val providerId: String, val modelId: String, val agent: String)
private data class OptionGroupKey(
    val source: FavoriteSource?, val providerId: String, val model: String, val fast: FavoriteFast?
)

/** Keep exact catalog objects. Session writes validate the picked object by identity.
 * A favorite with a retired level cannot silently select another level or harness,
 * and a favorite whose fast tier differs from the option can only be unstarred. */
internal fun pickerLines(
    options: List<ModelOption>, saved: List<SavedModel>, picked: ModelOption?, level: String, initialLevel: String?
): List<PickerLine> {
    val byIdentity = mutableMapOf<FavoriteIdentity, MutableList<ModelOption>>()
    if (saved.isNotEmpty()) for (entry in options) {
        val cfg = entry.favoriteConfig("") ?: continue
        byIdentity.getOrPut(FavoriteIdentity(cfg.providerId, cfg.modelId, cfg.agent)) { mutableListOf() }.add(entry)
    }
    val favorites = saved.distinctBy { it.uid }.distinctBy { it.config }.mapNotNull { item ->
        val config = item.config
        val candidates = byIdentity[FavoriteIdentity(config.providerId, config.modelId, config.agent)]
            ?: return@mapNotNull null
        val exact = candidates.filter { it.favoriteFast == config.fast }
        val pool = exact.ifEmpty { candidates }
        val option = pool.firstOrNull { it === picked } ?: modelPickerInitialChoice(pool) ?: pool.first()
        if (config.effort != null && config.effort !in option.efforts) return@mapNotNull null
        val value = option.level(config.effort)
        val mismatch = config.fast != option.favoriteFast
        PickerLine(option, value, item, !mismatch && picked === option && level == value,
            fast = config.fast, speedMismatch = mismatch)
    }.distinctBy { Triple(it.optionKey, it.effort, it.fast) }
    val starred = favorites.filterNot { it.speedMismatch }
        .mapTo(HashSet()) { OptionGroupKey(it.option.favoriteSource, it.option.providerId, it.option.model, it.option.favoriteFast) }
    val matched = favorites.any { it.selected }
    val others = options.groupBy { OptionGroupKey(it.favoriteSource, it.providerId, it.model, it.favoriteFast) }
        .mapNotNull { (groupKey, variants) ->
            val selection = picked?.takeIf { pick -> variants.any { it === pick } }
            if (groupKey in starred && (selection == null || matched)) return@mapNotNull null
            val available = variants.filter { it.unavailable == null }
            val option = selection ?: modelPickerInitialChoice(available) ?: available.firstOrNull()
                ?: modelPickerInitialChoice(variants) ?: variants.first()
            val effort = when {
                selection != null -> level
                option.pending -> option.level(option.pendingEffort)
                option.current -> option.level(initialLevel)
                else -> option.level(null)
            }
            PickerLine(option, effort, null, selection != null, fast = option.favoriteFast)
        }
    val counts = HashMap<String, Int>(favorites.size + others.size)
    return (favorites + others).map { line ->
        val base = line.key
        val n = (counts[base] ?: 0) + 1
        counts[base] = n
        if (n == 1) line else line.copy(keyOverride = "$base#$n")
    }
}
