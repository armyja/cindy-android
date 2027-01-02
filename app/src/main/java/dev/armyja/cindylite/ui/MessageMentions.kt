package dev.armyja.cindylite.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import dev.armyja.cindylite.Conversations
import dev.armyja.cindylite.R
import dev.armyja.cindylite.im.ChatLine
import dev.armyja.cindylite.im.ChatMember
import dev.armyja.cindylite.tr

internal fun mentionStyle(color: Color) = SpanStyle(color = color, fontWeight = FontWeight.Medium)

private class MentionContext(val labels: Map<String, String?>, val open: (String) -> Unit)
private val LocalMentions = staticCompositionLocalOf<MentionContext?> { null }

/** Only the current room can supply identity. An ambiguous name can be styled, never opened.
 * Older messages with no recipient field fall back to the roster, explicit IDs take priority. */
internal fun messageMentionLabels(
    members: Map<String, ChatMember>, ids: Set<String>?, audience: String?
): Map<String, String?> = buildMap {
    val candidates = if (ids == null && audience == null) members.values else ids.orEmpty().mapNotNull(members::get)
    for (member in candidates) {
        val name = member.name.trim()
        if (name.isEmpty()) continue
        put(name, if (containsKey(name)) null else member.id)
    }
    if (audience == "humans" || audience == "everyone")
        for (name in listOf("所有人", "全员", "全員", "all", "everyone", "All", "Everyone")) put(name, null)
    if (audience == "bots" || audience == "everyone")
        for (name in listOf("所有伙伴", "所有夥伴", "All buddies", "all buddies", "bots")) put(name, null)
}

/** Match displayed UTF-16 offsets after Markdown has consumed its delimiters. Never
 * rebuild the string or overlap a link, inline code, a fenced block or an email. */
internal fun decorateMentions(
    body: AnnotatedString, labels: Map<String, String?>, color: Color, open: (String) -> Unit
): AnnotatedString {
    if (labels.isEmpty() || '@' !in body) return body
    val names = labels.keys.sortedByDescending { it.length }
    val text = body.text
    val style = mentionStyle(color)
    var result: AnnotatedString.Builder? = null
    var fenced = false
    var offset = 0
    for (line in text.lineSequence()) {
        val delimiter = line.trimStart().startsWith("```")
        if (delimiter) fenced = !fenced
        if (!delimiter && !fenced) {
            var next = line.indexOf('@')
            while (next >= 0) {
                val from = offset + next
                val name = if (!text.canStartMention(from)) null else names.firstOrNull { label ->
                    text.startsWith(label, from + 1) &&
                        !(label.last().latinWord() && text.getOrNull(from + 1 + label.length)?.latinWord() == true)
                }
                next = line.indexOf('@', next + 1 + (name?.length ?: 0))
                if (name == null) continue
                val end = from + 1 + name.length
                if (body.hasLinkAnnotations(from, end) || body.spanStyles.any {
                    it.start < end && it.end > from && it.item.fontFamily == FontFamily.Monospace
                }) continue
                val builder = result ?: AnnotatedString.Builder(body).also { result = it }
                val id = labels[name]
                builder.addStyle(style, from, end)
                if (id != null) builder.addLink(LinkAnnotation.Clickable("mention/$id") { open(id) }, from, end)
            }
        }
        offset += line.length + 1
    }
    return result?.toAnnotatedString() ?: body
}

@Composable
internal fun groupMentionText(body: AnnotatedString): AnnotatedString {
    val context = LocalMentions.current ?: return body
    val color = MaterialTheme.colorScheme.primary
    return remember(body, context, color) { decorateMentions(body, context.labels, color, context.open) }
}

@Composable
internal fun GroupMessageBody(state: Conversations, row: ChatLine, text: String, body: @Composable () -> Unit) {
    if ('@' !in text || row.roomId != state.target?.group?.id || row.roomId == null) {
        body()
        return
    }
    val directory = state.directory
    val anchor = remember(row.roomId, row.id) { mutableStateOf(IntOffset.Zero) }
    var selected by remember(row.roomId, row.id, row.revision) { mutableStateOf<String?>(null) }
    val context = remember(directory, row.mentionIds, row.mentionAudience, row.id, row.revision, row.roomId) {
        MentionContext(messageMentionLabels(directory, row.mentionIds, row.mentionAudience)) { selected = it }
    }
    Box(Modifier.pointerInput(anchor) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            anchor.value = down.position.round()
        }
    }) {
        CompositionLocalProvider(LocalMentions provides context, content = body)
        val member = selected?.let(directory::get)
        if (member != null) Box(Modifier.absoluteOffset { anchor.value }) {
            LiteDropdownMenu(true, { selected = null }, shape = RoundedCornerShape(18.dp)) {
                Row(Modifier.widthIn(max = 280.dp).padding(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    MemberAvatar(member.name, state.groupAvatar(member.id), 36.dp)
                    Column(Modifier.weight(1f, fill = false)) {
                        Text(member.name, style = MaterialTheme.typography.titleSmall,
                            maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (state.directoryVerified) Text(tr(when {
                            member.mine -> R.string.chat_me
                            member.kind == "bot" -> R.string.lite_buddy
                            member.role == "owner" -> R.string.group_panel_owner
                            member.role == "admin" -> R.string.group_panel_admin
                            else -> R.string.lite_member
                        }), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
