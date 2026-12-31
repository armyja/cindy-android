package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.agentnet.enrollmentRevoked
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.math.roundToInt

private const val FIVE_HOURS = 300
private const val WEEK = 10080
private const val MAX_TIME_MS = 253402300799999L

private data class Window(val minutes: Int?, val remaining: Double, val resetMs: Long?, val scoped: Boolean = false)

private fun String.deviceRoute() = length in 1..128 && !startsWith("share:") && !startsWith("[") &&
    none { it.isWhitespace() || it.isISOControl() }

private fun IOException.accessLost() = this is LoginRequired || enrollmentRevoked() ||
    this is LinkError && code in setOf("ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED", "PERMISSION_DENIED")

/** The two-argument form never reads quotas from a different execution device. */
internal suspend fun TaskRpc.readMenuUsage(task: Task, pc: Computer): UsageSource? =
    readMenuUsage(task, pc) { _, _ -> null }

internal suspend fun TaskRpc.readMenuUsage(
    task: Task,
    pc: Computer,
    onDevice: suspend (String, suspend (TaskRpc, Computer) -> UsageSource?) -> UsageSource?
): UsageSource? {
    if (!pc.enabled || !pc.online || !pc.id.deviceRoute() || task.id.isBlank()) return null
    return try {
        val row = invoke("local-db:sessions:get", JSONArray().put(task.id)) as? JSONObject ?: return null
        val expected = if (task.archived) "archived" else "active"
        if (row.string("id") != task.id || row.string("status") != expected || !row.isTaskSource(expected) ||
            !row.isNull("remoteHostId") || !row.isNull("sharedTaskId") || row.optBoolean("isSharedTask") ||
            !row.isNull("modelGroupBinding") || !row.isNull("agentSwitchIntent") ||
            !row.isNull("pluginEngineSwitchIntent") || !row.has("providerId")) return null
        val agent = row.string("agentKind")?.let { if (it == "cc") "claude-code" else it }
        val provider = row.string("providerId")
        if (agent != task.agent || row.string("model") != task.model || provider != task.providerId ||
            provider == null && !row.isNull("providerId") ||
            provider != null && (provider.length > 512 || provider.startsWith("sroute:") ||
                provider.startsWith("share:") || provider == "xd" || provider.any { it.isISOControl() || it.isWhitespace() }))
            return null
        val target = row.string("agentDeviceId")
        currentCoroutineContext().ensureActive()
        when {
            target == null && row.isNull("agentDeviceId") -> executionUsage(task, pc, local = true)
            target == null || !target.deviceRoute() || provider == null -> null
            target == pc.id -> executionUsage(task, pc, local = true)
            else -> onDevice(target) { rpc, device ->
                if (device.id != target || !device.online || !device.enabled) null
                else rpc.executionUsage(task, device, local = false)
            }?.takeIf { it.computer.id == target }
        }
    } catch (error: IOException) {
        currentCoroutineContext().ensureActive()
        if (error.accessLost()) throw error
        null
    }
}

private val defaults = mapOf("codex" to "openai", "claude" to "anthropic", "xai" to "xai")

private suspend fun TaskRpc.accountFamily(id: String): String? {
    defaults.entries.firstOrNull { it.value == id }?.let { return it.key }
    val catalog = invoke("maker:provider:list", JSONArray().put(pickerCapabilities())) as? JSONObject ?: return null
    if (catalog.optJSONObject("providerContinuity")?.optBoolean("stale") == true) return null
    val entry = catalog.optJSONArray("providers")?.objects()?.singleOrNull { it.string("id") == id } ?: return null
    val auth = entry.optJSONObject("auth") ?: return null
    if (auth.string("method") != "oauth" || !entry.isNull("subscriptionPool") && entry.opt("subscriptionPool") != false ||
        entry.optBoolean("subscriptionPoolAlias") || entry.optBoolean("suspended") ||
        entry.optBoolean("removed") || entry.opt("connected") == false) return null
    return auth.string("native")?.takeIf { it in defaults }
}

private fun JSONObject.matchesProvider(id: String, scoped: Boolean) =
    (if (scoped || !isNull("providerId")) string("providerId") == id else true) &&
        opt("ok") != false && !optBoolean("stale") && !optBoolean("readFailed")

private suspend fun TaskRpc.executionUsage(task: Task, device: Computer, local: Boolean): UsageSource? {
    val provider = task.providerId
    if (task.agent == "acp") {
        if (provider == null || !isLocalPlugin(provider)) return null
        val args = JSONArray().put(provider.removePrefix("acp-plugin:"))
        // A separate execution device does not own the session. Never send it the host's task ID.
        if (local) args.put(JSONObject().put("sessionId", task.id))
        val usage = invoke("maker:get-plugin-engine-usage", args) as? JSONObject ?: return null
        if (!usage.matchesProvider(provider, false)) return null
        return usage.pluginUsage(task.model, device, System.currentTimeMillis())
    }
    val model = task.model.trim().lowercase()
    if (task.agent !in builtinAgents || provider?.startsWith("acp-plugin:") == true ||
        model.startsWith("openai-codex/") || model.startsWith("codex/")) return null
    val account = if (provider == null) null else accountFamily(provider) ?: return null
    val family = when {
        model.startsWith("chatgpt/") ->
            if (task.agent != "codex" && (account == null || account == "codex")) "codex" else return null
        model.startsWith("xai/") -> if (account == null || account == "xai") "xai" else return null
        account == "claude" -> "claude"
        account == "xai" -> "xai"
        task.agent == "codex" && (account == null || account == "codex") -> "codex"
        local && task.agent == "claude-code" && provider == null &&
            invoke("maker:claude-session-route:get", JSONArray().put(task.id)) == "subscription" -> "claude"
        else -> return null
    }
    val defaultId = defaults.getValue(family)
    val id = provider ?: defaultId
    val scoped = id != defaultId
    val args = JSONArray().apply { if (scoped) put(id) }
    currentCoroutineContext().ensureActive()
    val data = when (family) {
        "codex" -> {
            if (task.agent != "codex") {
                val request = JSONArray().put("codex").apply { if (scoped) put(id) }
                val result = invoke("maker:usage:account", request) as? JSONObject ?: return null
                if (!result.matchesProvider(id, scoped)) return null
                result.optJSONObject("webSnapshot") ?: result.takeIf { it.string("source") == "openai-web" } ?: return null
            } else try {
                invoke("maker:usage:codex-rate-limits", args) as? JSONObject ?: return null
            } catch (error: IOException) {
                if (error.accessLost()) throw error
                if (scoped || error is LinkError && error.code == "PRECONDITION_FAILED" ||
                    error.message.orEmpty().contains("PRECONDITION_FAILED")) return null
                currentCoroutineContext().ensureActive()
                invoke("maker:usage:account", JSONArray().put("codex")) as? JSONObject ?: return null
            }
        }
        "claude" -> invoke("maker:usage:claude-subscription", args) as? JSONObject ?: return null
        "xai" -> invoke("maker:usage:xai-subscription", args) as? JSONObject ?: return null
        else -> return null
    }
    // The bridge's outer account envelope was checked above. Its web snapshot need not repeat the ID.
    val webSnapshot = family == "codex" && task.agent != "codex"
    if (!data.matchesProvider(id, scoped && !webSnapshot)) return null
    val now = System.currentTimeMillis()
    return when (family) {
        "codex" -> data.codexUsage(task.model, device, now)
        "claude" -> data.claudeUsage(model, device, now)
        else -> {
            val updated = data.observed() ?: return null
            if (now - updated > 30 * 60_000 || updated > now + 60_000) return null
            val window = data.quota("creditUsagePercent", now, WEEK) ?: return null
            summarize(device, "xAI", listOf(window), updated, now)
        }
    }
}

private fun JSONObject.number(field: String) = (opt(field) as? Number)?.toDouble()?.takeIf { it.isFinite() }
private fun JSONObject.observed() = number("updatedAt")?.toLong()?.takeIf { it in 1..MAX_TIME_MS }

private fun JSONObject.quota(field: String, now: Long, duration: Int? = null, scoped: Boolean = false): Window? {
    val used = number(field) ?: return null
    val plugin = field == "remainingPercent"
    if (plugin && used !in 0.0..100.0) return null
    val resetMs = if (isNull("resetsAt")) null else {
        val raw = number("resetsAt") ?: return null
        val ms = (if (plugin) raw else raw * 1000).toLong()
        if (ms <= now || ms > MAX_TIME_MS) return null
        ms
    }
    val minutes = duration ?: number("windowMinutes")?.toInt()?.takeIf { it in 1..527040 }
    return Window(minutes, if (plugin) used else (100 - used).coerceIn(0.0, 100.0), resetMs, scoped)
}

private fun String.modelKey() = lowercase().filter { it in 'a'..'z' || it in '0'..'9' }

private fun JSONObject.buckets(field: String): Map<String, JSONObject>? {
    val raw = optJSONObject(field) ?: return null
    return buildMap {
        for (key in raw.keys()) {
            if (key == "__proto__" || key == "constructor" || key == "prototype") continue
            raw.optJSONObject(key)?.let { put(key, it) }
        }
    }.takeIf { it.isNotEmpty() }
}

private fun JSONObject.codexUsage(model: String, pc: Computer, now: Long): UsageSource? {
    val fallback = optJSONObject("rateLimits") ?: this
    val table = buckets("rateLimitsByLimitId") ?: buckets("appServerBuckets") ?: fallback.buckets("appServerBuckets")
    val generic = if (table == null) fallback else table["codex"] ?: table["__default__"]
    val key = model.modelKey()
    val specific = table?.values?.mapNotNull { bucket ->
        val name = bucket.string("limitName")?.modelKey() ?: return@mapNotNull null
        if (name.isEmpty() || name !in key) return@mapNotNull null
        bucket to name.length
    }?.maxByOrNull { it.second }?.first
    val windows = mutableListOf<Window>()
    var at = Long.MAX_VALUE
    for (bucket in listOfNotNull(generic, specific).distinct()) {
        if (bucket.string("providerId")?.let { it != (string("providerId") ?: "openai") } == true) continue
        for (field in listOf("primary", "secondary")) {
            val window = bucket.optJSONObject(field)?.quota("usedPercent", now, scoped = bucket !== generic) ?: continue
            windows.add(window)
            at = minOf(at, bucket.observed() ?: fallback.observed() ?: observed() ?: now)
        }
    }
    return summarize(pc, "Codex", windows, at, now)
}

private fun String.claudeFamily() =
    listOf("fable", "mythos", "opus", "sonnet", "haiku").firstOrNull { contains(it, ignoreCase = true) }

private fun JSONObject.claudeUsage(model: String, pc: Computer, now: Long): UsageSource? {
    val family = model.claudeFamily()
    val scoped = if (family == null) null else optJSONArray("scoped")?.objects()?.firstOrNull {
        val display = it.string("modelDisplayName") ?: return@firstOrNull false
        (it.string("modelId")?.claudeFamily() ?: display.claudeFamily()) == family
    }
    val windows = listOfNotNull(
        optJSONObject("fiveHour")?.quota("utilization", now, FIVE_HOURS),
        optJSONObject("sevenDay")?.quota("utilization", now, WEEK),
        scoped?.quota("utilization", now, WEEK, scoped = true)
    )
    return summarize(pc, "Claude", windows, observed(), now)
}

private val periodPattern = Regex("""([0-9]{1,5})\s*(h|hr|hours?|d|days?|m|min|minutes?|小时|天|分钟)""")
private fun String.periodMinutes(): Int? {
    val period = trim().lowercase()
    return when (period) {
        "week", "weekly", "每周", "周" -> WEEK
        "day", "daily", "每天", "每日" -> 1440
        else -> {
            val (_, count, unit) = periodPattern.matchEntire(period)?.groupValues ?: return null
            val factor = when (unit.first()) {
                'h', '小' -> 60
                'd', '天' -> 1440
                else -> 1
            }
            (factor * count.toInt()).takeIf { it in 1..527040 }
        }
    }
}

private val splitName = Regex("[^a-z0-9]+")
private fun String.tokens() = lowercase().split(splitName).filter { it.length >= 2 }.toSet()

private fun JSONObject.pluginUsage(model: String, pc: Computer, now: Long): UsageSource? {
    val at = observed() ?: return null
    val rows = optJSONArray("windows") ?: JSONArray()
    if (rows.length() > 24 || optBoolean("windowsTruncated")) return null
    val explicit = rows.objects().any { (it.optJSONArray("models")?.length() ?: 0) > 0 }
    val groups = mutableMapOf<String, MutableList<Window>>()
    val selected = mutableListOf<Window>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: return null
        val label = row.string("label")?.takeIf { it.length <= 120 } ?: return null
        val models = row.optJSONArray("models")
        if (row.has("models") && (models == null || models.length() > 200)) return null
        if (models != null && (model == "default" || (0 until models.length()).none { models.opt(it) == model })) continue
        val period = label.substringAfterLast(" · ").periodMinutes()
        val duration = if (!row.has("windowMinutes")) period else row.number("windowMinutes")
            ?.takeIf { it in 1.0..527040.0 && it.toInt().toDouble() == it }?.toInt() ?: return null
        val window = row.quota("remainingPercent", now, duration) ?: continue
        val group = if (explicit || period != null && " · " !in label) null else label.substringBeforeLast(" · ")
        if (group == null) selected.add(window)
        else groups.getOrPut(group) { mutableListOf() }.add(window)
    }
    if (groups.isNotEmpty() && model != "default") {
        // In particular, Antigravity may report independent Gemini and Claude pools.
        // A tie or a missing group is not evidence that either pool applies to this model.
        val tokens = model.tokens()
        val scores = groups.keys.associateWith { it.tokens().intersect(tokens).size }
        val best = scores.values.maxOrNull() ?: 0
        if (best > 0) scores.filterValues { it == best }.keys.singleOrNull()?.let { selected.addAll(groups.getValue(it)) }
    }
    val name = tr(R.string.task_usage_subscription)
    summarize(pc, name, selected.sortedBy { it.minutes }, at, now)?.let { return it }
    val balance = optJSONArray("balances")?.objects()?.singleOrNull() ?: return null
    val unit = balance.string("currency")?.takeIf { it.matches(Regex("[A-Z]{3}")) } ?: return null
    val value = balance.string("amount")?.takeIf { it.matches(Regex("""-?\d{1,15}(?:\.\d{1,12})?""")) } ?: return null
    return UsageSource(pc, name, "$unit $value", "balance", at)
}

private fun durationLabel(minutes: Int): String = when {
    minutes % 1440 == 0 -> tr(R.string.menu_api_days, minutes / 1440)
    minutes % 60 == 0 -> tr(R.string.menu_api_hours, minutes / 60)
    else -> tr(R.string.menu_api_minutes, minutes)
}

private fun countdown(ms: Long): String {
    val minutes = ((ms + 59999) / 60000).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    val unit = if (minutes >= 1440) 1440 else if (minutes >= 60) 60 else 1
    val remainder = minutes % unit
    val detail = if (unit == 1440) remainder / 60 * 60 else remainder
    return durationLabel(minutes - remainder) + if (detail == 0) "" else " " + durationLabel(detail)
}

private fun summarize(pc: Computer, name: String, windows: List<Window>, updated: Long?, now: Long): UsageSource? {
    if (windows.isEmpty()) return null
    val value = windows.joinToString(" · ") { window ->
        listOfNotNull(
            if (window.scoped) tr(R.string.menu_api_model) else null,
            window.minutes?.let(::durationLabel),
            "${window.remaining.roundToInt()}%"
        ).joinToString(" ")
    }
    val resets = windows.map { it.resetMs }
    val next = resets.filterNotNull().minOrNull()
    val resetLabel = if (next == null) null else tr(R.string.menu_api_resets,
        resets.joinToString(" · ") { if (it == null) "—" else countdown(it - now) })
    val remaining = windows.minOf { it.remaining }
    val pair = windows.size == 2 && windows.map { it.minutes }.toSet() == setOf(FIVE_HOURS, WEEK)
    fun fraction(minutes: Int) = if (pair) windows.single { it.minutes == minutes }.remaining.toFloat() / 100 else null
    return UsageSource(pc, name, value, "subscription", updated,
        fill = remaining.toFloat() / 100, shortFill = fraction(FIVE_HOURS), weekFill = fraction(WEEK),
        resetsAtMs = next, resetLabel = resetLabel,
        level = if (remaining <= 0) "error" else if (remaining < 10) "warn" else "normal")
}
