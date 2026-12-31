package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import org.json.JSONObject

internal enum class ToolKind { COMMAND, READ, EDIT, DIRECTORY, SEARCH, WEB, PLAN, TEAM, WAIT, PLUGIN, OTHER }

internal data class ToolLabel(val kind: ToolKind, val action: String) {
    fun title(active: Boolean) = if (active) tr(R.string.tool_active, action) else action
}

private val fileName = Regex("""[\p{L}\p{N}_][\p{L}\p{N}._+ -]{0,47}\.[a-zA-Z0-9]{1,10}""")
private val sensitiveFile = Regex(
    """secret|password|credential|token|api[_-]?key|private[_-]?key|id_rsa|(?:^|[._-])sk-|gh[pousr]_|github_pat_|\.env\b|\.(pem|key|p12|pfx|jks|keystore)$""",
    RegexOption.IGNORE_CASE
)

// Only use structured file paths. Commands, URLs, patches and descriptions can contain credentials.
private fun JSONObject?.safeFile(): String? {
    if (this == null) return null
    val path = string("file_path") ?: string("path") ?: string("filePath") ?: string("TargetFile")
        ?: string("AbsolutePath") ?: string("notebook_path") ?: return null
    if ("://" in path || path.any { it.isISOControl() || it in "?#@=" }) return null
    val name = path.substringAfterLast('/').substringAfterLast('\\')
    if (name == "Makefile" || name == "Dockerfile" || name == "README") return name
    return name.takeIf { fileName.matches(it) && !sensitiveFile.containsMatchIn(it) }
}

internal fun ToolCall.label(): ToolLabel {
    val key = name.lowercase().substringAfterLast("__").substringAfterLast(':').substringAfterLast('.')
        .replace("_", "").replace("-", "")
    fun fields(): JSONObject? {
        val raw = input?.takeIf { it.length <= 4096 && it.trimStart().startsWith('{') } ?: return null
        return runCatching { JSONObject(raw) }.getOrNull()
    }
    fun file(kind: ToolKind, generic: Int, named: Int, source: JSONObject? = fields()): ToolLabel {
        val file = source.safeFile()
        return ToolLabel(kind, if (file == null) tr(generic) else tr(named, file))
    }
    return when (key) {
        "bash", "exec", "shell", "execcommand", "shellcommand", "runcommand", "runshellcommand",
        "runterminalcmd", "powershell", "运行命令", "执行命令" -> ToolLabel(ToolKind.COMMAND, tr(R.string.tool_command))
        "writestdin", "commandstatus" -> ToolLabel(ToolKind.COMMAND, tr(R.string.tool_output))
        "read", "readfile", "viewfile", "openfile", "notebookread", "读取文件" -> file(ToolKind.READ, R.string.tool_read, R.string.tool_read_name)
        "edit", "multiedit", "editfile", "notebookedit", "replace", "replacefilecontent",
        "multireplacefilecontent", "applypatch", "编辑文件" -> file(ToolKind.EDIT, R.string.tool_edit, R.string.tool_edit_name)
        "write", "writefile", "writetofile", "写入文件" -> file(ToolKind.EDIT, R.string.tool_write, R.string.tool_write_name)
        "createfile" -> file(ToolKind.EDIT, R.string.tool_create, R.string.tool_create_name)
        "deletefile" -> file(ToolKind.EDIT, R.string.tool_delete, R.string.tool_delete_name)
        "filechange" -> {
            val changes = fields()?.optJSONArray("changes")
            val change = changes?.takeIf { it.length() == 1 }?.optJSONObject(0)
            when (change?.optJSONObject("kind")?.string("type")) {
                "add" -> file(ToolKind.EDIT, R.string.tool_create, R.string.tool_create_name, change)
                "delete" -> file(ToolKind.EDIT, R.string.tool_delete, R.string.tool_delete_name, change)
                else -> file(ToolKind.EDIT, R.string.tool_edit, R.string.tool_edit_name, change)
            }
        }
        "ls", "listdir", "listdirectory", "listfiles" -> ToolLabel(ToolKind.DIRECTORY, tr(R.string.tool_dir))
        "glob", "find", "findfiles", "findbyname" -> ToolLabel(ToolKind.SEARCH, tr(R.string.tool_find))
        "grep", "grepsearch", "searchfilecontent", "searchfiles", "codesearch" ->
            ToolLabel(ToolKind.SEARCH, tr(R.string.tool_search))
        "websearch", "searchweb", "googlesearch" -> ToolLabel(ToolKind.WEB, tr(R.string.tool_web_search))
        "webfetch", "fetchurl", "readurlcontent", "openurl" -> ToolLabel(ToolKind.WEB, tr(R.string.tool_web_open))
        "todowrite", "writetodos", "updateplan" -> ToolLabel(ToolKind.PLAN, tr(R.string.tool_plan))
        "askuser", "askuserquestion", "requestuserinput" -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_ask))
        "task", "agent", "spawnagent", "createworker", "createworkers" -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_delegate))
        "sendmessage", "sendtoworker" -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_send))
        "waitagent", "wait" -> ToolLabel(ToolKind.WAIT, tr(R.string.tool_result))
        "sleep" -> ToolLabel(ToolKind.WAIT, tr(R.string.tool_wait))
        "skill" -> ToolLabel(ToolKind.PLUGIN, tr(R.string.tool_skill))
        "ghostcall", "calltool" -> ToolLabel(ToolKind.PLUGIN, tr(R.string.tool_plugin))
        "listtools", "toolsearch" -> ToolLabel(ToolKind.SEARCH, tr(R.string.tool_lookup))
        else -> when {
            name.startsWith("mcp:") || name.startsWith("mcp__") -> ToolLabel(ToolKind.PLUGIN, tr(R.string.tool_external))
            name.startsWith("collab:") -> ToolLabel(ToolKind.TEAM, tr(R.string.tool_collab))
            else -> ToolLabel(ToolKind.OTHER, tr(R.string.tool_other))
        }
    }
}
