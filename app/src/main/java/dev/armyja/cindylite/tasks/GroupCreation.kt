package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.uiLanguageTag
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject

internal const val GROUP_NAME_LIMIT = 40
internal const val GROUP_BUDDY_LIMIT = 6
private const val GROUP_COLLECTION = "bot-groups"
private const val GROUP_KIND = "bot-group"

private fun groupIdentifier(value: String) = value.isNotBlank() && value.length <= 256 &&
    value == value.trim() && value.none(Char::isISOControl)

internal data class GroupBuddy(val id: String, val name: String, val device: String, val avatar: String?) {
    override fun toString() = "GroupBuddy(redacted)"
}

/** The host expects external bot IDs, never chat actor UUIDs. Prefer its own list for
 * its local members, including when a stale actor still mentions a former home. */
internal fun groupBuddies(host: String, local: List<Buddy>, cloud: List<CompanionActor>): List<GroupBuddy> {
    val rows = linkedMapOf<String, GroupBuddy>()
    for (buddy in local) {
        if (groupIdentifier(buddy.id)) rows.putIfAbsent(buddy.id, GroupBuddy(buddy.id, buddy.name, host, buddy.avatar))
    }
    for (buddy in cloud) {
        if (buddy.homeDeviceId != host && buddy.homeDeviceId.isNotBlank() && groupIdentifier(buddy.externalId)) {
            rows.putIfAbsent(buddy.externalId, GroupBuddy(buddy.externalId, buddy.name, buddy.homeDeviceId, buddy.avatar))
        }
    }
    return rows.values.toList()
}

internal fun groupNameValid(value: String) = value.isNotBlank() && value.length <= GROUP_NAME_LIMIT &&
    value == value.trim() && value.none(Char::isISOControl)

/** This is the only collection-level write permitted on a creation connection.
 * No group ref, existing resource, follow-up action or additional input is accepted. */
internal fun validGroupCreation(request: JSONObject): Boolean {
    if (request.length() != 4 || request.opt("collectionId") != GROUP_COLLECTION ||
        request.opt("actionId") != "create" || request.optJSONObject("client") == null) return false
    val input = request.optJSONObject("input") ?: return false
    val name = input.opt("name") as? String ?: return false
    val ids = input.optJSONArray("botIds") ?: return false
    if (input.length() != 2 || !groupNameValid(name) || ids.length() > GROUP_BUDDY_LIMIT) return false
    val seen = hashSetOf<String>()
    for (index in 0 until ids.length()) {
        val id = ids.opt(index) as? String ?: return false
        if (!groupIdentifier(id) || !seen.add(id)) return false
    }
    return true
}

private fun groupClient() = JSONObject().put("protocolVersion", 1).put("locale", uiLanguageTag())
    .put("primitives", JSONArray(listOf("status", "session-link", "session-controls",
        "bot-group-chat-read-only", "bot-group-chat-execution")))

internal suspend fun TaskRpc.supportsGroupCreation(): Boolean {
    val response = invoke("maker:remote-resources:manifest", JSONArray().put(JSONObject()
        .put("client", groupClient()))) as? JSONObject ?: return false
    if (response.optInt("protocolVersion", 1) != 1 || response.opt("ok") == false) return false
    val groups = response.optJSONArray("collections")?.objects()?.singleOrNull {
        it.opt("id") == GROUP_COLLECTION && it.opt("resourceKind") == GROUP_KIND
    } ?: return false
    return groups.optJSONArray("actions")?.objects()?.any {
        it.opt("id") == "create" && it.opt("disabled") != true
    } == true
}

internal fun createdGroupId(response: JSONObject): String? {
    if (response.opt("ok") == false || !response.isNull("error") ||
        response.optJSONObject("result")?.opt("ok") == false) return null
    val target = response.optJSONArray("effects")?.objects()?.singleOrNull { it.opt("kind") == "navigate" }
        ?.optJSONObject("target")?.takeIf { it.opt("kind") == "resource" } ?: return null
    val ref = target.optJSONObject("ref") ?: return null
    if (ref.opt("collectionId") != GROUP_COLLECTION || ref.opt("kind") != GROUP_KIND) return null
    return (ref.opt("id") as? String)?.takeIf(::groupIdentifier)
}

/** A timeout after invoke is ambiguous. There is no client idempotency key in
 * this protocol, so no automatic retries or second POST to the chat service. */
internal suspend fun TaskRpc.createBuddyGroup(name: String, ids: List<String>): String? {
    val input = JSONObject().put("name", name.trim()).put("botIds", JSONArray(ids))
    val request = JSONObject().put("client", groupClient()).put("collectionId", GROUP_COLLECTION)
        .put("actionId", "create").put("input", input)
    require(validGroupCreation(request))
    currentCoroutineContext().ensureActive()
    val response = invoke("maker:remote-resources:invoke", JSONArray().put(request)) as? JSONObject ?: return null
    return createdGroupId(response)
}
