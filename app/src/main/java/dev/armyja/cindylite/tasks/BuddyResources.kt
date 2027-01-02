package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.net.LinkError
import dev.armyja.cindylite.net.LoginRequired
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

class BuddyPageIssue(val code: String, message: String) : IOException(message)

private const val BUDDY_PROTOCOL = 1
private const val MAX_ACTIONS = 512
private const val MAX_ACTION_FIELDS = 20
private const val MAX_BLOCKS = 512
private const val MAX_ENTRIES = 2000
private const val MAX_PORTRAITS = 16
private const val MAX_OPTIONS = 2000
private const val MAX_TEXT = 20_000
private const val MAX_MARKDOWN = 64_000
private const val MAX_INPUT_STRING = 65_536
private const val MAX_ACTION_INPUT_BYTES = 64 * 1024
private const val MAX_RESOURCE_ID = 256
private const val MAX_CREATE_AVATAR = 60_000
private const val MAX_CREATE_CHAIN = 4_000

private val botIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val requestIdPattern = Regex("[A-Za-z0-9_-]{16,80}")
private val memoryEntryPattern = Regex("[a-z0-9_-]{1,80}")
private val automationIdPattern = Regex("[A-Za-z0-9_-]{1,128}")
private val hashPattern = Regex("[a-f0-9]{64}")
private val skillSectionPattern = Regex("[a-z0-9-]{1,128}")
private val connectionSectionPattern = Regex("skill|mcp|toolset")
private val workingPhasePattern = Regex("[a-z0-9_-]{1,64}")
private val portraitPattern = Regex("^data:image/png;base64,[A-Za-z0-9+/]+=*$")
private val errorCodePattern = Regex("""\[([A-Z0-9_]+)]""")
private val resourcePrimitives = listOf(
    "status", "session-link", "markdown", "form", "action", "list", "search",
    "companion-delete-keep-project"
)

private fun fail(code: String, message: String): Nothing = throw BuddyPageIssue(code, message)
private fun invalidResponse(): Nothing = fail("INVALID_PARAMS", tr(R.string.buddy_resources_invalid_response))
private fun invalidInput(message: String = tr(R.string.buddy_resources_invalid_input)): Nothing =
    fail("INVALID_PARAMS", message)

private fun safeText(value: Any?, max: Int, allowEmpty: Boolean = false): String? {
    val text = value as? String ?: return null
    if (text.length > max || (!allowEmpty && text.isEmpty())) return null
    return text
}

private fun safeNonBlank(value: Any?, max: Int): String? =
    safeText(value, max)?.takeIf { it.isNotBlank() }

private fun safeIdentifier(value: Any?, max: Int): String? =
    safeNonBlank(value, max)?.takeIf { it.none(Char::isISOControl) }

private fun resolvedLanguageTag(): String? =
    uiLanguageTag().takeIf { it.isNotBlank() && it.length <= 64 }

private fun resolveLocalized(value: Any?, max: Int = MAX_TEXT, allowEmpty: Boolean = false): String? {
    val direct = safeText(value, max, allowEmpty)
    if (direct != null) return direct
    val obj = value as? JSONObject ?: return null
    val fallback = safeText(obj.opt("fallback"), max, allowEmpty) ?: return null
    val translationsValue = obj.opt("translations")
    if (translationsValue == null || translationsValue == JSONObject.NULL) return fallback
    val translations = translationsValue as? JSONObject ?: return null
    if (translations.length() > 32) return null
    val locale = resolvedLanguageTag()
    var exact: String? = null
    var modern: String? = null
    var language: String? = null
    for (key in translations.keys()) {
        if (key.length > 64) return null
        val item = safeText(translations.opt(key), max, allowEmpty) ?: return null
        if (locale != null) {
            if (key == locale && item.isNotEmpty()) exact = item
            val base = when (locale) {
                "zh-Hant-x-lzh" -> "zh-TW"
                "zh-Hans-x-lzh" -> "zh-CN"
                else -> null
            }
            if (key == base && item.isNotEmpty()) modern = item
            if (key == locale.substringBefore('-') && item.isNotEmpty()) language = item
        }
    }
    return exact ?: modern ?: language ?: fallback
}

private fun validResourceId(botId: String, resourceId: String): Boolean {
    if (botId == "create") return resourceId == "create"
    if (!botIdPattern.matches(botId) || botId == "create") return false
    if (resourceId.isEmpty() || resourceId.length > MAX_RESOURCE_ID) return false
    if (resourceId == botId) return true
    if (resourceId == "todos:$botId") return true
    if (resourceId.startsWith("working:$botId/")) {
        val rest = resourceId.substring("working:$botId/".length)
        return rest.isNotEmpty() && '/' !in rest && workingPhasePattern.matches(rest)
    }
    val prefix = "settings:$botId/"
    if (!resourceId.startsWith(prefix)) return false
    val path = resourceId.substring(prefix.length)
    if (path.isEmpty() || path.length > MAX_RESOURCE_ID - prefix.length) return false
    val parts = path.split('/')
    if (parts.any { it.isEmpty() }) return false
    return when (parts[0]) {
        "memory" -> parts.size == 1 ||
            parts.size == 2 && memoryEntryPattern.matches(parts[1])
        "automations" -> parts.size == 1 ||
            parts.size == 2 && automationIdPattern.matches(parts[1])
        "projects" -> parts.size == 1 ||
            parts.size == 2 && hashPattern.matches(parts[1])
        "avatar" -> parts.size == 1
        "skills" -> when {
            parts.size == 1 -> true
            parts.size > 2 -> false
            parts[1] == "_core" || parts[1] == "new" -> true
            else -> skillSectionPattern.matches(parts[1])
        }
        "connections" -> when {
            parts.size == 1 -> true
            parts.size > 3 -> false
            !connectionSectionPattern.matches(parts[1]) -> false
            parts.size == 2 -> true
            else -> hashPattern.matches(parts[2])
        }
        else -> false
    }
}

private fun clientDescriptor(): JSONObject {
    val client = JSONObject().put("protocolVersion", BUDDY_PROTOCOL).put("primitives", JSONArray(resourcePrimitives))
    resolvedLanguageTag()?.let { client.put("locale", it) }
    return client
}

private fun resourceRef(id: String): JSONObject = JSONObject()
    .put("collectionId", "teammates")
    .put("kind", "bot")
    .put("id", id)

private fun errorCodeOf(error: Throwable): String? {
    val link = error as? LinkError
    if (link != null) {
        if (link.code.isNotBlank() && link.code != "IPC_ERROR" && link.code != "UNKNOWN") return link.code
        val message = link.message.orEmpty()
        errorCodePattern.find(message)?.groupValues?.get(1)?.let { return it }
        val marker = message.trim().substringBefore(' ').trim('[', ']', ':')
        if (marker.matches(Regex("[A-Z][A-Z0-9_]{2,}"))) return marker
    }
    val message = error.message.orEmpty()
    errorCodePattern.find(message)?.groupValues?.get(1)?.let { return it }
    return null
}

private fun classifyCode(raw: String?, writing: Boolean): String {
    return when (raw) {
        "ALREADY_EXISTS", "DUPLICATE_LABEL" -> "ALREADY_EXISTS"
        "INVALID_PARAMS", "INVALID_ARGS", "PAYLOAD_TOO_LARGE" -> "INVALID_PARAMS"
        "PRECONDITION_FAILED", "WORKER_STATE_CHANGED", "NOT_FOUND", "CONFLICT", "ACTION_EXPIRED" ->
            "PRECONDITION_FAILED"
        "UNSUPPORTED_CAPABILITY", "CHANNEL_NOT_ALLOWED", "DEVICE_LINK_CHANNEL_NOT_ALLOWED",
        "VERSION_MISMATCH", "ACTION_NOT_FOUND", "COLLECTION_NOT_FOUND", "UNSUPPORTED" ->
            "UNSUPPORTED"
        "DEVICE_OFFLINE", "LINK_NOT_OPEN", "NOT_CONNECTED", "REMOTE_DISABLED", "ACCESS_REVOKED",
        "DEVICE_REVOKED", "PERMISSION_DENIED", "DEVICE_LINK_CONTROL_DISABLED",
        "PLUGIN_MANAGEMENT_OWNER_ONLY", "RATE_LIMITED", "LOGIN_REQUIRED", "UNAUTHORIZED" ->
            "OFFLINE"
        "TIMEOUT", "INVOKE_TIMEOUT", "BACKPRESSURE", "NETWORK_ERROR", "PEER_RESET",
        "REMOTE_RESULT_UNKNOWN", "DELIVERY_UNKNOWN" -> if (writing) "UNCONFIRMED" else "OFFLINE"
        else -> if (writing) "UNCONFIRMED" else "OFFLINE"
    }
}

private fun messageForCode(code: String): String = when (code) {
    "ALREADY_EXISTS" -> tr(R.string.buddy_resources_already_exists)
    "INVALID_PARAMS" -> tr(R.string.buddy_resources_invalid_request)
    "PRECONDITION_FAILED" -> tr(R.string.buddy_resources_changed)
    "UNSUPPORTED" -> tr(R.string.buddy_resources_unsupported)
    "OFFLINE" -> tr(R.string.buddy_resources_offline)
    else -> tr(R.string.buddy_resources_unconfirmed)
}

private fun mappedThrowable(error: Throwable, writing: Boolean): BuddyPageIssue {
    if (error is LoginRequired) {
        return BuddyPageIssue("OFFLINE", messageForCode("OFFLINE"))
    }
    errorCodeOf(error)?.let { raw ->
        val code = classifyCode(raw, writing)
        return BuddyPageIssue(code, messageForCode(code))
    }
    return if (writing) {
        BuddyPageIssue("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    } else {
        BuddyPageIssue("OFFLINE", messageForCode("OFFLINE"))
    }
}

private fun responseFailure(response: JSONObject, writing: Boolean): BuddyPageIssue? {
    val errorValue = response.opt("error")
    val failed = response.opt("ok") == false ||
        (response.has("error") && errorValue != null && errorValue != JSONObject.NULL)
    val result = response.optJSONObject("result")
    val resultFailed = result?.opt("ok") == false
    if (!failed && !resultFailed) return null
    val errorObj = errorValue as? JSONObject
    val rawCode = (response.opt("errorCode") as? String)
        ?: (response.opt("code") as? String)
        ?: (result?.opt("errorCode") as? String)
        ?: (result?.opt("code") as? String)
        ?: (errorObj?.opt("errorCode") as? String)
        ?: (errorObj?.opt("code") as? String)
        ?: errorValue?.let { errorCodePattern.find(it.toString())?.groupValues?.get(1) }
        ?: errorValue?.toString()?.trim()?.takeIf { it.matches(Regex("[A-Z][A-Z0-9_]{2,}")) }
        ?: errorCodePattern.find(response.opt("message")?.toString().orEmpty())?.groupValues?.get(1)
    if (rawCode != null) {
        val code = classifyCode(rawCode, writing)
        return BuddyPageIssue(code, messageForCode(code))
    }
    if (writing) return BuddyPageIssue("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    return BuddyPageIssue("INVALID_PARAMS", tr(R.string.buddy_resources_invalid_response))
}

private fun parseAction(raw: Any?): BuddyAction? {
    val obj = raw as? JSONObject ?: return null
    val id = safeIdentifier(obj.opt("id"), 160) ?: return null
    val label = resolveLocalized(obj.opt("label"), MAX_TEXT) ?: return null
    val disabled = when (val value = obj.opt("disabled")) {
        null, JSONObject.NULL -> false
        is Boolean -> value
        else -> return null
    }
    val destructive = obj.opt("tone") == "destructive"
    val confirmation = if (obj.has("confirmation") && obj.opt("confirmation") != null && obj.opt("confirmation") != JSONObject.NULL) {
        val c = obj.opt("confirmation") as? JSONObject ?: return null
        val title = resolveLocalized(c.opt("title"), MAX_TEXT) ?: return null
        val body = if (c.has("body") && c.opt("body") != null && c.opt("body") != JSONObject.NULL)
            resolveLocalized(c.opt("body"), MAX_TEXT) ?: return null else ""
        val confirm = if (c.has("confirmLabel") && c.opt("confirmLabel") != null && c.opt("confirmLabel") != JSONObject.NULL)
            resolveLocalized(c.opt("confirmLabel"), MAX_TEXT) ?: return null else ""
        BuddyConfirmation(title, body, confirm)
    } else null
    val fields = mutableListOf<BuddyField>()
    val fieldIds = mutableSetOf<String>()
    if (obj.has("fields") && obj.opt("fields") != null && obj.opt("fields") != JSONObject.NULL) {
        val rows = obj.opt("fields") as? JSONArray ?: return null
        if (rows.length() > MAX_ACTION_FIELDS) return null
        for (index in 0 until rows.length()) {
            val field = rows.optJSONObject(index) ?: return null
            val fieldId = safeIdentifier(field.opt("id"), 160) ?: return null
            if (!fieldIds.add(fieldId)) return null
            val fieldLabel = resolveLocalized(field.opt("label"), MAX_TEXT) ?: return null
            val kind = safeText(field.opt("kind"), 64) ?: return null
            if (kind !in setOf("text", "multiline", "toggle", "select")) return null
            val required = when (val flag = field.opt("required")) {
                null -> false
                is Boolean -> flag
                else -> return null
            }
            val options = linkedMapOf<String, String>()
            if (kind == "select") {
                val rawOptions = field.opt("options")
                if (rawOptions !is JSONArray || rawOptions.length() > MAX_OPTIONS) return null
                for (optionIndex in 0 until rawOptions.length()) {
                    val option = rawOptions.optJSONObject(optionIndex) ?: return null
                    val value = safeText(option.opt("value"), 160) ?: return null
                    val optionLabel = resolveLocalized(option.opt("label"), MAX_TEXT) ?: return null
                    if (options.put(value, optionLabel) != null) return null
                }
            }
            fields += BuddyField(fieldId, fieldLabel, kind, required, options)
        }
    }
    return BuddyAction(id, label, fields, disabled, destructive, confirmation)
}

private fun parseActions(root: JSONObject): Map<String, BuddyAction> {
    if (!root.has("actions") || root.opt("actions") == null || root.opt("actions") == JSONObject.NULL) return emptyMap()
    val rows = root.opt("actions") as? JSONArray ?: invalidResponse()
    val result = linkedMapOf<String, BuddyAction>()
    if (rows.length() > MAX_ACTIONS) invalidResponse()
    val seen = hashSetOf<String>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val id = safeIdentifier(row.opt("id"), 160) ?: continue
        // A malformed duplicate must not hide a conflicting confirmation or disabled flag.
        if (!seen.add(id)) {
            result.remove(id)
            continue
        }
        parseAction(row)?.let { result[id] = it }
    }
    return result
}

private fun parsePanel(
    block: JSONObject, actions: Map<String, BuddyAction>, botId: String, creating: Boolean
): BuddyPanel? {
    val id = safeIdentifier(block.opt("id"), 160) ?: return null
    val primitive = safeIdentifier(block.opt("primitive"), 160) ?: return null
    val text = safeText(block.opt("fallbackMarkdown"), MAX_MARKDOWN, allowEmpty = true) ?: return null
    val title = if (block.has("title") && block.opt("title") != null && block.opt("title") != JSONObject.NULL)
        resolveLocalized(block.opt("title"), MAX_TEXT) ?: "" else ""
    val data = if (block.has("data") && block.opt("data") != null && block.opt("data") != JSONObject.NULL)
        block.opt("data") as? JSONObject ?: JSONObject() else JSONObject()

    var action: BuddyAction? = null
    val values = linkedMapOf<String, Any>()
    if (primitive == "form" || primitive == "action") {
        val actionId = safeText(data.opt("actionId"), 160)
        val candidate = actionId?.let { actions[it] }
        if (candidate != null) {
            val rawValues = data.opt("values")
            val valueMap = (rawValues as? JSONObject)
            var valid = true
            for (field in candidate.fields) {
                val present = valueMap?.has(field.id) == true
                val value = valueMap?.opt(field.id)
                if (!present) {
                    if (primitive == "form") {
                        valid = false
                        break
                    }
                    continue
                }
                if (field.kind == "toggle") {
                    if (value !is Boolean) {
                        valid = false
                        break
                    }
                    values[field.id] = value
                } else {
                    val stringValue = value as? String
                    if (stringValue == null || stringValue.length > MAX_INPUT_STRING) {
                        valid = false
                        break
                    }
                    values[field.id] = stringValue
                }
            }
            if (valid) action = candidate
            else values.clear()
        }
    }

    val entries = mutableListOf<BuddyEntry>()
    if (data.has("entries") && data.opt("entries") != null && data.opt("entries") != JSONObject.NULL) {
        val rows = data.opt("entries") as? JSONArray ?: JSONArray()
        val limit = minOf(rows.length(), MAX_ENTRIES)
        if (!creating) {
            for (index in 0 until limit) {
                val entry = rows.optJSONObject(index) ?: continue
                val entryId = safeIdentifier(entry.opt("id"), 160) ?: continue
                val entryTitle = resolveLocalized(entry.opt("title"), MAX_TEXT) ?: continue
                val resourceId = safeIdentifier(entry.opt("resourceId"), MAX_RESOURCE_ID) ?: continue
                if (!validResourceId(botId, resourceId)) continue
                val subtitle = if (entry.has("subtitle") && entry.opt("subtitle") != null && entry.opt("subtitle") != JSONObject.NULL)
                    resolveLocalized(entry.opt("subtitle"), MAX_TEXT) ?: "" else ""
                entries += BuddyEntry(entryId, entryTitle, subtitle, resourceId)
            }
        }
    }

    val portraits = linkedMapOf<String, String>()
    if (data.has("portraits") && data.opt("portraits") != null && data.opt("portraits") != JSONObject.NULL) {
        val rows = data.opt("portraits") as? JSONArray ?: JSONArray()
        val limit = minOf(rows.length(), MAX_PORTRAITS)
        for (index in 0 until limit) {
            val portrait = rows.optJSONObject(index) ?: continue
            val value = safeIdentifier(portrait.opt("value"), 160) ?: continue
            val uri = safeText(portrait.opt("uri"), 200_000) ?: continue
            if (!portraitPattern.matches(uri)) continue
            if (value !in portraits) portraits[value] = uri
        }
    }

    val chain = if (id == "create" && data.has("creationModelChain") &&
        data.opt("creationModelChain") != null && data.opt("creationModelChain") != JSONObject.NULL) {
        safeText(data.opt("creationModelChain"), MAX_CREATE_CHAIN, allowEmpty = true)
    } else null

    val query = if (primitive == "search")
        safeText(data.opt("query"), 1_000, allowEmpty = true).orEmpty() else ""
    val placeholder = if (primitive == "search" && data.has("placeholder") &&
        data.opt("placeholder") != null && data.opt("placeholder") != JSONObject.NULL) {
        resolveLocalized(data.opt("placeholder"), MAX_TEXT, allowEmpty = true).orEmpty()
    } else ""

    return BuddyPanel(
        id = id, primitive = primitive, title = title, text = text, action = action,
        values = values, entries = entries, portraits = portraits,
        creationModelChain = chain, query = query, placeholder = placeholder
    )
}

private fun parsePage(raw: Any?, botId: String, resourceId: String): BuddyPage {
    val response = raw as? JSONObject ?: invalidResponse()
    responseFailure(response, writing = false)?.let { throw it }
    if (response.has("ok") && response.opt("ok") != true) invalidResponse()
    if (response.has("error") && response.opt("error") != null && response.opt("error") != JSONObject.NULL)
        invalidResponse()
    val ref = response.optJSONObject("ref") ?: invalidResponse()
    if (safeText(ref.opt("collectionId"), 160) != "teammates" ||
        safeText(ref.opt("kind"), 160) != "bot" ||
        safeText(ref.opt("id"), MAX_RESOURCE_ID) != resourceId) invalidResponse()
    val revision = safeIdentifier(response.opt("revision"), 1_024) ?: invalidResponse()
    val display = response.optJSONObject("display") ?: invalidResponse()
    val title = resolveLocalized(display.opt("title"), 512) ?: invalidResponse()

    val actions = parseActions(response)
    val panels = mutableListOf<BuddyPanel>()
    if (response.has("blocks") && response.opt("blocks") != null && response.opt("blocks") != JSONObject.NULL) {
        val blocks = response.opt("blocks") as? JSONArray ?: invalidResponse()
        if (blocks.length() > MAX_BLOCKS) invalidResponse()
        val seen = hashSetOf<String>()
        val duplicates = hashSetOf<String>()
        for (index in 0 until blocks.length()) {
            val block = blocks.optJSONObject(index) ?: continue
            val id = safeIdentifier(block.opt("id"), 160) ?: continue
            if (!seen.add(id)) {
                duplicates.add(id)
                continue
            }
            parsePanel(block, actions, botId, creating = botId == "create")?.let { panels += it }
        }
        if (duplicates.isNotEmpty()) panels.removeAll { it.id in duplicates }
    }
    return BuddyPage(resourceId, revision, title, panels)
}

private fun validateReadArgs(botId: String, resourceId: String, query: String?): String? {
    if (botId.isEmpty() || resourceId.isEmpty() || !validResourceId(botId, resourceId)) {
        invalidInput(tr(R.string.buddy_resources_invalid_resource))
    }
    if (query == null) return null
    val trimmed = query.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.length > 1_000 || trimmed.any { it.isISOControl() }) {
        invalidInput(tr(R.string.buddy_resources_invalid_query))
    }
    return trimmed
}

/**
 * Read one companion page from the computer that owns the current account/device binding.
 * Invalid and foreign resource paths are rejected before any RPC is sent.
 */
internal suspend fun TaskRpc.readBuddyPage(
    botId: String, resourceId: String = botId, query: String? = null
): BuddyPage = withContext(Dispatchers.Default) {
    val trimmedQuery = validateReadArgs(botId, resourceId, query)
    val request = JSONObject()
        .put("client", clientDescriptor())
        .put("ref", resourceRef(resourceId))
    if (trimmedQuery != null) request.put("query", trimmedQuery)
    currentCoroutineContext().ensureActive()
    val raw = try {
        invoke("maker:remote-resources:get", JSONArray().put(request))
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw mappedThrowable(error, writing = false)
    }
    parsePage(raw, botId, resourceId)
}

private fun validCreationModelChain(value: String): Boolean {
    if (value.length > MAX_CREATE_CHAIN) return false
    val array = try { JSONArray(value) } catch (_: Exception) { return false }
    if (array.length() != 1) return false
    val route = array.optJSONObject(0) ?: return false
    val harness = safeText(route.opt("harness"), 64) ?: return false
    if (harness !in setOf("claude", "codex", "pi", "acp")) return false
    val model = safeText(route.opt("model"), 256) ?: return false
    if (model.isBlank()) return false
    val provider = route.opt("providerId")
    if (provider != null && provider != JSONObject.NULL && provider !is String) return false
    if (provider is String && (provider.length > 512 || provider.any(Char::isISOControl))) return false
    if (route.has("effort") && !route.isNull("effort") &&
        (route.opt("effort") !is String || (route.opt("effort") as String).length > 64)) return false
    val fast = route.opt("fastMode")
    if (fast != null && fast != JSONObject.NULL && fast != true && fast != false && fast != "ultrafast") return false
    return true
}

private fun validateActionInput(
    creating: Boolean, action: BuddyAction, input: Map<String, Any>
): Map<String, Any> {
    val declared = action.fields.associateBy { it.id }
    val copied = linkedMapOf<String, Any>()
    for ((key, rawValue) in input) {
        if (!creating && key !in declared) invalidInput()
        if (creating && key !in declared && key !in setOf("requestId", "modelChain")) invalidInput()
        when (val field = declared[key]) {
            null -> {
                if (key == "requestId" || key == "modelChain") {
                    if (rawValue !is String) invalidInput()
                    copied[key] = rawValue
                }
            }
            else -> {
                if (field.kind == "toggle") {
                    if (rawValue !is Boolean) invalidInput()
                    copied[key] = rawValue
                } else if (rawValue is String) {
                    if (rawValue.length > MAX_INPUT_STRING) invalidInput()
                    if (field.kind == "select" && rawValue !in field.options) invalidInput()
                    copied[key] = rawValue
                } else {
                    invalidInput()
                }
            }
        }
    }
    if (creating) {
        val requestId = copied["requestId"] as? String
            ?: invalidInput(tr(R.string.buddy_resources_invalid_request_id))
        if (!requestIdPattern.matches(requestId)) invalidInput(tr(R.string.buddy_resources_invalid_request_id))
        copied["modelChain"]?.let { chain ->
            if (chain !is String || !validCreationModelChain(chain)) {
                invalidInput(tr(R.string.buddy_resources_invalid_model_chain))
            }
        }
        for (field in action.fields) {
            if (!field.required) continue
            val value = copied[field.id] ?: invalidInput()
            if (field.kind == "toggle") {
                if (value !is Boolean) invalidInput()
            } else {
                val text = value as? String ?: invalidInput()
                if (field.id == "name") {
                    if (text.length > 200 || text.trim().isEmpty()) invalidInput(tr(R.string.buddy_resources_invalid_name))
                } else if (field.id == "avatarImageBase64") {
                    if (text.isBlank() || text.length > MAX_CREATE_AVATAR)
                        invalidInput(tr(R.string.buddy_resources_invalid_avatar))
                } else if (text.isBlank()) invalidInput()
            }
        }
        val rawName = copied["name"] as? String ?: invalidInput(tr(R.string.buddy_resources_invalid_name))
        val trimmedName = rawName.trim()
        if (trimmedName.isEmpty() || trimmedName.length > 200) {
            invalidInput(tr(R.string.buddy_resources_invalid_name))
        }
        val avatar = copied["avatarImageBase64"] as? String
            ?: invalidInput(tr(R.string.buddy_resources_invalid_avatar))
        if (avatar.isBlank() || avatar.length > MAX_CREATE_AVATAR) {
            invalidInput(tr(R.string.buddy_resources_invalid_avatar))
        }
        copied["name"] = trimmedName
    }
    val json = JSONObject()
    for ((key, value) in copied) json.put(key, value)
    if (json.toString().toByteArray(Charsets.UTF_8).size > MAX_ACTION_INPUT_BYTES) {
        invalidInput(tr(R.string.buddy_resources_invalid_input))
    }
    return copied
}

private fun parseInvokeReceipt(response: JSONObject, creating: Boolean, action: BuddyAction, pageId: String): BuddyReceipt {
    responseFailure(response, writing = true)?.let { throw it }
    if (response.has("ok") && response.opt("ok") != true)
        fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    if (response.has("collectionId") && safeText(response.opt("collectionId"), 160) != "teammates")
        fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    if (response.has("actionId") && safeText(response.opt("actionId"), 160) != action.id)
        fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    if (response.has("resourceRef") && response.opt("resourceRef") != null &&
        response.opt("resourceRef") != JSONObject.NULL) {
        val ref = response.opt("resourceRef") as? JSONObject
            ?: fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
        if (safeText(ref.opt("collectionId"), 160) != "teammates" ||
            safeText(ref.opt("kind"), 160) != "bot" ||
            safeText(ref.opt("id"), MAX_RESOURCE_ID) != pageId) {
            fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
        }
    }
    val effectsValue = response.opt("effects")
    if (effectsValue !is JSONArray) fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    var navigateId: String? = null
    var navigateCount = 0
    var notice: String? = null
    for (index in 0 until effectsValue.length()) {
        val effect = effectsValue.optJSONObject(index) ?: continue
        when (safeText(effect.opt("kind"), 64)) {
            "toast" -> if (notice == null) {
                notice = resolveLocalized(effect.opt("message"), MAX_TEXT)
            }
            "navigate" -> {
                val target = effect.optJSONObject("target")
                if (creating) {
                    navigateCount++
                    if (target == null || safeText(target.opt("kind"), 64) != "resource")
                        fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
                    val ref = target.optJSONObject("ref")
                        ?: fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
                    val id = safeText(ref.opt("id"), 128)
                        ?: fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
                    if (safeText(ref.opt("collectionId"), 160) != "teammates" ||
                        safeText(ref.opt("kind"), 160) != "bot" ||
                        id == "create" || !botIdPattern.matches(id)) {
                        fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
                    }
                    if (navigateId != null && navigateId != id) {
                        fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
                    }
                    navigateId = id
                }
            }
        }
    }
    if (creating) {
        if (navigateCount != 1 || navigateId == null) fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    }
    return BuddyReceipt(navigateId = if (creating) navigateId else null, notice = notice)
}

/**
 * Send one already-read panel action exactly once. Input fields and values are
 * checked against the panel declaration before any RPC is sent. No automatic
 * retry is performed; timeouts after sending are reported as UNCONFIRMED.
 */
internal suspend fun TaskRpc.applyBuddyPanel(
    botId: String, page: BuddyPage, panel: BuddyPanel, input: Map<String, Any>
): BuddyReceipt = withContext(Dispatchers.Default) {
    if (botId.isEmpty() || page.id.isEmpty() || !validResourceId(botId, page.id)) {
        invalidInput(tr(R.string.buddy_resources_invalid_resource))
    }
    if (page.revision.isBlank() || page.revision.length > 1_024) invalidInput()
    if (page.panels.none { it === panel }) {
        fail("PRECONDITION_FAILED", tr(R.string.buddy_resources_stale_panel))
    }
    val action = panel.action ?: fail("UNSUPPORTED", tr(R.string.buddy_resources_action_unavailable))
    if (action.disabled) fail("PRECONDITION_FAILED", tr(R.string.buddy_resources_action_disabled))
    val creating = botId == "create"
    val copied = LinkedHashMap(input)
    val validated = validateActionInput(creating, action, copied)
    val inputJson = JSONObject()
    for ((key, value) in validated) inputJson.put(key, value)
    val request = JSONObject()
        .put("client", clientDescriptor())
        .put("collectionId", "teammates")
        .put("resourceRef", resourceRef(page.id))
        .put("actionId", action.id)
        .put("input", inputJson)
    currentCoroutineContext().ensureActive()
    if (!action.consume()) fail("PRECONDITION_FAILED", tr(R.string.buddy_resources_stale_panel))
    val raw = try {
        invoke("maker:remote-resources:invoke", JSONArray().put(request))
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw mappedThrowable(error, writing = true)
    }
    val response = raw as? JSONObject ?: fail("UNCONFIRMED", messageForCode("UNCONFIRMED"))
    parseInvokeReceipt(response, creating, action, page.id)
}
