package dev.armyja.cindylite.tasks

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

private val lineSuffix = Regex("""(?:#[Ll][1-9]\d{0,6}(?:[Cc:][1-9]\d{0,6})?(?:-[Ll]?[1-9]\d{0,6}(?:[Cc:][1-9]\d{0,6})?)?|:[1-9]\d{0,6}(?::[1-9]\d{0,6})?)$""")
private val drivePrefix = Regex("""^[a-zA-Z]:[\\/]""")
private val encoded = Regex("""%[0-9a-fA-F]{2}""")
private val domain = setOf("com", "net", "org", "edu", "gov", "cn", "io", "co", "ai", "dev", "app", "me", "xyz")

/** A remote name, never a phone File or intent. Decode once and discard all URI authority. */
internal fun chatPath(raw: String, workdir: String?): String? {
    if (raw.length !in 1..8192 || raw.isBlank() || raw.trim() != raw) return null
    val value = lineSuffix.replace(raw, "")
    val path = when {
        value.startsWith("xdt-file://open?path=") && '&' !in value && '#' !in value ->
            deliveredFilePath(value)?.let(::computerPath)
        value.startsWith("xdt-file:///") -> computerPath(value.removePrefix("xdt-"))
        value.startsWith("file://", true) || value.startsWith('/') || value.startsWith('~') ||
            drivePrefix.containsMatchIn(value) -> computerLinkPath(value, workdir)
        else -> relativePath(value, workdir)
    } ?: return null
    if (encoded.containsMatchIn(path) || path.any { it in "<>|*?\"" } ||
        ':' in path.drop(if (drivePrefix.containsMatchIn(path)) 2 else 0)) return null
    if (path == "~" || path == "/" || path.length == 3 && path.endsWith(":\\")) return path
    val checked = if (path.startsWith("~/")) path.drop(1) else path
    return path.takeIf { checked.allowedPath() }
}

private fun relativePath(value: String, workdir: String?): String? {
    if (workdir == null || value.isEmpty() || value.startsWith('\\') || ':' in value || '@' in value) return null
    val decoded = decodePath(value)?.replace('\\', '/') ?: return null
    if (decoded.isEmpty() || decoded.startsWith('/') || decoded.startsWith('~') || "//" in decoded ||
        decoded.any { it in ":|;&$=" }) return null
    val parts = decoded.removeSuffix("/").split('/')
    if (parts.any { it.trim() != it } || parts.first().startsWith('-') ||
        (parts.size > 1 && parts.first().any(Char::isWhitespace))) return null
    if ('%' in value && parts.count { it == ".." } > value.split('/', '\\').count { it == ".." }) return null
    val explicit = decoded.startsWith("./") || decoded.startsWith("../") || decoded.endsWith('/')
    if (!explicit) {
        val name = decoded.substringAfterLast('/')
        val ext = name.substringAfterLast('.', "")
        if (name.length <= ext.length + 1 || ext.length !in 1..10 ||
            ext.any { it !in 'a'..'z' && it !in 'A'..'Z' && it !in '0'..'9' } ||
            ext.all { it.isDigit() } || ext.lowercase() in domain ||
            decoded.substringBefore('/').startsWith("www.", true)) return null
    }
    val normalized = computerPath(workdir)?.replace('\\', '/') ?: return null
    val root = when {
        normalized.startsWith('/') -> "/"
        normalized.startsWith('~') -> "~/"
        else -> normalized.take(3)
    }
    val names = normalized.drop(root.length).split('/').filter { it.isNotEmpty() }.toMutableList()
    for (segment in parts) {
        when (segment) {
            "." -> Unit
            ".." -> if (names.isEmpty()) return null else names.removeAt(names.lastIndex)
            else -> names.add(segment)
        }
    }
    return computerPath(root + names.joinToString("/"))
}

internal class PathSpan(val start: Int, val end: Int, val path: String) {
    override fun toString() = "PathSpan($start..$end)"
}

private const val delimiters = "，。！？；：、…“”‘’《》【】（）「」『』,;!()[]{}<>\"'\u0060"
private fun Char.separator() = isWhitespace() || this in delimiters
private fun String.hasPathShape() = '.' in this || '/' in this || '\\' in this || this == "~"

/** Per paragraph. Only consume unformatted runs and entire code literals, never search a URL for fragments. */
internal class PathSpans(private val workdir: String?) {
    val spans = ArrayList<PathSpan>()
    private var remaining = 48

    fun add(start: Int, end: Int, value: String): Boolean {
        if (start >= end || spans.size >= 16 || remaining <= 0 || !value.hasPathShape()) return false
        remaining--
        val path = chatPath(value, workdir) ?: return false
        spans.add(PathSpan(start, end, path))
        return true
    }

    fun prose(text: String, from: Int, until: Int, offset: Int) {
        var i = from
        while (i < until && remaining > 0 && spans.size < 16) {
            val ch = text[i]
            if (ch.separator()) {
                val closer = when (ch) {
                    '<' -> '>'
                    '"', '\'' -> ch
                    '“' -> '”'
                    '‘' -> '’'
                    else -> null
                }
                i++
                if (closer != null && i < until && (text[i] in "/~." || text.getOrNull(i + 1) == ':')) {
                    val end = text.indexOf(closer, i)
                    if (end in i + 1 until until) {
                        add(offset + i - from, offset + end - from, text.substring(i, end))
                        i = end + 1
                    }
                }
                continue
            }
            val start = i
            var shaped = false
            while (i < until && !text[i].separator()) {
                if (text[i] in "./\\") shaped = true
                i++
            }
            if (!shaped || i - start > 8192) continue
            var end = i
            while (end > start && text[end - 1] in ".:") end--
            if (end == start || text[start] in "\\@$" || start > 0 && text[start - 1] == '\u0060') continue
            val token = text.substring(start, end)
            if (token == "/" || token == "./" || token == "../") continue
            // An unquoted absolute filename can contain spaces. Keep this lookahead short,
            // and never join two independent paths or a path with an unrelated sentence.
            if ((token.startsWith('/') || token.startsWith("~/") || token.startsWith("file://", true) ||
                    drivePrefix.containsMatchIn(token)) &&
                !token.endsWith('/') && '.' !in token.substringAfterLast('/').substringAfterLast('\\') &&
                i < until && text[i] == ' ') {
                var next = i
                while (next < minOf(until, i + 160) && text[next] == ' ') {
                    next++
                    if (next == until || text[next] in "/~. " || text.getOrNull(next + 1) == ':') break
                    while (next < until && next <= i + 160 && !text[next].separator()) next++
                    if (next > i + 160) break
                    val longer = text.substring(start, next).trimEnd('.')
                    if (longer.substringAfterLast('/').substringAfterLast('\\').contains('.')) {
                        if (add(offset + start - from, offset + start - from + longer.length, longer)) {
                            i = next
                            end = start
                        }
                        break
                    }
                }
            }
            if (end > start) add(offset + start - from, offset + end - from, token)
        }
    }
}

/** Owned by one UI visit and one RPC instance. Main-dispatcher calls, no process cache, timers or background jobs. */
internal class PathChecks(
    private val current: () -> Boolean,
    private val stat: suspend (String) -> Boolean,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }
) {
    private class Verdict(val exists: Boolean, val until: Long)
    private val cache = LinkedHashMap<String, Verdict>(128, .75f, true)
    private val permits = Semaphore(2)
    private class Gate(val lock: Mutex = Mutex(), var users: Int = 0)
    private val pending = mutableMapOf<String, Gate>()

    fun cached(path: String): Boolean? = cache[path]?.takeIf { now() < it.until && current() }?.exists

    suspend fun check(path: String, visible: () -> Boolean = { true }): Boolean {
        if (!current() || !visible()) return false
        cached(path)?.let { return it }
        val gate = pending.getOrPut(path) { Gate() }
        gate.users++
        try {
            return gate.lock.withLock {
                cached(path) ?: permits.withPermit { verify(path, visible) }
            }
        } finally {
            if (--gate.users == 0) pending.remove(path)
        }
    }

    private suspend fun verify(path: String, visible: () -> Boolean): Boolean {
        if (!current() || !visible()) return false
        val exists = try {
            withTimeoutOrNull(3_000) { stat(path) } == true
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            false
        }
        currentCoroutineContext().ensureActive()
        if (!current()) return false
        cache[path] = Verdict(exists, now() + if (exists) 60_000 else 10_000)
        if (cache.size > 128) cache.remove(cache.keys.first())
        return exists
    }
}
