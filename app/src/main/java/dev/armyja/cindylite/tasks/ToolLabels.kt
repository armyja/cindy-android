package dev.armyja.cindylite.tasks

import org.json.JSONObject

internal enum class ToolKind { COMMAND, READ, EDIT, DIRECTORY, SEARCH, WEB, PLAN, TEAM, WAIT, PLUGIN, OTHER }

internal data class ToolLabel(val kind: ToolKind, val action: String) {
    fun title(active: Boolean) = if (active) "正在$action" else action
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
    fun file(action: String, source: JSONObject? = fields()): ToolLabel {
        val kind = if (action == "读取") ToolKind.READ else ToolKind.EDIT
        val target = source.safeFile()?.let { " $it" } ?: "文件"
        return ToolLabel(kind, action + target)
    }
    return when (key) {
        "bash", "exec", "shell", "execcommand", "shellcommand", "runcommand", "runshellcommand",
        "runterminalcmd", "powershell", "运行命令", "执行命令" -> ToolLabel(ToolKind.COMMAND, "运行命令")
        "writestdin", "commandstatus" -> ToolLabel(ToolKind.COMMAND, "查看命令输出")
        "read", "readfile", "viewfile", "openfile", "notebookread", "读取文件" -> file("读取")
        "edit", "multiedit", "editfile", "notebookedit", "replace", "replacefilecontent",
        "multireplacefilecontent", "applypatch", "编辑文件" -> file("编辑")
        "write", "writefile", "writetofile", "写入文件" -> file("写入")
        "createfile" -> file("创建")
        "deletefile" -> file("删除")
        "filechange" -> {
            val changes = fields()?.optJSONArray("changes")
            val change = changes?.takeIf { it.length() == 1 }?.optJSONObject(0)
            when (change?.optJSONObject("kind")?.string("type")) {
                "add" -> file("创建", change)
                "delete" -> file("删除", change)
                else -> file("编辑", change)
            }
        }
        "ls", "listdir", "listdirectory", "listfiles" -> ToolLabel(ToolKind.DIRECTORY, "查看目录")
        "glob", "find", "findfiles", "findbyname" -> ToolLabel(ToolKind.SEARCH, "查找文件")
        "grep", "grepsearch", "searchfilecontent", "searchfiles", "codesearch" ->
            ToolLabel(ToolKind.SEARCH, "搜索文件内容")
        "websearch", "searchweb", "googlesearch" -> ToolLabel(ToolKind.WEB, "搜索网页")
        "webfetch", "fetchurl", "readurlcontent", "openurl" -> ToolLabel(ToolKind.WEB, "读取网页")
        "todowrite", "writetodos", "updateplan" -> ToolLabel(ToolKind.PLAN, "更新计划")
        "askuser", "askuserquestion", "requestuserinput" -> ToolLabel(ToolKind.TEAM, "向你提问")
        "task", "agent", "spawnagent", "createworker", "createworkers" -> ToolLabel(ToolKind.TEAM, "分派任务")
        "sendmessage", "sendtoworker" -> ToolLabel(ToolKind.TEAM, "发送消息")
        "waitagent", "wait" -> ToolLabel(ToolKind.WAIT, "等待结果")
        "sleep" -> ToolLabel(ToolKind.WAIT, "等待")
        "skill" -> ToolLabel(ToolKind.PLUGIN, "使用技能")
        "ghostcall", "calltool" -> ToolLabel(ToolKind.PLUGIN, "调用插件")
        "listtools", "toolsearch" -> ToolLabel(ToolKind.SEARCH, "查找工具")
        else -> when {
            name.startsWith("mcp:") || name.startsWith("mcp__") -> ToolLabel(ToolKind.PLUGIN, "调用外部工具")
            name.startsWith("collab:") -> ToolLabel(ToolKind.TEAM, "协调任务")
            else -> ToolLabel(ToolKind.OTHER, "调用工具")
        }
    }
}
