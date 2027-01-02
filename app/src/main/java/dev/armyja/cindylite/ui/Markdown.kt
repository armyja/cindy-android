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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.*
import androidx.compose.ui.text.style.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.armyja.cindylite.R
import dev.armyja.cindylite.tr
import dev.armyja.cindylite.tasks.TaskReference
import dev.armyja.cindylite.tasks.PathSpans
import dev.armyja.cindylite.tasks.chatPath
import dev.armyja.cindylite.tasks.parseTaskReference
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal val LocalTaskJump = staticCompositionLocalOf<(TaskReference) -> Unit> { {} }

internal val LocalOpenFolder = staticCompositionLocalOf<((String) -> Unit)?> { null }

internal sealed interface Block {
    data class Prose(val value: String, val offset: Int = 0) : Block
    data class Code(val value: String, val lang: String, val offset: Int = 0) : Block
    data class Grid(val columns: List<String>, val rows: List<List<String>>, val align: List<TextAlign>,
                    val offset: Int = 0) : Block
}

private val rule = Regex(":?-+:?")
private val bullet = Regex("""^(\s*)[-*+]\s+(.*)$""")
private const val taskPrefix = """(?:cindy|xdt-maker)://session/"""
private const val webPrefix = """(?i:https?://|www\.)"""
// Consume the entire link before validating its destination. Keep rejected labels and
// targets out of the bare-path scanner. The buddy token has its own label escaping.
private const val linkTitle = """(?:"(?:[^"\\\r\n]++|\\.)*+"|'(?:[^'\\\r\n]++|\\.)*+'|\([^()\r\n]*+\))"""
private const val plainTarget = """(?:[^()<> \t\r\n]++|\([^()\r\n]*+\)|[ \t]++(?!["']))++"""
private const val markdownLink =
    """\[([^\[\]\r\n]++)]\([ \t]*+((?!cindy://bot/)(?:<[^<>\r\n]++>|$plainTarget)(?:[ \t]++$linkTitle)?+)[ \t]*+\)"""
private val trailingTitle = Regex("""(?<=\S)[ \t]++$linkTitle$""")
// An unfinished destination at the stream tail may display its label, never a clickable prefix.
private val pendingPath = Regex(
    """\[([^\[\]\r\n]++)]\([ \t]*+<?(?:(?i:file://)|xdt-file://|(?:~|\.{0,2}|[A-Za-z]:)[\\/])[^\[\])\r\n]*+$"""
)
// Consume code as a unit before looking for a closing emphasis marker. Operators
// and underscores inside a literal are data. Possessive runs avoid backtracking
// through a partially streamed line when the closing delimiter is still missing.
private const val codeToken = """(?<!`)(?:``(?!`)(?:[^`\n]++|`(?!`))++``|`[^`\n]++`)(?!`)"""
private const val starBody = """(?:$codeToken|[^*`\n]++|`)++"""
private const val strikeBody = """(?:$codeToken|[^~`\n]++|`)++"""
private const val underscoreBody = """(?:$codeToken|[^_`\n]++|`)++"""
private const val basicPattern =
    """\*\*($starBody)\*\*|($codeToken)|$markdownLink""" +
        """|~~($strikeBody)~~|(?<!\*)\*($starBody)\*(?!\*)|__($underscoreBody)__""" +
        """|(?<![A-Za-z0-9._~:/?=&@#%+\\-])($taskPrefix[A-Za-z0-9._~:/?=&@#%+!;,-]+)"""
private val basicTokens = Regex(basicPattern)
// Some desktop history pages include just the Markdown; these labels never create a recipient or a URL action.
private const val buddyToken = """\[((?:\\[\[\]\\]|[^\]\\\r\n]){1,128}+)]\(cindy://bot/[A-Za-z0-9_-]{1,128}\)"""
private val buddyEscape = Regex("""\\([\[\]\\])""")
internal val inlineTokens = Regex(basicPattern +
    """|(?<![A-Za-z0-9._~:/?=&@#%+\\-])($webPrefix[^\s<>"`，。！？；：、…“”‘’《》【】（）「」『』]+)|$buddyToken""")

private fun String.mayHaveWebLink() = "://" in this || ('.' in this && contains("www.", ignoreCase = true))

internal data class WebLink(val label: String, val url: String, val suffix: String)

// Peel off only unmatched closers. Parentheses in wiki links and IPv6 brackets belong to the URL.
private fun String.webEnd(): Int {
    var parens = 0
    var brackets = 0
    var braces = 0
    var end = 0
    while (end < length) {
        when (this[end]) {
            '(' -> parens++
            ')' -> if (parens > 0) parens-- else break
            '[' -> brackets++
            ']' -> if (brackets > 0) brackets-- else break
            '{' -> braces++
            '}' -> if (braces > 0) braces-- else break
        }
        end++
    }
    while (end > 0 && this[end - 1] in ".,;:!?'") end--
    return end
}

/** Validation only. Parsing a message must never resolve a host or fetch a preview. */
internal fun MatchResult.webLink(): WebLink? {
    if (groups.size <= 9) return null
    val bare = groups[9]?.value
    val raw = bare ?: groups[4]?.value?.removeSurrounding("<", ">") ?: return null
    if (raw.length > MAX_WEB_URL) return null
    val label = if (bare != null) raw.take(raw.webEnd()) else groups[3]!!.value
    val target = if (bare != null) label else raw
    val address = when {
        target.startsWith("www.", true) && target.length > 4 -> "https://$target"
        target.startsWith("https://", true) || target.startsWith("http://", true) -> target
        else -> return null
    }
    if (address.any { it.isISOControl() || it.isWhitespace() || it == '\\' ||
            it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069' }) return null
    val authority = (if (raw.startsWith("www.", true)) raw else raw.substringAfter("://"))
        .substringBefore('/').substringBefore('?').substringBefore('#')
    if (authority.isEmpty() || '@' in authority) return null
    val parsed = address.toHttpUrlOrNull() ?: return null
    if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
    return WebLink(label, parsed.toString(), if (bare == null) "" else raw.substring(label.length))
}

private fun String.pathDestination(): String {
    val value = trim(' ', '\t')
    val title = when (value.lastOrNull()) {
        '"', '\'', ')' -> trailingTitle.find(value)
        else -> null
    }
    val target = if (title == null) value else value.take(title.range.first)
    return target.removeSurrounding("<", ">").trim(' ', '\t')
}

internal fun folderDestination(value: String): String? {
    val target = value.pathDestination()
    // A private room can open an explicit local path, never a task's delivery reference.
    return if (target.startsWith("xdt-file:")) null else chatPath(target, null)
}

private fun String.hasMessageLink() = "](" in this || mayHaveWebLink()

@Composable
internal fun userBody(value: String, startsInCode: Boolean = false): AnnotatedString {
    val links = value.hasMessageLink()
    val row = LocalPathRow.current
    if (links || '`' in value) {
        val body = styledText(value, insideCell = !links, startsInCode = startsInCode)
        if (row != null || "](" in value || body.hasLinkAnnotations(0, body.length) ||
            body.spanStyles.any { it.item.fontFamily == FontFamily.Monospace }) return body
    }
    if (row?.scope?.checks != null && !startsInCode) {
        return remember(value, row.scope.workdir) {
            val paths = PathSpans(row.scope.workdir)
            paths.prose(value, 0, value.length, 0)
            PathText(AnnotatedString(value), paths.spans)
        }.linked()
    }
    return groupMentionText(remember(value) { AnnotatedString(value) })
}

/** A frozen fragment cannot acquire its closing marker from the next fragment.
 * Keep short spans in the mutable tail. For a long link look ahead by at most one
 * destination and a short label, including one excess character for rejection. */
internal fun inlineBoundary(text: String, start: Int, end: Int): Int {
    if (end >= text.length || text[end] == '\n' || end <= start + 1) return end
    var i = end
    while (i > start && text[i - 1] != '\n') i--
    var strong = -1
    var code = -1
    var ticks = 0
    var bracket = -1
    while (i < end) {
        val c = text[i]
        if (c == '`') {
            val at = i++
            while (i <= end && text[i] == '`') i++
            if (code == -1) {
                code = at
                ticks = i - at
            } else if (i - at == ticks && i <= end) code = -1
        } else if (code == -1 && (c == '*' || c == '_' || c == '~') && text[i + 1] == c) {
            if (strong == -1) strong = i
            else if (text[strong] == c && i + 1 < end) strong = -1
            i += 2
        } else {
            if (code == -1 && c == '[') bracket = i
            i++
        }
    }
    val floor = start + (end - start) / 2
    if (bracket >= 0 && strong !in floor until bracket) {
        val limit = bracket + minOf(text.length - bracket, MAX_WEB_URL + 513)
        val candidate = text.substring(bracket, limit)
        val token = inlineTokens.matchAt(candidate, 0)
        if (token != null && token.range.last >= end - bracket) return bracket + token.range.last + 1
        if (token == null && limit == text.length && '\n' !in candidate) {
            val close = candidate.indexOf(']')
            if ((close == -1 || close == candidate.lastIndex) && candidate.length <= 512 ||
                close > 0 && candidate.getOrNull(close + 1) == '(' && candidate.indexOf(')', close + 2) < 0) return limit
        }
    }
    return when {
        strong >= floor -> strong
        code >= floor -> code
        else -> end
    }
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

// Inherit the parent's weight and the platform selection highlight. Only the
// typeface, size and foreground change, including inside a strong span.
internal fun inlineCodeStyle(foreground: Color) = SpanStyle(
    fontFamily = FontFamily.Monospace, fontSize = 13.sp, color = foreground
)

internal fun AnnotatedString.Builder.appendMarkdownLine(
    line: String, code: SpanStyle, paths: PathSpans? = null, appendLink: (MatchResult) -> Unit
) {
    fun spans(text: String, depth: Int) {
        val tokens = if (text.mayHaveWebLink()) inlineTokens else basicTokens
        var cursor = 0
        for (match in tokens.findAll(text)) {
            paths?.prose(text, cursor, match.range.first, length)
            append(text, cursor, match.range.first)
            val groups = match.groups
            val literal = groups[2]?.value
            val content = groups[1] ?: groups[5] ?: groups[6] ?: groups[7]
            when {
                literal != null -> withStyle(code) {
                    val ticks = if (literal.startsWith("``")) 2 else 1
                    paths?.add(length, length + literal.length - ticks * 2, literal.substring(ticks, literal.length - ticks))
                    append(literal, ticks, literal.length - ticks)
                }
                content != null -> {
                    val style = when {
                        groups[5] != null -> SpanStyle(textDecoration = TextDecoration.LineThrough)
                        groups[6] != null -> SpanStyle(fontStyle = FontStyle.Italic)
                        else -> SpanStyle(fontWeight = FontWeight.Bold)
                    }
                    val body = content.value
                    withStyle(style) {
                        if (depth < 3 && ('`' in body || body.hasMessageLink())) spans(body, depth + 1)
                        else {
                            paths?.prose(body, 0, body.length, length)
                            append(body)
                        }
                    }
                }
                groups.size > 10 && groups[10] != null -> withStyle(SpanStyle(fontWeight = FontWeight.Medium)) {
                    append('@')
                    append(buddyEscape.replace(groups[10]!!.value) { it.groupValues[1] })
                }
                else -> appendLink(match)
            }
            cursor = match.range.last + 1
        }
        val pending = if (text.indexOf("](", cursor) >= 0) pendingPath.find(text, cursor) else null
        val end = pending?.range?.first ?: text.length
        paths?.prose(text, cursor, end, length)
        append(text, cursor, end)
        if (pending != null) append(pending.groupValues[1])
    }
    spans(line, 0)
}

/** Verification only adds an interaction to this range. Its text never changes. */
internal fun AnnotatedString.Builder.appendPathLink(
    paths: PathSpans?, label: String, destination: String,
    roomLink: ((String) -> LinkAnnotation.Clickable)? = null
) {
    val start = length
    append(label)
    if (paths != null) paths.add(start, length, destination.pathDestination())
    else if (roomLink != null) folderDestination(destination)?.let { addLink(roomLink(it), start, length) }
}

@Composable
private fun styledText(value: String, insideCell: Boolean, startsInCode: Boolean = false): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val uri = LocalUriHandler.current
    val ctx = LocalContext.current
    val jump = rememberUpdatedState(LocalTaskJump.current)
    val openFolder = rememberUpdatedState(LocalOpenFolder.current)
    val folders = openFolder.value != null
    val row = LocalPathRow.current
    val task = LocalTaskPaths.current != null
    val styled = remember(value, insideCell, colors, uri, ctx, startsInCode, folders, LocalConfiguration.current.locales,
        row?.scope, task) {
        val paths = row?.takeIf { it.scope.checks != null }?.let { PathSpans(it.scope.workdir) }
        val result = buildAnnotatedString {
            val link = TextLinkStyles(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline))
            val code = inlineCodeStyle(colors.onSurfaceVariant)
            // Even when there is no row verifier, a task must never use the private-room shortcut.
            val roomLink: ((String) -> LinkAnnotation.Clickable)? = if (task || !folders) null else { path ->
                LinkAnnotation.Clickable("folder", link) { openFolder.value?.invoke(path) }
            }
            fun messageLink(match: MatchResult) {
                val groups = match.groups
                val bare = groups[8]?.value
                val destination = groups[4]?.value
                val web = match.webLink()
                when {
                    web != null -> {
                        withLink(LinkAnnotation.Url(web.url, link) {
                            try { uri.openUri(web.url) }
                            catch (_: Exception) {
                                Toast.makeText(ctx, tr(R.string.chat_link_error), Toast.LENGTH_SHORT).show()
                            }
                        }) { append(web.label) }
                        append(web.suffix)
                    }
                    groups.size > 9 && groups[9] != null -> append(match.value)
                    destination != null && !destination.startsWith("cindy:") && !destination.startsWith("xdt-maker:") -> {
                        appendPathLink(paths, groups[3]!!.value, destination, roomLink)
                    }
                    bare != null || destination != null -> {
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
                }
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
                appendMarkdownLine(line, code, paths, ::messageLink)
                if (heading || quote) pop()
            }
        }
        PathText(result, paths?.spans.orEmpty())
    }
    return groupMentionText(styled.linked())
}

// Compose expands a link to the minimum button height by default. In a paragraph that
// can capture taps on code or on the text in the next line. Limit only the inline targets.
@Composable
internal fun InlineLinkTargets(value: AnnotatedString, content: @Composable () -> Unit) {
    if (!value.hasLinkAnnotations(0, value.length)) {
        content()
        return
    }
    val base = LocalViewConfiguration.current
    val inline = remember(base) {
        object : ViewConfiguration by base {
            override val minimumTouchTargetSize = DpSize(base.minimumTouchTargetSize.width, 0.dp)
        }
    }
    CompositionLocalProvider(LocalViewConfiguration provides inline, content = content)
}

@Composable
internal fun CellMarkdown(value: String, align: TextAlign, header: Boolean) {
    val content = if (LocalCardPlainText.current) AnnotatedString(value) else styledText(value, true)
    InlineLinkTargets(content) {
        MessageText(content, Modifier.fillMaxWidth(), style = LocalTextStyle.current.copy(textAlign = align,
            fontWeight = if (header) FontWeight.SemiBold else FontWeight.Normal,
            fontSize = 13.sp, lineHeight = 18.sp), color = MaterialTheme.colorScheme.onSurface)
    }
}

@Composable
internal fun ReplyPreview(source: String) {
    val first = remember(source) { markdownBlocks(source, false).firstOrNull() }
    val preview = when (first) {
        is Block.Prose -> styledText(first.value, false)
        is Block.Code -> AnnotatedString(first.value, inlineCodeStyle(MaterialTheme.colorScheme.onSurfaceVariant))
        is Block.Grid -> styledText(first.columns.joinToString(" · "), true)
        null -> AnnotatedString(source)
    }
    InlineLinkTargets(preview) {
        MessageText(preview, color = MaterialTheme.colorScheme.onSurface, style = MarkdownBodyTextStyle,
            maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

/** Keep streaming, preview and persisted paragraphs on the same metrics at fractional densities. */
internal val MarkdownBodyTextStyle = TextStyle(
    fontSize = 15.sp,
    lineHeight = 22.sp,
    letterSpacing = 0.sp,
    fontWeight = FontWeight.Normal,
    fontStyle = FontStyle.Normal
)

/** Shared vertical gap between Markdown blocks; never applied above the first block. */
internal val MarkdownBlockSpacing = 5.dp

@Composable
private fun MarkdownCodeBlock(value: String, lang: String, maxLines: Int = Int.MAX_VALUE) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth()
        .background(colors.surfaceContainerHigh, RoundedCornerShape(12.dp)).padding(10.dp)) {
        if (lang.isNotBlank()) Text(lang, color = colors.primary, style = MaterialTheme.typography.labelSmall)
        Text(value, Modifier.horizontalScroll(rememberScrollState()),
            fontFamily = FontFamily.Monospace,
            fontSize = 13.sp, lineHeight = 19.sp, color = colors.onSurface,
            maxLines = maxLines, overflow = TextOverflow.Ellipsis)
    }
}

// Give completed paragraphs a skippable boundary. Growing the last block should
// not rebuild link handlers and text styles for each earlier block in the chunk.
@Composable
private fun CompletedParagraph(value: String, error: Boolean) {
    val colors = MaterialTheme.colorScheme
    val paragraph = styledText(value, false)
    InlineLinkTargets(paragraph) {
        MessageText(paragraph, style = MarkdownBodyTextStyle.copy(
            color = if (error) colors.error else colors.onSurface
        ))
    }
}

@Composable
internal fun MarkdownBody(source: String, startsInCode: Boolean, error: Boolean, motion: ProseMotion? = null) {
    val blocks = remember(source, startsInCode) { markdownBlocks(source, startsInCode) }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MarkdownBlockSpacing)) {
        for (block in blocks) when (block) {
            is Block.Prose -> {
                if (motion != null && !error && block === blocks.last()) key(block.offset) {
                    SmoothProse(styledText(block.value, false), motion)
                } else CompletedParagraph(block.value, error)
            }
            is Block.Grid -> Box {
                MarkdownTable(block.columns, block.rows, block.align)
            }
            is Block.Code -> MarkdownCodeBlock(block.value, block.lang)
        }
    }
}

private sealed interface PreviewPrepared {
    data class Prose(val text: AnnotatedString) : PreviewPrepared
    data class Code(val value: String, val lang: String) : PreviewPrepared
    data class Grid(val columns: List<String>, val rows: List<List<String>>, val align: List<TextAlign>) : PreviewPrepared
}

private sealed interface PreviewShown {
    data class Prose(val text: AnnotatedString, val maxLines: Int) : PreviewShown
    data class Code(val value: String, val lang: String, val maxLines: Int) : PreviewShown
    data class Grid(val columns: List<String>, val rows: List<List<String>>, val align: List<TextAlign>) : PreviewShown
}

private data class PreviewPlan(val shown: List<PreviewShown>, val overflow: Boolean)

private fun previewPlan(
    blocks: List<PreviewPrepared>,
    measurer: TextMeasurer,
    constraints: Constraints,
    maxLines: Int,
    truncated: Boolean
): PreviewPlan {
    var remaining = maxLines.coerceAtLeast(1)
    var overflow = truncated
    val shown = ArrayList<PreviewShown>(blocks.size)
    for (block in blocks) {
        if (remaining <= 0) {
            overflow = true
            break
        }
        when (block) {
            is PreviewPrepared.Prose -> {
                val layout = measurer.measure(
                    text = block.text,
                    style = MarkdownBodyTextStyle,
                    overflow = TextOverflow.Ellipsis,
                    maxLines = remaining,
                    constraints = constraints
                )
                val lines = layout.lineCount.coerceAtLeast(1)
                val allowed = minOf(remaining, lines)
                shown += PreviewShown.Prose(block.text, allowed)
                remaining -= allowed
                if (layout.hasVisualOverflow) {
                    overflow = true
                    remaining = 0
                }
            }
            is PreviewPrepared.Code -> {
                val lines = block.value.lines().size.coerceAtLeast(1)
                val allowed = minOf(remaining, lines)
                shown += PreviewShown.Code(block.value, block.lang, allowed)
                remaining -= allowed
                if (lines > allowed) overflow = true
            }
            is PreviewPrepared.Grid -> {
                val headerLines = 1
                val allowedRows = minOf(block.rows.size, (remaining - headerLines).coerceAtLeast(0))
                shown += PreviewShown.Grid(block.columns, block.rows.take(allowedRows), block.align)
                remaining -= headerLines + allowedRows
                if (allowedRows < block.rows.size) overflow = true
            }
        }
    }
    return PreviewPlan(shown, overflow)
}

/**
 * Collapsed Markdown preview using the exact paragraph block model and inline spans as
 * [MarkdownBody], but parsing only a bounded leading slice and measuring/composing only the
 * blocks needed for [maxLines]. Links, selection and body tap handling remain in the caller.
 */
@Composable
internal fun MarkdownPreviewBody(
    source: String,
    startsInCode: Boolean,
    maxLines: Int,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.onSurface,
    onOverflowChange: (Boolean) -> Unit
) {
    val slice = remember(source, startsInCode) { markdownPreviewSlice(source, startsInCode) }
    val blocks = remember(slice, startsInCode) { markdownBlocks(slice.text, startsInCode) }
    val measurer = rememberTextMeasurer()
    val prepared = ArrayList<PreviewPrepared>(blocks.size)
    for (block in blocks) {
        when (block) {
            is Block.Prose -> prepared += PreviewPrepared.Prose(styledText(block.value, false))
            is Block.Code -> prepared += PreviewPrepared.Code(block.value, block.lang)
            is Block.Grid -> prepared += PreviewPrepared.Grid(block.columns, block.rows, block.align)
        }
    }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val widthPx = constraints.maxWidth
        val measureConstraints = if (constraints.hasBoundedWidth) Constraints(maxWidth = widthPx) else Constraints()
        val plan = remember(prepared, measurer, measureConstraints, maxLines, slice.truncated) {
            previewPlan(prepared, measurer, measureConstraints, maxLines, slice.truncated)
        }
        SideEffect { onOverflowChange(plan.overflow) }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(MarkdownBlockSpacing)) {
            for (item in plan.shown) when (item) {
                is PreviewShown.Prose -> InlineLinkTargets(item.text) {
                    Text(item.text, style = MarkdownBodyTextStyle.copy(color = color),
                        maxLines = item.maxLines, overflow = TextOverflow.Ellipsis)
                }
                is PreviewShown.Code -> MarkdownCodeBlock(item.value, item.lang, item.maxLines)
                is PreviewShown.Grid -> MarkdownTable(item.columns, item.rows, item.align)
            }
        }
    }
}
