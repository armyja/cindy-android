package dev.armyja.cindylite.im

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

data class CompanionActor(
    val id: String,
    val externalId: String,
    val name: String,
    val homeDeviceId: String,
    val avatar: String? = null
)

internal const val CLEAR_KEY = "companion.session-clear.v1"
private fun validId(value: Any?): String? = (value as? String)?.takeIf(chatUuid::matches)

suspend fun ChatApi.companions(): List<CompanionActor> = parseCompanions(get("/actors"))

internal fun parseCompanions(value: Any): List<CompanionActor> {
    val rows = value as? JSONArray ?: throw IOException(tr(R.string.lite_buddy_invalid))
    val homes = linkedMapOf<String, CompanionActor>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        if (row.opt("kind") != "bot" || row.optBoolean("disabled") || row.optBoolean("retired")) continue
        val id = validId(row.opt("id")) ?: continue
        val bot = (row.opt("externalId") as? String)?.takeIf { it.isNotBlank() } ?: continue
        val home = (row.opt("homeDeviceId") as? String)?.takeIf { it.isNotBlank() } ?: continue
        val name = (row.opt("name") as? String).orEmpty().trim().ifEmpty { tr(R.string.lite_buddy) }
        val avatar = row.memberPicture() ?: (row.opt("avatar") as? String)?.trim()?.takeIf { it.isNotEmpty() }
        // A migrated bot can have more than one row. Match the directory's last active home.
        homes[bot] = CompanionActor(id, bot, name, home, avatar)
    }
    return homes.values.toList()
}

suspend fun ChatApi.resolveCompanion(actor: CompanionActor): String =
    resolveCompanionRoom(actor) { post("/conversations", it) }

internal suspend fun resolveCompanionRoom(actor: CompanionActor, create: suspend (JSONObject) -> Any): String {
    val id = validId(actor.id) ?: throw IOException(tr(R.string.lite_buddy_id))
    val name = actor.name.trim().take(160).ifBlank { tr(R.string.lite_buddy) }
    val operation = "companion-room:$id"
    fun request(key: String) = JSONObject().put("kind", "direct").put("name", name)
        .put("participants", JSONArray().put(id)).put("sourceId", id).put("operationId", key)
    val room = try {
        create(request(operation))
    } catch (error: ChatError) {
        if (error.status != 409 || error.code != "OPERATION_CONFLICT") throw error
        // A renamed buddy may have an earlier room operation recorded under the original name.
        val hash = MessageDigest.getInstance("SHA-256").digest(name.toByteArray())
        val suffix = hash.take(6).joinToString("") { "%02x".format(it) }
        create(request("$operation:$suffix"))
    }
    return validId((room as? JSONObject)?.opt("id")) ?: throw IOException(tr(R.string.lite_buddy_room))
}

suspend fun ChatApi.clearBoundary(actor: CompanionActor): Long {
    val id = validId(actor.id) ?: throw IOException(tr(R.string.lite_buddy_id))
    return parseCompanionClearBoundary(get("/preferences?key=$CLEAR_KEY", id))
}

internal fun parseCompanionClearBoundary(value: Any): Long {
    val rows = value as? JSONArray ?: return 0L
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        if (row.opt("key") != CLEAR_KEY) continue
        val time = row.optJSONObject("value")?.opt("clearedAtMs") as? Number ?: return 0L
        val millis = time.toLong()
        return if (millis in 1L..9_007_199_254_740_991L && time.toDouble() == millis.toDouble()) millis else 0L
    }
    return 0L
}
