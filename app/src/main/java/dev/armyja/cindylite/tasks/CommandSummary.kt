package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.uiLanguageTag
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections

// Keep neither the request nor argv in the cache. The UI also remembers the label across frames.
private typealias CacheId = Pair<String, ByteBuffer>
private val summaries = Collections.synchronizedMap(object : LinkedHashMap<CacheId, String>(128, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheId, String>) = size > 128
})

internal fun ToolCall.commandSummary(): String? =
    input?.let { commandSummaryFromRawInput(it, inputPartial) }

private fun cachedSummary(tag: Char, raw: String, compute: () -> String?): String? {
    val digest = MessageDigest.getInstance("SHA-256").apply {
        update(tag.code.toByte())
        update(raw.toByteArray())
    }.digest()
    val key = uiLanguageTag() to ByteBuffer.wrap(digest)
    val title = summaries[key] ?: compute().orEmpty().also { summaries[key] = it }
    return title.ifEmpty { null }
}

internal fun commandSummaryFromRawInput(raw: String, partial: Boolean = false): String? {
    if (partial || raw.length !in 1..4096) return null
    return cachedSummary('r', raw) { summarize(raw) }
}

internal fun commandSummaryFromCommand(command: String): String? {
    val trimmed = command.trim()
    if (trimmed.length !in 1..4096 || trimmed.first() in "{[" ||
        isTruncatedSummaryText(trimmed) || '\u0000' in trimmed
    ) return null
    return cachedSummary('c', command) { summarizeInput(CommandInput(text = command)) }
}

private val privateData = Regex(
    """password|passwd|passphrase|secret|credential|authorization|bearer\b|cookie|(?:access|auth|refresh|session)[_-]?token|""" +
        """(?:^|\W)(?:--?(?:user|token|header|auth)|-u\s+\S+:|token|id_rsa|id_ed25519|id_dsa|id_ecdsa)\b|(?:api|private)[_-]?key|""" +
        """(?:^|[\s/'"\\])\.(?:env|ssh|aws|gnupg|netrc)\b|\.(?:pem|key|p12|pfx|jks|keystore)\b|(?:^|\W)(?:sk-|gh[pousr]_|github_pat_|AKIA)|""" +
        """[\w.+-]{1,64}@[\w.-]+|[a-f\d]{20,}|[a-z\d_-]{32,}|(?:https?|ssh)://\S*[?@#]""",
    RegexOption.IGNORE_CASE
)
internal fun isSensitiveSummaryText(text: String): Boolean = privateData.containsMatchIn(text)
internal fun isTruncatedSummaryText(text: String): Boolean =
    text.trimEnd().let { it.endsWith('…') || it.endsWith("...") }
internal fun capSummary(label: String): String =
    if (label.codePointCount(0, label.length) <= 30) label
    else label.take(label.offsetByCodePoints(0, 29)) + "…"

private val skip = setOf("source", ".", "export", "cd", "set", "unset", "pushd", "popd", "mkdir", "true", "echo", "pwd")
private val reads = setOf("cat", "head", "tail", "less", "more", "sed", "bat", "get-content")
private val searches = setOf("rg", "grep", "egrep", "fgrep", "select-string")
internal fun isSkipCommand(head: String): Boolean = head in skip
internal fun isReadCommand(head: String): Boolean = head in reads
internal fun isSearchCommand(head: String): Boolean = head in searches
internal fun commandParts(command: String): List<List<String>>? = CommandInput(text = command).segments()
internal fun gitSubcommand(args: List<String>): String? {
    var i = 0
    while (i < args.size && args[i].startsWith('-')) i += if (args[i] in gitValue) 2 else 1
    return args.getOrNull(i)
}
private val gitCommands = setOf("status", "diff", "log", "show", "branch", "fetch", "pull", "push", "add", "commit",
    "checkout", "switch", "restore", "blame", "ls-files", "rev-parse", "grep", "merge", "rebase", "clone", "tag", "stash")
private val gitValue = setOf("-C", "-c", "--git-dir", "--work-tree", "--namespace")
private val buildTask = Regex("""(?::[\w-]+:)?(?:assemble|test|lint|check|build|install|compile|clean)[A-Za-z]*""")
private val simpleName = Regex("""[\p{L}\p{N}_][\p{L}\p{N}._+ -]{0,43}""")
internal fun commandLeaf(path: String): String? = leaf(path)
private fun leaf(path: String): String? {
    if (path.any { it in "?@#=$" || it.isISOControl() } || "://" in path) return null
    return path.trimEnd('/', '\\').substringAfterLast('/').substringAfterLast('\\').takeIf(simpleName::matches)
}

private fun action(head: String, args: List<String>): String? = when (head) {
    "git" -> gitSubcommand(args)?.takeIf { it in gitCommands }?.let { "git $it" } ?: "git"
    in reads -> args.lastOrNull()?.takeIf { it.any(Char::isLetter) && !it.startsWith('-') }
        ?.let(::leaf)?.let { tr(R.string.command_view, it) }
    "ls", "dir", "get-childitem" -> tr(R.string.tool_dir)
    "find", "fd" -> tr(R.string.tool_find)
    "gradlew", "gradle" -> args.firstOrNull(buildTask::matches)?.let { "gradle " + it.substringAfterLast(':') } ?: "gradle"
    "npm", "pnpm", "yarn", "cargo", "go", "adb", "gh" -> when (val op = args.firstOrNull()) {
        "build", "test", "run", "check", "install", "lint", "start", "pr", "issue", "repo",
        "devices", "shell", "logcat", "connect" -> "$head $op"
        else -> head
    }
    "curl", "wget" -> {
        val output = args.indexOfFirst { it == "-o" || it == "--output" }
        if (output >= 0) args.getOrNull(output + 1)?.let(::leaf)?.let { "$head $it" } ?: head else head
    }
    "python", "python3", "node", "ruby", "swift" -> args.firstOrNull()?.takeIf { '.' in it && !it.startsWith('-') }
        ?.let(::leaf)?.let { "$head $it" } ?: head
    else -> null
}

private val values = setOf("-g", "--glob", "--iglob", "-t", "--type", "-T", "--type-not", "-A", "-B", "-C",
    "--after-context", "--before-context", "--context", "-m", "--max-count", "--max-depth", "--max-columns",
    "--color", "--include", "--exclude", "--exclude-dir", "-r", "--replace", "--sort", "--sortr", "--encoding",
    "-j", "--threads", "--max-filesize", "--path-separator")
private val combined = Regex("""-[a-zA-Z]+[ABCmdjtTg]""")
private val combinedPattern = Regex("""-[a-zA-Z]+e""")
private val braceList = Regex("""([^{}]*)\{([^{}]*,[^{}]*)\}([^{}]*)""")
private val noise = Regex("""\\[bBdDsSwWAZz]|\[[^\[\]]*]|\{[\d,]+\}""")
private val word = Regex("""[\p{L}_][\p{L}\p{N}_]*""")
private val stop = setOf("true", "false", "while", "and", "or")

// User patterns are data, never regular expressions to run on the phone.
internal fun searchTags(pattern: String): List<String> = tags(pattern)
private fun tags(pattern: String): List<String> {
    val words = word.findAll(noise.replace(pattern, " ")).map { it.value }
        .filter { it.length in 2..31 && it.lowercase() !in stop }
        .distinctBy { it.lowercase() }.take(3).toList()
    val hasStatus = words.any { it.equals("Running", true) || it.equals("IN_PROGRESS", true) }
    return words.mapNotNull {
        when (it.lowercase()) {
            "rememberinfinitetransition", "infiniterepeatable" -> tr(R.string.command_animation)
            "withframenanos", "awaitframe" -> tr(R.string.command_frame)
            "in_progress", "running" -> tr(R.string.command_status)
            "session" -> if (hasStatus) null else it
            "visibletimer", "visibletimers", "localvisible" -> tr(R.string.command_timer)
            "localmotion" -> tr(R.string.command_motion)
            else -> it
        }
    }.distinct()
}

private class Search(val directory: String?, val location: String, val count: Int, val labels: List<String>) {
    fun combine(other: Search): Search {
        val dir = directory.orEmpty()
        val total = count + other.count
        val base = leaf(dir)?.plus("/") ?: "."
        val spots = tr(R.string.command_locations, total)
        return Search(dir, "$base ($spots)", total, (labels + other.labels).distinctBy { it.lowercase() }.take(4))
    }

    fun display(): String {
        val terms = labels.take(3).joinToString("|") + if (labels.size > 3) "|…" else ""
        return tr(R.string.command_search, location) + if (terms.isEmpty()) "" else " · $terms"
    }
}

private fun search(head: String, args: List<String>): Search? {
    val patterns = mutableListOf<String>()
    val paths = mutableListOf<String>()
    var flags = true
    var i = 0
    while (i < args.size) {
        val x = args[i++]
        when {
            flags && x == "--" -> flags = false
            flags && (x == "-e" || x == "--regexp" || x == "-Pattern" || combinedPattern.matches(x)) ->
                patterns.add(args.getOrNull(i++) ?: return null)
            flags && x.startsWith("--regexp=") -> patterns.add(x.substringAfter('='))
            flags && x.startsWith("-e") && x.length > 2 -> patterns.add(x.drop(2))
            flags && (x == "-f" || x == "--file" || x == "--files") -> return null
            flags && head != "rg" && x == "-r" -> continue
            flags && (x in values || combined.matches(x)) -> i++
            flags && x.startsWith('-') -> continue
            patterns.isEmpty() -> patterns.add(x)
            else -> {
                val match = braceList.matchEntire(x)
                if (match == null) paths.add(x.replace('\\', '/'))
                else {
                    val (before, list, after) = match.destructured
                    val entries = list.split(',', limit = 33)
                    if (entries.size > 32) return null
                    for (entry in entries) paths.add(before + entry + after)
                }
            }
        }
    }
    if (patterns.isEmpty() || patterns.any { "://" in it || '@' in it || '=' in it && !it.contains("(?=") }) return null
    val targets = paths.ifEmpty { listOf(".") }
    fun directory(path: String) = path == "." || path.endsWith('/') || !path.substringAfterLast('/').contains('.')
    val parents = targets.map { if (directory(it)) it.trimEnd('/') else it.substringBeforeLast('/', ".") }
    val where = if (targets.size > 2) tr(R.string.command_locations, targets.size)
        else targets.map { if (it == ".") "." else (leaf(it) ?: return null) + if (directory(it)) "/" else "" }
            .joinToString(",")
    return Search(parents.distinct().singleOrNull(), where, targets.size, tags(patterns.joinToString("|")))
}

private fun summarize(raw: String): String? {
    val request = commandInput(raw) ?: return null
    return summarizeInput(request)
}

private fun summarizeInput(request: CommandInput): String? {
    if (request.text?.let(privateData::containsMatchIn) == true || request.argv?.any(privateData::containsMatchIn) == true) return null
    val parts = request.segments() ?: return null
    val labels = mutableListOf<String>()
    var previous: Search? = null
    fun flush() {
        previous?.let { labels.add(it.display()) }
        previous = null
    }
    for (part in parts) {
        if (part.any(privateData::containsMatchIn)) return null
        val head = executable(part.first())
        if (head in skip) {
            if (head == "cd" || head == "pushd" || head == "popd") flush()
            continue
        }
        val args = part.drop(1)
        if (head in searches) {
            val next = search(head, args) ?: return null
            val last = previous
            if (last != null && last.directory != null && last.directory == next.directory) previous = last.combine(next)
            else { flush(); previous = next }
        } else {
            flush()
            action(head, args)?.let(labels::add)
        }
    }
    flush()
    val label = labels.joinToString(" · ").ifEmpty { return null }
    return capSummary(label)
}
