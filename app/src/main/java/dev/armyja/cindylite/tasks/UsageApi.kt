package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.agentnet.enrollmentRevoked
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64

/** Fractions are remaining quota. The displayed value may instead be money or reserve credits. */
data class UsageSource(
    val computer: Computer,
    val name: String,
    val value: String,
    val kind: String,
    val updatedAtMs: Long?,
    val fill: Float? = null,
    val shortFill: Float? = null,
    val weekFill: Float? = null,
    val resetsAtMs: Long? = null,
    val resetLabel: String? = null,
    val stale: Boolean = false,
    val level: String = "normal",
    val reserve: Boolean = false,
    val logo: String? = null,
    val accountCount: Int = 1,
    internal val ownerKey: String? = null,
    internal val mirror: Boolean = false,
    internal val sharedKey: String? = null
) {
    override fun toString() = "UsageSource(redacted)"
}

data class UsageSnapshot(
    val computer: Computer,
    val sources: List<UsageSource> = emptyList(),
    val updatedAtMs: Long? = null,
    val error: String? = null,
    internal val receivedAtMs: Long = System.currentTimeMillis(),
    val history: UsageHistory? = null
) {
    override fun toString() = "UsageSnapshot(redacted)"
}

data class UsageReport(
    val plans: List<UsageSource>,
    val balances: List<UsageSource>,
    val failures: List<UsageSnapshot>,
    val updatedAtMs: Long?,
    val snapshotCount: Int
)

/** One account-scoped desktop connection. The caller discards results on account or access changes. */
class UsageApi(private val rpc: TaskRpc) {
    suspend fun load(computer: Computer): UsageSnapshot = withContext(Dispatchers.Default) {
        fun failure(message: String) = UsageSnapshot(computer, error = message)
        if (!computer.enabled) throw LinkError("REMOTE_DISABLED")
        if (!computer.online) return@withContext failure(tr(R.string.task_usage_offline))
        val reply = try {
            rpc.invoke("device-link:usage-widget:snapshot:v1", JSONArray())
        } catch (e: CancellationException) {
            throw e
        } catch (e: LoginRequired) {
            throw e
        } catch (e: LinkError) {
            return@withContext failure(when (e.code) {
                "ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED" -> throw e
                "VERSION_MISMATCH", "CHANNEL_NOT_ALLOWED", "UNSUPPORTED_CAPABILITY" -> tr(R.string.task_usage_upgrade)
                "DEVICE_OFFLINE" -> tr(R.string.task_usage_offline)
                "TIMEOUT" -> tr(R.string.task_usage_timeout)
                else -> tr(R.string.task_usage_unavailable)
            })
        } catch (e: Exception) {
            if (e.enrollmentRevoked()) throw e
            return@withContext failure(tr(R.string.task_usage_unavailable))
        }
        if (reply !is JSONObject || reply.opt("ok") != true) return@withContext failure(tr(R.string.task_usage_missing))
        val data = reply.optJSONObject("snapshot")
        val rows = data?.optJSONArray("sources")
        val usage = data?.optJSONObject("usage")
        if (data == null || data.opt("version") != 1 || rows == null ||
            usage?.optJSONArray("days") == null || usage.optJSONArray("daily") == null) {
            return@withContext failure(tr(R.string.task_usage_incompatible))
        }
        val at = data.timestamp("updatedAtMs") ?: data.timestamp("generatedAtMs")
        val balances = data.optJSONArray("providerBalances")
        val sources = buildList<UsageSource> {
            rows.eachRow { row -> row.source(computer, at)?.let { add(it) } }
            // Some desktops expose only a routing overview. Never add a group on top of its accounts.
            if (none { it.kind == "subscription" }) {
                val routing = data.optJSONObject("routing")
                val scopes = routing?.optJSONArray("scopes")
                val selected = routing?.opt("defaultScope") as? String
                var fallback = emptyList<UsageSource>()
                scopes?.eachRow(16) { scope ->
                    if (fallback.isEmpty() || scope.opt("id") == selected) {
                        val plans = buildList<UsageSource> {
                            scope.optJSONArray("sources")?.eachRow { row ->
                                if (row.opt("kind") == "subscription") row.source(computer, at)?.let { add(it) }
                            }
                        }
                        if (plans.isNotEmpty()) fallback = plans
                    }
                }
                addAll(fallback)
            }
            balances?.eachRow { row -> row.providerBalance(computer)?.let { add(it) } }
        }
        val missing = sources.isEmpty() && (rows.length() > 0 || (balances?.length() ?: 0) > 0)
        UsageSnapshot(computer, sources, at, if (missing) tr(R.string.task_usage_no_values) else null,
            history = readWidgetHistory(usage))
    }

    companion object {
        /** Local accounts with matching provider names on different computers remain distinct. */
        fun aggregate(snapshots: List<UsageSnapshot>): UsageReport {
            val (valid, failures) = snapshots.partition { it.error == null }
            val received = valid.associate { it.computer.id to it.receivedAtMs }
            val sources = valid.flatMap { snapshot ->
                snapshot.sources.filter { it.computer.id == snapshot.computer.id }
            }
            val local = sources.filterNot { it.mirror }.mapNotNullTo(hashSetOf()) { it.ownerKey }
            val candidates = sources.filterNot { it.mirror && it.ownerKey in local }
            val freshness = compareBy<UsageSource>({ !it.stale }, { it.updatedAtMs }, { received[it.computer.id] })
            val chosen = candidates.filter { it.sharedKey != null }.groupBy { it.sharedKey }
                .mapValues { (_, copies) -> copies.maxWith(freshness) }
            val rows = candidates.filter { it.sharedKey == null || chosen[it.sharedKey] === it }
            return UsageReport(
                plans = rows.filter { it.kind == "subscription" },
                balances = rows.filter { it.kind == "balance" },
                failures = failures,
                updatedAtMs = valid.mapNotNull { it.updatedAtMs }.maxOrNull(),
                snapshotCount = valid.size
            )
        }
    }
}

private inline fun JSONArray.eachRow(limit: Int = 512, block: (JSONObject) -> Unit) {
    for (i in 0 until minOf(length(), limit)) optJSONObject(i)?.let(block)
}

private fun JSONObject.timestamp(field: String) =
    (opt(field) as? Number)?.toLong()?.takeIf { it in 1L..253402300799999L }

private fun JSONObject.fraction(field: String) =
    (opt(field) as? Number)?.toFloat()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f)

// The wire IDs can contain account or provider identifiers. Keep only opaque comparison keys.
private fun key(scope: String, id: String): String = Base64.getEncoder().encodeToString(
    MessageDigest.getInstance("SHA-256").digest((scope + '\u0000' + id).toByteArray())
)

private val logos = mapOf("claude" to "Claude", "codex" to "Codex", "grok" to "Grok",
    "kimi" to "Kimi", "cindy" to "Cindy", "google" to "Google")
private val sensitive = Regex(
    """(?i)@|[/\\:=]|[\p{Cc}\p{Cf}]|bearer|authorization|api[ _-]?key|password|secret|token|sk[-_]|gh[pousr]_|[a-z0-9_-]{24}|\d{8}"""
)
private val amount = Regex("""[+−\-\p{Sc}A-Z\p{Zs}]{0,8}\d[\d.,\p{Zs}]*[\p{L}\p{Sc}\p{Zs}%]{0,8}|∞""")
private val unitPattern = Regex("""[\p{L}\p{Zs}%.]{1,16}""")
private val currency = Regex("[A-Z]{3,6}")
private val decimal = Regex("""[+-]?\d{1,15}(?:\.\d{1,16})?""")

private fun JSONObject.display(field: String) = (opt(field) as? String)
    ?.takeIf { it.length in 1..72 && !sensitive.containsMatchIn(it) }?.trim()?.ifBlank { null }

private fun JSONObject.providerBalance(computer: Computer): UsageSource? {
    val unit = (opt("currency") as? String)?.takeIf(currency::matches) ?: return null
    val balance = (opt("totalBalance") as? String)?.takeIf(decimal::matches) ?: return null
    return UsageSource(computer, display("name") ?: tr(R.string.task_usage_provider_balance), "$unit $balance", "balance", timestamp("fetchedAtMs"))
}

private fun JSONObject.source(computer: Computer, at: Long?): UsageSource? {
    val kind = opt("kind") as? String ?: return null
    if (kind != "subscription" && kind != "balance") return null
    val id = (opt("id") as? String)?.takeIf { it.isNotBlank() && it.length <= 512 && '\u0000' !in it } ?: return null
    val logo = (opt("logo") as? String)?.takeIf { it == "route" || it in logos }
    val logoName = if (logo == "route") tr(R.string.task_usage_route) else logos[logo]
    val plan = kind == "subscription"
    val count = (opt("accountCount") as? Number)?.toInt()?.takeIf { it in 1..100000 } ?: 1
    val name = if (plan) display("name") ?: logoName ?: tr(R.string.task_usage_subscription)
        else optJSONObject("detail")?.display("title") ?: display("name") ?: logoName ?: tr(R.string.task_usage_balance)
    val number = display("value")?.takeIf(amount::matches)
    val unit = display("unit")?.takeIf(unitPattern::matches).orEmpty()
    val value = when {
        number == null -> display("label") ?: return null
        unit.isEmpty() || number.endsWith(unit) -> number
        unit == "%" -> "$number%"
        else -> "$number $unit"
    }
    val reserve = opt("reserve") == true
    val short = fraction("shortFill")
    val week = fraction("weekFill")
    val windows = !reserve && short != null && week != null
    val remote = if (plan && id.startsWith("remote:")) {
        id.split(':', limit = 3).takeIf { it.size == 3 && it[1].isNotBlank() && it[2].isNotBlank() } ?: return null
    } else null
    val shared = when {
        plan -> remote != null || id.startsWith("share:")
        else -> id == "cindy" || logo == "cindy"
    }
    return UsageSource(
        computer, name, value, kind, at,
        fill = fraction("fill"), shortFill = if (windows) short else null, weekFill = if (windows) week else null,
        resetsAtMs = timestamp("resetsAtMs"), resetLabel = display("when"), stale = opt("stale") == true,
        level = when (opt("level")) {
            "warn" -> "warn"
            "error" -> "error"
            else -> "normal"
        },
        reserve = reserve, logo = logo, accountCount = count,
        ownerKey = if (plan) key(remote?.get(1) ?: computer.id, remote?.get(2) ?: id) else null,
        mirror = remote != null, sharedKey = if (shared) key(kind, id) else null
    )
}
