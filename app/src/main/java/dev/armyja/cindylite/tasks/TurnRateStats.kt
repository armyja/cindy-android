package dev.armyja.cindylite.tasks

/** Display-only rate statistics for the current task turn. */
internal data class TurnRateStats(
    val latest: Double? = null,
    val average: Double? = null,
    val outputTokens: Long? = null,
    val peak: Double? = null,
    val samples: List<Double> = emptyList(),
    val lastRequest: Boolean = false,
    val thinkingPercent: Int? = null
)
