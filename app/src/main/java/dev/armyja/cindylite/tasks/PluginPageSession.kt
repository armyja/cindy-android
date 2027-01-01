package dev.armyja.cindylite.tasks

import org.json.JSONObject

/**
 * A handle to one open surface on one computer. Only valid inside withPluginPage.
 * The host binding, page ID, action names and consent decisions are native-owned.
 */
internal interface PluginPageSession {
    val pageId: String
    val pluginId: String
    val surface: String
    val channels: Set<String>
    val unreadAt: Long?
    val bundle: PluginBundle

    suspend fun fetch(path: String, method: String, body: String?, offset: Long?, revision: String?): JSONObject
    suspend fun post(channel: String, data: Any?)
    suspend fun poll(after: Long): JSONObject
    suspend fun seen(seenAt: Long)
    suspend fun answer(confirmId: String, confirmed: Boolean)
    suspend fun acknowledgeTask(intentId: String)
}
