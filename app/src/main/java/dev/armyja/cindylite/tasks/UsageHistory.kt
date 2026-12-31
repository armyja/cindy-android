package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.net.decodeResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.format.DateTimeParseException

data class UsageDay(val date: LocalDate, val tokens: Long, val models: Map<String, Long> = emptyMap())

data class UsageHistory(
    val scope: String,
    val days: List<UsageDay>,
    val end: LocalDate? = null,
    val otherModels30d: Map<String, Long> = emptyMap()
) {
    override fun toString() = "UsageHistory(redacted)"
}

private const val MAX_DAY_TOKENS = 9_007_199_254_740_991L
private val dayPattern = Regex("""[0-9]{4}-[0-9]{2}-[0-9]{2}""")
private val modelPattern = Regex("""[\p{L}\p{N}][\p{L}\p{N} ._()+-]{0,79}""")
private val secret = Regex("""(?i)bearer|authorization|api[ _-]?key|password|secret|token|sk[-_]|gh[pousr]_|[a-z0-9]{28}""")
private val engines = setOf("claude-code", "codex", "pi", "auxiliary", "media", "acp")

private fun dayKey(value: Any?): LocalDate? {
    if (value !is String || !dayPattern.matches(value)) return null
    return try { LocalDate.parse(value) } catch (_: DateTimeParseException) { null }
}

private fun validName(value: Any?): String? = (value as? String)?.removeSuffix("#billing=subscription")
    ?.trim()?.takeIf { modelPattern.matches(it) && !secret.containsMatchIn(it) }

private fun count(value: Any?): Long? = (value as? Number)?.let { n ->
    n.toLong().takeIf { it in 0..MAX_DAY_TOKENS && it.toDouble() == n.toDouble() }
}

private fun MutableMap<String, Long>.addModel(name: String?, tokens: Long) {
    if (name != null && tokens > 0L) this[name] = getOrDefault(name, 0L) + tokens
}

private fun daily(date: LocalDate, row: JSONObject, names: List<String?>): UsageDay? {
    val parts = row.optJSONArray("tokens") ?: return null
    if (parts.length() !in 3..32) return null
    var total = 0L
    for (i in 0 until parts.length()) {
        total += count(parts.opt(i)) ?: return null
        if (total > MAX_DAY_TOKENS) return null
    }
    val amounts = row.optJSONArray("modelTokens") ?: return UsageDay(date, total)
    // The trailing slot is the combined remainder. daily.models is money, not tokens.
    if (amounts.length() !in names.size..(names.size + 1)) return UsageDay(date, total)
    val models = linkedMapOf<String, Long>()
    var represented = 0L
    for (index in 0 until amounts.length()) {
        val amount = count(amounts.opt(index)) ?: return UsageDay(date, total)
        represented += amount
        if (represented > total) return UsageDay(date, total)
        models.addModel(names.getOrNull(index), amount)
    }
    return UsageDay(date, total, models)
}

internal fun readWidgetHistory(value: JSONObject): UsageHistory? {
    val scope = value.string("scope")?.takeIf { it == "local" || it == "all" } ?: return null
    val dates = value.optJSONArray("days") ?: return null
    val rows = value.optJSONArray("daily") ?: return null
    if (dates.length() != rows.length() || dates.length() !in 1..366) return null
    val rawNames = value.optJSONArray("models")
    val names = List((rawNames?.length() ?: 0).coerceAtMost(128)) {
        validName(rawNames?.optJSONObject(it)?.opt("name"))
    }
    val days = sortedMapOf<LocalDate, UsageDay>()
    for (index in 0 until dates.length()) {
        val date = dayKey(dates.opt(index)) ?: continue
        val row = rows.optJSONObject(index) ?: continue
        val parsed = daily(date, row, names) ?: continue
        if (days.put(date, parsed) != null) return null
    }
    if (days.isEmpty()) return null
    val extra = linkedMapOf<String, Long>()
    // The desktop reports these totals for 30 days only. Never attribute them to a single day.
    if (days.size == 30 && days.firstKey().plusDays(29) == days.lastKey()) {
        val other = value.optJSONArray("otherModelTokens")
        for (index in 0 until minOf(100, other?.length() ?: 0)) {
            val row = other?.optJSONObject(index) ?: continue
            extra.addModel(validName(row.opt("name")), count(row.opt("tokens")) ?: continue)
        }
        if (extra.values.sum() > days.values.sumOf { it.tokens - it.models.values.sum() }) extra.clear()
    }
    return UsageHistory(scope, days.values.toList(), otherModels30d = extra)
}

/** Only request model totals when the user expands a specific computer's history. */
internal suspend fun readDeviceUsageHistory(rpc: TaskRpc, today: LocalDate = LocalDate.now()): UsageHistory? =
    withContext(Dispatchers.Default) {
        // Include the previous day in case the desktop is one timezone day behind.
        val since = today.minusDays(90)
        val args = JSONArray().put(JSONObject().put("sinceDay", since.toString()).put("modelsOnly", true))
        val reply = rpc.invoke("maker:usage:device-rows", args) as? JSONObject ?: return@withContext null
        if (reply.opt("format") != "usage-device-rows-v1" || reply.optBoolean("oversize") ||
            dayKey(reply.opt("sinceDay")) != since) return@withContext null
        val end = dayKey(reply.opt("todayKey")) ?: return@withContext null
        val compressed = reply.string("rowsGz")?.takeIf { it.length <= 1_500_000 } ?: return@withContext null
        // The transport decoder bounds decompression. Do not retain task or session metadata
        // if a legacy peer silently ignored modelsOnly.
        val raw = try { decodeResult(compressed) as? JSONObject } catch (_: Exception) { null }
            ?: return@withContext null
        if (listOf("sessionRows", "tasks", "spendDays").any { (raw.optJSONArray(it)?.length() ?: 0) > 0 }) {
            return@withContext null
        }
        val rows = raw.optJSONArray("modelRows") ?: return@withContext null
        val totals = sortedMapOf<LocalDate, Long>()
        val byModel = mutableMapOf<LocalDate, MutableMap<String, Long>>()
        for (index in 0 until rows.length()) {
            val row = rows.optJSONObject(index) ?: continue
            val date = dayKey(row.opt("day")) ?: continue
            if (date < since || date < end.minusDays(89) || date > end || row.string("agentKind") !in engines) continue
            val amount = (count(row.opt("inputTokens")) ?: continue) +
                (count(row.opt("outputTokens")) ?: continue) +
                (count(row.opt("cacheReadTokens")) ?: continue) +
                (count(row.opt("cacheCreateTokens")) ?: continue)
            val total = totals.getOrDefault(date, 0L) + amount
            if (total > MAX_DAY_TOKENS) return@withContext null
            totals[date] = total
            byModel.getOrPut(date) { linkedMapOf() }.addModel(validName(row.opt("model")), amount)
        }
        UsageHistory("local", totals.map { (day, total) -> UsageDay(day, total, byModel[day].orEmpty()) }, end)
    }

/** Prefer one authoritative all-device snapshot. Only distinct local scopes may be added. */
internal fun combinedUsageHistory(snapshots: List<UsageSnapshot>): UsageHistory? {
    val compare = compareBy<UsageSnapshot>({ it.history?.days?.maxOfOrNull(UsageDay::date) },
        { it.updatedAtMs }, { it.receivedAtMs })
    val recent = snapshots.filter { it.computer.enabled && !it.history?.days.isNullOrEmpty() }
        .groupBy { it.computer.id }.values.map { it.maxWith(compare) }
    recent.filter { it.history?.scope == "all" }.maxWithOrNull(compare)?.history?.let { return it }
    val local = recent.mapNotNull { it.history?.takeIf { h -> h.scope == "local" } }
    if (local.size <= 1) return local.singleOrNull()
    val end = local.maxOf { h -> h.days.maxOf(UsageDay::date) }
    val extra = linkedMapOf<String, Long>()
    for (h in local) if (h.days.maxOf(UsageDay::date) == end) {
        h.otherModels30d.forEach { (name, amount) -> extra.addModel(name, amount) }
    }
    val grouped = local.flatMap { it.days }.groupBy { it.date }.toSortedMap()
    val merged = grouped.map { (date, records) ->
        val models = linkedMapOf<String, Long>()
        var tokens = 0L
        for (record in records) {
            if (record.tokens > MAX_DAY_TOKENS - tokens) return null
            tokens += record.tokens
            record.models.forEach { (name, amount) -> models.addModel(name, amount) }
        }
        UsageDay(date, tokens, models)
    }
    return UsageHistory("local", merged, end, extra)
}

internal fun UsageHistory.range(length: Int): List<UsageDay> {
    val last = end ?: days.maxOfOrNull(UsageDay::date) ?: return emptyList()
    val start = last.minusDays(length.toLong() - 1)
    return days.filter { it.date in start..last }.sortedBy { it.date }
}

internal fun UsageHistory.ranking(rows: List<UsageDay>): List<Pair<String, Long>> {
    val totals = linkedMapOf<String, Long>()
    rows.forEach { day -> day.models.forEach { (name, amount) -> totals.addModel(name, amount) } }
    if (rows.size == 30 && rows.last().date == (end ?: days.maxOfOrNull(UsageDay::date)) &&
        rows.first().date.plusDays(29) == rows.last().date) {
        otherModels30d.forEach { (name, amount) -> totals.addModel(name, amount) }
    }
    return totals.toList().sortedByDescending { it.second }
}
