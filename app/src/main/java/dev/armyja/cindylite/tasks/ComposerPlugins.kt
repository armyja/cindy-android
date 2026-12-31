package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.net.LinkError
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class ComposerPlugin(val id: String, val namespace: String?, val command: String, val title: String) {
    val token get() = "$" + command
    fun matches(text: String) = text.trimStart().let {
        it.startsWith(token) && (it.length == token.length || it[token.length].isWhitespace())
    }

    fun insert(text: String, roster: List<ComposerPlugin>): String {
        val before = roster.firstOrNull { it.matches(text) }
        val rest = if (before == null) text else text.trimStart().removePrefix(before.token)
        return token + " " + rest.trimStart()
    }
}

private val validId = Regex("[A-Za-z0-9_.-]{1,128}")
private val validCommand = Regex("[\\p{L}\\p{N}._-]{1,32}")

internal suspend fun TaskRpc.composerPlugins(dir: String?): List<ComposerPlugin> = withContext(Dispatchers.Default) {
    val channel = "ghosts:composer-list"
    val options = JSONObject().put("iconRefs", 1).put("omitIcons", true)
    val data = try {
        invoke(channel, JSONArray().put(dir.orEmpty()).put(options))
    } catch (e: LinkError) {
        if (e.code != "INVALID_PARAMS") throw e
        invoke(channel, JSONArray().apply { if (!dir.isNullOrEmpty()) put(dir) })
    } as? JSONArray ?: throw IOException(tr(R.string.task_plugin_list_unavailable))
    val entries = data.objects().mapNotNull { row ->
        if (!row.optBoolean("enabled")) return@mapNotNull null
        val manifest = row.optJSONObject("manifest") ?: return@mapNotNull null
        val id = manifest.string("id")?.takeIf(validId::matches) ?: return@mapNotNull null
        val command = manifest.string("command")?.takeIf(validCommand::matches) ?: return@mapNotNull null
        val ns = row.string("namespace")
        if (!row.isNull("namespace") && (ns == null || !validId.matches(ns))) return@mapNotNull null
        ComposerPlugin(id, ns, command, manifest.string("name")?.take(80) ?: command)
    }.toList()
    val counts = entries.groupingBy { it.command.lowercase() }.eachCount()
    entries.map {
        if (counts[it.command.lowercase()] == 1) it
        else it.copy(command = it.command + "/" + (it.namespace ?: "@root"))
    }.groupBy { it.command.lowercase() }.values.mapNotNull { it.singleOrNull() }
}

// A selected plugin is a reference, never a reason to execute anything before the user sends.
// Keep the visible text verbatim and resolve the same installed instance at send time.
internal suspend fun TaskRpc.pluginPrompt(text: String, dir: String?, selected: ComposerPlugin): String {
    if (!selected.matches(text)) return text
    val current = composerPlugins(dir).singleOrNull {
        it.id == selected.id && it.namespace == selected.namespace && it.command == selected.command
    } ?: throw IOException(tr(R.string.task_plugin_changed))
    val target = JSONObject().put("ghost_id", current.id).put("namespace", current.namespace ?: JSONObject.NULL)
    return text + "\n\n[插件指令] 用户选中了 " + current.token +
        "。请用 Cindy 的 ghost_info 核对所选实例及可用工具，再通过 ghost_call 按用户消息操作。所选实例为 " + target
}
