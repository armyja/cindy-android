package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private val buddyModelBotId = Regex("[A-Za-z0-9_-]{1,128}")
private val harnesses = setOf("claude", "codex", "pi", "acp")
private val companionPrimitives = listOf(
    "status", "session-link", "markdown", "form", "action", "list",
    "search", "companion-delete-keep-project"
)
private const val MAX_ROUTES = 32

/** The exact partner and host binding for one companion profile request. */
internal data class BuddyModelTarget(
    val deviceId: String,
    val botId: String,
    val actorId: String? = null,
    val name: String = "",
    val avatar: String? = null
)

/** First routed model in the companion's model chain. */
internal data class BuddyModelRoute(
    val harness: String,
    val model: String,
    val providerId: String?,
    val effort: String = "",
    val fast: FavoriteFast? = null
)

internal data class BuddyModelChoice(
    val harness: String,
    val agent: String,
    val model: String,
    val label: String,
    val providerId: String,
    val providerName: String,
    val efforts: List<String>,
    val defaultEffort: String,
    val plugin: Boolean,
    val providerIcon: ProviderIconInfo,
    val favoriteSource: FavoriteSource? = null,
    val favoriteFast: FavoriteFast? = null
) {
    val key: String get() = routeKey(harness, providerId, model)

    fun matches(route: BuddyModelRoute): Boolean =
        harness == route.harness && providerId == route.providerId && model == route.model

    fun toRoute(): BuddyModelRoute = BuddyModelRoute(
        harness, model, providerId,
        defaultEffort.ifBlank { efforts.firstOrNull().orEmpty() }, null
    )
}

private fun routeKey(harness: String, providerId: String, model: String) =
    "$harness\u0000$providerId\u0000$model"

internal data class BuddyModelProfile(
    val target: BuddyModelTarget,
    val revision: String,
    val followsDefault: Boolean,
    val modelChain: String,
    val primary: BuddyModelRoute?,
    val choices: List<BuddyModelChoice>,
    val actionId: String?,
    val readOnlyReason: String? = null
) {
    val writable: Boolean get() = actionId != null && readOnlyReason == null
}

internal class BuddyModelIssue(message: String) : IOException(message)

private class ParsedAction(val disabled: Boolean, val fields: Map<String, String?>)

private class ParsedResource(
    val revision: String,
    val followsDefault: Boolean,
    val modelChain: String,
    val chain: JSONArray,
    val primary: BuddyModelRoute?,
    val actionId: String?,
    val readOnlyReason: String?
)

private fun invalid(): Nothing = throw BuddyModelIssue(tr(R.string.buddy_models_invalid))
private fun unsupported(): Nothing = throw BuddyModelIssue(tr(R.string.buddy_models_unsupported))
private fun unconfirmed(): Nothing = throw BuddyModelIssue(tr(R.string.buddy_models_unconfirmed))

private fun checkTarget(pc: Computer, target: BuddyModelTarget) {
    if (!pc.online || !pc.enabled || pc.id != target.deviceId ||
        pc.id.length !in 1..128 || pc.id.startsWith("share:") || pc.id.startsWith("[") ||
        pc.platform.lowercase() in setOf("android", "ios", "harmony", "harmonyos")) {
        throw BuddyModelIssue(tr(R.string.buddy_models_offline))
    }
    if (!buddyModelBotId.matches(target.botId) ||
        target.actorId?.let { it.length !in 1..128 || it.any(Char::isWhitespace) || it.any(Char::isISOControl) } == true) {
        throw BuddyModelIssue(tr(R.string.buddy_models_invalid_choice))
    }
}

private fun sameBinding(left: BuddyModelTarget, right: BuddyModelTarget) =
    left.deviceId == right.deviceId && left.botId == right.botId && left.actorId == right.actorId

private fun buddyModelClient() = JSONObject()
    .put("protocolVersion", 1)
    .put("locale", uiLanguageTag())
    .put("primitives", JSONArray(companionPrimitives))

private fun buddyRef(target: BuddyModelTarget) = JSONObject()
    .put("collectionId", "teammates")
    .put("kind", "bot")
    .put("id", target.botId)

private fun errorCode(error: Exception): String? {
    val link = error as? LinkError ?: return null
    if (link.code != "IPC_ERROR") return link.code
    return Regex("""\[([A-Z0-9_]+)]""").find(link.message.orEmpty())?.groupValues?.get(1)
}

private fun issue(error: Exception, fallback: Int): BuddyModelIssue {
    if (error is LinkError) {
        val label = when (errorCode(error)) {
            "CHANNEL_NOT_ALLOWED", "VERSION_MISMATCH", "UNSUPPORTED_CAPABILITY",
            "COLLECTION_NOT_FOUND", "ACTION_NOT_FOUND" -> R.string.buddy_models_unsupported
            "ACCESS_REVOKED", "DEVICE_REVOKED", "REMOTE_DISABLED", "PERMISSION_DENIED",
            "DEVICE_LINK_CONTROL_DISABLED", "PLUGIN_MANAGEMENT_OWNER_ONLY" -> R.string.buddy_models_denied
            "DEVICE_OFFLINE", "LINK_NOT_OPEN", "NOT_CONNECTED" -> R.string.buddy_models_offline
            "TIMEOUT", "INVOKE_TIMEOUT" -> fallback
            "PRECONDITION_FAILED" -> R.string.buddy_models_changed
            "INVALID_PARAMS", "PAYLOAD_TOO_LARGE" -> R.string.buddy_models_invalid
            else -> fallback
        }
        return BuddyModelIssue(tr(label))
    }
    if (error is LoginRequired) return BuddyModelIssue(tr(R.string.buddy_models_denied))
    return BuddyModelIssue(tr(fallback))
}

private fun JSONObject.safeString(key: String, max: Int): String? =
    string(key)?.takeIf { it.length <= max && it.none(Char::isISOControl) }

private fun parseActions(raw: JSONObject): Map<String, ParsedAction> {
    val array = if (raw.has("actions") && !raw.isNull("actions")) (raw.optJSONArray("actions") ?: invalid()) else null
    if (array == null) return emptyMap()
    if (array.length() > 512) invalid()
    val result = hashMapOf<String, ParsedAction>()
    for (index in 0 until array.length()) {
        val action = array.optJSONObject(index) ?: invalid()
        val id = action.safeString("id", 160) ?: invalid()
        if (id in result) invalid()
        val disabled = when {
            !action.has("disabled") || action.isNull("disabled") -> false
            action.opt("disabled") is Boolean -> action.optBoolean("disabled")
            else -> invalid()
        }
        val fields = linkedMapOf<String, String?>()
        if (action.has("fields") && !action.isNull("fields")) {
            val rows = action.optJSONArray("fields") ?: invalid()
            if (rows.length() > 20) invalid()
            for (i in 0 until rows.length()) {
                val field = rows.optJSONObject(i) ?: invalid()
                val fieldId = field.safeString("id", 160) ?: invalid()
                if (fieldId in fields) invalid()
                val kind = when {
                    !field.has("kind") || field.isNull("kind") -> null
                    else -> field.safeString("kind", 64) ?: invalid()
                }
                fields[fieldId] = kind
            }
        }
        result[id] = ParsedAction(disabled, fields)
    }
    return result
}

private fun parseChain(value: String): JSONArray? {
    val rows = try { JSONArray(value) } catch (_: Exception) { return null }
    if (rows.length() > MAX_ROUTES) return null
    for (index in 0 until rows.length()) {
        if (rows.opt(index) !is JSONObject) return null
    }
    return rows
}

private fun parseRoute(value: JSONObject?): BuddyModelRoute? {
    if (value == null) return null
    val harness = value.string("harness")?.takeIf { it in harnesses } ?: return null
    val model = value.safeString("model", 256) ?: return null
    val provider = when (val raw = value.opt("providerId")) {
        null, JSONObject.NULL -> null
        is String -> raw.takeIf { it.isNotBlank() && it.length <= 512 && it.none(Char::isISOControl) } ?: return null
        else -> return null
    }
    val effort = when (val raw = value.opt("effort")) {
        null, JSONObject.NULL -> ""
        is String -> raw.takeIf { it.length <= 64 && it.none(Char::isISOControl) } ?: return null
        else -> return null
    }
    val fast = when (val raw = value.opt("fastMode")) {
        null, JSONObject.NULL, false -> null
        true -> FavoriteFast.FAST
        "ultrafast" -> FavoriteFast.ULTRAFAST
        else -> return null
    }
    return BuddyModelRoute(harness, model, provider, effort, fast)
}

private fun parseResource(raw: Any, target: BuddyModelTarget): ParsedResource {
    val response = raw as? JSONObject ?: invalid()
    if (response.has("ok") && response.opt("ok") != true || !response.isNull("error")) invalid()
    val ref = response.optJSONObject("ref") ?: invalid()
    if (ref.string("collectionId") != "teammates" || ref.string("kind") != "bot" ||
        ref.string("id") != target.botId) invalid()
    val revision = response.safeString("revision", 1024) ?: invalid()
    val actions = parseActions(response)
    val blocks = response.optJSONArray("blocks") ?: unsupported()
    if (blocks.length() > 512) invalid()
    var models: JSONObject? = null
    for (index in 0 until blocks.length()) {
        val block = blocks.optJSONObject(index) ?: invalid()
        if (block.string("id") == "models") {
            if (models != null) invalid()
            models = block
        }
    }
    val block = models ?: unsupported()
    if (block.string("primitive") != "form") unsupported()
    val data = block.optJSONObject("data") ?: invalid()
    val values = data.optJSONObject("values") ?: invalid()
    val followsDefault = when (val stored = values.opt("followsDefault")) {
        is Boolean -> stored
        else -> invalid()
    }
    val modelChain = (values.opt("modelChain") as? String)
        ?.takeIf { it.length in 1..12_000 } ?: invalid()
    val chain = parseChain(modelChain) ?: throw BuddyModelIssue(tr(R.string.buddy_models_invalid_chain))
    val primary = if (chain.length() > 0) parseRoute(chain.optJSONObject(0)) else null
    val actionId = when {
        !data.has("actionId") || data.isNull("actionId") -> null
        else -> data.safeString("actionId", 160) ?: invalid()
    }
    val accepts = data.opt("acceptsModelSelection") == true
    var writableAction: String? = null
    var readOnly: Int? = null
    if (!accepts || actionId == null) {
        readOnly = R.string.buddy_models_readonly
    } else {
        val action = actions[actionId]
        if (action == null || action.disabled ||
            action.fields["followsDefault"] != "toggle" ||
            action.fields["modelChain"] !in setOf("multiline", "text")) {
            readOnly = R.string.buddy_models_readonly
        } else writableAction = actionId
    }
    return ParsedResource(revision, followsDefault, modelChain, chain, primary, writableAction,
        readOnly?.let { tr(it) })
}

private suspend fun TaskRpc.callBuddy(channel: String, args: JSONArray, fallback: Int): Any? {
    currentCoroutineContext().ensureActive()
    return try {
        invoke(channel, args)
    } catch (e: CancellationException) {
        throw e
    } catch (e: BuddyModelIssue) {
        throw e
    } catch (e: Exception) {
        throw issue(e, fallback)
    }
}

private suspend fun TaskRpc.optionalChannel(channel: String, args: JSONArray): Any? = try {
    currentCoroutineContext().ensureActive()
    invoke(channel, args)
} catch (e: CancellationException) {
    throw e
} catch (e: LoginRequired) {
    throw e
} catch (e: LinkError) {
    if (e.code in revokedCodes) throw e
    null
} catch (_: Exception) {
    null
}

private suspend fun TaskRpc.readResource(target: BuddyModelTarget): ParsedResource {
    val request = JSONObject()
        .put("client", buddyModelClient())
        .put("ref", buddyRef(target))
    val raw = callBuddy("maker:remote-resources:get", JSONArray().put(request), R.string.buddy_models_load_failed)
    return parseResource(raw ?: invalid(), target)
}

private suspend fun TaskRpc.builtinChoices(): List<BuddyModelChoice> = coroutineScope {
    val available = optionalChannel("maker:list-available-agents", JSONArray()) as? JSONArray
    val agents = available?.let { array ->
        (0 until array.length()).mapNotNull { array.opt(it) as? String }
    }?.filter { it in builtinAgents }?.distinct().orEmpty()
    if (agents.isEmpty()) return@coroutineScope emptyList()
    val catalog = optionalChannel("maker:provider:list", JSONArray().put(pickerCapabilities())) as? JSONObject
        ?: return@coroutineScope emptyList()
    if (catalog.optJSONObject("providerContinuity")?.opt("stale") == true) return@coroutineScope emptyList()
    val order = catalog.optJSONArray("providerOrder")?.let { array ->
        (0 until array.length()).mapNotNull { array.opt(it) as? String }
    }?.withIndex()?.associate { it.value to it.index }.orEmpty()
    val visible = catalog.optJSONObject("modelVisibilityOverrides")
    val providers = catalog.optJSONArray("providers")?.objects().orEmpty()
        .groupBy { it.string("id") }
        .values.mapNotNull { rows -> rows.singleOrNull() }
        .sortedBy { order[it.string("id")] ?: Int.MAX_VALUE }
    val result = mutableListOf<BuddyModelChoice>()
    for (provider in providers) {
        val id = provider.safeString("id", 512) ?: continue
        if (provider.opt("connected") != true || provider.optBoolean("hidden") ||
            provider.optBoolean("subscriptionPoolAlias") || provider.optBoolean("removed") ||
            provider.optBoolean("suspended") || id.startsWith("acp-plugin:")) continue
        val name = (provider.string("name") ?: provider.string("displayName") ?: id).take(64)
        val icon = providerIconInfo(id, name, provider.string("logoKind"), provider.string("customIcon"))
        val favoriteSource = catalogFavoriteSource(id, provider)
        val declared = provider.optJSONArray("agents")
        for (agent in agents) {
            val route = provider.optJSONObject("routing")?.optJSONObject(agent) ?: continue
            if (route.optBoolean("disabled")) continue
            if (declared != null && (0 until declared.length()).none { declared.opt(it) == agent }) continue
            val models = provider.optJSONObject("models")?.optJSONArray(agent) ?: continue
            for (item in models.objects().distinctBy { it.string("id") }) {
                val model = item.safeString("id", 256)?.takeIf { it == it.trim() } ?: continue
                val enabled = visible?.opt("$agent:$id:$model") as? Boolean
                    ?: item.optBoolean("defaultEnabled", true)
                if (!enabled || !item.selectableChatModel(provider)) continue
                val efforts = item.optJSONArray("efforts")?.let { array ->
                    (0 until array.length()).mapNotNull { array.opt(it) as? String }
                }?.filter { it.isNotBlank() && it.length <= 64 && it.none(Char::isISOControl) }
                    ?.distinct().orEmpty()
                val default = item.string("defaultEffort")?.takeIf { it in efforts }
                    ?: efforts.firstOrNull().orEmpty()
                val label = (item.string("name") ?: item.string("displayName") ?: model).take(200)
                result += BuddyModelChoice(
                    harness = when (agent) {
                        "claude-code" -> "claude"
                        else -> agent
                    },
                    agent = agent,
                    model = model,
                    label = label,
                    providerId = id,
                    providerName = name,
                    efforts = efforts,
                    defaultEffort = default,
                    plugin = false,
                    providerIcon = icon,
                    favoriteSource = favoriteSource
                )
            }
        }
    }
    result
}

private suspend fun TaskRpc.pluginChoices(): List<BuddyModelChoice> {
    val raw = optionalChannel("maker:list-plugin-engines", JSONArray()) as? JSONArray ?: return emptyList()
    return pluginOptions(raw, task = null, mode = null, allowSwitch = true).mapNotNull { option ->
        if (option.unavailable != null || option.agent != "acp" || option.model.isBlank()) return@mapNotNull null
        val provider = option.providerId.takeIf(::isLocalPlugin) ?: return@mapNotNull null
        val model = option.model.takeIf {
            it.length <= 256 && it == it.trim() && it.none(Char::isISOControl)
        } ?: return@mapNotNull null
        BuddyModelChoice(
            harness = "acp",
            agent = "acp",
            model = model,
            label = option.label,
            providerId = provider,
            providerName = option.providerName,
            efforts = option.efforts,
            defaultEffort = option.defaultEffort.ifBlank { option.efforts.firstOrNull().orEmpty() },
            plugin = true,
            providerIcon = option.providerIcon,
            favoriteSource = option.favoriteSource,
            favoriteFast = option.favoriteFast
        )
    }
}

private suspend fun TaskRpc.readChoices(): List<BuddyModelChoice> = coroutineScope {
    val plugins = async { pluginChoices() }
    val builtins = async { builtinChoices() }
    (plugins.await() + builtins.await()).distinctBy { it.key }
}

/** Read only the provider/plugin catalogs for a chain draft, without touching a buddy resource. */
internal suspend fun TaskRpc.readBuddyModelChoices(): List<BuddyModelChoice> =
    withContext(Dispatchers.Default) { readChoices() }

private fun buildProfile(target: BuddyModelTarget, parsed: ParsedResource,
                         choices: List<BuddyModelChoice>) = BuddyModelProfile(
    target = target,
    revision = parsed.revision,
    followsDefault = parsed.followsDefault,
    modelChain = parsed.modelChain,
    primary = parsed.primary,
    choices = choices,
    actionId = parsed.actionId,
    readOnlyReason = parsed.readOnlyReason
)

/** The composer only needs the current route. Enumerate providers on explicit open. */
internal suspend fun TaskRpc.buddyModelStatus(
    pc: Computer, target: BuddyModelTarget
): Pair<BuddyModelRoute?, Boolean> = withContext(Dispatchers.Default) {
    checkTarget(pc, target)
    val resource = readResource(target)
    resource.primary to resource.followsDefault
}

/** Read the buddy's own models form and the currently available local provider candidates. */
internal suspend fun TaskRpc.readBuddyModels(
    pc: Computer, target: BuddyModelTarget
): BuddyModelProfile = withContext(Dispatchers.Default) {
    checkTarget(pc, target)
    val parsed = readResource(target)
    val choices = try {
        readChoices()
    } catch (e: CancellationException) {
        throw e
    } catch (e: BuddyModelIssue) {
        throw e
    } catch (e: Exception) {
        throw issue(e, R.string.buddy_models_load_failed)
    }
    buildProfile(target, parsed, choices)
}

private fun routeJson(route: BuddyModelRoute) = JSONObject()
    .put("harness", route.harness)
    .put("model", route.model)
    .put("providerId", route.providerId ?: JSONObject.NULL)
    .put("effort", route.effort)
    .put(
        "fastMode", when (route.fast) {
            FavoriteFast.FAST -> true
            FavoriteFast.ULTRAFAST -> "ultrafast"
            null -> false
        }
    )

private fun sameJson(left: Any?, right: Any?): Boolean {
    val a = if (left == JSONObject.NULL) null else left
    val b = if (right == JSONObject.NULL) null else right
    return when {
        a == null || b == null -> a == b
        a is JSONObject && b is JSONObject -> a.length() == b.length() &&
            a.keys().asSequence().all { key -> b.has(key) && sameJson(a.opt(key), b.opt(key)) }
        a is JSONArray && b is JSONArray -> a.length() == b.length() &&
            (0 until a.length()).all { sameJson(a.opt(it), b.opt(it)) }
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        else -> a == b
    }
}

private fun validateWriteResponse(reply: Any?, target: BuddyModelTarget, actionId: String) {
    val response = reply as? JSONObject ?: unconfirmed()
    if (response.has("ok") && response.opt("ok") != true || !response.isNull("error")) unconfirmed()
    if (response.has("collectionId") && response.string("collectionId") != "teammates") unconfirmed()
    if (response.has("actionId") && response.string("actionId") != actionId) unconfirmed()
    if (response.has("resourceRef")) {
        val ref = response.optJSONObject("resourceRef") ?: unconfirmed()
        if (ref.string("collectionId") != "teammates" || ref.string("kind") != "bot" ||
            ref.string("id") != target.botId) unconfirmed()
    }
    if (response.has("effects") && !response.isNull("effects") && response.opt("effects") !is JSONArray)
        unconfirmed()
}

/**
 * Re-read the exact binding/settings/candidates first, write once with the latest action ID,
 * then read back and verify. The write is deliberately never retried.
 */
internal suspend fun TaskRpc.saveBuddyModel(
    pc: Computer,
    target: BuddyModelTarget,
    expected: BuddyModelProfile,
    selection: BuddyModelChoice,
    followsDefault: Boolean = false,
    effort: String = selection.toRoute().effort
): BuddyModelProfile = withContext(Dispatchers.Default) {
    checkTarget(pc, target)
    if (!sameBinding(target, expected.target)) throw BuddyModelIssue(tr(R.string.buddy_models_changed))
    if (!expected.writable) throw BuddyModelIssue(expected.readOnlyReason ?: tr(R.string.buddy_models_readonly))
    val before = readResource(target)
    if (before.revision != expected.revision || before.followsDefault != expected.followsDefault ||
        before.modelChain != expected.modelChain) throw BuddyModelIssue(tr(R.string.buddy_models_changed))
    if (before.actionId == null || before.readOnlyReason != null)
        throw BuddyModelIssue(before.readOnlyReason ?: tr(R.string.buddy_models_readonly))
    val choices = try {
        readChoices()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw issue(e, R.string.buddy_models_load_failed)
    }
    val fresh = choices.singleOrNull { it.key == selection.key }
        ?: throw BuddyModelIssue(tr(R.string.buddy_models_choice_missing))
    if (fresh.harness != selection.harness || fresh.providerId != selection.providerId ||
        fresh.model != selection.model || fresh.favoriteSource != selection.favoriteSource)
        throw BuddyModelIssue(tr(R.string.buddy_models_choice_missing))
    if (effort !in fresh.efforts && !(effort.isEmpty() && fresh.efforts.isEmpty()))
        throw BuddyModelIssue(tr(R.string.task_model_effort_unsupported))
    val route = fresh.toRoute().copy(
        effort = effort,
        fast = before.primary?.takeIf(fresh::matches)?.fast
    )
    val updatedChain = JSONArray().put(routeJson(route))
    for (index in 1 until before.chain.length()) updatedChain.put(before.chain.get(index))
    val chainText = updatedChain.toString()
    val request = JSONObject()
        .put("client", buddyModelClient())
        .put("collectionId", "teammates")
        .put("resourceRef", buddyRef(target))
        .put("actionId", before.actionId)
        .put("input", JSONObject()
            .put("followsDefault", followsDefault)
            .put("modelChain", chainText))
    val reply = try {
        currentCoroutineContext().ensureActive()
        invoke("maker:remote-resources:invoke", JSONArray().put(request))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw issue(e, R.string.buddy_models_unconfirmed)
    }
    validateWriteResponse(reply, target, before.actionId)
    val after = try {
        readResource(target)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        unconfirmed()
    }
    if (after.followsDefault != followsDefault) unconfirmed()
    if (!followsDefault) {
        val got = after.primary ?: unconfirmed()
        if (got.harness != route.harness || got.providerId != route.providerId ||
            got.model != route.model || got.effort != route.effort || got.fast != route.fast) unconfirmed()
        if (after.chain.length() != before.chain.length()) unconfirmed()
        for (index in 1 until before.chain.length()) {
            if (!sameJson(after.chain.opt(index), before.chain.opt(index))) unconfirmed()
        }
    }
    buildProfile(target, after, choices)
}
