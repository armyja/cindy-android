package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject

internal val commandKeys = setOf(
    "bash", "exec", "shell", "execcommand", "shellcommand", "runcommand", "runshellcommand",
    "runterminalcmd", "powershell", "运行命令", "执行命令", "localshell", "executecommand", "pwsh", "cmd"
)

// Display only. Never reconstruct a shell string from argv, execute it or use it for approval.
internal class CommandInput(val text: String? = null, val argv: List<String>? = null)

private val fields = listOf("command", "cmd", "argv", "input", "arguments")
private val invocation = Regex("""(?:^|[\s(])tools\.exec_command\s*\(\s*\{\s*["']?cmd["']?\s*:\s*""")

// A code-mode call may embed a literal command. Reject expressions, interpolation and computed args.
private fun literalCommand(code: String): String? {
    if (code.indexOf("tools.exec_command") != code.lastIndexOf("tools.exec_command")) return null
    val start = invocation.find(code)?.range?.last?.plus(1) ?: return null
    val quote = code.getOrNull(start)?.takeIf { it in "'\"`" } ?: return null
    val value = StringBuilder()
    var i = start + 1
    while (i < code.length) {
        val c = code[i++]
        when {
            c == quote -> return value.toString().takeIf { code.substring(i).trimStart().firstOrNull() in listOf(',', '}') }
            c == '$' && quote == '`' && code.getOrNull(i) == '{' -> return null
            c == '\\' -> value.append(when (val next = code.getOrNull(i++)) {
                '\\', '"', '\'', '`' -> next
                'r' -> '\r'
                'n' -> '\n'
                't' -> '\t'
                else -> return null
            })
            else -> value.append(c)
        }
    }
    return null
}

internal fun commandInput(value: Any?, depth: Int = 0): CommandInput? {
    if (depth > 4) return null
    return when (value) {
        is JSONObject -> {
            val keys = fields.filter(value::has)
            if (keys.isEmpty()) return (value.opt("code") as? String)?.let(::literalCommand)?.let(::CommandInput)
            val field = keys.singleOrNull() ?: return null
            val arg = value.opt(field)
            if (field == "input" || field == "arguments") commandInput(arg, depth + 1)
            else if (arg is JSONArray) commandInput(arg, depth + 1)
            else if (arg is String && field != "argv") CommandInput(text = arg) else null
        }
        is JSONArray -> {
            if (value.length() !in 1..128) return null
            CommandInput(argv = List(value.length()) { value.opt(it) as? String ?: return null })
        }
        is String -> {
            val raw = value.trim()
            if (raw.isEmpty() || raw.length > 32768) return null
            if (raw.first() != '{' && raw.first() != '[') {
                val literal = if ("tools.exec_command" in raw) literalCommand(raw) else value
                return literal?.let(::CommandInput)
            }
            if (raw.count { it == '{' || it == '[' } > 64) return null
            val parsed = try {
                if (raw.first() == '{' && raw.last() == '}') JSONObject(raw)
                else if (raw.first() == '[' && raw.last() == ']') JSONArray(raw) else return null
            } catch (_: Exception) { return null }
            commandInput(parsed, depth + 1)
        }
        else -> null
    }
}

// Used solely by the details sheet. Keep the original quoting, shell wrapper and newlines.
internal fun ToolCall.originalCommand(): String? {
    if (name.length > MAX_SUMMARY_NAME_CHARS || isSummaryEnvelope(name) || toolKey !in commandKeys ||
        inputPartial || input == null || input.length > 32768) return null
    return commandInput(input)?.text?.takeIf { it.isNotBlank() && it != input }
}

private val assignment = Regex("[A-Za-z_][A-Za-z_0-9]*=.*", RegexOption.DOT_MATCHES_ALL)
private val shells = setOf("bash", "sh", "zsh", "dash", "ksh", "powershell", "pwsh", "cmd")
private val switches = setOf("-c", "-lc", "-cl", "-ic", "-lic", "-command", "/c")

internal fun executable(word: String) = word.substringAfterLast('/').substringAfterLast('\\')
    .lowercase().removeSuffix(".exe")

/** A bounded lexer, not a shell. An incomplete quote or dynamic substitution aborts the preview. */
internal fun CommandInput.segments(): List<List<String>>? {
    val parts = mutableListOf<List<String>>()
    fun split(source: CommandInput, depth: Int): Boolean {
        if (depth > 3) return false
        fun push(args: List<String>): Boolean {
            if (args.size > 128 || parts.size >= 32) return false
            val cmd = args.dropWhile { it == "env" || it == "command" || assignment.matches(it) }
            if (cmd.isEmpty()) return true
            if (executable(cmd.first()) in shells) {
                val switch = cmd.indexOfFirst { it.lowercase() in switches }
                if (switch < 1 || switch + 1 >= cmd.size) return false
                return split(CommandInput(text = cmd[switch + 1]), depth + 1)
            }
            parts.add(cmd.toList())
            return true
        }
        source.argv?.let { return push(it) }
        val s = source.text ?: return false
        val args = mutableListOf<String>()
        val word = StringBuilder()
        var quote: Char? = null
        var started = false
        fun finish() {
            if (started) args.add(word.toString())
            word.setLength(0)
            started = false
        }
        var i = 0
        while (i < s.length) {
            val c = s[i++]
            when {
                c == quote -> quote = null
                quote != '\'' && c == '\\' -> {
                    val next = s.getOrNull(i) ?: return false
                    if (next == '\n') i++
                    else if (next in "\\\"$`" || quote == null && (next in "';|&#" || next.isWhitespace())) {
                        word.append(next)
                        started = true
                        i++
                    } else {
                        word.append(c)
                        started = true
                    }
                }
                quote != '\'' && (c == '`' || c == '$' && s.getOrNull(i) == '(') -> return false
                quote != null -> word.append(c)
                c == '\'' || c == '"' -> { quote = c; started = true }
                c == '#' && !started -> i = s.indexOf('\n', i).takeIf { it >= 0 } ?: s.length
                c in ";&|\n" -> {
                    finish()
                    if (!push(args)) return false
                    args.clear()
                }
                c.isWhitespace() -> finish()
                else -> { word.append(c); started = true }
            }
        }
        finish()
        return quote == null && push(args)
    }
    return if (split(this, 0)) parts else null
}
