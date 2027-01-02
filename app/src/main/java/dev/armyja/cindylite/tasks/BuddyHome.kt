package dev.armyja.cindylite.tasks

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal const val BUDDY_HAND_OVER = "maker:companion-cloud:hand-over"

internal data class BuddyDestination(
    val id: String,
    val name: String,
    val online: Boolean,
    val outdated: Boolean,
    val projectNotice: Boolean
)

internal enum class BuddyBusyChoice(val wire: String) { WAIT("wait"), STOP("stop") }
internal enum class BuddyMoveResult { MOVED, BUSY, CHANGED, UNSUPPORTED, REJECTED, UNKNOWN }
internal class BuddyHomeUnsupported : IOException()

internal fun buddyDestinations(raw: JSONArray, source: String, self: String): List<BuddyDestination> {
    val byId = linkedMapOf<String, BuddyDestination>()
    val ambiguous = hashSetOf<String>()
    for (i in 0 until raw.length()) {
        val row = raw.optJSONObject(i) ?: continue
        val id = row.opt("deviceId") as? String ?: continue
        if (id.length !in 1..200 || id.isBlank() || id != id.trim() || id.any(Char::isISOControl) ||
            id == source || id == self) continue
        val name = (row.opt("name") as? String)?.trim()?.take(200)
            ?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) } ?: id
        val entry = BuddyDestination(id, name, row.opt("online") == true,
            row.opt("outdated") == true, row.opt("projectAutomationNotice") == true)
        if (byId.put(id, entry) != null) ambiguous += id
    }
    return byId.values.filterNot { it.id in ambiguous }.sortedByDescending { it.online }
}

internal suspend fun TaskRpc.buddyHomes(source: String, self: String): List<BuddyDestination> {
    val caps = invoke("maker:companion-cloud:caps", JSONArray()) as? JSONObject
    val version = (caps?.opt("companionCloud") as? Number)?.toDouble()
    if (version == null || !version.isFinite() || version < 2.0) throw BuddyHomeUnsupported()
    val raw = invoke("maker:companion-cloud:targets", JSONArray()) as? JSONArray ?: throw IOException()
    return buddyDestinations(raw, source, self)
}

/** Recheck the previously confirmed destination, including its warning flags, immediately
 * before the only write. An uncertain reply is resolved by reading the cloud directory. */
internal suspend fun TaskRpc.requestBuddyMove(
    target: BuddyModelTarget,
    self: String,
    selected: BuddyDestination,
    busyChoice: BuddyBusyChoice?,
    currentHome: suspend () -> String?
): BuddyMoveResult {
    if (target.actorId.isNullOrBlank() || !target.botId.matches(Regex("[A-Za-z0-9_-]{1,128}")) ||
        target.botId == "create" || !selected.online || target.deviceId.isBlank() ||
        selected.id == target.deviceId || selected.id == self) return BuddyMoveResult.CHANGED
    if (selected !in buddyHomes(target.deviceId, self) || currentHome() != target.deviceId)
        return BuddyMoveResult.CHANGED
    val args = JSONArray().put(target.botId).put(selected.id)
    if (busyChoice != null) args.put(JSONObject().put("whenBusy", busyChoice.wire))
    currentCoroutineContext().ensureActive()
    val response = try {
        invoke(BUDDY_HAND_OVER, args) as? JSONObject
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
    if (response?.opt("ok") == false) return when (response.opt("code")) {
        "BUSY" -> if (busyChoice == null) BuddyMoveResult.BUSY else BuddyMoveResult.REJECTED
        "TARGET_OUTDATED", "SKILL_TARGET_OUTDATED" -> BuddyMoveResult.UNSUPPORTED
        "HOME_CONFLICT" -> BuddyMoveResult.CHANGED
        else -> BuddyMoveResult.REJECTED
    }
    return try {
        when (currentHome()) {
            selected.id -> BuddyMoveResult.MOVED
            target.deviceId, null -> BuddyMoveResult.UNKNOWN
            else -> BuddyMoveResult.CHANGED
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        BuddyMoveResult.UNKNOWN
    }
}
