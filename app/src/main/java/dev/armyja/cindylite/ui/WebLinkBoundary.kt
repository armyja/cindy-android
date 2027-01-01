package dev.armyja.cindylite.ui

internal const val MAX_WEB_URL = 8192

private fun String.webPrefixAt(at: Int) = when (getOrNull(at)) {
    'h', 'H' -> startsWith("http://", at, true) || startsWith("https://", at, true)
    'w', 'W' -> startsWith("www.", at, true)
    else -> false
}

private fun Char.endsBareUrl() = isWhitespace() || this in "<>\"`，。！？；：、…“”‘’《》【】（）「」『』"

/**
 * A hard cut inside a URL would leave a clickable prefix pointing to a different address.
 * Look back only within the current fragment. Scan forward at most one URL, including
 * one extra character so webLink rejects oversized destinations instead of opening a prefix.
 */
internal fun webLinkBoundary(text: String, start: Int, end: Int): Int {
    if (start < 0 || end <= start || end >= text.length || text[end] == '\n' || text[end] == '\r') return end
    val floor = maxOf(start, end - MAX_WEB_URL)
    var marker = -1
    var bare = -1
    var inWord = true
    for (i in end - 1 downTo floor) {
        val c = text[i]
        if (c == '\n' || c == '\r') break
        if (marker < 0 && (c == '[' || c == ']')) marker = i
        if (inWord && c.endsBareUrl()) inWord = false
        if (inWord && bare < 0 && text.webPrefixAt(i)) bare = i
        if (!inWord && marker >= 0) break
    }

    // The cut may land inside the label, between ] and (, or inside the destination.
    if (marker >= 0) {
        var close = marker
        if (text[marker] == '[') {
            close = end
            val stop = end + minOf(text.length - end, 512)
            while (close < stop && text[close] !in "]\r\n[") close++
        }
        if (text.startsWith("](", close)) {
            val angle = text.getOrNull(close + 2) == '<'
            val target = close + if (angle) 3 else 2
            if (text.webPrefixAt(target)) {
                val limit = target + minOf(text.length - target, MAX_WEB_URL + 1)
                var depth = 0
                var i = target
                while (i < limit && !text[i].isWhitespace()) {
                    val c = text[i]
                    if (angle && c == '>' && text.getOrNull(i + 1) == ')') {
                        if (i + 2 > end) return i + 2
                        break
                    }
                    if (!angle && c == ')' && depth == 0) {
                        if (i + 1 > end) return i + 1
                        break
                    }
                    if (c == '(') depth++ else if (c == ')') depth--
                    i++
                }
                if (i == limit && i > end) return i
            }
        }
    }
    if (bare < 0) return end
    val limit = bare + minOf(text.length - bare, MAX_WEB_URL + 1)
    var next = end
    while (next < limit && !text[next].endsBareUrl()) next++
    return next
}
