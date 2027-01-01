package dev.armyja.cindylite.ui

import java.text.BreakIterator
import java.util.Locale

/** All indexes are UTF-16 offsets into the already styled, bounded, last prose block.
 * No raw Markdown, message history, network buffers or timers live here. */
internal class StreamPacer {
    private data class Step(val end: Int, val due: Long)

    private var source = ""
    private var lastArrival: Long? = null
    private var windowMs = 128L
    private val steps = ArrayDeque<Step>()
    private val graphemes by lazy { BreakIterator.getCharacterInstance(Locale.ROOT) }
    var shown = 0
        private set
    val pending get() = steps.isNotEmpty()
    fun matches(text: String) = text == source
    fun extends(text: String) = text.startsWith(source)

    fun finish(text: String) {
        steps.clear()
        shown = text.length
        source = text
        lastArrival = null
        windowMs = 128L
    }

    /** Re-space the pending tail when a packet arrives. Each previously queued unit keeps
     * its earlier deadline if faster packets would otherwise postpone it indefinitely. */
    fun offer(text: String, nowMs: Long, atomic: List<IntRange> = emptyList()) {
        if (matches(text)) return
        if (!extends(text) || text.length - shown > 1024) {
            finish(text)
            return
        }
        val gap = lastArrival?.let { (nowMs - it).coerceAtLeast(0L) }
        val immediate = source.isEmpty() || (!pending && gap != null && gap > 200)
        if (gap != null) windowMs = (windowMs * 2 + gap.coerceIn(70L, 240L)) / 3
        windowMs = windowMs.coerceIn(100L, MAX_DELAY_MS)
        lastArrival = nowMs
        source = text
        if (shown >= text.length) return
        val ends = boundaries(text, shown, atomic)
        val first = if (immediate && ends.isNotEmpty()) 1 else 0
        if (first == 1) shown = ends[0]
        val previous = steps.toList()
        steps.clear()
        for (i in first until ends.size) {
            val due = nowMs + windowMs * (i - first + 1) / (ends.size - first)
            steps.addLast(Step(ends[i], minOf(due, previous.getOrNull(i)?.due ?: due)))
        }
    }

    fun advance(nowMs: Long): Int {
        while (steps.isNotEmpty() && steps.first().due <= nowMs) shown = steps.removeFirst().end
        return shown
    }

    private fun boundaries(text: String, start: Int, atomic: List<IntRange>): List<Int> = buildList {
        val limit = if (text.last().isHighSurrogate()) text.lastIndex else text.length
        graphemes.setText(text)
        var i = start
        while (i < limit) {
            val word = text[i].wordLetter()
            var end = clusterEnd(text, i, limit)
            if (word) {
                while (end < limit && (text[end].wordLetter() || text[end] in "'’" &&
                        end + 1 < limit && text[end + 1].wordLetter())) {
                    end = clusterEnd(text, end, limit)
                }
            }
            // Include a complete inline code run or link in the same reveal.
            for (range in atomic) if (end - 1 in range) end = minOf(limit, range.last + 1)
            while (end < limit && text[end].isWhitespace()) end++
            add(end)
            i = end
        }
    }

    private fun Char.wordLetter() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9' || this == '_'

    private fun clusterEnd(text: String, start: Int, limit: Int): Int {
        // Android uses ICU. Older JDKs may return separate boundaries inside emoji sequences.
        var end = graphemes.following(start).coerceIn(start + 1, limit)
        while (end < limit) {
            val cp = text.codePointAt(end)
            if (cp != 0x200D && text[end - 1] != '\u200D' && cp !in 0x1F3FB..0x1F3FF &&
                cp != 0xFE0F && !(cp in 0x1F1E6..0x1F1FF && end == start + 2 &&
                    text.codePointAt(start) in 0x1F1E6..0x1F1FF)) break
            end = graphemes.following(end).coerceIn(end + 1, limit)
        }
        return end
    }

    companion object {
        const val MAX_DELAY_MS = 170L
        const val FADE_MS = 140L
        fun opacity(ageMs: Long): Float {
            val left = 1f - ageMs.coerceIn(0, FADE_MS).toFloat() / FADE_MS
            return 1f - .62f * left * left
        }
    }
}
