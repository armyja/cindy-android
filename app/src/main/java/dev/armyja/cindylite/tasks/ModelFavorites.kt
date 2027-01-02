package dev.armyja.cindylite.tasks

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

// Favorites belong to the model's computer. No global disk cache, even across two
// connections that happen to advertise the same provider or model id.
internal data class FavoriteConfig(
    val providerId: String,
    val modelId: String,
    val agent: String,
    val effort: String?,
    val fast: FavoriteFast? = null
) {
    override fun toString() = "FavoriteConfig(redacted)"
}

internal data class SavedModel(val uid: String, val config: FavoriteConfig) {
    override fun toString() = "SavedModel(redacted)"
}

internal data class FavoriteChange(val config: FavoriteConfig, val remove: SavedModel? = null) {
    override fun toString() = "FavoriteChange(redacted)"
}

internal fun interface ModelFavorites {
    /** A null change reads the snapshot. A mutation returns its replacement snapshot. */
    suspend fun request(change: FavoriteChange?): List<SavedModel>
}

private val favoriteEfforts = setOf("minimal", "low", "medium", "high", "xhigh", "max", "ultra", "persistent")

private fun String?.validId() =
    this != null && length in 1..MAX_FAVORITE_WIRE_CHARS && isNotBlank() && none(Char::isISOControl)

private fun FavoriteConfig.valid(): Boolean {
    if (!isValidFavoriteProviderId(providerId, agent) || !modelId.validId()) return false
    if (agent !in setOf("cc", "codex", "pi")) return false
    if (providerId == MODEL_GROUP_FAVORITE_PROVIDER_ID) {
        return agent == "cc" && effort == null && fast == null
    }
    return effort == null || effort in favoriteEfforts
}

internal fun ModelOption.favoriteConfig(effort: String): FavoriteConfig? {
    if (unavailable != null || (effort.isNotEmpty() && effort !in efforts)) return null
    val source = favoriteSource
    val sourceProvider = if (source != null) source.wireId ?: return null else providerId
    if (sourceProvider == MODEL_GROUP_FAVORITE_PROVIDER_ID) {
        return FavoriteConfig(MODEL_GROUP_FAVORITE_PROVIDER_ID, model, "cc", null, null).takeIf { it.valid() }
    }
    val wire = when (agent) {
        "claude-code" -> "cc"
        "acp" -> if (isValidFavoritePluginSource(sourceProvider)) "cc" else return null
        "codex", "pi" -> agent
        else -> return null
    }
    return FavoriteConfig(sourceProvider, model, wire, effort.ifEmpty { null }, favoriteFast).takeIf { it.valid() }
}

private fun invalidFavorites(): Nothing = throw IOException("Invalid model favorites response")

private fun FavoriteChange.wire(includeFast: Boolean): JSONObject {
    if (!config.valid() || (!includeFast && config.fast != null)) invalidFavorites()
    val item = JSONObject().put("providerId", config.providerId).put("modelId", config.modelId)
        .put("agent", config.agent)
    config.effort?.let { item.put("effort", it) }
    when (config.fast) {
        FavoriteFast.FAST -> item.put("fast", true)
        FavoriteFast.ULTRAFAST -> item.put("fast", "ultrafast")
        null -> Unit
    }
    if (remove == null) return JSONObject().put("kind", "add").put("item", item)
    if (remove.config != config || !remove.uid.validId()) invalidFavorites()
    // A stale row can never delete a different configuration that reused its uid.
    return JSONObject().put("kind", "remove").put("expected", item.put("uid", remove.uid))
}

private fun parseFavorites(raw: Any?, includeFast: Boolean, removedUid: String?): List<SavedModel> {
    val rows = raw as? JSONArray ?: invalidFavorites()
    if (rows.length() > 4096) invalidFavorites()
    val seen = HashSet<String>()
    return buildList {
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: invalidFavorites()
            val uid = row.opt("uid") as? String ?: invalidFavorites()
            // Unsupported presets are hidden, but their uid still counts when checking a removal receipt.
            if (!uid.validId() || uid == removedUid || !seen.add(uid)) invalidFavorites()
            val fast = if (!row.has("fast")) {
                null
            } else when (row.opt("fast")) {
                false -> null
                true -> if (includeFast) FavoriteFast.FAST else continue
                "ultrafast" -> if (includeFast) FavoriteFast.ULTRAFAST else continue
                else -> continue
            }
            if (row.has("effort") && row.opt("effort") !is String) continue
            val config = FavoriteConfig(
                row.string("providerId") ?: continue,
                row.string("modelId") ?: continue,
                row.string("agent") ?: continue,
                row.opt("effort") as? String,
                fast
            )
            if (config.valid()) add(SavedModel(uid, config))
        }
    }
}

internal suspend fun TaskRpc.modelFavorites(change: FavoriteChange?, includeFast: Boolean = false): List<SavedModel> {
    currentCoroutineContext().ensureActive()
    val reply = if (change == null) invoke("maker:model-favorites:get", JSONArray())
        else invoke("maker:model-favorites:apply", JSONArray().put(change.wire(includeFast)))
    currentCoroutineContext().ensureActive()
    return withContext(Dispatchers.Default) {
        val saved = parseFavorites(reply, includeFast, change?.remove?.uid)
        if (change != null && change.remove == null && saved.none { it.config == change.config }) invalidFavorites()
        saved
    }
}
