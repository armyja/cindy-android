package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

// Favorites belong to the model's computer. No global disk cache, even across two
// connections that happen to advertise the same provider or model id.
internal data class FavoriteConfig(
    val providerId: String, val modelId: String, val agent: String, val effort: String?
)

internal data class SavedModel(val uid: String, val config: FavoriteConfig)
internal data class FavoriteChange(val config: FavoriteConfig, val remove: SavedModel? = null)

internal fun interface ModelFavorites {
    /** A null change reads the snapshot. A mutation returns its replacement snapshot. */
    suspend fun request(change: FavoriteChange?): List<SavedModel>
}

private val favoriteEfforts = setOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent")

private fun String?.validId() = this != null && length in 1..512 && isNotBlank() && none(Char::isISOControl)
private fun FavoriteConfig.valid() = providerId.validId() && providerId != "*" &&
    !providerId.startsWith("agent-device-favorite:") && !providerId.startsWith("provider-share-favorite:") &&
    !providerId.startsWith("model-group-favorite:") && modelId.validId() &&
    agent in setOf("cc", "codex", "pi") && (effort == null || effort in favoriteEfforts) &&
    (!providerId.startsWith("acp-plugin:") || agent == "cc" && isLocalPlugin(providerId))

internal fun ModelOption.favoriteConfig(effort: String): FavoriteConfig? {
    if (unavailable != null || (effort.isNotEmpty() && effort !in efforts)) return null
    val wire = when (agent) {
        "claude-code" -> "cc"
        "acp" -> if (isLocalPlugin(providerId)) "cc" else return null
        "codex", "pi" -> agent
        else -> return null
    }
    return FavoriteConfig(providerId, model, wire, effort.ifEmpty { null }).takeIf { it.valid() }
}

private fun invalidFavorites(): Nothing = throw IOException("Invalid model favorites response")

private fun FavoriteChange.wire(): JSONObject {
    if (!config.valid()) invalidFavorites()
    val item = JSONObject().put("providerId", config.providerId).put("modelId", config.modelId)
        .put("agent", config.agent)
    config.effort?.let { item.put("effort", it) }
    if (remove == null) return JSONObject().put("kind", "add").put("item", item)
    if (remove.config != config || !remove.uid.validId()) invalidFavorites()
    // A stale row can never delete a different configuration that reused its uid.
    return JSONObject().put("kind", "remove").put("expected", item.put("uid", remove.uid))
}

private fun parseFavorites(raw: Any?): List<SavedModel> {
    val rows = raw as? JSONArray ?: invalidFavorites()
    if (rows.length() > 4096) invalidFavorites()
    val seen = HashSet<String>()
    return buildList {
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: invalidFavorites()
            val uid = row.opt("uid") as? String ?: invalidFavorites()
            if (!uid.validId() || !seen.add(uid)) invalidFavorites()
            // Do not reinterpret paid fast-mode presets as normal speed or overwrite them.
            if (row.has("fast") && row.opt("fast") != false) continue
            if (row.has("effort") && row.opt("effort") !is String) continue
            val config = FavoriteConfig(row.string("providerId") ?: continue, row.string("modelId") ?: continue,
                row.string("agent") ?: continue, row.opt("effort") as? String)
            if (config.valid()) add(SavedModel(uid, config))
        }
    }
}

internal suspend fun TaskRpc.modelFavorites(change: FavoriteChange?): List<SavedModel> {
    currentCoroutineContext().ensureActive()
    val reply = if (change == null) invoke("maker:model-favorites:get", JSONArray())
        else invoke("maker:model-favorites:apply", JSONArray().put(change.wire()))
    currentCoroutineContext().ensureActive()
    val saved = parseFavorites(reply)
    if (change != null) {
        val removed = change.remove
        if (removed == null && saved.none { it.config == change.config } ||
            removed != null && saved.any { it.uid == removed.uid }) invalidFavorites()
    }
    return saved
}
