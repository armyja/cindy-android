package dev.armyja.cindylite.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.TaskReference
import dev.armyja.cindylite.tasks.parseTaskReference
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal val LocalTaskJump = staticCompositionLocalOf<(TaskReference) -> Unit> { {} }

internal sealed interface Block {
    data class Prose(val value: String, val offset: Int = 0) : Block
    data class Code(val value: String, val lang: String, val offset: Int = 0) : Block
    data class Grid(val columns: List<String>, val rows: List<List<String>>, val align: List<TextAlign>,
                    val offset: Int = 0) : Block
}

private val rule = Regex(":?-+:?")
private val bullet = Regex("""^(\s*)[-*+]\s+(.*)$""")
private const val taskPrefix = """(?:cindy|xdt-maker)://session/"""
private val inline = Regex(
    """\*\*([^*\n]+)\*\*|`([^`\n]+)`|\[([^\]\n]+)]\(((?:https?://|$taskPrefix)[^\s)]+)\)""" +
        """|~~([^~\n]+)~~|(?<!\*)\*([^*\n]+)\*(?!\*)|__([^_\n]+)__""" +
        """|(?<![A-Za-z0-9._~:/?=&@#%+\\-])($taskPrefix[A-Za-z0-9._~:/?=&@#%+!;,-]+)"""
)

private fun String.hasTaskUrl() = "cindy://session/" in this || "xdt-maker://session/" in this

@Composable
internal fun userBody(value: String, startsInCode: Boolean = false): AnnotatedString {
    if (value.hasTaskUrl()) {
        val body = styledText(value, false, startsInCode)
        if (body.getLinkAnnotations(0, body.length).any { it.item is LinkAnnotation.Clickable }) return body
    }
    return remember(value) { AnnotatedString(value) }
}

private fun cells(line: String): List<String> {
    val value = line.trim().removePrefix("|")
    val items = mutableListOf<String>()
    val cell = StringBuilder()
    var literal = false
    var pos = 0
    while (pos < value.length) {
        val ch = value[pos++]
        when {
            ch == '\\' && value.getOrNull(pos) == '|' -> { cell.append('|'); pos++ }
            ch == '`' -> { literal = !literal; cell.append(ch) }
            ch == '|' && !literal -> { items.add(cell.toString().trim()); cell.clear() }
            else -> cell.append(ch)
        }
    }
    if (cell.isNotEmpty() || !value.endsWith('|')) items.add(cell.toString().trim())
    return items
}

/** Keep a contiguous set of Markdown table rows in a single display block, including
 * a header or unfinished row arriving at a streaming segment boundary. */
internal fun tableBoundary(text: String, start: Int, end: Int): Int {
    if (end >= text.length) return text.length
    var rowStart = text.lastIndexOf('\n', end - 1).plus(1).coerceAtLeast(start)
    val rowEnd = text.indexOf('\n', end).let { if (it < 0) text.length else it }
    if (!text.substring(rowStart, rowEnd).contains('|')) return end
    while (rowStart > start) {
        val previous = text.lastIndexOf('\n', rowStart - 2).plus(1).coerceAtLeast(start)
        if (!text.substring(previous, rowStart - 1).contains('|')) break
        rowStart = previous
    }
    if (rowStart > start) return rowStart - 1
    var next = rowEnd
    while (next < text.length) {
        val after = text.indexOf('\n', next + 1).let { if (it < 0) text.length else it }
        if ('|' !in text.substring(next + 1, after)) break
        next = after
    }
    return next
}

internal fun markdownBlocks(text: String, startsInCode: Boolean): List<Block> = buildList {
    val lines = text.lines()
    var index = 0
    var cursor = 0
    var blockStart = 0
    fun takeLine(): String {
        val line = lines[index++]
        cursor += line.length
        if (text.getOrNull(cursor) == '\r') cursor++
        if (text.getOrNull(cursor) == '\n') cursor++
        return line
    }
    var fenced = startsInCode
    var lang = ""
    val buffer = ArrayList<String>()
    fun flush() {
        if (buffer.isEmpty()) return
        val body = buffer.joinToString("\n")
        if (fenced) add(Block.Code(body, lang, blockStart))
        else if (body.isNotBlank()) add(Block.Prose(body.trim('\n'), blockStart))
        buffer.clear()
    }
    while (index < lines.size) {
        val lineStart = cursor
        val line = takeLine()
        if (line.trimStart().startsWith("```")) {
            flush()
            fenced = !fenced
            lang = if (fenced) line.trimStart().drop(3).trim().take(35) else ""
            continue
        }
        if (!fenced && '|' in line && index < lines.size && '|' in lines[index] && '-' in lines[index]) {
            val split = cells(lines[index])
            val names = cells(line)
            if (split.size == names.size && names.isNotEmpty() && split.all(rule::matches)) {
                flush()
                takeLine()
                val alignment = split.map {
                    when {
                        it.startsWith(':') && it.endsWith(':') -> TextAlign.Center
                        it.endsWith(':') -> TextAlign.End
                        else -> TextAlign.Start
                    }
                }
                val rows = mutableListOf<List<String>>()
                while (index < lines.size && '|' in lines[index] && !lines[index].trimStart().startsWith("```")) {
                    val fields = cells(takeLine())
                    rows.add(fields.take(names.size))
                }
                add(Block.Grid(names, rows, alignment, lineStart))
                continue
            }
        }
        if (buffer.isEmpty()) {
            if (!fenced && line.isEmpty()) continue
            blockStart = lineStart
        }
        buffer.add(line)
    }
    flush()
}

@Composable
private fun styledText(value: String, insideCell: Boolean, startsInCode: Boolean = false): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val uri = LocalUriHandler.current
    val ctx = LocalContext.current
    val jump = rememberUpdatedState(LocalTaskJump.current)
    return remember(value, insideCell, colors, uri, ctx, startsInCode, LocalConfiguration.current.locales) {
        buildAnnotatedString {
            val link = TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline))
            val code = SpanStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp, background = colors.surfaceContainerHigh)
            fun spans(line: String, nested: Boolean = false) {
                var cursor = 0
                for (match in inline.findAll(line)) {
                    append(line, cursor, match.range.first)
                    val groups = match.groups
                    val literal = groups[2]?.value
                    val bare = groups[8]?.value
                    val destination = groups[4]?.value
                    when {
                        literal != null -> withStyle(code) { append(literal) }
                        bare != null || (destination != null && !destination.startsWith("http")) -> {
                            val url = bare?.trimEnd('.', ',', ';', ':', '!', '?') ?: destination.orEmpty()
                            val ref = parseTaskReference(url)
                            if (ref == null) append(match.value)
                            else {
                                val title = groups[3]?.value?.trim()?.takeIf { it.isNotBlank() && it != url }
                                val target = ref.copy(label = title)
                                withLink(LinkAnnotation.Clickable(url, link) { jump.value(target) }) {
                                    append(if (ref.messageId == null) "↳ " else "❝ ")
                                    append(title ?: if (ref.messageId != null) tr(R.string.chat_message) else tr(R.string.chat_link_task, ref.sessionId.take(8)))
                                }
                                if (bare != null) append(bare, url.length, bare.length)
                            }
                        }
                        destination != null -> {
                            val url = destination.toHttpUrlOrNull()
                            if (url == null || url.username.isNotEmpty() || url.password.isNotEmpty()) append(match.value)
                            else withLink(LinkAnnotation.Url(url.toString(), link) {
                                try { uri.openUri(url.toString()) }
                                catch (_: IllegalArgumentException) {
                                    Toast.makeText(ctx, tr(R.string.chat_link_error), Toast.LENGTH_SHORT).show()
                                }
                            }) { append(groups[3]!!.value) }
                        }
                        else -> {
                            val content = (groups[1] ?: groups[5] ?: groups[6] ?: groups[7])!!.value
                            val style = when {
                                groups[5] != null -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                                groups[6] != null -> SpanStyle(fontStyle = FontStyle.Italic)
                                else -> SpanStyle(fontWeight = FontWeight.Bold)
                            }
                            withStyle(style) {
                                if (!nested && content.hasTaskUrl()) spans(content, true) else append(content)
                            }
                        }
                    }
                    cursor = match.range.last + 1
                }
                append(line, cursor, line.length)
            }
            var fenced = startsInCode
            value.lineSequence().forEachIndexed { n, raw ->
                if (n > 0) append('\n')
                val delimiter = raw.trimStart().startsWith("```")
                if (delimiter || fenced) {
                    if (delimiter) fenced = !fenced
                    append(raw)
                    return@forEachIndexed
                }
                var line = raw
                val hashes = line.takeWhile { it == '#' }.length
                val heading = !insideCell && hashes in 1..6 && line.getOrNull(hashes) == ' '
                val quote = !insideCell && line.startsWith("> ")
                if (heading) {
                    pushStyle(SpanStyle(fontSize = when (hashes) { 1 -> 20.sp; 2 -> 18.sp; else -> 16.sp },
                        fontWeight = FontWeight.Bold))
                    line = line.drop(hashes + 1)
                } else if (quote) {
                    pushStyle(SpanStyle(color = colors.onSurfaceVariant))
                    line = "▎" + line.drop(2)
                } else if (!insideCell) {
                    bullet.matchEntire(line)?.let { match ->
                        val item = match.groupValues[2]
                        val prefix = match.groupValues[1]
                        line = prefix + when {
                            item.startsWith("[ ] ") -> "☐ " + item.drop(4)
                            item.startsWith("[x] ", true) -> "☑ " + item.drop(4)
                            else -> "• " + item
                        }
                    }
                }
                spans(line)
                if (heading || quote) pop()
            }
        }
    }
}

@Composable
internal fun CellMarkdown(value: String, align: TextAlign, header: Boolean) {
    Text(styledText(value, true), Modifier.fillMaxWidth(), textAlign = align,
        fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
        fontSize = 13.sp, lineHeight = 18.sp, color = MaterialTheme.colorScheme.onSurface,
        maxLines = if (LocalTablePreview.current) 4 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun MarkdownBody(source: String, startsInCode: Boolean, error: Boolean, select: (Int) -> Unit) {
    val blocks = remember(source, startsInCode) { markdownBlocks(source, startsInCode) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for (block in blocks) when (block) {
            is Block.Prose -> {
                val hit = remember { MessageHit() }
                Text(styledText(block.value, false), onTextLayout = hit,
                    modifier = Modifier.messagePress { select(block.offset + hit.offset(it, block.value)) },
                    color = if (error) colors.error else colors.onSurface,
                    fontSize = 15.sp, lineHeight = 22.sp, letterSpacing = 0.sp)
            }
            is Block.Grid -> Box(Modifier.messagePress { select(block.offset) }) {
                MarkdownTable(block.columns, block.rows, block.align)
            }
            is Block.Code -> Column(Modifier.fillMaxWidth()
                .background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp)).padding(10.dp)) {
                val hit = remember { MessageHit() }
                if (block.lang.isNotBlank()) Text(block.lang, color = colors.primary, style = MaterialTheme.typography.labelSmall)
                Text(block.value, Modifier.horizontalScroll(rememberScrollState())
                    .messagePress { select(block.offset + hit.offset(it, block.value)) },
                    onTextLayout = hit, fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurface)
            }
        }
    }
}
