package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr

private val whitespace = Regex("[\\s\\p{Z}]+")
private val linePrefix = Regex("""^(?:#{1,6}|[-+*]|\d{1,9}[.)])\s+""")
private val checkBox = Regex("""^\[[xX ]\] +""")
private val tableRule = Regex("""^:?-{2,}:?$""")
private val htmlTag = Regex("""</?(?:p|div|span|br|code|pre|h[1-6]|em|strong|del|i|u|b|s|a|img|blockquote|ul|ol|li|hr|table|thead|tbody|th|tr|td|details|summary|kbd|sup|sub)(?:\s[^<>]*)?/?>""", RegexOption.IGNORE_CASE)
private val entity = Regex("""&(#(?:[xX][\da-fA-F]{1,6}|\d{1,7})|lt|gt|amp|quot|apos|nbsp|hellip|mdash|ndash);""")
private val decoded = mapOf("lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'",
    "nbsp" to " ", "hellip" to "…", "mdash" to "—", "ndash" to "–")

private fun decodeEntity(match: MatchResult): String {
    val body = match.groupValues[1]
    decoded[body]?.let { return it }
    val code = if (body.startsWith("#x", true)) body.drop(2).toIntOrNull(16) else body.drop(1).toIntOrNull()
    if (code == null || code !in 32..0x10ffff || code in 0xd800..0xdfff || code in 0x7f..0x9f) return " "
    return String(Character.toChars(code))
}

/** Preview payloads are sometimes already cut in the middle of a link or emphasis.
 * Read only the display text. Never include an unfinished link destination. */
private fun StringBuilder.inlinePreview(line: String, depth: Int = 0) {
    var i = 0
    while (i < line.length && length < 600) {
        val ch = line[i]
        val next = line.getOrNull(i + 1)
        when {
            ch == '\\' && next != null && next in "\\*_~[]()!|#`" -> {
                append(next)
                i += 2
            }
            ch == '`' -> {
                val start = i
                while (line.getOrNull(i) == ch) i++
                val end = line.indexOf(line.substring(start, i), i)
                append(line, i, if (end < 0) line.length else end)
                i = if (end < 0) line.length else end + i - start
            }
            depth < 3 && (ch == '[' || ch == '!' && next == '[') -> {
                val from = i + if (ch == '!') 2 else 1
                var j = from
                var brackets = 1
                while (j < line.length && brackets > 0) {
                    when (line[j++]) {
                        '\\' -> j++
                        '[' -> brackets++
                        ']' -> brackets--
                    }
                }
                if (brackets != 0 || line.getOrNull(j) != '(') {
                    append(ch)
                    i++
                    continue
                }
                inlinePreview(line.substring(from, j - 1), depth + 1)
                var level = 1
                i = j + 1
                while (i < line.length && level > 0) when (line[i++]) {
                    '\\' -> i++
                    '(' -> level++
                    ')' -> level--
                }
            }
            ch == '<' && htmlTag.matchesAt(line, i) -> {
                val tag = requireNotNull(htmlTag.matchAt(line, i))
                if (tag.value.trimStart('<', '/').lowercase().startsWithAnyBlock()) append(' ')
                i = tag.range.last + 1
            }
            ch == '&' -> {
                val hit = entity.matchAt(line, i)
                if (hit == null) { append(ch); i++ }
                else { append(decodeEntity(hit)); i = hit.range.last + 1 }
            }
            ch == '*' || ch == '_' || ch == '~' && next == '~' -> {
                val from = i
                while (line.getOrNull(i) == ch) i++
                val left = line.getOrNull(from - 1)
                val right = line.getOrNull(i)
                val opening = right != null && !right.isWhitespace()
                val closing = left != null && !left.isWhitespace()
                if ((!opening && !closing) ||
                    ch == '_' && left?.isLetterOrDigit() == true && right?.isLetterOrDigit() == true ||
                    i == from + 1 && ch == '*' && left?.isDigit() == true && right?.isDigit() == true ||
                    i == from + 1 && !closing && line.indexOf(ch, i) < 0 ||
                    i == from + 1 && !opening && line.lastIndexOf(ch, from - 1) < 0) append(line, from, i)
            }
            else -> append(line[i++])
        }
    }
}

private fun String.startsWithAnyBlock() = startsWith("br") || startsWith("p") || startsWith("div") ||
    startsWith("li") || startsWith("td") || startsWith("th") || startsWith("tr") || startsWith("h")

internal fun previewLine(text: String): String {
    var source = text.take(1200).trim().replace("\r\n", "\n")
    if (source.startsWith("[客户端说明]")) source = source.substringAfter("\n\n", "").trimStart()
    if (source.startsWith("```cindy-ui")) return tr(R.string.lite_interactive)
    source = source.substringBefore("```cindy-ui")
    // Reject inline payloads before stripping links, including a split/truncated destination.
    if (source.contains("data:", ignoreCase = true) && source.contains("base64", ignoreCase = true)) return ""
    if (source.isBlank()) return ""
    if (source.none { it in "\n\r#>*_`~[<|&\\" } && !linePrefix.containsMatchIn(source)) {
        return whitespace.replace(source, " ").take(300).dropLastWhile { it.isHighSurrogate() }
    }
    val result = StringBuilder()
    var fence: String? = null
    var table = false
    for (raw in source.lineSequence()) {
        if (result.length >= 600) break
        var line = raw.trim()
        if (line.isEmpty()) { table = false; continue }
        val current = fence
        if (current != null) {
            if (line.startsWith(current)) fence = null else result.append(' ').append(line)
            continue
        }
        while (line.startsWith('>')) line = line.drop(1).trimStart()
        if (line.startsWith("```") || line.startsWith("~~~")) {
            fence = line.take(3)
            continue
        }
        val cells = if ('|' in line) line.trim('|').split('|') else emptyList()
        if (cells.isNotEmpty() && cells.all { tableRule.matches(it.trim()) }) {
            table = true
            continue
        }
        if (line.length >= 3 && line.first() in "-=*_" && line.all { it == line.first() }) continue
        if (cells.isNotEmpty() && (table || line.startsWith('|') || line.endsWith('|') ||
                source.contains("\n---|") || source.contains("\n--- |"))) line = cells.joinToString(" ")
        line = checkBox.replaceFirst(linePrefix.replaceFirst(line, ""), "")
        result.append(' ')
        result.inlinePreview(line)
    }
    return whitespace.replace(result, " ").trim().take(300).dropLastWhile { it.isHighSurrogate() }
}
